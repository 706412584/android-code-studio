/*
 * This file is part of AndroidCodeStudio.
 *
 * AndroidCodeStudio is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidCodeStudio is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.templates.android.flutter;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

/**
 * 字符串级断言：Flutter 模板生成的文本里必须出现（或不出现）哪些关键内容。
 *
 * <p>这里只做「长什么样」的校验；「工程结构齐备」由
 * {@code FlutterProjectGenTest} 断言。
 */
public class FlutterSourcesTest {

  private static final String PKG = "com.example.fluttertest";
  private static final String PROJECT = "fluttertest";

  // ------------------------------------------------------------------ 版本

  @Test
  public void versionMatrix_matchesFlutterCreateOutput() {
    // 构建版本来自 SDK 3.51 的 gradle_utils.dart 默认值（templateDefault*）。
    // 旧组合 9.3.1/9.1.0 会被 3.51 的 Gradle 插件拒绝（最低 AGP 9.1.1、
    // 最低 Gradle 9.5.0），升级 Flutter 时全套一起换。
    assertEquals("3.47.7", FlutterSources.FLUTTER_VERSION);
    assertEquals("3.13.5", FlutterSources.DART_VERSION);
    assertEquals("9.5.0", FlutterSources.GRADLE_VERSION);
    assertEquals("9.3.1", FlutterSources.AGP_VERSION);
    assertEquals("2.4.20", FlutterSources.KOTLIN_VERSION);
  }

  // ------------------------------------------------------------------ settings.gradle.kts

  @Test
  public void settingsGradle_requiresFlutterSdk() {
    // flutter.sdk 的 require 是 Flutter 工具链的硬约束——也是本模板
    // 设备端不可构建的根本原因（README 说明）。这个结构必须与
    // flutter create 产物一字不差。
    String s = FlutterSources.INSTANCE.androidSettingsGradleKts();
    assertTrue(s.contains("flutter.sdk not set in local.properties"));
    assertTrue(s.contains("includeBuild(\"$flutterSdkPath/packages/flutter_tools/gradle\")"));
    assertTrue(s.contains("id(\"dev.flutter.flutter-plugin-loader\") version \"1.0.0\""));
    assertTrue(s.contains("id(\"com.android.application\") version \"" + FlutterSources.AGP_VERSION + "\""));
    assertTrue(s.contains("id(\"org.jetbrains.kotlin.android\") version \"" + FlutterSources.KOTLIN_VERSION + "\""));
    assertTrue(s.contains("include(\":app\")"));
  }

  // ------------------------------------------------------------------ Gradle 配置

  @Test
  public void gradleProperties_hasFlutterFlags() {
    String p = FlutterSources.INSTANCE.androidGradleProperties();
    assertTrue(p.contains("android.useAndroidX=true"));
    assertTrue(p.contains("android.newDsl=false"));
    assertTrue(p.contains("android.builtInKotlin=false"));
    // 内存调低（云端 runner 7G 内存，官方 8G 堆会 OOM）
    assertTrue(p.contains("-Xmx4G"));
  }

  @Test
  public void gradleWrapper_usesTencentMirror() {
    // 云端 CI 无所谓，但用户若有桌面 Flutter 环境构建，镜像更快
    String w = FlutterSources.INSTANCE.gradleWrapperProperties();
    assertTrue(w.contains("mirrors.aliyun.com/macports/distfiles/gradle/gradle-" + FlutterSources.GRADLE_VERSION + "-all.zip"));
    assertTrue("Flutter 模板默认 all 分发（IDE 需要源码）", w.contains("-all.zip"));
    assertEquals(
        "必须钉住 all 分发的官方哈希（否则会走镜像 .sha256 404 的死路）",
        com.tom.rv2ide.utils.GradleDistributionChecksums.sha256For(
            FlutterSources.GRADLE_VERSION, true),
        firstGroup(w, "distributionSha256Sum=([0-9a-f]{64})"));
  }

  private static String firstGroup(String text, String pattern) {
    java.util.regex.Matcher m = java.util.regex.Pattern.compile(pattern).matcher(text);
    return m.find() ? m.group(1) : null;
  }

