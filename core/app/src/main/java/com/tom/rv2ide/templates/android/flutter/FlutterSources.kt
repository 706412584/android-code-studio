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

package com.tom.rv2ide.templates.android.flutter

import com.tom.rv2ide.templates.TemplateNames
import java.io.File

/**
 * Flutter 模板的文本生成器。
 *
 * <h3>两条出包路径（本地 / 云端）</h3>
 *
 * Flutter 的 Gradle 构建**必须有完整 Flutter SDK**：settings.gradle.kts 里
 * `require(flutterSdkPath != null)` + `includeBuild("$flutterSdkPath/packages/
 * flutter_tools/gradle")`（`FlutterPlugin.kt:56-66` 直接抛
 * "flutter.sdk must point to the Flutter SDK directory"），而 Dart 产物
 * （debug 的 kernel_blob.bin / release 的 app.so）必须由 SDK 内 `flutter
 * assemble` 生成——任何 Maven 都没有这些构件。官方 HostPlatform 枚举
 * 也不含 Android/bionic（flutter issue #75864 至今 open）。
 *
 * 因此本模板的形态是：**生成完整工程骨架（flutter create 产物固化）+
 * GitHub Actions workflow**；设备端只编辑 Dart 代码，构建由云端完成。
 * 在设备上点构建会因缺 SDK 报错——README 里明确说明这一点。
 *
 * <h3>版本组合（2026-10-12，flutter create 实测产物）</h3>
 *
 * Flutter 3.51.0-0.2.pre（工具链镜像）× Gradle 9.5.0 × AGP 9.3.1 ×
 * Kotlin 2.4.20（SDK 的 `gradle_utils.dart` 默认值）。**不要手改回旧组合**：
 * 3.47.7 的 Gradle 9.3.1 / AGP 9.1.0 会被 3.51 的 Flutter Gradle 插件拒绝
 * （最低 AGP 9.1.1、最低 Gradle 9.5.0，真机实测），Flutter 工具链对版本
 * 组合有强校验。
 *
 * <h3>trimIndent 陷阱</h3>
 *
 * 所有 `"""…"""` 模板遵守 QuickDevelop 踩过三次的规则：多行插入值不直接内嵌，
 * 一律用单行占位符 + `trimIndent()` 后 `.replace("@…@", value)`。
 */
object FlutterSources {

  /** Flutter stable 版本（README 与 workflow 里展示用）。 */
  const val FLUTTER_VERSION = "3.47.7"

  /** Dart 版本（pubspec 的 sdk 约束来源）。 */
  const val DART_VERSION = "3.13.5"

  /** 模板默认的 Gradle 版本（SDK 3.51 的 `templateDefaultGradleVersion`）。 */
  const val GRADLE_VERSION = "9.5.0"

  /** 模板默认的 AGP 版本（SDK 3.51 要求最低 9.1.1，模板默认 9.3.1）。 */
  const val AGP_VERSION = "9.3.1"

  /** 模板默认的 Kotlin 版本。 */
  const val KOTLIN_VERSION = "2.4.20"

  // ---------------------------------------------------------------------------
  // Android 侧（flutter create 产物固化）
  // ---------------------------------------------------------------------------

  /**
   * `android/settings.gradle.kts`。
   *
   * **flutter.sdk 的 require 是 Flutter 工具链的硬约束**——设备上没有
   * SDK 时这里直接失败（这正是本模板设备端不可构建的原因，README 已说明）。
   * 云端 CI 里 `flutter build` 会先运行 flutter tool 并自动写好
   * local.properties 的 flutter.sdk 行。
   */
  fun androidSettingsGradleKts(): String =
      """
      pluginManagement {
          val flutterSdkPath =
              run {
                  val properties = java.util.Properties()
                  file("local.properties").inputStream().use { properties.load(it) }
                  val flutterSdkPath = properties.getProperty("flutter.sdk")
                  require(flutterSdkPath != null) { "flutter.sdk not set in local.properties" }
                  flutterSdkPath
              }

          includeBuild("${'$'}flutterSdkPath/packages/flutter_tools/gradle")

          repositories {
              google()
              mavenCentral()
              gradlePluginPortal()
          }
      }

      plugins {
          id("dev.flutter.flutter-plugin-loader") version "1.0.0"
          id("com.android.application") version "$AGP_VERSION" apply false
          id("org.jetbrains.kotlin.android") version "$KOTLIN_VERSION" apply false
      }

      include(":app")
      """
          .trimIndent() + "\n"

  /** `android/build.gradle.kts`（flutter create 产物，一字未改）。 */
  fun androidRootBuildGradleKts(): String =
      """
      allprojects {
          repositories {
              google()
              mavenCentral()
          }
      }

      val newBuildDir: Directory =
          rootProject.layout.buildDirectory
              .dir("../../build")
              .get()
      rootProject.layout.buildDirectory.value(newBuildDir)

      subprojects {
          val newSubprojectBuildDir: Directory = newBuildDir.dir(project.name)
          project.layout.buildDirectory.value(newSubprojectBuildDir)
      }
      subprojects {
          project.evaluationDependsOn(":app")
      }

      tasks.register<Delete>("clean") {
          delete(rootProject.layout.buildDirectory)
      }
      """
          .trimIndent() + "\n"

