/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.services.builder

import android.os.Build
import androidx.annotation.StringRes
import com.tom.rv2ide.R
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.tooling.api.Aapt2Config
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.ReleaseAssets
import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit
import java.util.function.BooleanSupplier
import org.slf4j.LoggerFactory

/**
 * 选出这次构建该用的 aapt2：随包带的 37.0.0，或者回退到 34.0.4。
 *
 * 为什么要两版：AGP 9.x 打 release 包时固定调用
 * `aapt2 optimize … --resource-path-shortening-map=<映射>`，34.0.4 不认这个参数（报 unknown option），
 * AGP 又把失败吞掉，结果是 APK 里没有 manifest 和资源。37.0.0 支持它。
 * 34.0.4 留着当回退：系统太旧、二进制跑不起来，或者用户在设置里手动选了它——这时由兼容层
 * （`assets/acs-compat`）把资源包顶上。
 *
 * 37.0.0 来自 AOSP android-17.0.0_r1，静态链接，实测 Android 10 上能完整跑通
 * （compile / link / optimize 以应用 uid 执行）；再低的系统没有验证过，就不再冒险。
 * 能不能跑以**实际执行一次 `aapt2 version`** 为准，而不是只看版本号。
 */
object Aapt2Selector {

  const val VERSION = "37.0.0"
  const val LEGACY_VERSION = "34.0.4"

  /** 随包带的 37.0.0：放在 jniLibs 里，安装器会把它解到 nativeLibraryDir 并带上执行权限。 */
  const val LIBRARY_NAME = "libaapt2_37.so"

  /**
   * 可选下载的版本。37 随包、34.0.4 是最终回退，36 只在用户于设置里明确选择时下载
   * （见 [download]）；素材来自 `components-v1` Release 的 `aapt2-36.0.0-aarch64`。
   */
  const val DOWNLOADABLE_VERSION = "36.0.0"

  /**
   * 装给 Gradle 用的文件名必须是 `aapt2`：AGP 会检查
   * `android.aapt2FromMavenOverride` 指定的路径**以 aapt2 结尾**，否则直接拒绝配置
   * （"Custom AAPT2 location does not point to an AAPT2 executable"）。
   * nativeLibraryDir 里的文件只能叫 lib*.so，所以复制一份到这里。
   */
  private const val INSTALLED_NAME = "aapt2"

  /** 自动选用 37.0.0 的最低系统版本（见类注释）。 */
  const val MIN_SDK = 29

  private const val PROBE_TIMEOUT_SECONDS = 10L

  private val logger = LoggerFactory.getLogger(Aapt2Selector::class.java)

  /** 这次构建用的 aapt2；回退到 34.0.4 时 [fallbackReason] 说明原因。 */
  data class Choice(val file: File, val version: String, @StringRes val fallbackReason: Int? = null)

  private val lock = Any()

  @Volatile private var cached: Choice? = null

  /** 这次构建该用的 aapt2。结果在进程内缓存，第一次调用时会对 37.0.0 做一次自检。 */
  fun effective(): File = choose().file

  fun choose(): Choice {
    cached?.let { return it }
    synchronized(lock) {
      cached?.let { return it }
      val context = BaseApplication.getBaseInstance()
      val legacy = Environment.AAPT2
      val preference = BuildPreferences.aapt2Version
      val forceLegacy = preference == BuildPreferences.AAPT2_VERSION_LEGACY
      val sdkInt = Build.VERSION.SDK_INT

      // 用户选了按需下载的 36：已下载且能在本机跑就用它；否则用随包的 37，并在摘要里说明原因。
      var downloadedUnavailable: Int? = null
      if (
          preference == BuildPreferences.AAPT2_VERSION_36 &&
              !forceLegacy &&
              sdkInt >= MIN_SDK
      ) {
        val downloaded = installedTarget(DOWNLOADABLE_VERSION)
        if (downloaded.isFile && downloaded.canExecute() && runsOnThisDevice(downloaded)) {
          val choice = Choice(downloaded, DOWNLOADABLE_VERSION)
          logger.info("Using downloaded aapt2 {}", DOWNLOADABLE_VERSION)
          cached = choice
          // 这条早退路径同样要发布：否则启动时已发布 37、或回退时已删掉属性，
          // 用户改选 36 后 shell 构建拿到的仍是旧值/没有值。
          publishForShellBuilds(choice)
          return choice
        }
        downloadedUnavailable =
            if (downloaded.isFile) R.string.aapt2_reason_36_unusable else R.string.aapt2_reason_36_missing
        logger.warn(
            "Selected aapt2 {} is unavailable; using the bundled version instead", DOWNLOADABLE_VERSION)
      }

      // 强制回退或系统太旧时不复制（复制一次约 6 MB，没必要）。
      val installed =
          if (!forceLegacy && sdkInt >= MIN_SDK) {
            installCandidate(context)?.also { cleanOldInstalls() }
          } else {
            null
          }
      val target = installedTarget()
      val decided =
          decide(
              forceLegacy = forceLegacy,
              sdkInt = sdkInt,
              candidatePresent = installed != null,
              candidateRuns = { installed != null && runsOnThisDevice(installed) },
              legacy = legacy,
              candidate = installed ?: target,
          )
      val choice =
          if (
              downloadedUnavailable != null &&
                  decided.version == VERSION &&
                  decided.fallbackReason == null
          ) {
            decided.copy(fallbackReason = downloadedUnavailable)
          } else {
            decided
          }
      if (choice.fallbackReason != null) {
        logger.warn("Using the fallback aapt2 {} ({})", choice.version, context.getString(choice.fallbackReason))
      } else {
        logger.info("Using aapt2 {}", choice.version)
      }
      cached = choice
      publishForShellBuilds(choice)
      return choice
    }
  }

