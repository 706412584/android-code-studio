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
    val merged = Aapt2Selector.mergeShellOverride("$overrideKey: /old/aapt2\nb=2", "/new/aapt2")

    assertEquals("$overrideKey=/new/aapt2\nb=2", merged)
  }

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
}
