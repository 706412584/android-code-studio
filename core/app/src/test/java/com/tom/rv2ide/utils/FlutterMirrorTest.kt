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

import com.termux.shared.termux.TermuxConstants
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Assume.assumeFalse
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** shebang 改写只动「有执行位 + bash shebang」的脚本首行，其余文件与内容原样保留。 */
class FlutterMirrorTest {

  @Rule @JvmField val temp = TemporaryFolder()

  private val sdk: File
    get() = temp.root

  private val termuxBash = "#!${TermuxConstants.TERMUX_PREFIX_DIR_PATH}/bin/bash"

  private fun script(path: String, text: String, executable: Boolean = true): File =
      File(sdk, path).apply {
        parentFile?.mkdirs()
        writeText(text)
        setExecutable(executable)
      }

  @Test
  fun bashShebangsBecomeTheTermuxBash() {
    script("bin/flutter", "#!/usr/bin/env bash\n# script\nexit 0\n")
    script("bin/tool-a", "#!/bin/bash\n true\n")
    script("bin/tool-b", "#!/usr/bin/bash\r\n true\r\n")

    assertEquals(3, FlutterMirror.rewriteShebangs(sdk))

    // 首行之后的内容（含行尾风格）逐字节保留。
    assertEquals("$termuxBash\n# script\nexit 0\n", File(sdk, "bin/flutter").readText())
    assertEquals("$termuxBash\n true\n", File(sdk, "bin/tool-a").readText())
    assertEquals("$termuxBash\r\n true\r\n", File(sdk, "bin/tool-b").readText())
  }

  @Test
  fun filesWithoutABashShebangAreLeftAlone() {
    val untouched =
        listOf(
            // Android 上原生就能解析，换解释器没有验证过，不改。
            script("bin/gradlew", "#!/bin/sh\napp_home=\$(pwd)\n"),
            script("bin/perl-tool", "#!/usr/bin/perl\n"),
            script("bin/dart-tool", "#!/usr/bin/env dart\n"),
            script("bin/cache/dart-sdk/bin/dart", "\u007fELF\u0002\u0001\u0001\u0000"),
            // 第一行超过一次预读的长度时认不出，不碰。
            script("bin/long-first-line", "#!/usr/bin/env bash ${"x".repeat(300)}\n"),
        )
    val before = untouched.associateWith { it.readBytes() }

    assertEquals(0, FlutterMirror.rewriteShebangs(sdk))

    before.forEach { (file, bytes) -> assertTrue(file.path, file.readBytes().contentEquals(bytes)) }
  }

  @Test
  fun scriptsWithoutTheExecutableBitAreSkipped() {
    // Windows 上 File.canExecute() 恒为 true，表达不了「没有执行位」。
    assumeFalse(System.getProperty("os.name", "").startsWith("Windows"))
    val sourced = script("bin/internal/shared.sh", "#!/usr/bin/env bash\n", executable = false)

    assertEquals(0, FlutterMirror.rewriteShebangs(sdk))

    assertEquals("#!/usr/bin/env bash\n", sourced.readText())
  }

  @Test
  fun rewritingTwiceChangesNothingTheSecondTime() {
    script("bin/flutter", "#!/usr/bin/env bash\n")

    assertEquals(1, FlutterMirror.rewriteShebangs(sdk))
    assertEquals(0, FlutterMirror.rewriteShebangs(sdk))
    assertEquals("$termuxBash\n", File(sdk, "bin/flutter").readText())
  }

  @Test
  fun gitMetadataIsSkipped() {
    // 镜像包是完整克隆（512MB 的 .git）：里面没有需要执行的文件，不遍历。
    val inGit = script(".git/hooks/post-checkout", "#!/usr/bin/env bash\n", executable = true)

    assertEquals(0, FlutterMirror.rewriteShebangs(sdk))

    assertEquals("#!/usr/bin/env bash\n", inGit.readText())
  }

  @Test
  fun aLeadingBomIsNotMistakenForAShebang() {
    // BOM 在 #! 之前时 startsWith("#!") 为 false——保持原样，不做猜测性改写。
    val file = script("bin/bom", "\uFEFF#!/usr/bin/env bash\n")

    assertEquals(0, FlutterMirror.rewriteShebangs(sdk))

    assertEquals("\uFEFF#!/usr/bin/env bash\n", file.readText())
  }
}
