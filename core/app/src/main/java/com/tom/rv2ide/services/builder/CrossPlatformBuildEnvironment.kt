package com.tom.rv2ide.services.builder

import com.tom.rv2ide.tooling.api.CrossPlatformProject
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.FlutterMirror
import com.tom.rv2ide.utils.flashError
import java.io.File

/** RN 依赖齐备但缺少 arm64 hermesc——可指引安装（区别于其他 require 失败）。 */
class MissingHermesException(val rnVersion: String) :
    IllegalStateException("缺少 RN $rnVersion 的 arm64 hermesc，请到「构建环境 → 工具链」安装 Hermes 工具链后再构建。")

/** 编辑器与后台连接共用；不修改终端或进程级环境。 */
object CrossPlatformBuildEnvironment {
  fun apply(projectPath: String, base: Map<String, String>): Map<String, String> {
    val project = CrossPlatformProject.resolve(File(projectPath))
    if (project.kind == CrossPlatformProject.Kind.ANDROID) return base
    return base.toMutableMap().apply {
      remove("LD_PRELOAD")
      val prefix = Environment.PREFIX.absolutePath
      put("HOME", Environment.HOME.absolutePath)
      put("PREFIX", prefix)
      put("TMPDIR", Environment.TMP_DIR.absolutePath)
      put("ANDROID_HOME", File(Environment.HOME, "android-sdk").absolutePath)
      put("ANDROID_SDK_ROOT", getValue("ANDROID_HOME"))
      put("PATH", "${FlutterMirror.sdkRoot()}/bin:$prefix/bin:${get("PATH").orEmpty()}:/system/bin")
      // RN 0.81 的 Gradle 8.14.3 与 Java 25 不兼容（Groovy 解析 settings 阶段即抛
      // Unsupported class file major version 69——真机实测）。tooling server 本身按
      // ACS 当前 JDK（可能是 25）启动，daemon 会继承它的 javaHome；跨平台工程统一
      // 钉到 17（RN 0.81 / Flutter 3.51 的模板验证版本）。
      val java17 = File(prefix, "lib/jvm/java-17-openjdk")
      if (java17.isDirectory) {
        put("JAVA_HOME", java17.absolutePath)
        // tooling server 侧据此给 GradleConnector 设 javaHome（daemon 用 17 启动）
        put("ACS_JAVA_HOME", java17.absolutePath)
        put("PATH", "${java17.absolutePath}/bin:${get("PATH")}")
      }
      val prebuilt = nativePrebuilt()
      put("LD_LIBRARY_PATH", listOfNotNull(prebuilt?.resolve("lib64")?.path,
          prebuilt?.resolve("lib")?.path, "$prefix/lib").joinToString(":"))
      val cmake = listOf("4.5.1", "4.1.2").firstOrNull {
        File(Environment.HOME, "android-sdk/cmake/$it/bin/cmake").canExecute()
      }
      if (prebuilt != null && cmake != null) {
        val ndk = prebuilt.parentFile!!.parentFile!!.parentFile!!.parentFile!!
        val view = prepareNdkView(ndk)
        val toolchain = File(view, "acs-host.cmake")
        val content = "set(CMAKE_HOST_SYSTEM_NAME Linux)\n" +
            "set(CMAKE_HOST_SYSTEM_PROCESSOR aarch64)\n" +
            "include(\"${ndk.path}/build/cmake/android.toolchain.cmake\")\n"
        if (!toolchain.isFile || toolchain.readText() != content) toolchain.writeText(content)
        put("ACS_NATIVE_NDK_VIEW", view.path)
        put("ACS_NATIVE_TOOLCHAIN", toolchain.path)
        put("ACS_NATIVE_CMAKE_VERSION", cmake)
      }
    }
  }

  private fun prepareNdkView(ndk: File): File {
    val view = File(Environment.PREFIX, "opt/acs-native/${ndk.name}")
    val prebuilt = File(view, "toolchains/llvm/prebuilt").apply { mkdirs() }
    val links = ndk.listFiles().orEmpty().filter { it.name != "toolchains" }
        .map { File(view, it.name) to it } +
        listOf("linux-arm64", "linux-x86_64").map {
          File(prebuilt, it) to File(ndk, "toolchains/llvm/prebuilt/linux-arm64")
        }
    for ((link, source) in links) {
      if (!java.nio.file.Files.exists(link.toPath(), java.nio.file.LinkOption.NOFOLLOW_LINKS)) {
        java.nio.file.Files.createSymbolicLink(link.toPath(), source.toPath())
      }
    }
    return view
  }

