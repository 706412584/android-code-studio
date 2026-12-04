package com.tom.rv2ide.templates

import com.tom.rv2ide.handlers.system.installer.CMakeOptionalInstaller
import com.tom.rv2ide.templates.android.etc.NativeCpp.Check
import java.io.IOException
import kotlinx.coroutines.runBlocking
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertThrows
import org.junit.Rule
import org.junit.Test
import org.junit.rules.TemporaryFolder

class CMakeOptionalTest {
  @get:Rule val temp = TemporaryFolder()

  @Test
  fun automaticKeepsTheHighestRunnableRegularVersion() {
    val probed = mutableListOf<String>()
    val version = Check.resolveRunnableCMakeVersion(null, listOf("4.5.1", "4.3.0", "4.1.2", "3.22.1")) {
      probed += it
      it != "4.3.0"
    }
    assertEquals("4.1.2", version)
    assertEquals(listOf("4.3.0", "4.1.2"), probed)
  }

  @Test
  fun onlyTheOptionalVersionRequiresAnExplicitChoice() {
    val installed = listOf("4.5.1")
    assertNull(Check.resolveRunnableCMakeVersion(null, installed) { true })
    assertEquals("4.5.1", Check.resolveRunnableCMakeVersion("4.5.1", installed) { true })
  }

  @Test
  fun invalidExplicitSelectionDoesNotFallBack() {
    assertNull(Check.resolveRunnableCMakeVersion("4.5.1", listOf("4.1.2")) { true })
    assertNull(Check.resolveRunnableCMakeVersion("4.5.1", listOf("4.5.1", "4.1.2")) { it == "4.1.2" })
  }

  @Test
  fun existingVersionIsNotReplacedOrExtractedOver() {
    val sdk = temp.newFolder("sdk")
    val original = sdk.resolve("cmake/4.5.1/source.properties")
    original.parentFile.mkdirs()
    original.writeText("已装版本")
    assertThrows(IOException::class.java) {
      runBlocking {
        CMakeOptionalInstaller.installCheckedArchive(sdk) { error("不应解包") }
      }
    }
    assertEquals("已装版本", original.readText())
    assertEquals(listOf("cmake"), sdk.list()?.toList())
  }

  @Test
  fun failedExtractionAndWrongVersionLeaveNoInstallation() {
    val sdk = temp.newFolder("sdk")
    val oldPackage = sdk.resolve("cmake/4.1.2/source.properties")
    oldPackage.parentFile.mkdirs()
    oldPackage.writeText("Pkg.Revision = 4.1.2")

    assertThrows(IOException::class.java) {
      runBlocking {
        CMakeOptionalInstaller.installCheckedArchive(sdk) { stage ->
          stage.resolve("4.5.1").mkdir()
          throw IOException("解包中断")
        }
      }
    }
    assertThrows(IOException::class.java) {
      runBlocking {
        CMakeOptionalInstaller.installCheckedArchive(sdk) { stage ->
          stage.resolve("4.5.1").mkdir()
          stage.resolve("4.5.1/source.properties").writeText("Pkg.Revision = 4.2.0")
        }
      }
    }
    assertFalse(sdk.resolve("cmake/4.5.1").exists())
    assertEquals("Pkg.Revision = 4.1.2", oldPackage.readText())
    assertEquals(listOf("cmake"), sdk.list()?.toList())
  }
}
