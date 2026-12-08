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

@file:Suppress("UnstableApiUsage")

import com.tom.rv2ide.build.config.BuildConfig
import com.tom.rv2ide.desugaring.utils.JavaIOReplacements.applyJavaIOReplacements
import com.tom.rv2ide.plugins.AndroidIDEAssetsPlugin
import java.io.File
import java.util.Properties
import org.gradle.api.DefaultTask
import org.gradle.api.file.DirectoryProperty
import org.gradle.api.tasks.InputFiles
import org.gradle.api.tasks.OutputDirectory
import org.gradle.api.tasks.TaskAction

plugins {
  id("com.tom.rv2ide.core-app")
  id("com.android.application")
  id("kotlin-android")
  id("kotlin-kapt")
  id("kotlinx-serialization")
  id("kotlin-parcelize")
  id("androidx.navigation.safeargs.kotlin")
  id("com.tom.rv2ide.desugaring")
  // Compose 编译器插件。Kotlin 2.x 起它由官方插件提供，版本必须与 Kotlin 一致
  // （由根项目的 kotlin 版本目录统一约束），不再需要 composeOptions.kotlinCompilerExtensionVersion。
  id("org.jetbrains.kotlin.plugin.compose")
}

apply { plugin(AndroidIDEAssetsPlugin::class.java) }

buildscript {
  dependencies {
    classpath(libs.logging.logback.core)
    classpath(libs.composite.desugaringCore)
  }
}

// AGP 用 *FileDependencies 任务把 `files(...)` 形式的 jar 依赖 dex 化
// （本项目有 9 个：jdk-compiler / java-compiler / jaxp / jdt / javapoet 等）。
// 这些任务曾被一条「名字含 desugar 就禁用」的规则连带禁掉，后果是：
// jar 虽然在运行时 classpath 上，却从未进入 dex 合并输入，导致
// `openjdk.tools.javac.**`（约 1900 个类）在 APK 中整体缺失，
// 打开项目做 Gradle 同步时抛 NoClassDefFoundError: openjdk/tools/javac/file/CacheFSInfo。
// 那次修复改成只禁 l8DexDesugarLib*，理由是「core library desugaring 的库
// dex 化由 com.tom.rv2ide.desugaring 插件接管」。
//
// **那条理由是错的**：com.tom.rv2ide.desugaring 只做 ASM 类转换（替换个别
// 方法实现），完全不打包 desugar_jdk_libs 的运行时类。于是 `j$.*` 只被引用、
// 从不被定义——之前没暴露是因为没人用到 java.util.stream；jgit 6.8 的
// RefDirectory.getRefsByPrefix 用了它，一点 Git 就
// `NoClassDefFoundError: j$/util/stream/DesugarCollectors` 闪退（PJA110 实测）。
//
// 因此这里**不再禁用任何任务**：core library desugaring 必须由 AGP 自己的
// l8DexDesugarLib 流程完成。上面 *FileDependencies 的问题已由「不再按名字
// 模糊匹配」解决，两者互不冲突（真机构建已验证 APK 内含 41 个 j$/util 类）。

configurations.all {
  resolutionStrategy {
    force("com.google.guava:guava:32.1.3-android")
    eachDependency {
      if (requested.group == "com.google.guava" && requested.name == "guava") {
        if (requested.version?.contains("jre") == true) {
          useVersion("32.1.3-android")
          because("Force Android version to avoid synthetic lambda conflicts")
        }
      }
    }
  }
}

// CN 版开关：`-PcnMirror=true` 产出 Gitee 源版本（国内首装全链路可达）。
//
// 为什么用 gradle property 而不是环境变量：CI 同一 job 内会连续调用两次 Gradle
// （常规版 → CN 版），而 Gradle daemon 进程的环境变量是首次启动时的快照——
// 第二次调用的 `System.getenv("CN_MIRROR")` 会读到旧值。`-P` 参数随每次调用
// 显式传递，无此缓存问题。
//
// 默认 false = 常规版：GitHub 主源 + Gitee 回退，与已发布 r08 的主行为一致。
val cnMirror = providers.gradleProperty("cnMirror").orNull == "true"

