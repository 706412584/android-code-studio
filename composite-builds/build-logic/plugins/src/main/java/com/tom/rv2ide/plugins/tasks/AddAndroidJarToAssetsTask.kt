/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.plugins.tasks

import java.io.BufferedOutputStream
import java.io.File
import java.time.LocalDateTime
import java.time.ZoneOffset
import java.util.zip.ZipEntry
import java.util.zip.ZipFile
import java.util.zip.ZipOutputStream
import org.gradle.api.DefaultTask
import org.gradle.api.GradleException
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.Internal
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

/**
 * Adds the class files of the `android.jar` file from the Android SDK to assets.
 *
 * Only `.class` entries are kept. At runtime this jar serves a single purpose — listing class
 * names (`BootClasspathProvider` → `JarFsClasspathReader`, which looks at `.class` entries only)
 * — while close to ninety percent of the SDK's android.jar is framework resources
 * (`resources.arsc` ≈ 19 MiB plus `res/` ≈ 15 MiB), which cost about 21 MiB of APK for nothing.
 *
 * @author Akash Yadav
 */
abstract class AddAndroidJarToAssetsTask : DefaultTask() {

  /** 固定的条目时间戳，产物可复现。 */
  private val fixedTime =
      LocalDateTime.of(2000, 1, 1, 0, 0).toInstant(ZoneOffset.UTC).toEpochMilli()

  /** Path to the `android.jar` file. */
  @get:Internal internal var androidJar: File? = null

  /** The output directory to copy the `android.jar` file to. */
  @get:OutputDirectory abstract val outputDirectory: DirectoryProperty

  @TaskAction
  fun addAndroidJarToAssets() {
    val outFile =
        outputDirectory
            .dir("data/common")
            .get()
            .asFile
            .also { dir -> dir.mkdirs() }
            .let { dir -> File(dir, "android.jar") }

    val androidJar = this.androidJar!!
    if (!androidJar.exists() || !androidJar.isFile) {
      throw GradleException("File $androidJar does not exist or is not a file.")
    }

    var classes = 0
    ZipFile(androidJar).use { source ->
      ZipOutputStream(BufferedOutputStream(outFile.outputStream())).use { target ->
        val entries = source.entries()
        while (entries.hasMoreElements()) {
          val entry = entries.nextElement()
          if (entry.isDirectory || !entry.name.endsWith(".class")) {
            continue
          }
          val copy = ZipEntry(entry.name)
          copy.time = fixedTime
          copy.size = entry.size
          target.putNextEntry(copy)
          source.getInputStream(entry).use { it.copyTo(target) }
          target.closeEntry()
          classes++
        }
      }
    }
    if (classes == 0) {
      throw GradleException("No class entries found in $androidJar")
    }
  }
}
