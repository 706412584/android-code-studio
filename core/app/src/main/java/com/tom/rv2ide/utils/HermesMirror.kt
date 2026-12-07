/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of GNU GPL v3.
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
 * RN 各版本对应的 arm64 hermesc 分发（Gitee Release）。
 *
 * npm 包里的 hermesc 只有 linux-x86_64 / osx / win64——Android arm64 设备上
 * release 构建必须用自行编译的 arm64 版本（验证配方见 memory/rn-local-build.md）。
 * 每个支持的 RN 版本一个二进制，安装到 `$PREFIX/opt/react-native/<rnVersion>/hermesc`；
 * 构建侧（acs-compat.init.gradle 的 react.hermesCommand）按工程 node_modules 里
 * 实际的 RN 版本取对应路径，版本不匹配时报错而不是静默用错编译器。
 */
object HermesMirror {

  private const val RELEASE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-react-native-mirror/releases/download/hermesc-v1"

  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 300_000

  /**
   * RN 版本 → hermesc 二进制的 sha256。
   *
   * 自编译产物（Termux clang20、PIE、`HERMES_IS_ANDROID=ON`，配套
   * hermes-2025-07-07-RNv0.81.0-e0fc67142ec0763c6b6153ca2bf96df815539782）。
   * 新增 RN 版本时先在设备上按同一配方编译并填入真实哈希，禁止占位。
   */
  private val HERMESC =
      mapOf(
          // 设备上按 memory/rn-local-build.md 配方自编译并真机验证过的产物。
          "0.81.4" to "139a9196e696e9efa319dc8c59e5132dcc597f8082653d4b71953b8e0b070332",
      )

  /** 镜像只提供 aarch64 二进制。 */
  fun isAvailable(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

  /** 安装根：`$PREFIX/opt/react-native/<rnVersion>/`。 */
  @JvmStatic
  fun installRoot(rnVersion: String): File =
      File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "opt/react-native/$rnVersion")

  /** 该 RN 版本的 hermesc 是否已就位且可执行。 */
  @JvmStatic
  fun isInstalled(rnVersion: String): Boolean = hermesc(rnVersion).canExecute()

  internal fun hermesc(rnVersion: String): File = File(installRoot(rnVersion), "hermesc")

  /** 该 RN 版本是否在分发表内（不在表内的版本无 arm64 hermesc 可装）。 */
  @JvmStatic
  fun isSupported(rnVersion: String): Boolean = HERMESC.containsKey(rnVersion)

  /** 分发表里的默认版本（没有 RN 工程打开时工具链页展示/安装它）。 */
  @JvmStatic
  fun defaultReactNativeVersion(): String = HERMESC.keys.first()

  fun install(rnVersion: String, onOutput: (String) -> Unit): Boolean {
    if (!isAvailable()) {
      onOutput("[Hermes] 仅提供 aarch64 二进制，当前设备架构不受支持。")
      return false
    }
    val expected = HERMESC[rnVersion]
    if (expected == null) {
      onOutput("[Hermes] RN $rnVersion 没有对应的 arm64 hermesc 分发。")
      return false
    }
    if (isInstalled(rnVersion)) {
      onOutput("[Hermes] RN $rnVersion 的 hermesc 已安装，跳过。")
      return true
    }
    val workDir = File(com.tom.rv2ide.utils.Environment.HOME, "acs/hermes-mirror")
        .apply { mkdirs() }
    val target = File(workDir, "hermesc-$rnVersion")
    target.delete()
    onOutput("[Hermes] 下载 RN $rnVersion 的 hermesc（约 2.3MB）…")
    if (!download("$RELEASE_BASE/hermesc-$rnVersion", target, onOutput)) {
      target.delete()
      return false
    }
    val actual = sha256(target)
    if (!actual.equals(expected, ignoreCase = true)) {
      target.delete()
      onOutput("[Hermes] 校验失败：期望 $expected，实际 $actual")
      return false
    }
    val dest = hermesc(rnVersion)
    dest.parentFile?.mkdirs()
    if (!target.renameTo(dest)) {
      try {
        FileOutputStream(dest).use { out -> target.inputStream().use { it.copyTo(out) } }
        target.delete()
      } catch (e: Exception) {
        onOutput("[Hermes] 写入失败：${e.message}")
        return false
      }
    }
    if (!dest.setExecutable(true)) {
      onOutput("[Hermes] 无法设置可执行位：${dest.absolutePath}")
      return false
    }
    onOutput("[Hermes] RN $rnVersion hermesc 安装完成：${dest.absolutePath}")
    return true
  }

  private fun download(url: String, target: File, onOutput: (String) -> Unit): Boolean {
    var connection: HttpURLConnection? = null
    return try {
      connection = URL(url).openConnection() as HttpURLConnection
      connection.connectTimeout = CONNECT_TIMEOUT_MS
      connection.readTimeout = READ_TIMEOUT_MS
      if (connection.responseCode !in 200..299) {
        onOutput("[Hermes] HTTP ${connection.responseCode}：$url")
        return false
      }
      connection.inputStream.use { input ->
        FileOutputStream(target).use { output ->
          val buffer = ByteArray(8192)
          while (true) {
            val n = input.read(buffer)
            if (n <= 0) break
            output.write(buffer, 0, n)
          }
        }
      }
      target.isFile && target.length() > 0L
    } catch (e: Exception) {
      onOutput("[Hermes] 下载异常：${e.message}")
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
