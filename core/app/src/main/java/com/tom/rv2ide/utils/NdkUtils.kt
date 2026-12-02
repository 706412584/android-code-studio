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

package com.tom.rv2ide.utils

import java.io.File
import org.slf4j.LoggerFactory

/**
 * NDK 安装探测。
 *
 * <p><b>只做结构性判断</b>：`ndk/<version>/ndk-build` 或 `source.properties` 存在即视为已安装。
 * 不执行 `clang -v`——Android 设备上的 NDK 往往包含宿主 Linux 的 x86-64 二进制，
 * 在本机根本执行不了；用它做可用性判断会把「已安装」误报成「未安装/损坏」，
 * 用户于是反复安装同一个 NDK。真正能否构建由 Gradle 构建阶段给出具体错误。
 *
 * <p>目录名也不要求必须是纯版本号：ACS 的 `android-native-kit` 解压后可能保留
 * `android-ndk-r28` 之类的名字（重命名失败时）。只要目录里有 `ndk-build` 就算可用。
 */
object NdkUtils {

  private val log = LoggerFactory.getLogger("ACSNdk")

  /** SDK 根目录；`ANDROID_HOME` 未初始化时退回 `HOME/android-sdk`。 */
  fun sdkRoot(): File {
    Environment.ANDROID_HOME?.let {
      return it
    }
    Environment.HOME?.let {
      return File(it, "android-sdk")
    }
    return File("android-sdk")
  }

  fun ndkRoot(): File = File(sdkRoot(), "ndk")

  /** 目录是否是结构完整的 NDK。 */
  fun isUsableNdk(dir: File?): Boolean {
    if (dir == null || !dir.isDirectory) {
      return false
    }
    return File(dir, "ndk-build").isFile || File(dir, "source.properties").isFile
  }

  /** 已安装 NDK 的目录（只含结构完整的）。 */
  fun installedNdkDirs(): List<File> = usableDirsIn(ndkRoot())

  /** 已安装版本名，按版本号降序；无法解析为版本号的目录排在后面。 */
  fun installedVersions(): List<String> = versionsIn(ndkRoot())

  fun isAnyInstalled(): Boolean = installedNdkDirs().isNotEmpty()

  /** 指定版本是否结构完整。 */
  fun isInstalled(version: String): Boolean {
    val dir = File(ndkRoot(), version)
    val usable = isUsableNdk(dir)
    log.info(
        "NDK {} 检查：dir={} exists={} usable={}", version, dir.absolutePath, dir.exists(), usable)
    return usable
  }

  /** 打印当前 NDK 探测详情，供实机排查「装了但检测不到」。 */
  fun logState() {
    val root = ndkRoot()
    log.info(
        "SDK={} readable={} NDK={} exists={} readable={}",
        sdkRoot().absolutePath,
        sdkRoot().canRead(),
        root.absolutePath,
        root.exists(),
        root.canRead())
    if (!root.isDirectory) {
      return
    }
    val children = root.listFiles()
    if (children.isNullOrEmpty()) {
      log.info("  （NDK 目录为空或不可读）")
      return
    }
    children.sortedBy { it.name }.forEach { dir ->
      log.info(
          "  {}: dir={} ndk-build={} source.properties={}",
          dir.name,
          dir.isDirectory,
          File(dir, "ndk-build").isFile,
          File(dir, "source.properties").isFile)
    }
  }

  // ---- 纯函数（供单测与排序） ----

  internal fun usableDirsIn(root: File): List<File> {
    if (!root.isDirectory) {
      return emptyList()
    }
    return root.listFiles()?.filter { isUsableNdk(it) }.orEmpty()
  }

  internal fun versionsIn(root: File): List<String> =
      usableDirsIn(root).map { it.name }.sortedWith { a, b -> compareVersionsDesc(a, b) }

  internal fun compareVersionsDesc(a: String, b: String): Int {
    val pa = parseVersion(a)
    val pb = parseVersion(b)
    return when {
      pa != null && pb != null -> compareParts(pb, pa) // 降序
      pa != null -> -1
      pb != null -> 1
      else -> a.compareTo(b)
    }
  }

  private fun parseVersion(name: String): List<Int>? {
    if (name.isEmpty()) {
      return null
    }
    val parts = name.split('.')
    val out = ArrayList<Int>(parts.size)
    for (part in parts) {
      out.add(part.toIntOrNull() ?: return null)
    }
    return out
  }

  private fun compareParts(a: List<Int>, b: List<Int>): Int {
    for (i in 0 until minOf(a.size, b.size)) {
      val cmp = a[i].compareTo(b[i])
      if (cmp != 0) {
        return cmp
      }
    }
    return a.size.compareTo(b.size)
  }
}