  /**
   * `android/gradle.properties`。
   *
   * 内存参数调低（官方模板 -Xmx8G/-XX:MaxMetaspaceSize=4G 是桌面级配置）：
   * 云端 runner 规格不一（GitHub 标准 runner 现为 16G，但更小的环境常见），
   * 4G 堆实测足够构建（本机 `flutter build apk --debug` 验证通过）；
   * 设备端不构建，调低无副作用。
   */
  fun androidGradleProperties(): String =
      """
      org.gradle.jvmargs=-Xmx4G -XX:MaxMetaspaceSize=1G -XX:ReservedCodeCacheSize=512m -XX:+HeapDumpOnOutOfMemoryError
      android.useAndroidX=true
      # This newDsl flag was added by the Flutter template
      android.newDsl=false
      # This builtInKotlin flag was added by the Flutter template
      android.builtInKotlin=false
      """
          .trimIndent() + "\n"

  /**
   * `android/app/build.gradle.kts`。
   *
   * 与 flutter create 产物的唯一差异：namespace/applicationId 用用户包名。
   * `flutter.compileSdkVersion` 等由 Flutter Gradle 插件提供（来自 SDK），
   * 不在模板里写死——这也是设备端缺 SDK 时配置阶段就失败的原因之一。
   */
  fun appBuildGradleKts(packageId: String): String =
      """
      import java.io.File

      plugins {
          id("com.android.application")
          // The Flutter Gradle Plugin must be applied after the Android and Kotlin Gradle plugins.
          id("dev.flutter.flutter-gradle-plugin")
      }

      // 设备端构建：Flutter 插件会用空 CMake 工程迫使 AGP 准备 NDK
      //（打包前剥离 libflutter.so 符号）。AGP 默认的 CMake 3.22.1 与
      // NDK 28.2 只带 x86-64 主机工具，在 Android arm64 设备上无法执行。
      // 若本机是 arm64 且 IDE 的 SDK 管理器已装 arm64 版 CMake/NDK，
      // 显式指向它们；云端 CI（x86-64）不满足条件，保持 Flutter 默认组合。
      val isArm64Host = System.getProperty("os.arch") in listOf("aarch64", "arm64")
      val sdkRootDir =
          System.getenv("ANDROID_HOME") ?: System.getenv("ANDROID_SDK_ROOT")
              ?: System.getenv("HOME")?.let { "${'$'}it/android-sdk" }
      val hasCmake: (String) -> Boolean = { v ->
          sdkRootDir?.let { File(it, "cmake/${'$'}v/bin/cmake").isFile } ?: false
      }
      val hasNdk: (String) -> Boolean = { v ->
          sdkRootDir?.let { File(it, "ndk/${'$'}v").isDirectory } ?: false
      }
      val deviceCmake =
          if (isArm64Host) listOf("4.1.2", "4.5.1").firstOrNull(hasCmake) else null
      // NDK 29 的设备版在 linux-x86_64/ 下也放了 arm64 工具（AGP 的 host tag
      // 固定找那个目录）；31 只有 linux-arm64/，AGP 找不到 llvm-strip，因此 29 优先。
      val deviceNdk =
          if (isArm64Host) listOf("29.0.14033849", "31.0.16996043").firstOrNull(hasNdk) else null

      android {
          namespace = "$packageId"
          compileSdk = flutter.compileSdkVersion
          deviceCmake?.let { cmakeVersion ->
              externalNativeBuild {
                  cmake {
                      version = cmakeVersion
                  }
              }
          }
          // 设备上没找到 arm64 NDK 时回退到 Flutter 的默认值——云端 CI（x86-64）
          // 依赖这个回退；设备上回退会去下载 x86-64 的 NDK 并失败，README 已列前置。
          ndkVersion = deviceNdk ?: flutter.ndkVersion

          compileOptions {
              sourceCompatibility = JavaVersion.VERSION_17
              targetCompatibility = JavaVersion.VERSION_17
          }

          defaultConfig {
              applicationId = "$packageId"
              minSdk = flutter.minSdkVersion
              targetSdk = flutter.targetSdkVersion
              versionCode = flutter.versionCode
              versionName = flutter.versionName
          }

          buildTypes {
              release {
                  // TODO: Add your own signing config for the release build.
                  // Signing with the debug keys for now, so `flutter run --release` works.
                  signingConfig = signingConfigs.getByName("debug")
              }
          }
      }

      kotlin {
          compilerOptions {
              jvmTarget = org.jetbrains.kotlin.gradle.dsl.JvmTarget.JVM_17
          }
      }

      flutter {
          source = "../.."
      }
      """
          .trimIndent() + "\n"