  /** Gradle 侧拿到的路径：必须是可执行文件且文件名以 aapt2 结尾（见 [INSTALLED_NAME]）。 */
  private fun installedTarget(version: String): File =
      File(File(Environment.ANDROIDIDE_HOME, "aapt2-$version"), INSTALLED_NAME)

  private fun installedTarget(): File = installedTarget(VERSION)

  /** 该版本是否已下载到本机（不试跑，供设置页展示用）。 */
  fun isDownloadedInstalled(version: String = DOWNLOADABLE_VERSION): Boolean {
    val file = installedTarget(version)
    return file.isFile && file.canExecute()
  }

  /**
   * 下载并安装可选版本（目前只有 36.0.0），返回可直接交给 Gradle 的可执行文件。
   *
   * 走 [ReleaseAssets]：Gitee 优先、GitHub 兜底、sha256 钉住；下载后试跑一次，跑不起来会
   * 删掉并抛 [IOException]。调用方应在 IO 线程执行，并通过 [progress] 把进度切回主线程。
   */
  @JvmOverloads
  fun download(
      version: String,
      progress: ((read: Long, total: Long) -> Unit)? = null,
      cancelled: () -> Boolean = { false },
  ): File {
    require(version == DOWNLOADABLE_VERSION) { "Unsupported downloadable aapt2: $version" }
    val target = installedTarget(version)
    ReleaseAssets.ensure(
        ReleaseAssets.AAPT2_36,
        target,
        progress?.let { callback -> ReleaseAssets.Progress { read, total -> callback(read, total) } },
        BooleanSupplier { cancelled() },
    )
    if (!target.canExecute() && !target.setExecutable(true)) {
      target.delete()
      throw IOException("无法把下载的 aapt2 $version 设为可执行：$target")
    }
    if (!runsOnThisDevice(target)) {
      target.delete()
      throw IOException("下载的 aapt2 $version 无法在这台设备上运行")
    }
    invalidate()
    logger.info("Downloaded and verified aapt2 {}", version)
    return target
  }

  /**
   * 把随包的 37 复制到应用私有目录，供 Gradle 通过 `android.aapt2FromMavenOverride` 使用。
   *
   * 直接指 nativeLibraryDir 里的 `libaapt2_37.so` 不行：AGP 只接受以 `aapt2` 结尾的路径。
   * 已存在且大小、可执行位一致时跳过复制（应用每次启动都会走到这里）。
   *
   * @return 可用的副本；随包文件缺失或复制失败时为 null
   */
  private fun installCandidate(context: android.content.Context): File? {
    val source = File(context.applicationInfo.nativeLibraryDir, LIBRARY_NAME)
    if (!source.isFile) {
      logger.warn("Bundled aapt2 {} is missing at {}", VERSION, source)
      return null
    }
    val target = installedTarget()
    if (target.isFile && target.length() == source.length() && target.canExecute()) {
      return target
    }
    return runCatching {
          target.parentFile?.mkdirs()
          source.copyTo(target, overwrite = true)
          target.setExecutable(true)
          target
        }
        .onFailure { logger.warn("Unable to install aapt2 {} to {}", VERSION, target, it) }
        .getOrNull()
  }