android {
  namespace = BuildConfig.packageName
  // compileSdk 由 convention 插件统一设置，这里显式重申以免被后续改动漂移。
  // material3 1.4.0-alpha10 的 M3 Expressive 组件要求 compileSdk >= 35；
  // 平台目录名带 minor（android-37.2），故必须同时给 compileSdkMinor——
  // 只写 37 时 AGP 会去找不存在的 android-37。
  compileSdk = BuildConfig.compileSdk
  compileSdkMinor = BuildConfig.compileSdkMinor

  defaultConfig {
    applicationId = BuildConfig.packageName
    vectorDrawables.useSupportLibrary = true
    // 运行时下载源开关（见文件顶部 cnMirror 的说明）。
    // 消费点：AcsProvider / IdeSetupConfigurationFragment / DartSdkInstaller / TomIDEUpdater。
    buildConfigField("boolean", "CN_MIRROR", cnMirror.toString())
  }
  
  experimentalProperties["android.experimental.enableGlobalSynthetics"] = true
  

  signingConfigs {
      create("custom") {
          val keyStorePath = "${rootProject.projectDir}/signing/signing-key.jks"
          val keyStoreFile = file(keyStorePath)
          
          val signing_storePassword = System.getenv("SIGNING_STORE_PASSWORD") ?: ""
          val signing_keyPassword = System.getenv("SIGNING_KEY_PASSWORD") ?: ""
          // storeFile 与 keyAlias 支持环境变量覆盖：仓库内 signing-key.jks 的密码只在
          // CI Secrets 里，本机无法还原；本机发布/调试用
          // D:/android/keys/acs-debug-signing.jks（密码 android，别名 androidcs，
          // 证书 SHA-1 83AB...C1DA，即已发布 r4/r5/r6 用的那把）。
          // 未设置这两个变量时行为与之前完全一致（CI 仍走仓库内密钥）。
          val signing_storeFileEnv = System.getenv("SIGNING_STORE_FILE")
          val signing_keyAliasEnv = System.getenv("SIGNING_KEY_ALIAS")
          
          storeFile =
              if (signing_storeFileEnv.isNullOrBlank()) keyStoreFile else file(signing_storeFileEnv)
          storePassword = signing_storePassword
          keyAlias = if (signing_keyAliasEnv.isNullOrBlank()) "androidcs" else signing_keyAliasEnv
          keyPassword = signing_keyPassword
      }
  }

  androidResources {
    generateLocaleConfig = true

    // 资源 ID 稳定化（热更新的前提，见 tools/hotupdate-extract-stable-ids.py）。
    //
    // 不注入时：新增资源会把后面的 ID 整体后移（实测 r11→r12 漂移 981 个），
    // 而热更新补丁只带差分 dex——未变更的类仍内联旧 ID，指向错误的资源，
    // 界面文字错乱且**完全静默**（补丁应用成功、日志无异常）。
    //
    // 注入后 aapt2 复用映射里的旧 ID，新资源分配新 ID，旧类内联的 ID 永远
    // 指向同一资源。映射由 CI 从上一发布 APK 自动提取（零人工维护）。
    //
    // 未提供 -PstableIdsFile 时保持现状（ID 自由分配）——首次 bootstrap 或
    // 本地开发不传即可，不会因为空映射打乱正常分配。
    val stableIdsFile = providers.gradleProperty("stableIdsFile").orNull
    if (!stableIdsFile.isNullOrBlank()) {
      val f = file(stableIdsFile)
      if (f.isFile) {
        // Kotlin DSL 把 additionalParameters 暴露为只读的 MutableList——
        // 赋值会报 "Val cannot be reassigned"，可变参数重载又会撞上
        // Collection.addAll(index, elements)。就地向列表里加。
        additionalParameters.add("--stable-ids")
        additionalParameters.add(f.absolutePath)
        logger.lifecycle("资源 ID 稳定化已启用：$stableIdsFile")
      } else {
        logger.warn("stableIdsFile 指向的文件不存在，已忽略：$stableIdsFile")
      }
    }
  }

  buildFeatures {
    aidl = true
    dataBinding = true
    // Compose 只用于 AI 助手的消息渲染层（ComposeView 嵌进现有 View 树），
    // 不替换现有 XML/View 体系——两者并存，避免一次性重写整个界面。
    compose = true
  }

  buildTypes {
    debug {
      signingConfig = signingConfigs.getByName("custom")
    }

    release {
      isShrinkResources = false
      signingConfig = signingConfigs.getByName("custom")
    }
  }
  
  lint {
    abortOnError = false
    disable.addAll(arrayOf("VectorPath", "NestedWeights", "ContentDescription", "SmallSp"))
  }

  packaging {
    resources {
      pickFirsts += "kotlin/**.kotlin_builtins"
      pickFirsts += "THIRD-PARTY"
      pickFirsts += "LICENSE"
      // sshj 自带一份 sshj.properties，与本项目同名资源冲突（AGP 打包会直接报重复）。
      // 它只用于读取 sshj 版本号（DefaultConfig.readVersionFromProperties），缺失时
      // sshj 自行回退成 "unknown"，不影响任何功能。
      excludes += "/sshj.properties"
      // bcprov-jdk18on 与 jspecify 都带该 multi-release OSGi 元数据文件，打包路径冲突；
      // 仅是 OSGi MANIFEST，排除即可。
      excludes += "/META-INF/versions/9/OSGI-INF/MANIFEST.MF"
    }
    jniLibs {
      // libaapt2_37.so 是上游发布的静态可执行文件（来源与 sha256 见
      // termux/application/src/main/jniLibs/NOTICE-aapt2.txt）。默认的 strip 会改写它
      // （大小不变、哈希变），装到设备上的就不再是验证过的那一份；这里不剥。
      keepDebugSymbols += "**/libaapt2_37.so"
    }
  }

  applicationVariants.all {
    val variant = this
    variant.outputs.all {
      val output = this as com.android.build.gradle.internal.api.BaseVariantOutputImpl

      val versionName = variant.versionName ?: "unknown"
      val versionCode = variant.versionCode
      val buildType = variant.buildType.name
      val filters = output.filters
      val abiFilter = filters.find { it.filterType == "ABI" }
      val archSuffix =
          abiFilter?.identifier
              ?: run {
                val variantName = variant.name.lowercase()
                when {
                  variantName.contains("arm64") -> "arm64-v8a"
                  variantName.contains("armeabi") || variantName.contains("arm7") -> "armeabi-v7a"
                  else -> {
                    // This should not happen with our configuration
                    throw IllegalStateException(
                        "Could not determine ABI for variant: $variantName. Expected arm64-v8a or armeabi-v7a."
                    )
                  }
                }
              }

      if (archSuffix !in listOf("arm64-v8a", "armeabi-v7a")) {
        throw IllegalStateException(
            "Unsupported architecture: $archSuffix. Only arm64-v8a and armeabi-v7a are supported."
        )
      }

      val appName = "android-code-studio"
      // CN 版加 -cn 后缀，与常规版产物共存不冲突（CI 两次构建的发布资产靠它区分）。
      val cnSuffix = if (cnMirror) "-cn" else ""
      val fileName =
          if (buildType == "release") {
            "${appName}-${archSuffix}${cnSuffix}-${versionName}.apk"
          } else {
            "${appName}-${archSuffix}${cnSuffix}-${buildType}-${versionName}.apk"
          }

      output.outputFileName = fileName

      println(
          "Generated APK: $fileName for variant: ${variant.name}, arch: $archSuffix, versionCode: $versionCode"
      )
    }
  }
}