  @Test
  public void appBuildGradle_usesFlutterPluginAndPackage() {
    String g = FlutterSources.INSTANCE.appBuildGradleKts(PKG);
    assertTrue(g.contains("id(\"com.android.application\")"));
    assertTrue(g.contains("id(\"dev.flutter.flutter-gradle-plugin\")"));
    assertTrue(g.contains("namespace = \"" + PKG + "\""));
    assertTrue(g.contains("applicationId = \"" + PKG + "\""));
    // 版本全部来自 Flutter 插件（不在模板写死）
    assertTrue(g.contains("compileSdk = flutter.compileSdkVersion"));
    assertTrue(g.contains("minSdk = flutter.minSdkVersion"));
    assertTrue(g.contains("flutter {"));
    assertTrue(g.contains("source = \"../..\""));
  }

  // ------------------------------------------------------------------ Android 壳

  @Test
  public void mainActivity_isMinimalFlutterActivity() {
    String s = FlutterSources.INSTANCE.mainActivityKt(PKG);
    assertTrue(s.contains("package " + PKG));
    assertTrue(s.contains("import io.flutter.embedding.android.FlutterActivity"));
    assertTrue(s.contains("class MainActivity : FlutterActivity()"));
  }

  @Test
  public void appManifest_hasFlutterEmbedding() {
    String m = FlutterSources.INSTANCE.appManifest();
    assertTrue(m.contains("android:label=\"@string/app_name\""));
    assertTrue(m.contains("flutterEmbedding"));
    assertTrue(m.contains("io.flutter.embedding.android.NormalTheme"));
    assertTrue(m.contains("@style/LaunchTheme"));
    assertTrue(m.contains(".MainActivity"));
    // Flutter 的固定配置（不手改）
    assertTrue(m.contains("android:launchMode=\"singleTop\""));
    assertTrue(m.contains("android:taskAffinity=\"\""));
  }

  // ------------------------------------------------------------------ Dart 侧

  @Test
  public void pubspec_hasCorrectNameAndSdk() {
    String p = FlutterSources.INSTANCE.pubspecYaml(PROJECT);
    assertTrue(p.contains("name: " + PROJECT));
    assertTrue(p.contains("sdk: ^" + FlutterSources.DART_VERSION));
    assertTrue(p.contains("flutter_lints: ^6.0.0"));
    assertTrue(p.contains("uses-material-design: true"));
    // cupertino_icons 是 flutter create 默认依赖
    assertTrue(p.contains("cupertino_icons"));
  }

  @Test
  public void mainDart_hasCounterExample() {
    String d = FlutterSources.INSTANCE.mainDart(PROJECT);
    assertTrue(d.contains("void main()"));
    assertTrue(d.contains("runApp(const MyApp())"));
    assertTrue(d.contains("StatefulWidget"));
    assertTrue(d.contains("setState"));
    assertTrue(d.contains("_counter"));
    assertTrue(d.contains(PROJECT));
    // 只依赖 Flutter SDK 自身的 material 包（无任何第三方依赖）
    assertTrue(d.contains("import 'package:flutter/material.dart';"));
    assertFalse("示例不应引入第三方包", d.contains("package:http"));
    assertFalse("示例不应引入第三方包", d.contains("package:provider"));
  }

  @Test
  public void widgetTest_matchesMainDart() {
    String t = FlutterSources.INSTANCE.widgetTest(PROJECT);
    // 测试 import 的包名必须与 pubspec 的 name 一致
    assertTrue(t.contains("package:" + PROJECT + "/main.dart"));
    assertTrue(t.contains("MyApp"));
    assertTrue(t.contains("Icons.add"));
    assertTrue(t.contains("findsOneWidget"));
  }

  // ------------------------------------------------------------------ web

  @Test
  public void webIndex_hasBootstrap() {
    String h = FlutterSources.INSTANCE.webIndexHtml(PROJECT);
    assertTrue(h.contains("flutter_bootstrap.js"));
    assertTrue(h.contains("$FLUTTER_BASE_HREF"));
    assertTrue(h.contains("<title>" + PROJECT + "</title>"));
  }