  /** 删掉不再使用的版本留下的副本目录（随包 37 与可下载的 36 保留），升级后不长期占着几 MB。 */
  private fun cleanOldInstalls() {
    val keep = setOf("aapt2-$VERSION", "aapt2-$DOWNLOADABLE_VERSION")
    Environment.ANDROIDIDE_HOME
        .listFiles { file -> file.isDirectory && file.name.startsWith("aapt2-") && file.name !in keep }
        ?.forEach { stale -> runCatching { stale.deleteRecursively() } }
  }

  /** 设置变化后清掉缓存，下一次构建重新选。 */
  fun invalidate() {
    cached = null
  }

  /**
   * 写在属性行上方的说明；撤掉属性时**只撤带这行说明的项**（用户手写的不动）。
   *
   * <p>用英文：Gradle 按 ISO-8859-1 读 properties，中文注释在用户侧显示为乱码。
   */
  private const val SHELL_OVERRIDE_COMMENT =
      "# Managed by Android Code Studio: the aapt2 used by gradlew in the built-in terminal and AI shell."

  /** gradle.properties 里的属性行（不含行尾）；`=` 与 `:` 两种分隔符都认。 */
  private val shellOverrideLine =
      Regex("[ \\t]*${Regex.escape(Aapt2Config.PROPERTY_AAPT2_FROM_MAVEN_OVERRIDE)}[ \\t]*[:=].*")

  /**
   * 把选中的 aapt2 同步给**不经** [GradleBuildService] 的构建：用户终端与 AI shell 里的
   * `gradlew` 没有 `-Pandroid.aapt2FromMavenOverride`，AGP 会从 Maven 取 x86-64 的 aapt2，
   * 在手机上起不来（真机实测：`Daemon startup failed`）。
   *
   * 写进用户级 gradle.properties 即可：AGP 在所有构建里都读它（真机实测，不带 `-P` 也生效），
   * IDE 构建照旧显式传 `-P`，两者取值相同。
   *
   * 回退到 [LEGACY_VERSION] 时撤掉这一项而不是写入它的路径：那条路径靠 IDE 构建专用的
   * 兼容层（`acs-compat`）兜着，shell 构建没有它，与其静默产出缺资源的 APK，不如让构建明确失败。
   * 同步失败只记日志——它只是让 shell 构建少传一个参数，不该影响 IDE 自己的构建。
   */
  private fun publishForShellBuilds(choice: Choice) {
    val home = Environment.GRADLE_USER_HOME ?: return
    publishForShellBuilds(choice, home)
  }

  /** [publishForShellBuilds] 的可测重载：显式指定 Gradle 用户目录。 */
  internal fun publishForShellBuilds(choice: Choice, gradleUserHome: File) {
    runCatching {
        val file = File(gradleUserHome, "gradle.properties")
        // ISO-8859-1 与原始字节一一对应：文件里任何非 ASCII 内容（例如 UTF-8
        // 中文注释）都能原样往返。Gradle 本身也是按 ISO-8859-1 读 properties 的。
        val current = if (file.isFile) String(file.readBytes(), Charsets.ISO_8859_1) else ""
        val updated =
            mergeShellOverride(
                current,
                choice.file.absolutePath.takeIf { choice.version != LEGACY_VERSION },
            )
        if (updated != current) {
          writeAtomically(file, updated.toByteArray(Charsets.ISO_8859_1))
          logger.info("Published aapt2 {} for shell builds", choice.version)
        }
      }
      .onFailure { logger.warn("Unable to publish the aapt2 override for shell builds", it) }
  }

  /**
   * 同目录临时文件 + rename 覆盖：启动瞬间可能有 shell 构建正在读该文件，
   * 截断再写会让它读到空文件或半截内容。
   */
  private fun writeAtomically(file: File, bytes: ByteArray) {
    file.parentFile?.mkdirs()
    val tmp = File(file.parentFile, "${file.name}.tmp")
    tmp.writeBytes(bytes)
    if (!tmp.renameTo(file)) {
      // rename 失败（极罕见，例如文件被占用）时退化为直接写，并清理临时文件。
      file.writeBytes(bytes)
      tmp.delete()
    }
  }