kapt { arguments { arg("eventBusIndex", "${BuildConfig.packageName}.events.AppEventsIndex") } }

/**
 * 把仓库根的 whatsnew 目录里的 .md 文件打进 APK 的 assets/whatsnew/。
 *
 * 为什么：变更日志原先只从 GitHub raw 拉，国内设备实测该域名 50% 概率返回 503，
 * 导致「加载更新日志失败」占位文案频繁出现。打包后当前版本的日志可直接读本地文件。
 *
 * 覆盖范围只限构建此 APK 时仓库里已有的版本；更新弹窗要看新版本日志仍需网络。
 *
 * 实现：任务把 md 拷到 build 下的生成目录（内含 whatsnew 子目录），再把该生成目录
 * 挂成 main 的 assets 源根，并让 merge 资产的合并任务依赖这个拷贝任务。
 *
 * 注意：本文件其它注释里不要出现「斜杠紧跟星号」的连续字符——Kotlin 块注释可嵌套，
 * 多一个嵌套起点就会让后面整段代码（包括 dependencies）被当成注释吞掉，
 * 表现是 module 依赖神秘缺失（库资源 attr 找不到 + Kotlin 编译 ICE）。
 */
abstract class CopyWhatsnewTask : DefaultTask() {
  @get:InputFiles
  abstract val sourceDir: DirectoryProperty