  @Test
  public void webManifest_isValidPwa() {
    String m = FlutterSources.INSTANCE.webManifestJson(PROJECT);
    assertTrue(m.contains("\"name\": \"" + PROJECT + "\""));
    assertTrue(m.contains("Icon-192.png"));
    assertTrue(m.contains("maskable"));
    assertTrue(m.contains("standalone"));
  }

  @Test
  public void chineseNames_keepDisplaySeparateFromBuildIdentifiers() {
    String directory = "记事本项目";
    String display = "记事本 ' & \" < > \\ $ @ %s %d";
    String dartName = FlutterSources.dartPackageName(directory);
    assertEquals("app", dartName);
    assertTrue(FlutterSources.INSTANCE.pubspecYaml(dartName).contains("name: app"));
    assertTrue(FlutterSources.INSTANCE.widgetTest(dartName).contains("package:app/main.dart"));
    String dart = FlutterSources.INSTANCE.mainDart(display);
    assertTrue(dart.contains("记事本 \\' & \" < > \\\\ \\$"));
    assertFalse(dart.contains(directory));
    String web = FlutterSources.INSTANCE.webIndexHtml(display);
    assertTrue(web.contains("&amp;"));
    assertTrue(web.contains("&lt;"));
    assertFalse(web.contains("< >"));
    com.google.gson.JsonObject manifest = com.google.gson.JsonParser.parseString(
        FlutterSources.INSTANCE.webManifestJson(display)).getAsJsonObject();
    assertEquals(display, manifest.get("name").getAsString());
    assertEquals(display, manifest.get("short_name").getAsString());
    String workflow = FlutterSources.INSTANCE.ciWorkflow(directory);
    assertTrue(workflow.contains("flutter create --project-name app --platforms=ios ."));
    assertTrue(workflow.contains("name: App-android-apk"));
    assertFalse(workflow.contains(directory));
  }

  // ------------------------------------------------------------------ CI 与 README

  @Test
  public void ciWorkflow_buildsApkAndWeb() {
    String w = FlutterSources.INSTANCE.ciWorkflow(PROJECT);
    assertTrue(w.contains("subosito/flutter-action@v2"));
    assertTrue(w.contains("flutter-version: '" + FlutterSources.FLUTTER_VERSION + "'"));
    // 构建模式经 build_mode input 传入，默认 release（targets 改动引入）。
    assertTrue(w.contains("flutter build apk --${{ github.event.inputs.build_mode || 'release' }}"));
    assertTrue(w.contains("flutter build web --${{ github.event.inputs.build_mode || 'release' }}"));
    assertTrue(w.contains("flutter pub get"));
    // artifact 上传
    assertTrue(w.contains("actions/upload-artifact@v4"));
    assertTrue(w.contains("build/app/outputs/flutter-apk/*.apk"));
  }

  @Test
  public void readme_explainsNoDeviceBuild() {
    // 未安装形态：说明当前由云端出包，并指向工具链安装入口
    String r = FlutterSources.INSTANCE.projectReadme(PKG, PROJECT);
    assertTrue(r.contains("GitHub Actions"));
    assertTrue("必须指向工具链安装入口", r.contains("工具链"));
    assertTrue(r.contains("flutter.sdk") || r.contains("Flutter SDK"));
    assertTrue(r.contains("lib/main.dart"));
    assertTrue(r.contains(FlutterSources.FLUTTER_VERSION));
  }

  @Test
  public void readmeForInstalledSdk_documentsTheLocalBuildRecipe() {
    String r = FlutterSources.INSTANCE.projectReadme(PKG, PROJECT, true);
    assertFalse("占位符不应残留", r.contains("@BUILD_SECTIONS@"));
    assertTrue("给出 bash gradlew 配方", r.contains("bash gradlew assembleDebug"));
    assertFalse("不再要求 -P 参数（aapt2 走用户级 gradle.properties）",
        r.contains("-Pandroid.aapt2FromMavenOverride"));
    assertTrue("警告不要用 flutter build apk", r.contains("不要用 `flutter build apk`"));
    assertTrue("列出设备端前置（CMake）", r.contains("CMake"));
    assertTrue("列出设备端前置（NDK）", r.contains("NDK"));
    assertTrue("说明产物在 apk/debug", r.contains("build/app/outputs/apk/debug/"));
    assertFalse("已安装形态不应再说本项目在手机上不构建", r.contains("本项目在手机上不构建"));
  }