  /** `android/app/src/main/kotlin/<pkg>/MainActivity.kt`。 */
  fun mainActivityKt(packageId: String): String =
      """
      package $packageId

      import io.flutter.embedding.android.FlutterActivity

      class MainActivity : FlutterActivity()
      """
          .trimIndent() + "\n"

  /** `android/app/src/main/AndroidManifest.xml`，标签由独立的 app_name 资源提供。 */
  fun appManifest(): String =
      """
      <manifest xmlns:android="http://schemas.android.com/apk/res/android">
          <application
              android:label="@string/app_name"
              android:name="${'$'}{applicationName}"
              android:icon="@mipmap/ic_launcher">
              <activity
                  android:name=".MainActivity"
                  android:exported="true"
                  android:launchMode="singleTop"
                  android:taskAffinity=""
                  android:theme="@style/LaunchTheme"
                  android:configChanges="orientation|keyboardHidden|keyboard|screenSize|smallestScreenSize|locale|layoutDirection|fontScale|screenLayout|density|uiMode"
                  android:hardwareAccelerated="true"
                  android:windowSoftInputMode="adjustResize">
                  <meta-data
                    android:name="io.flutter.embedding.android.NormalTheme"
                    android:resource="@style/NormalTheme"
                    />
                  <intent-filter>
                      <action android:name="android.intent.action.MAIN"/>
                      <category android:name="android.intent.category.LAUNCHER"/>
                  </intent-filter>
              </activity>
              <meta-data
                  android:name="flutterEmbedding"
                  android:value="2" />
          </application>
          <queries>
              <intent>
                  <action android:name="android.intent.action.PROCESS_TEXT"/>
                  <data android:mimeType="text/plain"/>
              </intent>
          </queries>
      </manifest>
      """
          .trimIndent() + "\n"

  // ---------------------------------------------------------------------------
  // Dart 侧
  // ---------------------------------------------------------------------------

  /**
   * `lib/main.dart`——自写的计数器示例（与 CMP/RN 模板同一验证语义）。
   *
   * 不用 flutter create 的完整计数器模板（它带 FloatingActionButton 与
   * 大量教学注释）；精简版保留「Material 主题 + setState 计数器」，
   * 验证 Dart 逻辑 → Flutter 框架 → 原生渲染整条链路。
   */
  fun mainDart(displayName: String): String {
    val title = displayName.replace("\\", "\\\\").replace("'", "\\'").replace("$", "\\$")
    return """
      import 'package:flutter/material.dart';

      void main() {
        runApp(const MyApp());
      }

      class MyApp extends StatelessWidget {
        const MyApp({super.key});

        @override
        Widget build(BuildContext context) {
          return MaterialApp(
            title: '$title',
            theme: ThemeData(
              colorScheme: ColorScheme.fromSeed(seedColor: Colors.blue),
            ),
            home: const MyHomePage(),
          );
        }
      }

      class MyHomePage extends StatefulWidget {
        const MyHomePage({super.key});

        @override
        State<MyHomePage> createState() => _MyHomePageState();
      }

      class _MyHomePageState extends State<MyHomePage> {
        int _counter = 0;

        void _incrementCounter() {
          setState(() {
            _counter++;
          });
        }

        @override
        Widget build(BuildContext context) {
          return Scaffold(
            appBar: AppBar(
              backgroundColor: Theme.of(context).colorScheme.inversePrimary,
              title: const Text('$title'),
            ),
            body: Center(
              child: Column(
                mainAxisAlignment: MainAxisAlignment.center,
                children: <Widget>[
                  const Text('Hello Flutter'),
                  Text(
                    '${'$'}_counter',
                    style: Theme.of(context).textTheme.displayLarge,
                  ),
                ],
              ),
            ),
            floatingActionButton: FloatingActionButton(
              onPressed: _incrementCounter,
              tooltip: 'Increment',
              child: const Icon(Icons.add),
            ),
          );
        }
      }
      """
          .trimIndent() + "\n"
  }

  /**
   * `pubspec.yaml`。
   *
   * `flutter create` 产物的精简版：保留 name/description/version/environment/
   * dependencies/flutter 节；`flutter_lints` 与注释全部保留（lint 配置
   * 影响 IDE 诊断，去掉会让 analysis_options.yaml 的 include 失效）。
   */
  /**
   * 项目名 → 合法 Dart 包名（pubspec 的 name:）。
   *
   * <p><b>为什么必须转</b>：`flutter create` 校验包名必须是
   * 「小写字母/数字/下划线、以字母开头」——`MyFlutter` 会被直接拒绝
   * （「is not a valid Dart package name」），CI 里任何用到 `flutter create`
   * 的步骤（iOS/桌面平台脚手架生成）都会失败。设备端只出 android/web 时
   * 不跑 flutter create，因此这个约束此前未暴露（2026-10-12 云端实测踩中）。
   *
   * <p>规则与 [CloudBuildService.deriveRepoName] 同思路但更严格：
   * 大写转小写、非 [a-z0-9_] 转下划线、去首尾下划线、数字开头补前缀、
   * 空结果兜底 `app`。Dart 保留字（如 `class`）不做穷举——项目名撞上保留字
   * 的概率极低，且 flutter create 会给出明确报错。
   */
  @JvmStatic
  fun dartPackageName(projectName: String): String {
    val name =
        projectName
            .trim()
            .lowercase(java.util.Locale.ROOT)
            .replace(Regex("[^a-z0-9_]"), "_")
            .replace(Regex("_+"), "_")
            .trim('_')
    if (name.isEmpty()) {
      return "app"
    }
    // 不能以数字开头（Dart 标识符规则）。
    return if (name[0].isDigit()) "app_$name" else name
  }