  @get:OutputDirectory
  abstract val outputDir: DirectoryProperty

  @TaskAction
  fun run() {
    val root = outputDir.get().asFile
    root.deleteRecursively() // 先清空，避免已删除的 whatsnew 长期残留
    // assets 源目录的内容会铺到 assets 根，所以写进 whatsnew 子目录，
    // 最终落到 assets/whatsnew 下（app 用 assets.open("whatsnew/版本名.md") 读取）。
    val dir = File(root, "whatsnew")
    dir.mkdirs()
    sourceDir.get().asFile.listFiles()
        ?.filter { it.isFile && it.name.endsWith(".md") }
        ?.forEach { it.copyTo(File(dir, it.name), overwrite = true) }
  }
}

// 走 AGP 变体 API：生成目录必须由任务产出并登记到变体，才能正确接线。
// 不要用 legacy sourceSets.srcDir 指向 build 下的目录——那会让 AGP 把它当成
// 没有生产者的源目录（与产出它的任务形成环），导致变体装配失败、依赖整体丢失。
androidComponents {
  onVariants { variant ->
    val task =
        tasks.register<CopyWhatsnewTask>(
            "copyWhatsnewToAssets" + variant.name.replaceFirstChar { it.uppercase() }) {
          sourceDir.set(rootProject.layout.projectDirectory.dir("whatsnew"))
          outputDir.set(layout.buildDirectory.dir("generated/whatsnewAssets/${variant.name}"))
        }
    variant.sources.assets?.addGeneratedSourceDirectory(task, CopyWhatsnewTask::outputDir)
  }
}

desugaring {
  replacements {
    includePackage(
        "org.eclipse.jgit",
    )

    applyJavaIOReplacements()
  }
}


