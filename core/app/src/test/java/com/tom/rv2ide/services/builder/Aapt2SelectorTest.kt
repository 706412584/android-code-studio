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

import com.tom.rv2ide.R
import com.tom.rv2ide.tooling.api.Aapt2Config
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertTrue
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

/** aapt2 选哪一版的判定顺序（不碰设备，试跑结果由参数给）。 */
class Aapt2SelectorTest {

  @Rule @JvmField val temp = TemporaryFolder()

  private val legacy: File
    get() = File(temp.root, "aapt2")

  private val candidate: File
    get() = File(temp.root, "libaapt2_37.so")

  private fun decide(force: Boolean = false, sdk: Int = 34, present: Boolean = true, runs: Boolean = true) =
      Aapt2Selector.decide(force, sdk, present, { runs }, legacy, candidate)

  @Test
  fun theNewVersionIsUsedWhenItRuns() {
    val choice = decide()

    assertEquals(candidate, choice.file)
    assertEquals(Aapt2Selector.VERSION, choice.version)
    assertEquals(null, choice.fallbackReason)
  }

  @Test
  fun theUserCanForceTheFallback() {
    val choice = decide(force = true)

    assertEquals(legacy, choice.file)
    assertEquals(Aapt2Selector.LEGACY_VERSION, choice.version)
    assertEquals(R.string.aapt2_reason_forced, choice.fallbackReason)
  }

  @Test
  fun android10IsNewEnoughButAndroid9IsNot() {
    assertEquals(Aapt2Selector.VERSION, decide(sdk = 29).version)
    val choice = decide(sdk = 28)
    assertEquals(Aapt2Selector.LEGACY_VERSION, choice.version)
    assertEquals(R.string.aapt2_reason_old_system, choice.fallbackReason)
  }

  @Test
  fun missingOrBrokenBinaryFallsBack() {
    assertEquals(R.string.aapt2_reason_missing, decide(present = false).fallbackReason)
    assertEquals(R.string.aapt2_reason_unusable, decide(runs = false).fallbackReason)
  }

  @Test
  fun theProbeOnlyRunsWhenThereIsSomethingToProbe() {
    var probed = false
    val choice =
        Aapt2Selector.decide(
            forceLegacy = false,
            sdkInt = 34,
            candidatePresent = false,
            candidateRuns = {
              probed = true
              true
            },
            legacy = legacy,
            candidate = candidate,
        )

    assertFalse(probed)
    assertEquals(legacy, choice.file)
  }

  // ---- 同步给 shell 构建（终端、AI shell 里的 gradlew）的 gradle.properties ----

  private val overrideKey = Aapt2Config.PROPERTY_AAPT2_FROM_MAVEN_OVERRIDE

  @Test
  fun shellOverrideIsAppendedAfterWhatTheUserAlreadyHas() {
    val merged = Aapt2Selector.mergeShellOverride("org.gradle.jvmargs=-Xmx2g", "/home/aapt2-37/aapt2")

    assertTrue(merged.startsWith("org.gradle.jvmargs=-Xmx2g\n"))
    assertTrue(merged.endsWith("$overrideKey=/home/aapt2-37/aapt2\n"))
  }

  @Test
  fun shellOverrideFollowsTheSelectedPath() {
    val first = Aapt2Selector.mergeShellOverride("", "/home/aapt2-37/aapt2")

    val second = Aapt2Selector.mergeShellOverride(first, "/home/aapt2-36/aapt2")

    assertEquals(first.replace("/home/aapt2-37/aapt2", "/home/aapt2-36/aapt2"), second)
  }

  @Test
  fun mergingTheSamePathAgainChangesNothing() {
    val merged = Aapt2Selector.mergeShellOverride("a=1\n", "/home/aapt2/aapt2")

    assertEquals(merged, Aapt2Selector.mergeShellOverride(merged, "/home/aapt2/aapt2"))
  }

  @Test
  fun aLineTheUserWroteByHandIsUpdatedInPlace() {
    // 原地更新（含 `:` 分隔符），并补上说明行——之后撤销时据此识别为 IDE 项。
    val merged = Aapt2Selector.mergeShellOverride("$overrideKey: /old/aapt2\nb=2", "/new/aapt2")

    assertEquals("$ideComment\n$overrideKey=/new/aapt2\nb=2", merged)
  }

  private val ideComment =
      "# Managed by Android Code Studio: the aapt2 used by gradlew in the built-in terminal and AI shell."

  @Test
  fun theFallbackRemovesTheOverrideButKeepsEverythingElse() {
    val merged = Aapt2Selector.mergeShellOverride("# my settings\na=1\n", "/home/aapt2/aapt2")

    assertEquals("# my settings\na=1\n", Aapt2Selector.mergeShellOverride(merged, null))
  }

  @Test
  fun removingAnAbsentOverrideChangesNothing() {
    val text = "a=1\n"

    assertEquals(text, Aapt2Selector.mergeShellOverride(text, null))
  }