  fun pubspecYaml(dartPackageName: String): String =
      """
      name: $dartPackageName
      description: "A new Flutter project created by Android Code Studio."
      publish_to: 'none'

      version: 1.0.0+1

      environment:
        sdk: ^$DART_VERSION

      dependencies:
        flutter:
          sdk: flutter

        # The following adds the Cupertino Icons font to your application.
        cupertino_icons: ^1.0.8

      dev_dependencies:
        flutter_test:
          sdk: flutter

        flutter_lints: ^6.0.0

      flutter:
        uses-material-design: true
      """
          .trimIndent() + "\n"

  /** `analysis_options.yaml`（flutter create 产物精简版）。 */
  fun analysisOptionsYaml(): String =
      """
      include: package:flutter_lints/flutter.yaml

      analyzer:
        exclude:
          - build/**
          - android/**
          - web/**

      linter:
        rules:
          # avoid_print: false
          # prefer_single_quotes: true
      """
          .trimIndent() + "\n"

  /** `test/widget_test.dart`——与 main.dart 的计数器示例对应的冒烟测试。 */
  fun widgetTest(dartPackageName: String): String =
      """
      // 计数器冒烟测试：与 lib/main.dart 的示例对应。

      import 'package:flutter/material.dart';
      import 'package:flutter_test/flutter_test.dart';

      import 'package:$dartPackageName/main.dart';

      void main() {
        testWidgets('Counter increments smoke test', (WidgetTester tester) async {
          await tester.pumpWidget(const MyApp());

          expect(find.text('0'), findsOneWidget);
          expect(find.text('1'), findsNothing);

          await tester.tap(find.byIcon(Icons.add));
          await tester.pump();

          expect(find.text('0'), findsNothing);
          expect(find.text('1'), findsOneWidget);
        });
      }
      """
          .trimIndent() + "\n"

  // ---------------------------------------------------------------------------
  // web 侧
  // ---------------------------------------------------------------------------

  /** `web/index.html`（flutter create 产物，标题用项目名）。 */
  fun webIndexHtml(projectName: String): String =
      """
      <!DOCTYPE html>
      <html>
      <head>
        <base href="${'$'}FLUTTER_BASE_HREF">

        <meta charset="UTF-8">
        <meta content="IE=Edge" http-equiv="X-UA-Compatible">
        <meta name="description" content="${TemplateNames.xmlText(projectName)} - Flutter web app.">

        <meta name="mobile-web-app-capable" content="yes">
        <meta name="apple-mobile-web-app-status-bar-style" content="black">
        <meta name="apple-mobile-web-app-title" content="${TemplateNames.xmlText(projectName)}">
        <link rel="apple-touch-icon" href="icons/Icon-192.png">

        <link rel="icon" type="image/png" href="favicon.png"/>

        <title>${TemplateNames.xmlText(projectName)}</title>
        <link rel="manifest" href="manifest.json">
      </head>
      <body>
        <script src="flutter_bootstrap.js" async></script>
      </body>
      </html>
      """
          .trimIndent() + "\n"

  /** `web/manifest.json`。 */
  fun webManifestJson(projectName: String): String =
      """
      {
          "name": ${TemplateNames.jsonString(projectName)},
          "short_name": ${TemplateNames.jsonString(projectName)},
          "start_url": ".",
          "display": "standalone",
          "background_color": "#0175C2",
          "theme_color": "#0175C2",
          "description": ${TemplateNames.jsonString("$projectName - Flutter web app.")},
          "orientation": "portrait-primary",
          "prefer_related_applications": false,
          "icons": [
              {
                  "src": "icons/Icon-192.png",
                  "sizes": "192x192",
                  "type": "image/png"
              },
              {
                  "src": "icons/Icon-512.png",
                  "sizes": "512x512",
                  "type": "image/png"
              },
              {
                  "src": "icons/Icon-maskable-192.png",
                  "sizes": "192x192",
                  "type": "image/png",
                  "purpose": "maskable"
              },
              {
                  "src": "icons/Icon-maskable-512.png",
                  "sizes": "512x512",
                  "type": "image/png",
                  "purpose": "maskable"
              }
          ]
      }
      """
          .trimIndent() + "\n"

  // ---------------------------------------------------------------------------
  // 工程元数据
  // ---------------------------------------------------------------------------

