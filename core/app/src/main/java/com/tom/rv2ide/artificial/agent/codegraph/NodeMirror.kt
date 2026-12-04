/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.artificial.agent.codegraph

import android.os.Build
import com.termux.shared.termux.TermuxConstants
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.security.MessageDigest
import java.util.concurrent.TimeUnit

/**
 * CodeGraph 依赖的 nodejs 运行链的 Gitee 镜像兜底（aarch64 deb）。
 *
 * <p><b>为什么需要</b>：CodeGraph 硬依赖 `nodejs + c-ares + libicu + libsqlite`
 * （[CodeGraphInstaller.REQUIRED_PACKAGES]），缺一个 node 就起不来。这些包只能走
 * Termux 的 apt，而 ACS 自举源（`acs-packages-*.gitlab.io`）实测在设备上 DNS 都解析
 * 不了；CodeGraph 的安装界面遇到缺包时只会提示「先在终端里装好」，没有兜底路径。
 *
 * <p><b>包从哪来</b>：Termux 官方源（packages-cf.termux.dev）的 deb **重打包**——
 * 官方 deb 安装路径写死 `data/data/com.termux`，在本应用（包名 `com.tom.rv2ide`）
 * 下 dpkg 会 Permission denied；重打包把路径与维护脚本 shebang 统一改写为
 * `com.tom.rv2ide`（与 JDK 25 的自编译包同一前缀），上传到
 * `wu-yongchengsvip_admin/acs-apt-arm64` 的 `node-debs-v1` Release。
 *
 * <p><b>包含哪些包、为什么**必须**连 libicu/libcxx 一起装</b>：官方 nodejs 26/24 的
 * NEEDED 里有 `libicui18n.so.79`，而 ACS 自举源的 libicu 停在 77——只装 nodejs
 * 会因 ABI 不匹配起不来；官方 node 24.23 还引用 `std::__ndk1::__hash_memory`
 * （NDK r30 的 libc++ 新符号），自举源 libc++ 28c 里没有。镜像里 libicu 79.1、
 * libc++ 30 与 nodejs 配套（本地文件名用 `libcxx`——Gitee 资产名里 `++` 会被
 * 上传接口破坏成空格，deb 内的 Package 名仍是 `libc++`）。其余运行时依赖
 * （openssl/c-ares/libsqlite/zlib/libffi）随 ACS bootstrap 首装就位，无需镜像。
 *
 * <p><b>为什么用 dpkg 而不是 apt</b>：与 [com.tom.rv2ide.utils.JdkMirror] 同理由——
 * apt 仍会去连同一个不可达的源；`dpkg -i` 只处理本地文件。
 */
object NodeMirror {

  private const val RELEASE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-apt-arm64/releases/download/node-debs-v1"

  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 120_000
  private const val DPKG_TIMEOUT_MS = 10 * 60 * 1000L

  /**
   * 按依赖从底层到顶层排列（dpkg 按此顺序解包）。
   *
   * <p>不带 nodejs 26（`nodejs` 包）：CodeGraph 与 RN 都以 lts 的 24.x 为基线
   * （RN 6 要求 node ≥ 22 且实测 24.7 可用；26 与 `nodejs` 包名冲突字段
   * `Conflicts: nodejs-lts`）。26 的 deb 已在同一个 Release 里存档，将来要给
   * 用户「新版 node」时再接。
   *
   * <p><b>libicu 的「已装」必须按 ABI 版本判，不能按包名</b>：自举源的 libicu 77
   * 也叫包名 `libicu`，按名跳过会漏装 79——node 起不来（实测：
   * `CANNOT LINK EXECUTABLE "node": library "libicui18n.so.79" not found`）。
   * [Deb.installedCheck] 用 `libicui18n.so.79` 文件存在性替代包名判据。
   */
  private val PACKAGES =
      listOf(
          Deb(
              "libcxx_30_aarch64.deb",
              "d05dba5009974002cd112e2f64123b8f7ff2c98783b7c78a4775836617af713a") { _ ->
            // 官方 node 24.23 引用 `std::__ndk1::__hash_memory`（NDK r30 的 libc++ 新
            // 符号）；自举源 libc++ 是 28c（r28），运行期 CANNOT LINK。按包版本判
            // 而不是文件存在性：libc++_shared.so 文件名不带版本。
            currentLibcxxVersion() >= 30
          },
          Deb(
              "libicu_79.1_aarch64.deb",
              "4ba6402a52f7eaa40d2fa6a0abc0b860d42c83a5cc0b4821526c70750a0dd0e7") { _ ->
            // 按 ABI 文件判：包名 libicu 装的是 77 也算「已装」，会把 79 漏掉。
            File(prefixDir(), "lib/libicui18n.so.79").isFile
          },
          Deb("nodejs-lts_24.23.0_aarch64.deb", "0754470d49a4238edf6e3133431ae0148684cac7300495978c89f789f6e9bfca"),
          Deb("npm_12.2.3_all.deb", "6630f6a5a75886fc1d7f67fdd0721bd3670cb8a293723f06a76cb5ec3e14cf3b"),
      )

  /**
   * 一个镜像 deb。`installedCheck` 默认按 dpkg 清单判包名；libicu 这类**同包名
   * 不同 ABI 版本**的包必须传入文件级判据（`marker` 为要存在的文件名，如
   * `libicui18n.so.79`）。
   */
  private data class Deb(
      val fileName: String,
      val sha256: String,
      /**
       * `marker` 是包名。默认按 dpkg status 判 installed（不按 .list 文件——
       * `dpkg -r` 留下的残留 list 会误判「已装」而跳过安装）；libicu/libcxx 用
       * 文件级/版本级判据，见 [PACKAGES] 各条目注释。
       */
      val installedCheck: (String) -> Boolean = { marker ->
        CodeGraphInstaller.isDpkgStatusInstalled(marker)
      },
  )

