package com.tom.rv2ide.templates

import com.tom.androidcodestudio.project.manager.PackageHelper
import com.tom.androidcodestudio.project.manager.builder.LanguageType
import com.tom.rv2ide.templates.android.TemplateOptions
import java.io.File
import org.junit.Assert.*
import org.junit.Test

class TemplateNamesTest {
  @Test fun directoryKeepsUnicodeWithoutNormalizing() {
    assertTrue(TemplateNames.isValidDirectoryName("记事本项目"))
    assertTrue(TemplateNames.isValidDirectoryName("Notes_项目2"))
    assertTrue(TemplateNames.isValidDirectoryName("Cafe\u0301"))
    assertTrue(TemplateNames.isValidDirectoryName("记".repeat(85)))
    assertFalse(TemplateNames.isValidDirectoryName("记".repeat(86)))
    listOf("", ".", "..", "../记事本", "记事本/项目", "记事本\\项目", "记事本\n项目",
        "记事本*", "记事本:", "记事本 ", " 记事本", "1Notes").forEach {
      assertFalse(it, TemplateNames.isValidDirectoryName(it))
    }
  }

  @Test fun displayNameIsIndependentAndSingleLine() {
    assertTrue(TemplateNames.isValidDisplayName("记事本 ' & \" < > \\ \$ @ ? %s %d"))
    listOf("", "  ", "记事本\n项目", "记事本\r项目", "记事本\u0000", "记事本\u2028", "记事本\uD800").forEach {
      assertFalse(it, TemplateNames.isValidDisplayName(it))
    }
    val options = TemplateOptions("记事本项目", "com.example.mynotes", LanguageType.KOTLIN,
        21, true, File("projects"), "记事本")
    val changed = options.copy(projectName = "另一个项目", appDisplayName = "新的显示名")
    assertEquals("com.example.mynotes", changed.packageId)
    assertEquals("记事本项目", options.projectName)
    assertEquals("记事本", options.appDisplayName)
  }

  @Test fun applicationIdRemainsAscii() {
    assertTrue(PackageHelper.isValidPackageId("com.example.mynotes"))
    assertTrue(PackageHelper.isValidPackageId("Com.Example.my_notes2"))
    listOf("", "app", "com.example.记事本", "com.1notes", "com._notes", "com..notes", "com.notes.",
        " com.notes", "com.notes ", "com.notes\n", "com." + "a".repeat(252)).forEach {
      assertFalse(it, PackageHelper.isValidPackageId(it))
    }
  }

  @Test fun internalIdentifiersNeverRenameTheDirectory() {
    assertEquals("App", TemplateNames.asciiIdentifier("记事本项目"))
    assertEquals("MyNotes", TemplateNames.asciiIdentifier("MyNotes"))
    assertEquals("App_123", TemplateNames.asciiIdentifier("123"))
    assertEquals("Notes", TemplateNames.asciiIdentifier("记事本Notes"))
  }

  @Test fun resourceTextEscapesAndroidAndXmlSeparately() {
    val xml = TemplateNames.appNameXml("@记事本 ' & < > \" \\ %s %d")
    assertTrue(xml.contains("formatted=\"false\""))
    assertTrue(xml.contains("&amp;"))
    assertTrue(xml.contains("&lt;"))
    assertTrue(xml.contains("\\&quot;"))
    assertTrue(xml.contains("\\\\"))
    assertFalse(xml.contains("&amp;amp;"))
  }
}