  /**
   * `.metadata`——Flutter 工具链的工程标识（版本 + migration 记录）。
   *
   * revision 固定为 3.47.7 的 commit（flutter create 产物值）。手工改它没有
   * 收益：Flutter 只在 migrate/upgrade 时读它，版本不匹配时给 warning 而非错误。
   */
  fun metadata(): String =
      """
      # This file tracks properties of this Flutter project.
      # Used by Flutter tool to assess capabilities and perform upgrades etc.
      #
      # This file should be version controlled and should not be manually edited.

      version:
        revision: "abaf9c523780a608bd46686fd5e53740a07077f8"
        channel: "stable"

      project_type: app

      # Tracks metadata for the flutter migrate command
      migration:
        platforms:
          - platform: root
            create_revision: abaf9c523780a608bd46686fd5e53740a07077f8
            base_revision: abaf9c523780a608bd46686fd5e53740a07077f8
          - platform: android
            create_revision: abaf9c523780a608bd46686fd5e53740a07077f8
            base_revision: abaf9c523780a608bd46686fd5e53740a07077f8
          - platform: web
            create_revision: abaf9c523780a608bd46686fd5e53740a07077f8
            base_revision: abaf9c523780a608bd46686fd5e53740a07077f8

        # User provided section

        # List of Local paths (relative to this file) that should be
        # ignored by the migrate tool.
        #
        # Files that are not part of the templates will be ignored by default.
        unmanaged_files:
          - 'lib/main.dart'
          - 'ios/Runner.xcodeproj/project.pbxproj'
      """
          .trimIndent() + "\n"

  /** 根 `.gitignore`（flutter create 产物精简版）。 */
  fun gitignore(): String =
      """
      # Miscellaneous
      *.class
      *.log
      *.pyc
      *.swp
      .DS_Store
      .atom/
      .build/
      .buildlog/
      .history
      .svn/
      .swiftpm/
      migrate_working_dir/

      # IntelliJ related
      *.iml
      *.ipr
      *.iws
      .idea/

      # Flutter/Dart/Pub related
      **/doc/api/
      .dart_tool/
      .flutter-plugins-dependencies
      build/

      # Android related
      **/android/**/gradle-wrapper.jar
      **/android/.gradle
      **/android/captures/
      **/android/gradlew
      **/android/gradlew.bat
      **/android/local.properties
      **/android/**/GeneratedPluginRegistrant.java
      **/android/key.properties
      *.jks

      # Web related
      lib/generated_plugin_registrant.dart

      # 云编译产物与缓存（ACS 云编译功能下载的 artifact / 日志 zip）
      cloudbuild-output/
      .cloudbuild-cache/
      """
          .trimIndent() + "\n"

  /** `android/.gitignore`（flutter create 产物，一字未改）。 */
  fun androidGitignore(): String =
      """
      gradle-wrapper.jar
      /.gradle
      /captures/
      /gradlew
      /gradlew.bat
      /local.properties
      GeneratedPluginRegistrant.java
      .cxx/

      # Remember to never publicly share your keystore.
      # See https://flutter.dev/to/reference-keystore
      key.properties
      **/*.keystore
      **/*.jks
      """
          .trimIndent() + "\n"

  /**
   * `android/gradle/wrapper/gradle-wrapper.properties`。
   *
   * distributionUrl 用阿里云镜像（与其它模板同策略）——云端 CI 无所谓，
   * 但用户若在有网络的环境尝试构建（如桌面 Flutter），镜像更快。
   * 注意 Flutter 模板默认是 `-all.zip`（IDE 需要源码），保留 all 分发。
   */
  fun gradleWrapperProperties(): String {
    // 与 13 份 assets 模板一致：有官方哈希就钉住。
    // 不钉哈希时，Gradle wrapper 在 zip 解压失败后会去拉镜像的 `.sha256`，
    // 而国内镜像不提供该文件（实测 404），真实网络错误会被掩盖成「发行包不存在」。
    val checksum =
        com.tom.rv2ide.utils.GradleDistributionChecksums
            .sha256For(GRADLE_VERSION, allVariant = true)
    return buildString {
      appendLine("distributionBase=GRADLE_USER_HOME")
      appendLine("distributionPath=wrapper/dists")
      appendLine("zipStoreBase=GRADLE_USER_HOME")
      appendLine("zipStorePath=wrapper/dists")
      appendLine("distributionUrl=https\\://mirrors.aliyun.com/macports/distfiles/gradle/gradle-$GRADLE_VERSION-all.zip")
      if (checksum != null) appendLine("distributionSha256Sum=$checksum")
    }
  }

  // ---------------------------------------------------------------------------
  // CI workflow 与 README
  // ---------------------------------------------------------------------------

