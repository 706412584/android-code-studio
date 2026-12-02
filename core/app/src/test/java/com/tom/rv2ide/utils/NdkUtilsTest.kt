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
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/**
 * NDK 探测必须只依赖目录结构，不能执行宿主 clang。
 *
 * <p>这些用例锁住两个曾经导致「装了却提示未安装」的边界：ACS 的 NDK 目录可能保留
 * `android-ndk-r28` 名字；`source.properties` 存在但 `ndk-build` 缺失的包也应视为已安装。
 */
class NdkUtilsTest {

  @get:Rule val temp = TemporaryFolder()

  private fun install(ndk: File, name: String, marker: String) {
    val dir = File(ndk, name)
    dir.mkdirs()
    File(dir, marker).writeText("")
  }

  @Test
  fun versionsAreSortedAndPartialDirsIgnored() {
    val ndk = temp.newFolder("ndk")
    install(ndk, "29.0.14033849", "ndk-build")
    install(ndk, "28.2.13676358", "source.properties")
    install(ndk, "android-ndk-r27", "ndk-build")
    File(ndk, "partial").mkdirs()

    assertEquals(
        listOf("29.0.14033849", "28.2.13676358", "android-ndk-r27"),
        NdkUtils.versionsIn(ndk))
    assertTrue(NdkUtils.isUsableNdk(File(ndk, "29.0.14033849")))
    assertTrue(NdkUtils.isUsableNdk(File(ndk, "28.2.13676358")))
    assertFalse(NdkUtils.isUsableNdk(File(ndk, "partial")))
    assertFalse(NdkUtils.isUsableNdk(null))
    assertFalse(NdkUtils.versionsIn(File(ndk, "missing")).isNotEmpty())
  }

  @Test
  fun compareVersionsPutsNumericFirstAndSortsDescending() {
    assertTrue(NdkUtils.compareVersionsDesc("29.0.1", "28.2.1") < 0)
    assertTrue(NdkUtils.compareVersionsDesc("28.2.1", "29.0.1") > 0)
    assertTrue(NdkUtils.compareVersionsDesc("29.0.1", "android-ndk-r28") < 0)
    assertTrue(NdkUtils.compareVersionsDesc("android-ndk-r28", "29.0.1") > 0)
    assertEquals(0, NdkUtils.compareVersionsDesc("29.0.1", "29.0.1"))
  }
}
