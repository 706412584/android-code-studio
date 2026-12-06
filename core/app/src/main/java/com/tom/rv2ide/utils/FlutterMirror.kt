/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.utils

import android.os.Build
import com.termux.shared.termux.TermuxConstants
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * Flutter SDK 的 Gitee 镜像直装（TermuxVoid flutter-termux 的 aarch64 预编译包）。
 *
 * <p><b>为什么能本地构建</b>：TermuxVoid 的包是 **bionic 原生**（ELF 解释器
 * `/system/bin/linker64`，NEEDED 只有 libc/libdl/libm）——不需要 proot，
 * 装进 Termux 前缀直接跑。包内含 Dart SDK（arm64）、gen_snapshot
 * （android-arm/arm64/x64 三 ABI 的 release AOT）、engine 工件，
 * `flutter build apk --release` 在手机上可完成。
 *
 * <p><b>分发</b>：原包 122MB 超 Gitee 单附件 100MB 上限，分两卷（64MB+53MB）
 * 上传 `acs-flutter-mirror` Release；安装时依次下载、拼接、校验整包
 * sha256、tar 解压到 `$PREFIX/opt/flutter`。
 *
 * <p><b>消费方</b>：Flutter 模板的本地构建（替代/补充云编译）；AI 助手经
 * shell 调 `flutter` 命令。与 [RgMirror] 的差异：不走 dpkg（不是 deb 包），
 * 判据是 `$PREFIX/opt/flutter/bin/flutter` 可执行。
 */
object FlutterMirror {

  private const val RELEASE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-flutter-mirror/releases/download/flutter-3.51.0-v1"

  private const val SDK_VERSION = "3.51.0-0.2.pre"

  private val PARTS =
      listOf(
          "flutter-3.51.0-aarch64.tar.xz.part-0" to
              "d350158af0a14149a65c36bdc72ab01892264edc396c24052b1b6aaa3a58928a",
          "flutter-3.51.0-aarch64.tar.xz.part-1" to
              "40a10eb6b7e24854f3d65778221a3336d00195f80eb9e657362bb4f3d8cd6112",
      )

  /** 整包（拼接后）sha256——TermuxVoid 官方 Release 的值。 */
  private const val FULL_SHA256 =
      "be1ce61254a3abe8ffc4ac318b32d1775fd0a442f983d4b5b077ed42c91217b8"

  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 600_000

  /** 镜像只提供 aarch64。 */
  fun isAvailable(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

  /** 安装根：`$PREFIX/opt/flutter`（TermuxVoid 的文档约定，与 NDK 同区）。 */
  @JvmStatic
  fun sdkRoot(): File = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "opt/flutter")

  /** `bin/flutter` 存在且可执行（幂等判据；sdkRoot/bin/flutter）。 */
  @JvmStatic
  fun isInstalled(): Boolean =
      File(sdkRoot(), "bin/flutter").isFile && File(sdkRoot(), "bin/flutter").canExecute()

  /** 下载两卷 → 拼接 → sha256 校验 → tar.xz 解压到 $PREFIX/opt。 */
  fun install(onOutput: (String) -> Unit): Boolean {
    if (!isAvailable()) {
      onOutput("[镜像] 仅提供 aarch64 包，当前设备架构不受支持。")
      return false
    }
    if (isInstalled()) {
      // 存量 SDK（shebang 修复上线前安装的）在这里补齐——幂等，已改写的返回 0。
      // 否则这些用户既拿不到修复，也不会重走安装流程（UI 对已安装项不给按钮）。
      val healed = rewriteShebangs(sdkRoot(), onOutput)
      if (healed > 0) {
        onOutput("[镜像] 已为现有 SDK 补齐 $healed 个脚本的 shebang。")
      }
      onOutput("[镜像] Flutter SDK 已安装，跳过。")
      return true
    }
    val workDir = File(Environment.HOME, "acs/flutter-mirror").apply { mkdirs() }
    val full = File(workDir, "flutter-aarch64.tar.xz")
    full.delete()

    // ---- 分卷下载与校验 ----
    for ((index, pair) in PARTS.withIndex()) {
      val (name, sha) = pair
      val part = File(workDir, name)
      part.delete()
      onOutput("[镜像] 下载 $name（第 ${index + 1}/${PARTS.size} 卷）…")
      if (!download("$RELEASE_BASE/$name", part, onOutput)) {
        part.delete()
        full.delete()
        onOutput("[镜像] 下载失败")
        return false
      }
      val actual = sha256(part)
      if (!actual.equals(sha, ignoreCase = true)) {
        part.delete()
        full.delete()
        onOutput("[镜像] 分卷校验失败：期望 $sha，实际 $actual")
        return false
      }
      onOutput("[镜像] 分卷 $name 校验通过")
    }

    // ---- 拼接 + 整包校验 ----
    onOutput("[镜像] 拼接分卷…")
    FileOutputStream(full).use { out ->
      for ((name, _) in PARTS) {
        File(workDir, name).inputStream().use { it.copyTo(out) }
      }
    }
    for ((name, _) in PARTS) File(workDir, name).delete()
    val fullActual = sha256(full)
    if (!fullActual.equals(FULL_SHA256, ignoreCase = true)) {
      full.delete()
      onOutput("[镜像] 整包校验失败：期望 $FULL_SHA256，实际 $fullActual")
      return false
    }
    onOutput("[镜像] 整包 sha256 校验通过（$SDK_VERSION）")

    // ---- 解压到 $PREFIX/opt（包内顶层是 flutter/）----
    val opt = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "opt").apply { mkdirs() }
    val existing = sdkRoot()
    if (existing.exists()) {
      onOutput("[镜像] 清理旧的 ${existing.absolutePath}…")
      existing.deleteRecursively()
    }
    onOutput("[镜像] 解压中（122MB，约 1-2 分钟）…")
    val ok = try {
      extractTarXz(full, opt, onOutput)
    } catch (e: Exception) {
      onOutput("[镜像] 解压异常：${e.message}")
      false
    }
    full.delete()
    if (!ok) {
      sdkRoot().deleteRecursively()
      onOutput("[镜像] 安装失败，已清理。")
      return false
    }