  @Test
  fun windowsLineEndingsAreKept() {
    val merged = Aapt2Selector.mergeShellOverride("a=1\r\n", "/home/aapt2/aapt2")

    assertTrue(merged.startsWith("a=1\r\n#"))
    assertTrue(merged.endsWith("$overrideKey=/home/aapt2/aapt2\r\n"))
  }

  @Test
  fun aLineAtTheStartOfFileIsUpdatedInPlace() {
    val merged = Aapt2Selector.mergeShellOverride("$overrideKey=/old/aapt2\nb=1\n", "/new/aapt2")

    assertEquals("$ideComment\n$overrideKey=/new/aapt2\nb=1\n", merged)
  }

  @Test
  fun duplicateKeysCollapseToOneIdeEntry() {
    // Properties 语义下最后一处生效：只改第一处会让残留的旧行继续生效。
    val merged =
        Aapt2Selector.mergeShellOverride(
            "$overrideKey=/a\na=1\n$overrideKey=/b\n",
            "/new",
        )

    assertEquals(1, Regex(Regex.escape(overrideKey)).findAll(merged).count())
    assertTrue(merged.contains("$overrideKey=/new\n"))
    assertTrue(merged.contains("a=1\n"))
  }

  @Test
  fun removingAnIdeEntryBetweenUserSectionsLeavesThemIntact() {
    val merged = Aapt2Selector.mergeShellOverride("a=1\n$ideComment\n$overrideKey=/x\nb=2\n", null)

    assertEquals("a=1\nb=2\n", merged)
  }

  @Test
  fun removingKeepsAUserHandWrittenLine() {
    // 用户自己写的（没有 IDE 说明行）不能被 IDE 撤销逻辑删掉。
    val text = "a=1\n$overrideKey=/user/path\nb=2\n"

    assertEquals(text, Aapt2Selector.mergeShellOverride(text, null))
  }

  // ---- 发布到 Gradle 用户目录（文件写出） ----

  private fun choice(path: String, version: String = Aapt2Selector.VERSION) =
      Aapt2Selector.Choice(File(temp.root, path), version)

  private fun publishedFile() = File(temp.root, "gradle.properties")

  @Test
  fun publishWritesTheOverrideAndTheExplanation() {
    val selector = Aapt2Selector

    selector.publishForShellBuilds(choice("aapt2-37.0.0/aapt2"), temp.root)

    val text = publishedFile().readText()
    assertTrue(text.contains("$overrideKey=${File(temp.root, "aapt2-37.0.0/aapt2")}"))
    assertTrue("必须带说明行（撤销时据此识别）", text.contains("Managed by Android Code Studio"))
  }

  @Test
  fun publishIsIdempotent() {
    Aapt2Selector.publishForShellBuilds(choice("aapt2-37.0.0/aapt2"), temp.root)
    val first = publishedFile().readText()

    Aapt2Selector.publishForShellBuilds(choice("aapt2-37.0.0/aapt2"), temp.root)

    assertEquals(first, publishedFile().readText())
  }

  @Test
  fun publishFollowsTheSelectedVersion() {
    Aapt2Selector.publishForShellBuilds(choice("aapt2-37.0.0/aapt2"), temp.root)
    Aapt2Selector.publishForShellBuilds(choice("aapt2-36.0.0/aapt2", "36.0.0"), temp.root)

    // 用 File.absolutePath 比较：Windows 的分隔符与字符串里的 `/` 不同。
    val text = publishedFile().readText()
    assertTrue(text.contains(File(temp.root, "aapt2-36.0.0/aapt2").absolutePath))
    assertFalse(text.contains(File(temp.root, "aapt2-37.0.0/aapt2").absolutePath))
  }

  @Test
  fun publishKeepsNonAsciiContentByteForByte() {
    // 文件按 ISO-8859-1 字节映射读写：已有的 UTF-8 中文内容原样保留。
    val original = "// 中文注释：构建缓存\nb=1\n"
    publishedFile().writeText(original)

    Aapt2Selector.publishForShellBuilds(choice("aapt2-37.0.0/aapt2"), temp.root)

    val text = publishedFile().readText()
    assertTrue("中文内容必须完好", text.startsWith(original))
    assertFalse("不应留下 .tmp 文件", File(temp.root, "gradle.properties.tmp").exists())
  }

  @Test
  fun publishRemovesTheOverrideForTheLegacyFallback() {
    Aapt2Selector.publishForShellBuilds(choice("aapt2-37.0.0/aapt2"), temp.root)

    Aapt2Selector.publishForShellBuilds(
        choice("aapt2", Aapt2Selector.LEGACY_VERSION),
        temp.root,
    )

    val text = publishedFile().readText()
    assertFalse("回退到 34.0.4 时必须撤掉该项", text.contains(overrideKey))
    assertFalse(text.contains("Managed by Android Code Studio"))
  }
}
