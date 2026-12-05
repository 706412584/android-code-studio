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
 * Python 3.14 运行时的 Gitee 镜像直装（aarch64 deb，`tools-debs-v1` Release）。
 *
 * <p><b>为什么需要</b>：ACS 自举源（`acs-packages-*.gitlab.io`）只有 python 3.12
 * 时代的旧链且实测 DNS 不可达；而 Python 3.14 由 termux-packages 全源码自编译
 * （与 JDK 25 同一工作区、同一 `com.tom.rv2ide` 前缀），产出本应用可直接
 * `dpkg -i` 的 deb。消费方：AI 助手的 python 执行能力、模板脚本工具链。
 *
 * <p><b>闭包怎么定的</b>：先对 `libpython3.14.so` 与全部 lib-dynload 下的 `.so` 做
 * `readelf -d` NEEDED 扫描、与设备 `$PREFIX/lib` 比对 soname；再经黑鲨实机验证
 * （2026-12-06）补上两个 NEEDED 扫描覆盖不到的维度——dpkg **声明依赖**
 * （`libcrypt`、`ncurses-ui-libs`：不装则 `dpkg --configure python` 直接拒绝）与
 * **符号级 ABI**（设备 libexpat 2.7.1 缺 `XML_SetHashSalt16Bytes`，`pyexpat.so`
 * dlopen 失败 → xmlrpc → distlib → pip 整链瘫，ensurepip 装不上）。最终
 * **8 个 deb**：5 个缺库（libcrypt/libexpat/gdbm/libandroid-posix-semaphore/
 * ncurses 6.6）+ ui-libs + python 本体 + ensurepip wheels；其余 10 个依赖
 * （zlib/zstd/libffi/liblzma/readline/libbz2/openssl/libsqlite/libandroid-support/
 * ncursesw 等）随 bootstrap 就位且 ABI 兼容。
 *
 * <p><b>ncurses 的坑</b>：文件名含 `+`（`6.6.20260307+really6.5.20250830`），
 * Gitee 上传接口会把 `+` 变空格（libc++ → `libc  ` 同款问题）。镜像登记的是
 * 重命名后的 `-` 版；**deb 内的 Package 名不受影响**（仍是 `ncurses`），dpkg
 * 按包名判「已装」不受文件名影响。
 *
 * <p><b>同包名不同版本的判装</b>：ncurses（设备 6.5，文件级判 `libpanelw.so.6`）
 * 与 libexpat（设备 2.7.1，**按 dpkg 版本 ≥ 2.8 判**——按文件名判不出符号缺失）
 * 都不能用包名跳过。与 [com.tom.rv2ide.artificial.agent.codegraph.NodeMirror]
 * 的 libicu 同理。
 *
 * <p><b>为什么用 dpkg 而不是 apt</b>：与 [JdkMirror] 同理由——apt 仍会去连
 * 同一个不可达的自举源；`dpkg -i` 只处理本地文件，依赖闭包已在镜像清单里。
 */
object PythonMirror {

  private const val RELEASE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-apt-arm64/releases/download/tools-debs-v1"

  private const val CONNECT_TIMEOUT_MS = 15_000
  private const val READ_TIMEOUT_MS = 120_000
  private const val DPKG_TIMEOUT_MS = 5 * 60 * 1000L

  /**
   * 按依赖从底层到顶层排列（dpkg 按此顺序解包）。
   *
   * <p>installedCheck 的判据各不相同，见各条目注释。
   */
  private val PACKAGES =
      listOf(
          // libandroid-posix-semaphore：`_thread` 模块链的 posix 信号量桥，
          // bootstrap 没有。按包名判装（同包名无版本歧义）。
          Deb("libandroid-posix-semaphore_0.1-4_aarch64.deb",
              "f13ded38b6b788114828549c7f5595c151599e67e5b661728b0b2aaa2aa3f493") { marker ->
            isDpkgInstalled(marker)
          },
          // libcrypt：python deb 的声明依赖（NEEDED 扫描不可见——运行时不被
          // libpython 直接链接）。不装则 dpkg --configure python 直接拒绝（实机踩过）。
          Deb("libcrypt_0.2-6_aarch64.deb",
              "0b41e109cdebfb22fc9371ac260cf3b4c2b464213eb8697a3cd9fad0aed57908") { marker ->
            isDpkgInstalled(marker)
          },
          // libexpat 2.11：**符号级 ABI**——pyexpat.so 引用 `XML_SetHashSalt16Bytes`，
          // 设备自举源的 2.7.1 没有，dlopen 失败让 xmlrpc→distlib→pip 整链瘫。
          // 包名判装会跳过旧版，必须按 dpkg 版本 ≥ 2.8 判（同 NodeMirror libicu 的坑）。
          Deb("libexpat_2.11.0_aarch64.deb",
              "45f328012daefc9b848fc96a08896dddc557f52de2c72dff0a734f30f3df2e73") { _ ->
            currentLibexpatVersion() >= 2.8f
          },
          // gdbm：提供 libgdbm.so / libgdbm_compat.so（`_gdbm` 动态模块的 NEEDED）。
          // Depends: readline（设备已有 8.3.1）。按包名判装。
          Deb("gdbm_1.26-1_aarch64.deb",
              "2179f5dac9cd8994ed6bc9f06089b9b092b5175e83dd8a8ddf61eba454daa660") { marker ->
            isDpkgInstalled(marker)
          },
          // ncurses 6.6：只为 `libpanelw.so.6`（`curses` 动态模块的 NEEDED）。
          // 设备 6.5 的包名也是 ncurses——按包名跳过会漏装，必须按文件判。
          Deb("ncurses_6.6.20260307-really6.5.20250830_aarch64.deb",
              "ba37a196e394799dc2d334f35a969db21fdbec6120f35b33774c6e27508f19ca") { _ ->
            File(prefixDir(), "lib/libpanelw.so.6").isFile
          },
          // ncurses-ui-libs：ncurses 6.6 的声明依赖（menu/form 库），python 的
          // 声明依赖链要求它。按包名判装。
          Deb("ncurses-ui-libs_6.6.20260307-really6.5.20250830_aarch64.deb",
              "7cb969e220e022753e14e4e469cc0f225d42c2ae443ba7f7f9886ef06f4c555a") { marker ->
            isDpkgInstalled(marker)
          },
          // python 本体：libpython3.14.so + 解释器 + 标准库。按包名判装。
          Deb("python_3.14.10-1_aarch64.deb",
              "66e90493961ad57ef0700e8f5a04934e4bed840a91486250ac760489d68ec408") { marker ->
            isDpkgInstalled(marker)
          },
          // ensurepip wheels：pip 的离线 wheel（`python -m ensurepip` 用）。
          // 架构无关（all），Recommended 而非 Depends——pip 是可选能力但脚本生态
          // 几乎离不开它。按包名判装。
          Deb("python-ensurepip-wheels_3.14.10-1_all.deb",
              "f41a7abde7f667e83cb1ee786454932d464dc50e4c7238a2ac0016a7cd742cd1") { marker ->
            isDpkgInstalled(marker)
          },
      )

