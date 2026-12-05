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
 * ripgrep 16 的 Gitee 镜像直装（单 deb，`tools-debs-v1` Release）。
 *
 * <p><b>为什么独立成类而不并入 PythonMirror</b>：rg 与 python 无依赖关系
 * （rg 静态链 pcre2，不碰 python 的闭包），两者可各自安装/升级；把两套清单
 * 混在一个类里，改 python 闭包时容易误动 rg 的 sha256。
 *
 * <p>安装判据按 dpkg 包名（`ripgrep`）；rg 是独立工具，无「同包名旧版 ABI」
 * 问题——升级即重装，不需要 PythonMirror 那套版本判装。
 *
 * <p>消费方：AI grep 工具的加速后端（[com.tom.rv2ide.ai.tool.RgBackend] 的
 * Termux 实现按 `$PREFIX/bin/rg` 存在性探测，装上即生效，无需重启 agent）。
 */
object RgMirror {

  private const val RELEASE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-apt-arm64/releases/download/tools-debs-v1"

  private const val DEB_NAME = "ripgrep_16.0.0_aarch64.deb"
  private const val DEB_SHA256 =
      "ccc859c8c1cdac0e58f65948793fce137b83d12f577f7451622f02985ffa3933"

  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 120_000
  private const val DPKG_TIMEOUT_MS = 60_000L

  /** 镜像只提供 aarch64。 */
  fun isAvailable(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

  /** `$PREFIX/bin/rg` 存在且可执行（幂等的成功判据）。 */
  fun isInstalled(): Boolean = rgBinary().isFile && rgBinary().canExecute()

  /** 下载、校验并 dpkg 安装。已装（dpkg 可见 `ripgrep` 包）则跳过。 */
  fun install(onOutput: (String) -> Unit): Boolean {
    if (!isAvailable()) {
      onOutput("[镜像] 仅提供 aarch64 包，当前设备架构不受支持。")
      return false
    }
    if (isDpkgInstalled("ripgrep") && isInstalled()) {
      onOutput("[镜像] ripgrep 已安装，跳过。")
      return true
    }
    val workDir = File(Environment.HOME, "acs/rg-mirror").apply { mkdirs() }
    val file = File(workDir, DEB_NAME)
    file.delete()
    onOutput("[镜像] 下载 $DEB_NAME…")
    if (!download("$RELEASE_BASE/$DEB_NAME", file, onOutput)) {
      file.delete()
      onOutput("[镜像] 下载失败")
      return false
    }
    val actual = sha256(file)
    if (!actual.equals(DEB_SHA256, ignoreCase = true)) {
      file.delete()
      onOutput("[镜像] 校验失败：期望 $DEB_SHA256，实际 $actual")
      return false
    }
    if (!runDpkg(file, onOutput)) {
      onOutput("[镜像] dpkg 安装失败")
      return false
    }
    file.delete()
    return if (isInstalled()) {
      onOutput("[镜像] ripgrep 安装完成：${rgBinary().absolutePath}")
      true
    } else {
      onOutput("[镜像] dpkg 成功，但 ${rgBinary().absolutePath} 不可执行。")
      false
    }
  }

  private fun rgBinary(): File = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/rg")

  private fun isDpkgInstalled(pkg: String): Boolean {
    val status = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "var/lib/dpkg/status")
    if (!status.isFile) return false
    return try {
      status
          .bufferedReader()
          .lineSequence()
          .run {
            var inPkg = false
            var installed = false
            for (line in this) {
              if (line.startsWith("Package:")) {
                if (installed) break
                inPkg = line.substringAfter(':').trim() == pkg
              } else if (inPkg && line.startsWith("Status:")) {
                if (line.substringAfter(':').trim() == "install ok installed") installed = true
              }
            }
            installed
          }
    } catch (_: Exception) {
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

  private fun runDpkg(deb: File, onOutput: (String) -> Unit): Boolean {
    val prefix = TermuxConstants.TERMUX_PREFIX_DIR_PATH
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
        onOutput("[镜像] dpkg 超时，已终止。")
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