dependencies {
  // debugImplementation(libs.common.leakcanary)
  implementation("org.jetbrains.kotlinx:kotlinx-serialization-json:1.6.0")
  implementation("org.tukaani:xz:1.9")
  implementation("org.apache.commons:commons-compress:1.21")

  // ---- SSH 传输层（AI agent 的远程执行后端，见 com.tom.rv2ide.ssh）----
  // 版本钉死为 sshj 0.38.0 + bcprov 1.78.1，照抄 Aharou 的踩坑结论，不要随手升
  // （两处版本与理由都写在 gradle/libs.versions.toml）。
  implementation(libs.sshj)
  implementation(libs.apksig)
  // BouncyCastle：sshj 0.38.0 用 X25519 密钥交换，Android 自带裁剪版 BC 不含该算法，
  // 需显式引入完整版并注册替换（见 com.tom.rv2ide.ssh.SshSecurity.ensureInstalled，
  // 它在建连前把系统裁剪版 BC 换成这里的完整版并令 sshj 使用它）。
  implementation(libs.bouncycastle.prov)

  // ---- 热更新 SDK（OrangeUpdate，本地 AAR）----
  // 预编译产物 update-release.aar（2026-02-06，含 b5f43b5「Android 10+ 可写目录 DEX 加载限制」
  // 修复：注入前先把补丁 dex 复制到 code_cache 只读目录）。更早的产物直接从 filesDir 可写目录
  // 加载 DEX，Android 10 会静默失败，故必须用这个版本。
  implementation(files("libs/hotupdate-1.4.0.aar"))
  // AAR 的运行时依赖：ZIP 密码支持（PatchStorage/ZipPasswordManager 用）。
  // 该 artifact 不在本项目版本目录中，靠本机 Gradle 缓存离线解析。
  implementation("net.lingala.zip4j:zip4j:2.11.5")

  // ---- Jetpack Compose（仅 AI 助手消息渲染层用，见 buildFeatures.compose 的说明）----
  // 不引 BOM：BOM 只做版本对齐，而这里依赖面窄（6 个 artifact），
  // 显式写版本更可控，也避免多一个需要联网解析的平台约束。
  implementation("androidx.compose.runtime:runtime:1.7.6")
  implementation("androidx.compose.foundation:foundation:1.7.6")
  implementation("androidx.compose.ui:ui:1.7.6")
  // 1.4.0-alpha10：最早公开 LoadingIndicator / ButtonGroup / FloatingToolbar / SplitButton /
  // MaterialShapes 的版本里，唯一仍只依赖 Compose 1.7.5 的一档（alpha14 起要 1.8.1，
  // beta 起这些组件被收回，1.5.0-rc01 要 compileSdk 37 + AGP 9.1 + Kotlin 2.2）。
  implementation("androidx.compose.material3:material3:1.4.0-alpha10")
  // ComposeView 嵌入现有 View 树所需（ComposeView 本身在 ui 里，但 Activity 集成在此）
  implementation("androidx.activity:activity-compose:1.9.3")
  // 图标：Aharou 的组件引用 compose.icons.FeatherIcons，直接引入它的来源库，
  // 使被移植组件的图标引用逐字可用（不需要任何兼容层）。
  implementation("br.com.devsrsouza.compose.icons:feather:1.1.1")
  // 图标：Aharou 自身也声明了 material-icons-extended，其组件里另有直接引用 Material 图标之处。
  implementation("androidx.compose.material:material-icons-extended:1.7.8")
  // Markdown 正文渲染。Aharou 的消息气泡与代码卡都走它，属逐字移植的前提。
  //
  // 版本必须停在 0.33.0。这是**三条**独立天花板取交集的结果，不是随意挑的：
  //
  // 1) Kotlin 元数据：0.36 起改用 Kotlin 2.2+ 编译，其 .class 元数据版本 2.2/2.3，
  //    本项目 Kotlin 2.1.0 的编译器读不了（实测 0.41.0 报
  //    "Module was compiled with an incompatible version of Kotlin ... 2.3.0, expected 2.1.0"）。
  // 2) compileSdk：0.39 起 AAR metadata 声明 minCompileSdk=36，而本项目统一 compileSdk=34。
  // 3) **Compose ABI**（最容易漏的一条，且只有运行时才暴露）：0.34 起该库改为针对更新的
  //    Compose 编译，会调用 `BasicText(…, TextAutoSize, …)`，而 TextAutoSize 是
  //    Compose foundation **1.8** 才加入的参数。本项目钉 foundation 1.7.6，编译期完全不报错
  //    （Kotlin 只校验我们自己的代码对库 AAR 的引用，不校验库内部调用的目标是否存在），
  //    到**运行时渲染 Markdown 段落**才抛
  //    `NoSuchMethodError: No static method BasicText-CL7eQgs(…, TextAutoSize, …)`，
  //    并被应用自带崩溃处理器捕获。实测 0.34/0.35 各引用 TextAutoSize 2 处，0.33 及更早为 0 处。
  //    已在 foundation 1.7.6 上逐个核验：0.33.0 需要的 BasicText-RWo7tUw 与 BasicText-VhcvRP8
  //    两个重载均存在；0.35.0 需要的 BasicText-CL7eQgs 不存在。
  //
  // 三条同时满足的只有 ≤0.33.0。取最新的 0.33.0（kotlin-stdlib 2.1.20、minCompileSdk=1）。
  implementation("com.mikepenz:multiplatform-markdown-renderer-m3:0.33.0")
  implementation("com.mikepenz:multiplatform-markdown-renderer-code:0.33.0")
  // 代码块语法高亮（markdown-renderer-code 的高亮后端）
  implementation("dev.snipme:highlights-jvm:1.1.0")
  // 数学公式（MarkdownMathSupport）
  implementation("ru.noties:jlatexmath-android:0.2.0")
  // 图片加载（ChatImageLoader / 消息内图片）
  implementation("io.coil-kt:coil-compose:2.7.0")

  // external deps here
  implementation("com.github.Dimezis:BlurView:version-3.2.0")
  // USB 串口（mcu_flash/mcu_serial 的传输层）：CH340/CP210x/FTDI/PL2303/Profilic
  // 全支持。ESP32 开发板的板载 USB-UART 几乎都是 CP210x 或 CH340。
  implementation("com.github.mik3y:usb-serial-for-android:3.12.0")
  implementation("androidx.security:security-crypto:1.1.0-alpha06")
  implementation(projects.external.acsprovider)
  implementation(projects.external.atc) 
  implementation(libs.external.customizable.cardview)
  implementation(projects.external.logwire)
	implementation(libs.external.seasonal.effects)
  
  // Annotation processors
  kapt(libs.common.glide.ap)
  kapt(libs.google.auto.service)
  kapt(projects.annotation.processors)

  implementation(libs.common.editor)
  implementation(libs.common.utilcode)
  implementation(libs.common.glide)
  implementation(libs.common.jsoup)
  implementation(libs.common.kotlin.coroutines.android)
  implementation(libs.common.retrofit)
  implementation(libs.common.retrofit.gson)
  implementation(libs.common.charts)
  implementation(libs.common.hiddenApiBypass)
  implementation(libs.aapt2.common)

  implementation(libs.google.auto.service.annotations)
  implementation(libs.google.gson)
  implementation(libs.google.guava)
  // 屏幕 OCR：ML Kit bundled 中文版——模型与推理库随 APK 分发（黑鲨无 GMS，实测），
  // 运行时不联网、不依赖 Google Play 服务。经 OcrPort 注入工具层（见 MlKitOcrPort.kt）。
  implementation(libs.mlkit.text.recognition.chinese)

  implementation("com.google.ai.client.generativeai:generativeai:0.9.0") {
    exclude(group = "org.slf4j", module = "slf4j-api")
    exclude(group = "org.slf4j", module = "slf4j-simple")
    exclude(group = "org.slf4j", module = "slf4j-nop")
  }
  
  // TODO: remove this
  implementation("com.github.MiyazKaori:SilentInstaller:1.0.0-alpha")

  // Shizuku：agent 的 shell 后端之一，提供 adb 级权限（pm install / am start / logcat）。
  // aidl 由 api 传递引入，含 IShizukuService / IRemoteProcess。
  implementation("dev.rikka.shizuku:api:13.1.5")
  implementation("dev.rikka.shizuku:provider:13.1.5")

  // Git
  implementation(libs.git.jgit)

  // AndroidX
  implementation(libs.androidx.splashscreen)
  implementation(libs.androidx.annotation)
  implementation(libs.androidx.appcompat)
  implementation(libs.androidx.cardview)
  implementation(libs.androidx.constraintlayout)
  implementation(libs.androidx.coordinatorlayout)
  implementation(libs.androidx.drawer)
  implementation(libs.androidx.grid)
  implementation(libs.androidx.nav.fragment)
  implementation(libs.androidx.nav.ui)
  implementation(libs.androidx.preference)
  implementation(libs.androidx.recyclerview)
  implementation(libs.androidx.transition)
  implementation(libs.androidx.vectors)
  implementation(libs.androidx.animated.vectors)
  implementation(libs.androidx.work)
  implementation(libs.androidx.work.ktx)
  implementation(libs.google.material)
  implementation(libs.google.flexbox)

  // Markdown rendering for assistant replies. markwon 4.6.2 was already declared in
  // libs.versions.toml and used by the termux modules, so this adds no new dependency
  // to the build — only a new consumer.
  implementation(libs.common.markwon.core)
  implementation(libs.common.markwon.extStrikethrough)
  implementation(libs.common.markwon.linkify)

  // 代码块语法高亮。见 libs.versions.toml 中 prism4j 的说明——用 Nekogram 分支
  // （32 种语言内嵌、无 kapt），代价是不能用 markwon 官方的 syntax-highlight 扩展，
  // 高亮由 AssistantCodeHighlighter 自己实现。
  implementation(libs.common.prism4j)

  // Kotlin
  implementation(libs.androidx.core.ktx)
  implementation(libs.common.kotlin)

  // Dependencies in composite build
  implementation(libs.composite.appintro)
  implementation(libs.composite.desugaringCore)
  // implementation(libs.composite.javapoet)
  implementation(files(rootProject.file("composite-builds/build-deps/libs/javapoet.jar")))

  // Local projects here
  // AI agent stack: tool API contracts, model protocols, tool implementations,
  // and the multi-turn agent loop. All four are pure java-library modules.
  implementation(projects.core.aiToolApi)
  implementation(projects.core.aiProtocol)
  implementation(projects.core.aiTool)
  implementation(projects.core.aiAgent)
  implementation(projects.core.projectdata)
  implementation(projects.ideconfigurations)
  implementation(projects.core.actions)
  implementation(projects.core.common)
  implementation(projects.core.indexingApi)
  implementation(projects.core.indexingCore)
  implementation(projects.core.lspApi)
  implementation(projects.core.projects)
  implementation(projects.core.resources)
  implementation(projects.editor.impl)
  implementation(projects.editor.lexers)
  implementation(projects.event.eventbus)
  implementation(projects.event.eventbusAndroid)
  implementation(projects.event.eventbusEvents)
  implementation(projects.java.javacServices)
  implementation(projects.java.lspSetup)
  implementation(projects.java.lsp)
  implementation(projects.logging.idestats)
  implementation(projects.logging.logsender)
  implementation(projects.termux.application)
  implementation(projects.termux.view)
  implementation(projects.termux.emulator)
  implementation(projects.termux.shared)
  implementation(projects.tooling.api)
  implementation(projects.tooling.pluginConfig)
  implementation(projects.utilities.buildInfo)
  implementation(projects.utilities.lookup)
  implementation(projects.utilities.preferences)
  implementation(projects.utilities.templatesApi)
  implementation(projects.utilities.templatesImpl)
  implementation(projects.utilities.treeview)
  implementation(projects.utilities.uidesigner)
  implementation(projects.utilities.xmlInflater)
  implementation(projects.xml.aaptcompiler)
  implementation(projects.xml.lsp)
  implementation(projects.xml.utils)

  // This is to build the tooling-api-impl project before the app is built
  // So we always copy the latest JAR file to assets
  compileOnly(projects.tooling.impl)

  // JVM unit tests for the pure-logic pieces of the AI assistant UI (streaming throttle,
  // code fence parser, provider config).
  // Deliberately no Robolectric: the tested classes have no Android dependencies, and
  // pulling in Robolectric would slow every test run for no gain.
  //
  // org.json 在单测里要显式依赖：运行时它由 Android 框架提供，而 JVM 单测跑在桩实现上
  // （每个方法抛 "not mocked"）。ProviderConfig 的序列化要用真实实现才测得了。
  testImplementation(libs.tests.junit)
  testImplementation(libs.org.json)
}