  @Test
  public void appBuildGradleAdaptsToArm64DeviceHost() {
    String g = FlutterSources.INSTANCE.appBuildGradleKts(PKG);
    // .kts 里 File 会解析成 Gradle 的 java 扩展——必须显式 import。
    assertTrue(g.contains("import java.io.File"));
    assertTrue(g.contains("val isArm64Host"));
    assertTrue(g.contains("deviceCmake"));
    assertTrue(g.contains("deviceNdk"));
    // 云端（x86-64）保持 Flutter 默认 NDK：设备上找不到 arm64 NDK 时同样回退。
    assertTrue(g.contains("ndkVersion = deviceNdk ?: flutter.ndkVersion"));
    // 实测可用的版本组合（arm64 主机）
    assertTrue(g.contains("\"4.1.2\", \"4.5.1\""));
    assertTrue(g.contains("\"29.0.14033849\", \"31.0.16996043\""));
    // 旧终端会话没有 ANDROID_HOME 时用 HOME 兜底
    assertTrue(g.contains("System.getenv(\"HOME\")"));
  }

  @Test
  public void localPropertiesPointsAtAcsSdkAndFlutter() {
    // 生产上的默认值是 Environment.HOME 下的 android-sdk 与 $PREFIX/opt/flutter；
    // JVM 测试没有 Environment 初始化，显式传路径验证格式。
    java.io.File sdk = new java.io.File("sdk-home");
    java.io.File flutter = new java.io.File("flutter-home");
    String p = FlutterSources.INSTANCE.localProperties(sdk, flutter);
    assertEquals(
        "sdk.dir=" + sdk.getAbsolutePath() + "\nflutter.sdk=" + flutter.getAbsolutePath() + "\n",
        p);
  }

  @Test
  public void readme_documentsDartLsp() {
    // README 必须说明 Dart LSP 需要先装 Dart SDK（设置里下载）
    String r = FlutterSources.INSTANCE.projectReadme(PKG, PROJECT);
    assertTrue(r.contains("Dart LSP"));
    assertTrue(r.contains("设置"));
    assertTrue(r.contains("下载"));
    assertTrue(r.contains("pubspec.yaml"));
  }

  @Test
  public void readme_explainsUnresolvedImportSquiggles() {
    // 方案 A（用户选定）：满屏红波浪线保留 + README 显著说明「预期行为」。
    // 用户实测截图确认过：缺 package_config.json 时 package:flutter 全部未解析，
    // 连锁报错满屏。这段说明是用户理解「不是我的代码坏了」的唯一依据，必须存在。
    String r = FlutterSources.INSTANCE.projectReadme(PKG, PROJECT);
    assertTrue("必须说明波浪线是预期行为", r.contains("预期行为"));
    assertTrue("必须解释根因（package_config.json）", r.contains("package_config.json"));
    assertTrue("必须说明云端构建不受影响", r.contains("云端"));
    // 指向关闭 LSP 的降噪手段
    assertTrue("必须给出降噪手段（关 LSP）", r.contains("关闭 Dart LSP"));
  }

  @Test
  public void metadata_hasStableChannel() {
    String m = FlutterSources.INSTANCE.metadata();
    assertTrue(m.contains("channel: \"stable\""));
    assertTrue(m.contains("project_type: app"));
  }

  @Test
  public void gitignore_coversFlutterArtifacts() {
    String g = FlutterSources.INSTANCE.gitignore();
    assertTrue(g.contains(".dart_tool/"));
    assertTrue(g.contains("build/"));
    assertTrue(g.contains("local.properties"));
    assertTrue(g.contains("*.jks"));

    String a = FlutterSources.INSTANCE.androidGitignore();
    assertTrue(a.contains("gradle-wrapper.jar"));
    assertTrue(a.contains("key.properties"));
  }
}