  /** 镜像只提供 aarch64（npm 为 all，但依赖链整体按 arm64 校验）。 */
  fun isAvailable(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

  /**
   * 下载、逐个校验并按序 dpkg 安装全部 deb。
   *
   * <p>**已装的包跳过**（按 dpkg status 的 installed 态判；libicu 按 ABI 文件、
   * libcxx 按版本判，见 [PACKAGES] 各条目）：设备已有 node 时只补缺的，不会把
   * 用户环境降到镜像版本，也不会重复解包 50MB 的 node。
   *
   * @return `$PREFIX/bin/node` 存在且可执行
   */
  fun install(onOutput: (String) -> Unit): Boolean {
    if (!isAvailable()) {
      onOutput("[镜像] 仅提供 aarch64 包，当前设备架构不受支持。")
      return false
    }
    val workDir = File(Environment.HOME, "acs/node-mirror").apply { mkdirs() }

    for (deb in PACKAGES) {
      if (deb.installedCheck(debName(deb.fileName))) {
        onOutput("[镜像] ${debName(deb.fileName)} 已安装，跳过。")
        continue
      }
      val file = File(workDir, deb.fileName)
      file.delete()
      onOutput("[镜像] 下载 ${deb.fileName}…")
      if (!download("$RELEASE_BASE/${deb.fileName}", file, onOutput)) {
        file.delete()
        onOutput("[镜像] 下载失败：${deb.fileName}")
        return false
      }
      val actual = sha256(file)
      if (!actual.equals(deb.sha256, ignoreCase = true)) {
        file.delete()
        onOutput("[镜像] 校验失败（${deb.fileName}）：期望 ${deb.sha256}，实际 $actual")
        return false
      }
      if (!runDpkg(file, onOutput)) {
        onOutput("[镜像] dpkg 安装失败：${deb.fileName}")
        return false
      }
      file.delete()
    }

    val node = nodeBinary()
    val ok = node.isFile && node.canExecute()
    if (ok) {
      onOutput("[镜像] nodejs 安装完成：${node.absolutePath}")
    } else {
      onOutput("[镜像] dpkg 全部成功，但 ${node.absolutePath} 不可执行。")
    }
    return ok
  }

  /** deb 文件名去掉版本与后缀 → 包名（`nodejs-lts_24.23.0_aarch64.deb` → `nodejs-lts`）。 */
  @JvmStatic fun debName(fileName: String): String = fileName.substringBefore("_")

  private fun prefixDir(): File = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH)

  private fun nodeBinary(): File = File(prefixDir(), "bin/node")

  /**
   * 设备已装 libc++ 的版本（dpkg status 里 `Package: libc++` 的 Version 段）。
   *
   * <p>读不了（文件缺失/解析失败）返回 0，代表「旧到必须升级」——宁可多装一次
   * libc++（无害的幂等升级），不能把起不来的 node 留在设备上。
   */
  @JvmStatic fun currentLibcxxVersion(): Int {
    val status = File(prefixDir(), "var/lib/dpkg/status")
    if (!status.isFile) return 0
    return try {
      status
          .bufferedReader()
          .lineSequence()
          .run {
            var inLibcxx = false
            var version = 0
            for (line in this) {
              if (line.startsWith("Package:")) {
                inLibcxx = line.substringAfter(':').trim() == "libc++"
              } else if (inLibcxx && line.startsWith("Version:")) {
                version =
                    line.substringAfter(':').trim().substringBefore('-').toIntOrNull() ?: 0
                break
              }
            }
            version
          }
    } catch (_: Exception) {
      0
    }
  }

  /** 单文件下载，转发进度行。 */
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

  /** `dpkg -i` 安装本地 deb；输出原样转发。 */
  private fun runDpkg(deb: File, onOutput: (String) -> Unit): Boolean {
    val prefix = prefixDir().absolutePath
    val script =
        "export PREFIX='$prefix'; " +
            "export PATH=\"\$PREFIX/bin:\$PATH\"; " +
            "export LD_LIBRARY_PATH=\"\$PREFIX/lib\"; " +
            "export HOME='${Environment.HOME.absolutePath}'; " +
            "export DEBIAN_FRONTEND=noninteractive; " +
            "dpkg -i --force-overwrite '${deb.absolutePath}' 2>&1"
    return try {
      val pb = ProcessBuilder("/system/bin/sh", "-c", script)
      pb.redirectErrorStream(true)
      val process = pb.start()
      val reader =
          Thread {
            try {
              process.inputStream.bufferedReader().useLines { lines -> lines.forEach { onOutput(it) } }
            } catch (_: Exception) {
              // 进程被强杀时读取会抛，忽略：退出码已表达失败。
            }
          }
      reader.start()
      val finished = process.waitFor(DPKG_TIMEOUT_MS, TimeUnit.MILLISECONDS)
      if (!finished) {
        process.destroyForcibly()
        onOutput("[镜像] dpkg 超时（${DPKG_TIMEOUT_MS / 1000}s），已终止。")
        return false
      }
      reader.join(2000)
      process.exitValue() == 0
    } catch (e: Exception) {
      onOutput("[镜像] 无法执行 dpkg：${e.message}")
      false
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