  /**
   * GitHub Actions workflow——云端出 Android APK + Web 站点。
   *
   * `subosito/flutter-action@v2` 是社区标准（2613★），支持锁定版本；
   * `flutter build apk --release` 在 ubuntu runner 上无需额外配置。
   * Web 构建同 runner（`flutter build web`），产物可直接部署静态托管。
   *
   * 注意：**Flutter 的设备端构建不可行**（缺 SDK），所以这个 workflow
   * 是用户获取安装包的唯一路径——README 里要显著说明。
   *
   * <p><b>retention-days: 7</b>：Actions artifact 计入仓库存储配额，而 APK
   * 单个上百 MB——仓库默认保留期 90 天时，几次构建就能把免费配额堆满，之后
   * workflow 直接跑不起来（用户实测踩过）。7 天足够取回产物。
   */
  fun ciWorkflow(directoryName: String): String {
    val projectName = TemplateNames.asciiIdentifier(directoryName)
    val dartName = dartPackageName(directoryName)
    return """
      name: Build Flutter App

      on:
        push:
          branches: [ main, master ]
        workflow_dispatch:
          inputs:
            targets:
              description: '出包目标：all=全部（默认）/ 逗号分隔的 android,ios,web,windows,macos,linux'
              required: false
              default: 'all'
              type: string
            build_mode:
              description: '构建模式'
              required: false
              default: 'release'
              type: choice
              options:
                - release
                - debug

      jobs:
        android:
          if: ${'$'}{{ github.event_name == 'push' || github.event.inputs.targets == 'all' || contains(github.event.inputs.targets, 'android') }}
          runs-on: ubuntu-latest
          steps:
            - uses: actions/checkout@v4
            - uses: subosito/flutter-action@v2
              with:
                flutter-version: '$FLUTTER_VERSION'
                channel: 'stable'
                cache: true
            - run: flutter pub get
            - run: flutter build apk --${'$'}{{ github.event.inputs.build_mode || 'release' }}
            - uses: actions/upload-artifact@v4
              with:
                name: ${projectName}-android-apk
                retention-days: 7
                path: build/app/outputs/flutter-apk/*.apk

        web:
          if: ${'$'}{{ github.event_name == 'push' || github.event.inputs.targets == 'all' || contains(github.event.inputs.targets, 'web') }}
          runs-on: ubuntu-latest
          steps:
            - uses: actions/checkout@v4
            - uses: subosito/flutter-action@v2
              with:
                flutter-version: '$FLUTTER_VERSION'
                channel: 'stable'
                cache: true
            - run: flutter pub get
            - run: flutter build web --${'$'}{{ github.event.inputs.build_mode || 'release' }}
            - uses: actions/upload-artifact@v4
              with:
                name: ${projectName}-web
                retention-days: 7
                path: build/web/**

        # iOS 产物是 .app（未签名，模拟器可装）；真机分发需 Apple 开发者账号
        # 签名后导出 ipa，见下方 README 的「iOS」一节。
        ios:
          if: ${'$'}{{ github.event_name == 'push' || github.event.inputs.targets == 'all' || contains(github.event.inputs.targets, 'ios') }}
          runs-on: macos-latest
          steps:
            - uses: actions/checkout@v4
            - uses: subosito/flutter-action@v2
              with:
                flutter-version: '$FLUTTER_VERSION'
                channel: 'stable'
                cache: true
            - run: flutter pub get
            # 模板只带 android/web 平台目录；iOS 脚手架在 CI 现场生成
            # （flutter create 不会覆盖已有文件，仅补缺失的平台目录）。
            - run: flutter create --project-name $dartName --platforms=ios .
            - run: flutter build ios --${'$'}{{ github.event.inputs.build_mode || 'release' }} --no-codesign
            - name: Package .app
              run: |
                cd build/ios/iphoneos
                zip -r "${projectName}-ios-app.zip" Runner.app
            - uses: actions/upload-artifact@v4
              with:
                name: ${projectName}-ios
                retention-days: 7
                path: build/ios/iphoneos/${projectName}-ios-app.zip

        windows:
          if: ${'$'}{{ github.event_name == 'push' || github.event.inputs.targets == 'all' || contains(github.event.inputs.targets, 'windows') }}
          runs-on: windows-latest
          steps:
            - uses: actions/checkout@v4
            - uses: subosito/flutter-action@v2
              with:
                flutter-version: '$FLUTTER_VERSION'
                channel: 'stable'
                cache: true
            - run: flutter pub get
            - run: flutter create --project-name $dartName --platforms=windows .
            - run: flutter build windows --${'$'}{{ github.event.inputs.build_mode || 'release' }}
            - uses: actions/upload-artifact@v4
              with:
                name: ${projectName}-windows
                retention-days: 7
                path: build/windows/x64/runner/Release/**

        macos:
          if: ${'$'}{{ github.event_name == 'push' || github.event.inputs.targets == 'all' || contains(github.event.inputs.targets, 'macos') }}
          runs-on: macos-latest
          steps:
            - uses: actions/checkout@v4
            - uses: subosito/flutter-action@v2
              with:
                flutter-version: '$FLUTTER_VERSION'
                channel: 'stable'
                cache: true
            - run: flutter pub get
            - run: flutter create --project-name $dartName --platforms=macos .
            - run: flutter build macos --${'$'}{{ github.event.inputs.build_mode || 'release' }}
            - uses: actions/upload-artifact@v4
              with:
                name: ${projectName}-macos
                retention-days: 7
                path: build/macos/Build/Products/Release/*.app/**

        linux:
          if: ${'$'}{{ github.event_name == 'push' || github.event.inputs.targets == 'all' || contains(github.event.inputs.targets, 'linux') }}
          runs-on: ubuntu-latest
          steps:
            - uses: actions/checkout@v4
            - uses: subosito/flutter-action@v2
              with:
                flutter-version: '$FLUTTER_VERSION'
                channel: 'stable'
                cache: true
            - name: Install Linux desktop dependencies
              run: |
                sudo apt-get update
                sudo apt-get install -y clang cmake ninja-build pkg-config libgtk-3-dev liblzma-dev
            - run: flutter pub get
            - run: flutter create --project-name $dartName --platforms=linux .
            - run: flutter build linux --${'$'}{{ github.event.inputs.build_mode || 'release' }}
            - uses: actions/upload-artifact@v4
              with:
                name: ${projectName}-linux
                retention-days: 7
                path: build/linux/x64/release/bundle/**
      """
          .trimIndent() + "\n"
  }