  /**
   * 把 [path] 合并进 gradle.properties 的文本；无需改动时返回 [existing] 本身。
   *
   * [path] 为 null 表示撤掉这一项。语义（与「由 IDE 管理该键」的注释一致）：
   *
   * - 写入/更新后，文件里**只保留一处**该属性，值就是 [path]；重复的旧行删除——
   *   Properties 语义下「最后一处生效」，只改第一处会让残留的旧行继续生效。
   * - IDE 写的项以上一行 [SHELL_OVERRIDE_COMMENT] 为标记；撤销时**只删带标记的**，
   *   用户手写的配置原样保留。
   * - 其余每一行连同各自的行尾逐字节保留。
   */
  internal fun mergeShellOverride(existing: String, path: String?): String {
    // 在换行符之后切开，每一段都带着自己的行尾，拼回去时文件其余部分逐字节不变。
    val lines = existing.split(Regex("(?<=\\n)")).toMutableList()
    val matches = lines.indices.filter { shellOverrideLine.matches(lines[it].trimEnd('\r', '\n')) }
    fun managedByIde(i: Int) = i > 0 && lines[i - 1].trimEnd('\r', '\n') == SHELL_OVERRIDE_COMMENT

    if (path == null) {
      val owned = matches.filter { managedByIde(it) }
      if (owned.isEmpty()) {
        return existing
      }
      val drop = mutableSetOf<Int>()
      owned.forEach { i ->
        drop.add(i)
        drop.add(i - 1)
      }
      return lines.filterIndexed { i, _ -> i !in drop }.joinToString("")
    }

    val entry = "${Aapt2Config.PROPERTY_AAPT2_FROM_MAVEN_OVERRIDE}=$path"
    if (matches.isEmpty()) {
      val eol = if (existing.contains("\r\n")) "\r\n" else "\n"
      val separator = if (existing.isEmpty() || existing.endsWith("\n")) "" else eol
      return existing + separator + SHELL_OVERRIDE_COMMENT + eol + entry + eol
    }

    // 第一处匹配行成为唯一的 IDE 项（必要时补上说明行）；其余匹配行连同它们的说明删除。
    val first = matches.first()
    val eol = if (existing.contains("\r\n")) "\r\n" else "\n"
    val body = lines[first].trimEnd('\r', '\n')
    val updatedFirst = entry + lines[first].substring(body.length)
    val drop =
        matches.drop(1).flatMap { i -> if (managedByIde(i)) listOf(i - 1, i) else listOf(i) }
            .toSet()
    val result = mutableListOf<String>()
    lines.forEachIndexed { i, line ->
      when {
        i == first -> {
          if (!managedByIde(first)) result.add(SHELL_OVERRIDE_COMMENT + eol)
          result.add(updatedFirst)
        }
        i in drop -> {}
        else -> result.add(line)
      }
    }
    val joined = result.joinToString("")
    return if (joined == existing) existing else joined
  }

  /** 纯决策，不碰设备：顺序就是优先级。 */
  internal fun decide(
      forceLegacy: Boolean,
      sdkInt: Int,
      candidatePresent: Boolean,
      candidateRuns: () -> Boolean,
      legacy: File,
      candidate: File,
  ): Choice {
    val fallback = Choice(legacy, LEGACY_VERSION)
    return when {
      forceLegacy -> fallback.copy(fallbackReason = R.string.aapt2_reason_forced)
      sdkInt < MIN_SDK -> fallback.copy(fallbackReason = R.string.aapt2_reason_old_system)
      !candidatePresent -> fallback.copy(fallbackReason = R.string.aapt2_reason_missing)
      !candidateRuns() -> fallback.copy(fallbackReason = R.string.aapt2_reason_unusable)
      else -> Choice(candidate, VERSION)
    }
  }

  /**
   * 让 37.0.0 跑一次 `version`：它自己是静态链接的，能不能在这台设备上执行只有试了才知道
   * （缺系统调用、被执行策略拦住等情况 exit code 都不是 0）。卡住按不能用处理。
   */
  private fun runsOnThisDevice(candidate: File): Boolean {
    val process =
        try {
          ProcessBuilder(candidate.absolutePath, "version").redirectErrorStream(true).start()
        } catch (e: IOException) {
          logger.warn("{} cannot be started on this device: {}", candidate, e.toString())
          return false
        }
    try {
      val output = process.inputStream.bufferedReader().use { it.readText() }
      val finished = process.waitFor(PROBE_TIMEOUT_SECONDS, TimeUnit.SECONDS)
      val ok = finished && process.exitValue() == 0 && output.contains("Android Asset Packaging Tool")
      if (!ok) {
        logger.warn("{} did not run properly (finished={}, output={})", candidate, finished, output.take(200))
      }
      return ok
    } finally {
      process.destroyForcibly()
    }
  }

  /** 进程启动后在后台先把自检做掉，免得第一次构建时才等它。 */
  fun warmUp() {
    Thread({
          runCatching { choose() }.onFailure { logger.warn("aapt2 warm-up failed", it) }
        })
        .apply {
          isDaemon = true
          name = "aapt2-selector"
          start()
        }
  }
}