    // ---- 可执行位 ----
    val flutterBin = File(sdkRoot(), "bin/flutter")
    flutterBin.setExecutable(true)
    File(sdkRoot(), "bin/cache/dart-sdk/bin/dart").setExecutable(true)
    // gen_snapshot 也要（release AOT 用）
    sdkRoot()
        .walkTopDown()
        .filter { it.isFile && it.name == "gen_snapshot" || it.name == "flutter-dev" }
        .forEach { it.setExecutable(true) }

    // ---- shebang 改写 ----
    // Android 没有 /usr/bin/env，而 Flutter Gradle 插件（build.gradle 的
    // `executable("$flutterSdk/bin/flutter")`）由 Gradle daemon 直接 exec 脚本。
    // daemon 由 App 进程拉起，不带 termux-exec 的 LD_PRELOAD，shebang 必须是
    // Termux 绝对路径才能启动；终端里有 login 注入的预载，两条路径都应成立。
    val rewritten = rewriteShebangs(sdkRoot(), onOutput)
    onOutput("[镜像] 已改写 $rewritten 个脚本的 shebang（Termux bash 绝对路径）。")

    // ---- PATH 注入：Termux 的 login shell 会 source $PREFIX/etc/profile.d/*.sh ----
    // 比 Java 侧改 PATH 干净：AI 的 shell_execute（Termux 后端）、用户终端
    // 都自动生效。dart 的 pub 缓存走 HOME。
    val profileD = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "etc/profile.d")
    profileD.mkdirs()
    val script = buildString {
      append("export PATH=\"$")  // $PREFIX 展开留给 shell：写死会被 Termux 前缀迁移弄坏
      append("PREFIX/opt/flutter/bin:$")
      append("PATH\"\n")
      append("export ANDROID_HOME=\"$")
      append("HOME/android-sdk\"\n")
      append("export ANDROID_SDK_ROOT=\"$")
      append("HOME/android-sdk\"\n")
    }
    File(profileD, "flutter-sdk.sh").writeText(script)

    return if (isInstalled()) {
      onOutput("[镜像] Flutter $SDK_VERSION 安装完成：${sdkRoot().absolutePath}")
      onOutput("[镜像] PATH 已注入 profile.d（新终端会话生效）。")
      true
    } else {
      onOutput("[镜像] 解压完成但 ${flutterBin.absolutePath} 不可执行。")
      false
    }
  }

  /**
   * 把 SDK 内可执行脚本的 bash shebang 改写成 Termux 的 bash 绝对路径，返回改写的文件数。
   *
   * <p>为什么需要：Flutter 的 Gradle 插件由 Gradle daemon 直接 exec
   * `$flutterSdk/bin/flutter`，daemon 继承的是 App 进程环境（没有 termux-exec
   * 的 LD_PRELOAD），Android 又没有 `/usr/bin/env`——不改写时构建以
   * "bad interpreter" 失败。
   *
   * <p><b>只改 bash 系列</b>（`/usr/bin/env bash`、`/bin/bash`、`/usr/bin/bash`）：
   * 前两种写法里的 `/usr/bin/…` 在 Android 上不存在，`/bin/bash` 要 Android 10 才有。
   * `#!/bin/sh` 原生就能解析，保持原样——真机 SDK 里有 13 个这样的脚本，不改写时
   * 构建照样成功，换了解释器反而没有验证过。
   *
   * <p><b>只看有执行位的文件</b>：shebang 只在脚本被直接 exec 时才起作用；没有执行位的
   * 脚本总是经解释器调用（如被 source 的 `bin/internal/shared.sh`），改了也没有意义。
   * 范围限于 SDK 自身（安装器所有，升级时整体覆盖）。
   */
  internal fun rewriteShebangs(sdkRoot: File, onOutput: (String) -> Unit = {}): Int {
    val shebang = "#!${TermuxConstants.TERMUX_PREFIX_DIR_PATH}/bin/bash"
    var count = 0
    sdkRoot
        .walkTopDown()
        // 跳过 .git（镜像包是完整克隆，512MB）：里面没有需要执行的文件。
        .onEnter { it.name != ".git" }
        .filter { it.isFile && it.canExecute() }
        .forEach { file ->
          try {
            if (rewriteShebang(file, shebang)) count++
          } catch (e: Exception) {
            // 逐文件容错：单个文件失败不该中断安装（半装状态不会被 isInstalled 识别，
            // 但 PATH 注入等后续步骤仍应完成）。覆盖 IOException 与 SecurityException。
            onOutput("[镜像] shebang 改写失败：${file.absolutePath}（${e.message}）")
          }
        }
    return count
  }

  /** Android 上解析不了的 bash shebang（首行，已去掉行尾的回车与空白）。 */
  private val BASH_SHEBANGS = setOf("#!/usr/bin/env bash", "#!/bin/bash", "#!/usr/bin/bash")

  /** 首行不是 [BASH_SHEBANGS] 之一时原样返回 false；否则把首行换成 [shebang]。 */
  private fun rewriteShebang(file: File, shebang: String): Boolean {
    val head =
        file.inputStream().use { input ->
          val buffer = ByteArray(256)
          val n = input.read(buffer)
          if (n > 2) String(buffer, 0, n, Charsets.UTF_8) else ""
        }
    val original = head.substringBefore('\n').trimEnd('\r', ' ', '\t')
    if (original !in BASH_SHEBANGS) return false
    val bytes = file.readBytes()
    FileOutputStream(file).use { out ->
      out.write(shebang.toByteArray(Charsets.UTF_8))
      // 匹配到的 shebang 是纯 ASCII，字符数即字节数；其后的内容（行尾空白、换行、正文）
      // 逐字节照搬。
      out.write(bytes, original.length, bytes.size - original.length)
    }
    return true
  }

  /** tar.xz 解压（纯 Java XZ + tar：Android 无 xz 命令的兜底走 shell tar -xJ）。 */
  private fun extractTarXz(archive: File, targetDir: File, onOutput: (String) -> Unit): Boolean {
    // Termux 自带 tar 与 xz-utils（rootfs 里有）；shell 一把梭最快。
    val script =
        "export PREFIX='${TermuxConstants.TERMUX_PREFIX_DIR_PATH}'; " +
            "export PATH=\"\$PREFIX/bin:\$PATH\"; " +
            "export LD_LIBRARY_PATH=\"\$PREFIX/lib\"; " +
            "cd '${targetDir.absolutePath}' && " +
            "tar -xJf '${archive.absolutePath}' 2>&1"
    return try {
      val pb = ProcessBuilder("/system/bin/sh", "-c", script)
      pb.redirectErrorStream(true)
      val process = pb.start()
      val reader =
          Thread {
            try {
              process.inputStream.bufferedReader().useLines { lines ->
                var count = 0
                lines.forEach {
                  count++
                  if (count <= 5 || count % 500 == 0) onOutput(it)
                }
              }
            } catch (_: Exception) {
              // 进程被杀时流断开：退出码已表达结果。
            }
          }
      reader.start()
      val finished = process.waitFor(10, TimeUnit.MINUTES)
      if (!finished) {
        process.destroyForcibly()
        onOutput("[镜像] 解压超时，已终止。")
        return false
      }
      reader.join(2000)
      process.exitValue() == 0
    } catch (e: Exception) {
      onOutput("[镜像] 无法执行 tar：${e.message}")
      false
    }
  }

  private fun download(url: String, target: File, onOutput: (String) -> Unit): Boolean {
    var connection: HttpURLConnection? = null
    return try {
      connection = URL(url).openConnection() as HttpURLConnection
      connection.connectTimeout = CONNECT_TIMEOUT_MS
      connection.readTimeout = READ_TIMEOUT_MS
      if (connection.responseCode !in 200..299) {
        onOutput("[镜像] HTTP ${connection.responseCode}：$url")
        return false
      }
      val total = connection.contentLengthLong
      var readTotal = 0L
      var lastPercent = -1
      connection.inputStream.use { input ->
        FileOutputStream(target).use { output ->
          val buffer = ByteArray(8192)
          while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            output.write(buffer, 0, n)
            readTotal += n
            if (total > 0) {
              val percent = ((readTotal * 100) / total).toInt()
              if (percent / 10 != lastPercent / 10) {
                lastPercent = percent
                onOutput("[镜像] ${target.name} 下载 $percent%")
              }
            }
          }
        }
      }
      target.isFile && target.length() > 0L
    } catch (e: Exception) {
      onOutput("[镜像] 下载异常：${e.message}")
      false
    } finally {
      connection?.disconnect()
    }
  }

  private fun sha256(file: File): String {
    val digest = MessageDigest.getInstance("SHA-256")
    file.inputStream().use { input ->
      val buffer = ByteArray(8192)
      while (true) {
        val n = input.read(buffer)
        if (n <= 0) break
        digest.update(buffer, 0, n)
      }
    }
    return digest.digest().joinToString("") { "%02x".format(it) }
  }
}