  fun nativePrebuilt(): File? = listOf("31.0.16996043", "29.0.14033849")
      .map { File(Environment.HOME, "android-sdk/ndk/$it/toolchains/llvm/prebuilt/linux-arm64") }
      .firstOrNull { it.resolve("bin/clang").isFile }

  /**
   * 手动构建入口的预检包装。
   *
   * <p>可安装的缺失（hermesc）抛给调用方弹 [MissingToolDialog]，**不再**先弹
   * toast——弹窗已含完整说明，重复提示只会闪一下看不清。其余失败仍 toast
   * 文案后向上抛（调用方中止构建）。
   */
  fun checkProject(activity: android.app.Activity) {
    val projectDir = com.tom.rv2ide.projects.internal.ProjectManagerImpl.getInstance().projectDirPath
        ?: return  // 普通工程没有跨平台预检需求
    val project = CrossPlatformProject.resolve(File(projectDir))
    if (project.kind == CrossPlatformProject.Kind.ANDROID) return
    try {
      check(project)
    } catch (e: MissingHermesException) {
      throw e  // 弹窗路径：文案在 MissingToolDialog 里
    } catch (e: IllegalStateException) {
      activity.runOnUiThread { com.tom.rv2ide.utils.flashError(e.message) }
      throw e
    }
  }

  @JvmStatic
  fun check(project: CrossPlatformProject) {
    if (project.kind == CrossPlatformProject.Kind.ANDROID) return
    require(project.gradleRoot.resolve("gradle/wrapper/gradle-wrapper.properties").isFile) {
      "缺少项目 Gradle wrapper，请恢复项目自己的 wrapper，不能替换为 IDE 的 Gradle 版本。"
    }
    if (project.kind == CrossPlatformProject.Kind.FLUTTER) {
      val properties = java.util.Properties()
      project.gradleRoot.resolve("local.properties").takeIf { it.isFile }
          ?.inputStream()?.use { properties.load(it) }
      val sdk = properties.getProperty("flutter.sdk")?.let(::File) ?: FlutterMirror.sdkRoot()
      require(sdk.resolve("bin/flutter").canExecute()) {
        "缺少可执行的 Flutter SDK，请先到「构建环境 → 工具链」安装 Flutter SDK。"
      }
      require(!project.missingDependencies()) {
        "Flutter 依赖尚未安装，请先在工程根执行 flutter pub get（需要允许执行依赖代码），再同步项目。"
      }
    } else {
      // /sdcard（FUSE）上 symlink 硬链接被禁，npm install 本身就会失败——但历史上
      // 已有用户在 /sdcard 建过 RN 工程（编辑器/索引照常用）。这里只在**依赖已存在
      // 但处于共享存储**时报错（说明它装过依赖但接下来任何 npm 操作都会坏），
      // 没有 node_modules 的共享存储工程在依赖检查处就会给出指引。
      val privateHome = Environment.HOME.canonicalFile.toPath()
      val inSharedStorage = !project.root.canonicalFile.toPath().startsWith(privateHome)
      require(!inSharedStorage || project.missingDependencies()) {
        "RN 工程位于共享存储（/sdcard），npm 的符号链接在此不可用。请将项目移到应用私有目录 ${Environment.HOME}/ACSProjects 后再构建。"
      }
      require(Environment.PREFIX.resolve("bin/node").canExecute()) {
        "缺少 Node.js，请先在构建环境安装 Node.js。"
      }
      require(!project.missingDependencies()) {
        "React Native 依赖尚未安装，请先在工程根执行 npm install（需要允许执行依赖脚本），再同步项目。"
      }
      val rnPackage = project.root.resolve("node_modules/react-native/package.json")
      if (rnPackage.isFile) {
        val rnVersion = try {
          com.google.gson.JsonParser.parseReader(rnPackage.reader()).asJsonObject
              .get("version")?.asString
        } catch (_: Exception) { null }
        if (rnVersion != null && !com.tom.rv2ide.utils.HermesMirror.isInstalled(rnVersion)) {
          require(com.tom.rv2ide.utils.HermesMirror.isSupported(rnVersion)) {
            "RN $rnVersion 暂无设备端 arm64 hermesc 分发，release 构建不可用；请把 RN 固定在受支持版本（如 0.81.4）。"
          }
          throw MissingHermesException(rnVersion)
        }
      }
    }
  }
}
