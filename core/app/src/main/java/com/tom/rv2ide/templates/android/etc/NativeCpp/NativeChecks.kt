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
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.templates.android.etc.NativeCpp

import com.tom.rv2ide.handlers.system.installer.CMakeOptionalInstaller
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.GeneralFileUtils
import com.tom.rv2ide.utils.NdkUtils
import java.io.File
import java.util.concurrent.TimeUnit

/*
 * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */

object Check {

  /**
   * Returns all installed NDK versions sorted from highest to lowest.
   *
   * <p>判据与构建期一致（见 [NdkUtils]）：目录里有 `ndk-build` 或 `source.properties`
   * 就算已安装。此前还要求目录名能解析成版本号、并执行 `clang -v`，两者都会把
   * 正常安装的 NDK 误判为「未安装」——ACS 的 android-native-kit 解压后可能保留
   * `android-ndk-r28` 名字，而宿主 clang 在 Android 上本来就跑不了。
   */
  fun getAllNdkVersions(): List<String> = NdkUtils.installedVersions()

  /**
   * Returns the highest installed NDK version as a string, e.g. "27.3.13750724", or null if no NDK
   * versions are found.
   */
  fun getHighestNdkVersion(): String? = getAllNdkVersions().firstOrNull()

  /**
   * Returns the highest installed CMake version as a string, e.g. "3.22.1", or null if no CMake
   * versions are found.
   */
  fun getHighestCMakeVersion(): String? = getAllCMakeVersions().firstOrNull()

  /** 自动时按原顺序选择最高的可运行版本；4.5.1 必须显式选中。 */
  internal fun resolveRunnableCMakeVersion(
      selected: String?,
      versions: List<String> = getAllCMakeVersions(),
      isRunnable: (String) -> Boolean = { validateCMakeVersion(it) != null },
  ): String? = if (selected != null) {
    selected.takeIf { it in versions && isRunnable(it) }
  } else {
    versions.firstOrNull { it != CMakeOptionalInstaller.VERSION && isRunnable(it) }
  }

  /** Checks if at least one NDK is installed. */
  fun isAtLeastOneInstalled(): Boolean = NdkUtils.isAnyInstalled()

  /**
   * Validates a specific NDK version by checking its directory structure.
   *
   * <p>不执行 clang：见 [NdkUtils] 的说明——Android 上无法运行宿主二进制，
   * 执行检测只会制造「装了却提示未安装」的假象。
   */
  fun validateNdkVersion(version: String): Boolean = NdkUtils.isInstalled(version)

  /** Finds all CMake installations in android-sdk/cmake directory. */
  fun getAllCMakeVersions(): List<String> {
    val cmakeDir = File(Environment.HOME, "android-sdk/cmake")
    if (!cmakeDir.exists() || !cmakeDir.isDirectory) return emptyList()

    return GeneralFileUtils.listDirsInDirectory(cmakeDir)
        .map { it.name to versionStringToList(it.name) }
        .filter { it.second.isNotEmpty() }
        .sortedWith(
            Comparator { a, b ->
              compareVersionLists(b.second, a.second) // reversed for descending
            }
        )
        .map { it.first }
  }

  /** Validates a specific CMake version by running cmake --version. */
  fun validateCMakeVersion(version: String): String? {
    val cmakePath = findCMakeExecutable(version) ?: return null

    return try {
      val process =
          ProcessBuilder(cmakePath.absolutePath, "--version").redirectErrorStream(true).start()

      if (!process.waitFor(10, TimeUnit.SECONDS)) {
        process.destroy()
        null
      } else {
        if (process.exitValue() == 0) cmakePath.absolutePath else null
      }
    } catch (e: Exception) {
      null
    }
  }

  /** Finds the cmake binary for a given version. */
  private fun findCMakeExecutable(version: String): File? {
    val cmakeDir = File(Environment.HOME, "android-sdk/cmake/$version/bin")
    if (!cmakeDir.exists()) return null

    val cmakeFile = File(cmakeDir, "cmake")
    return if (cmakeFile.exists() && cmakeFile.canExecute()) cmakeFile else null
  }

  /**
   * Converts a version string like "27.3.13750724" into a list of integers [27, 3, 13750724] for
   * proper numerical comparison.
   */
  private fun versionStringToList(version: String): List<Int> =
      version.split('.').mapNotNull { it.toIntOrNull() }

  /**
   * Compares two version lists element by element. Returns: negative if v1 < v2, positive if v1 >
   * v2, zero if equal
   */
  private fun compareVersionLists(v1: List<Int>, v2: List<Int>): Int {
    val minSize = minOf(v1.size, v2.size)
    for (i in 0 until minSize) {
      val cmp = v1[i].compareTo(v2[i])
      if (cmp != 0) return cmp
    }
    return v1.size.compareTo(v2.size)
  }
}