  /**
   * `android/local.properties`——**总是写入**（两条路径都是确定的，见下）。
   *
   * flutter.sdk 是 settings.gradle.kts 的 `require` 消费项（不写则 Gradle
   * 同步直接失败）；sdk.dir 指 ACS 的 Android SDK（Flutter 的 gradle
   * 插件也要读它找 aapt2/zipalign）。
   *
   * <p>曾经只在「创建工程时 SDK 已安装」才写，于是先建工程、后装 SDK 的用户
   * 按 README/助手提示构建时必挂（flutter.sdk 缺失），而且没有任何指引。
   * SDK 未装时这两个路径只是指向不存在的目录，不影响云端 CI（该文件在
   * android/.gitignore 里）。
   */
  @JvmOverloads
  fun localProperties(
      sdkDir: File = com.tom.rv2ide.utils.Environment.HOME.resolve("android-sdk"),
      flutterSdk: File = com.tom.rv2ide.utils.FlutterMirror.sdkRoot(),
  ): String = "sdk.dir=" + sdkDir.absolutePath + "\nflutter.sdk=" + flutterSdk.absolutePath + "\n"

  /**
   * README——按 Flutter SDK 安装状态选形态：
   * 装了（本地构建就绪）双路径并陈，没装纯云编译。
   *
   * 用户最容易困惑的点：在 ACS 里点构建会报 flutter.sdk 错误。README
   * 要开门见山解释为什么（Flutter 的构建必须有完整 SDK），以及正确
   * 用法（本地装了 SDK → 设备直接构建；没装 → 编辑 Dart → 推 GitHub →
   * 下载 artifact）。
   */
  @JvmOverloads
  fun projectReadme(
      packageId: String,
      projectName: String,
      flutterInstalled: Boolean = false,
  ): String {
    val localSection = if (flutterInstalled) {
      """
      ## 本地构建（已就绪）

      本机已安装 Flutter SDK（TermuxVoid 预编译，bionic 原生）。

      - **首次**：工程根目录执行 `flutter pub get` 拉依赖。
      - **出 APK**：进入 `android/`，执行 `bash gradlew assembleDebug`（Maven 镜像与
        aapt2 由 IDE 自动配置，在 ACS 内置终端与 AI 助手的 shell 里生效，
        无需额外参数）。产物在工程根的 `build/app/outputs/apk/debug/`。
      - **release**：把任务换成 `assembleRelease`（AOT 编译，耗时更长）。
      - **交给 AI 助手**：说「构建这个 Flutter 工程」，它会按上述步骤执行。
      - **云端**：推 GitHub，Actions 出 APK + Web。

      > 设备端前置：`构建环境 → 原生构建` 里要有 arm64 版的 CMake
      > （4.1.2 / 4.5.1）与 NDK（29.0.14033849 优先）——AGP 与 Flutter 的
      > 默认组合是 x86-64 工具，在手机上无法执行。
      >
      > 不要用 `flutter build apk`：工程默认位于 `/sdcard`（FUSE），不支
      > 持可执行位，Flutter 工具内部调用 `android/gradlew` 会 Permission denied。
      """.trimIndent()
    } else {
      """
      ## 重要：当前由 GitHub Actions 云端出包

      Flutter 的构建**必须依赖完整的 Flutter SDK**（Dart 编译器 + 引擎工具链，
      官方不支持 Android 宿主机）。本机尚未安装——可在
      **构建环境 → 工具链**里安装 Flutter SDK（约 1.3GB），之后即可本地出包。
      在此之前：
      """.trimIndent()
    }
    val cloudSection = if (flutterInstalled) {
      ""  // 双路径时云端细节并入 localSection 提及，不再展开
    } else {
      // 末尾补空行（与后文 LSP 章节分隔）
      """
      - **在 ACS 里编辑 `lib/main.dart`**
      - **推送到 GitHub**，`.github/workflows/flutter.yml` 自动构建
      - **在 Actions 页面下载产物**：`${TemplateNames.asciiIdentifier(projectName)}-android-apk`（APK）与
        `${TemplateNames.asciiIdentifier(projectName)}-web`（网页站点，可直接部署到任意静态托管）

      > 在手机上点「构建」不会本地出包——Flutter 构建需要先装 Flutter SDK
      > （构建环境 → 工具链），否则走上面的云端出包。
      """.trimIndent()
    }
    return buildReadme(packageId, projectName, localSection, cloudSection)
  }

