package com.tom.rv2ide.tooling.api

import com.google.gson.JsonParser
import java.io.File

/** 工作区保持在语言工程根，只有 Gradle 连接进入 Android 子目录。 */
data class CrossPlatformProject(val root: File, val gradleRoot: File, val kind: Kind) {
  enum class Kind { ANDROID, FLUTTER, REACT_NATIVE }

  companion object {
    @JvmStatic
    fun resolve(directory: File): CrossPlatformProject = resolveFor(directory)

    @JvmStatic
    fun resolveFor(directory: File): CrossPlatformProject {
      val root = directory.absoluteFile
      if (File(root, "pubspec.yaml").isFile && File(root, "android").isDirectory) {
        return CrossPlatformProject(root, File(root, "android"), Kind.FLUTTER)
      }
      val manifest = File(root, "package.json")
      val reactNative = if (manifest.isFile) {
        try {
          val json = manifest.reader().use { JsonParser.parseReader(it).asJsonObject }
          listOf("dependencies", "devDependencies").any {
            json.getAsJsonObject(it)?.has("react-native") == true
          }
        } catch (_: Exception) {
          false
        }
      } else false
      val nested = File(root, "android")
      val gradleRoot = if (!hasSettings(root) && hasSettings(nested)) nested else root
      return CrossPlatformProject(root, gradleRoot, if (reactNative) Kind.REACT_NATIVE else Kind.ANDROID)
    }

    private fun hasSettings(root: File): Boolean =
        File(root, "settings.gradle").isFile || File(root, "settings.gradle.kts").isFile
  }

  fun missingDependencies(): Boolean = when (kind) {
    Kind.FLUTTER -> !File(root, ".dart_tool/package_config.json").isFile
    Kind.REACT_NATIVE -> !File(root, "node_modules/react-native/package.json").isFile ||
        !File(root, "node_modules/@react-native/gradle-plugin").isDirectory
    Kind.ANDROID -> false
  }
}
