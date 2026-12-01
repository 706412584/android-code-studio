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
import java.io.File
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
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
}