  private fun buildReadme(
      packageId: String,
      projectName: String,
      localSection: String,
      cloudSection: String,
  ): String =
      """
      # $projectName

      由 **Android Code Studio** 的 *Flutter* 模板生成：
      用 Dart 写一份代码，构建 Android APK 与 Web 站点。

      @BUILD_SECTIONS@

      ## 代码补全与诊断（Dart LSP）

      ACS 支持 Dart 语言服务器（基于官方 Dart SDK 的分析服务器，
      提供补全/诊断/跳转/格式化）。**需要先安装 Dart SDK**（约 67MB，
      解压后约 169MB）——它不是 APK 内置组件：

      1. 打开 **设置 → 编辑器 → 语言服务器 → Dart / Flutter**
      2. 点击「下载」等待完成（安装在应用私有目录，不占用项目空间）
      3. 重新打开本项目的 `.dart` 文件，补全与诊断即生效

      安装后打开 `lib/main.dart` 即可看到：输入 `setState` / `Widget` 等
      标识符时的补全、`Ctrl+点击` 跳转定义。

      ### 满屏红色波浪线是预期行为（不是代码错误）

      打开 Flutter 项目时，若 `.dart_tool/package_config.json` 尚未生成（没执行
      过 `flutter pub get`），会看到大量红色波浪线（`package:flutter/material.dart`
      未解析、类型未知等）——**这是缺包解析数据的必然结果，不是你的代码有问题**：

      - Dart 分析器依赖项目内的 `.dart_tool/package_config.json` 做包解析
      - 该文件由 `flutter pub get` 生成；缺失时 `package:flutter/...` 全部
        「未解析」→ 连锁导致所有 Flutter 类型报错
      - 若已装 Flutter SDK（构建环境 → 工具链），在工程根目录跑一次
        `flutter pub get` 即可消除

      **云端 CI 构建不受影响**（runner 上有完整 Flutter SDK，会先跑 `pub get`）。
      判断代码是否真有错：以构建结果为准，或 `flutter analyze`。
      如需减少设备端噪声，可临时关闭 Dart LSP（设置 → 语言服务器）。

      ## 项目结构

      ```
      $projectName/
      ├── lib/main.dart            # 你的 Dart 代码（编辑这里）
      ├── pubspec.yaml             # 依赖声明
      ├── test/widget_test.dart    # 冒烟测试
      ├── web/                     # Web 平台（index.html / manifest）
      └── android/                 # Android 平台（Gradle 工程）
          ├── settings.gradle.kts  # flutter.sdk 引入点
          └── app/                 # 模块（MainActivity / manifest / res）
      ```

      ## 云端构建说明

      workflow 使用 `subosito/flutter-action@v2` 安装 Flutter
      $FLUTTER_VERSION（本地工具链镜像为 3.51；Gradle/AGP/Kotlin 版本按
      3.51 的最低要求配置，向上兼容）。**默认出全部平台**，也可以只出
      指定平台（省时间省额度）：

      | 目标 | 产物 | runner |
      |---|---|---|
      | android | APK（release/debug） | ubuntu |
      | web | 静态站点 | ubuntu |
      | ios | 未签名 .app（zip） | macOS |
      | windows | 桌面可执行目录 | windows |
      | macos | 桌面 .app | macOS |
      | linux | 桌面 bundle | ubuntu |

      手动触发时在 **Run workflow** 表单里填 `targets`：
      留空或填 `all` 出全部；填 `android` 只出安卓；填 `android,web`
      出两个（逗号分隔）。`build_mode` 选 release/debug。

      - 公共仓库 Actions 免费（含 artifact 存储）
      - 首次构建约 5–10 分钟（含 Flutter SDK 下载缓存）；全平台约 20 分钟
      - iOS/桌面平台目录（`ios/`、`windows/` 等）由 CI 现场用
        `flutter create --project-name ${dartPackageName(projectName)} --platforms=...` 生成——模板只带 android/web，
        设备端用不到其它平台目录
      - iOS 产物为**未签名** .app：真机分发需 Apple 开发者账号签名导出 ipa

      ## 版本组合

      | 组件 | 版本 |
      |---|---|
      | Flutter | $FLUTTER_VERSION |
      | Dart | $DART_VERSION |
      | Gradle | $GRADLE_VERSION |
      | Android Gradle Plugin | $AGP_VERSION |
      | Kotlin | $KOTLIN_VERSION |
      | 包名 | $packageId |
      """
          .trimIndent()
          .replace(
              "@BUILD_SECTIONS@",
              if (cloudSection.isEmpty()) localSection else "$localSection\n$cloudSection",
          ) + "\n"
}