  /** 一个镜像 deb 及其「已装」判据。 */
  private data class Deb(
      val fileName: String,
      val sha256: String,
      val installedCheck: (String) -> Boolean,
  )

  /** 镜像只提供 aarch64。 */
  fun isAvailable(): Boolean = Build.SUPPORTED_ABIS.firstOrNull() == "arm64-v8a"

  /** `$PREFIX/bin/python3.14` 存在且可执行（幂等的成功判据）。 */
  fun isInstalled(): Boolean = pythonBinary().isFile && pythonBinary().canExecute()

  /**
   * 下载、逐个校验并按序 dpkg 安装全部 deb。
   *
   * <p>**已装的包跳过**（判据见 [PACKAGES] 各条目）：设备若有 3.12 的旧 python
   * 也**不会被覆盖**（包名 `python` 相同、版本号更高，dpkg 视为升级；如需保留
   * 旧版由调用方先判 `isInstalled()`）。实际上自举源装不出 python，这里几乎
   * 总是全新安装。
   *
   * @return [isInstalled]
   */
  fun install(onOutput: (String) -> Unit): Boolean {
    if (!isAvailable()) {
      onOutput("[镜像] 仅提供 aarch64 包，当前设备架构不受支持。")
      return false
    }
    val workDir = File(Environment.HOME, "acs/python-mirror").apply { mkdirs() }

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

    return if (isInstalled()) {
      onOutput("[镜像] Python 3.14 安装完成：${pythonBinary().absolutePath}")
      true
    } else {
      onOutput("[镜像] dpkg 全部成功，但 ${pythonBinary().absolutePath} 不可执行。")
      false
    }
  }

  /** deb 文件名去掉版本与后缀 → 包名（`python_3.14.10-1_aarch64.deb` → `python`）。 */
  @JvmStatic fun debName(fileName: String): String = fileName.substringBefore("_")

  private fun prefixDir(): File = File(TermuxConstants.TERMUX_PREFIX_DIR_PATH)

  /**
   * 设备已装 libexpat 的版本（dpkg status 里 `Package: libexpat` 的 Version 段，
   * 如 `2.7.1-1` → 2.7）。
   *
   * <p>pyexpat 需要的 `XML_SetHashSalt16Bytes` 在 2.8+ 才有；读不了返回 0f
   * （代表「旧到必须升级」——宁可多装一次无害的幂等升级）。
   */
  private fun currentLibexpatVersion(): Float {
    val status = File(prefixDir(), "var/lib/dpkg/status")
    if (!status.isFile) return 0f
    return try {
      status
          .bufferedReader()
          .lineSequence()
          .run {
            var inPkg = false
            var version = 0f
            for (line in this) {
              if (line.startsWith("Package:")) {
                inPkg = line.substringAfter(':').trim() == "libexpat"
              } else if (inPkg && line.startsWith("Version:")) {
                val v = line.substringAfter(':').trim().substringBefore('-').substringBefore('+')
                version = v.toFloatOrNull() ?: 0f
                break
              }
            }
            version
          }
    } catch (_: Exception) {
      0f
    }
  }

  private fun pythonBinary(): File = File(prefixDir(), "bin/python3.14")

  /**
   * dpkg status 里某包是否 `install ok installed`。
   *
   * <p>自包含实现（不复用 CodeGraphInstaller 的同名方法——那会引入
   * codegraph 包的反向依赖；判装逻辑 30 行，复制比耦合划算）。
   */
  private fun isDpkgInstalled(pkg: String): Boolean {
    val status = File(prefixDir(), "var/lib/dpkg/status")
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

  /** 单文件下载，每 10% 转发一次进度。 */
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
