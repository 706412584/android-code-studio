/*
 *  This file is part of AndroidCodeStudio.
 *
 *  This program is free software: you can redistribute it and/or modify
 *  it under the terms of GNU General Public License as published by
 *  the Free Software Foundation.
 */
package com.tom.rv2ide.artificial.agent.tool;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * 跨平台工程识别与产物定位。
 *
 * <p>Flutter 的 Gradle 根在 android/ 子目录、产物在工程根 build/（buildDirectory
 * 重定向）；RN 扁平化布局 Gradle 根即工程根。两条入口（手动 QuickRun 与 AI
 * gradle_build）必须用同一套识别，否则一个能构建、一个找不到产物。
 */
public class CrossPlatformBuildTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private File mkdirs(File dir) throws IOException {
    assertTrue("应能创建目录 " + dir, dir.isDirectory() || dir.mkdirs());
    return dir;
  }

  private void touch(File file, String content) throws IOException {
    mkdirs(file.getParentFile());
    Files.write(file.toPath(), content.getBytes(StandardCharsets.UTF_8));
  }

  private void touchEmpty(File file) throws IOException {
    touch(file, "");
  }

  @Test
  public void flutterProject_resolvesGradleRootToAndroidDir() throws IOException {
    File root = tmp.newFolder("flutter-app");
    touch(root.toPath().resolve("pubspec.yaml").toFile(), "name: demo");
    touchEmpty(new File(root, "android/settings.gradle.kts"));
    touchEmpty(new File(root, "android/gradlew"));
    touchEmpty(new File(root, "android/app/build.gradle.kts"));

    com.tom.rv2ide.tooling.api.CrossPlatformProject project =
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(root);
    assertEquals(com.tom.rv2ide.tooling.api.CrossPlatformProject.Kind.FLUTTER, project.getKind());
    assertEquals(new File(root, "android"), project.getGradleRoot());
    assertEquals(root, project.getRoot());
  }

  @Test
  public void reactNativeFlatLayout_gradleRootIsProjectRoot() throws IOException {
    File root = tmp.newFolder("rn-app");
    touch(root.toPath().resolve("package.json").toFile(),
        "{\"dependencies\":{\"react-native\":\"0.81.4\"}}");
    touchEmpty(new File(root, "settings.gradle"));
    touchEmpty(new File(root, "gradlew"));

    com.tom.rv2ide.tooling.api.CrossPlatformProject project =
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(root);
    assertEquals(
        com.tom.rv2ide.tooling.api.CrossPlatformProject.Kind.REACT_NATIVE, project.getKind());
    assertEquals(root, project.getGradleRoot());
  }

  @Test
  public void reactNativeNestedAndroidDir_gradleRootMovesWhenRootHasNoSettings()
      throws IOException {
    File root = tmp.newFolder("rn-nested");
    touch(root.toPath().resolve("package.json").toFile(),
        "{\"dependencies\":{\"react-native\":\"0.81.4\"}}");
    touchEmpty(new File(root, "android/settings.gradle"));
    touchEmpty(new File(root, "android/gradlew"));

    com.tom.rv2ide.tooling.api.CrossPlatformProject project =
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(root);
    assertEquals(new File(root, "android"), project.getGradleRoot());
  }

  @Test
  public void plainAndroidProject_staysAtRoot() throws IOException {
    File root = tmp.newFolder("native-app");
    touchEmpty(new File(root, "settings.gradle"));
    touchEmpty(new File(root, "gradlew"));
    touchEmpty(new File(root, "app/build.gradle"));

    com.tom.rv2ide.tooling.api.CrossPlatformProject project =
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(root);
    assertEquals(com.tom.rv2ide.tooling.api.CrossPlatformProject.Kind.ANDROID, project.getKind());
    assertEquals(root, project.getGradleRoot());
    assertFalse(project.missingDependencies());
  }

  @Test
  public void missingDependencies_flutterNeedsPubGet_reactNativeNeedsNpmInstall()
      throws IOException {
    File flutter = tmp.newFolder("f2");
    touchEmpty(new File(flutter, "pubspec.yaml"));
    touchEmpty(new File(flutter, "android/settings.gradle.kts"));
    assertTrue(
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(flutter).missingDependencies());

    // 跑过 pub get 后（.dart_tool/package_config.json 出现）不再算缺依赖。
    touchEmpty(new File(flutter, ".dart_tool/package_config.json"));
    assertFalse(
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(flutter).missingDependencies());

    File rn = tmp.newFolder("r2");
    touch(rn.toPath().resolve("package.json").toFile(),
        "{\"dependencies\":{\"react-native\":\"0.81.4\"}}");
    touchEmpty(new File(rn, "settings.gradle"));
    assertTrue(
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(rn).missingDependencies());
    touchEmpty(new File(rn, "node_modules/react-native/package.json"));
    touchEmpty(new File(rn, "node_modules/@react-native/gradle-plugin/build.gradle.kts"));
    assertFalse(
        com.tom.rv2ide.tooling.api.CrossPlatformProject.resolve(rn).missingDependencies());
  }

  @Test
  public void apkLocator_findsFlutterApkUnderProjectRootBuild() throws IOException {
    // Flutter 的 build/ 在工程根（不是 android/build/）：android/build.gradle.kts 里
    // rootProject.layout.buildDirectory.value(../../build)。扫错层级会找不到产物。
    File root = tmp.newFolder("flutter-apk");
    touchEmpty(new File(root, "pubspec.yaml"));
    touchEmpty(new File(root, "android/settings.gradle.kts"));
    File apk = new File(root, "build/app/outputs/flutter-apk/app-debug.apk");
    touch(apk, "PK\u0003\u0004flutter");
    assertTrue(apk.setLastModified(System.currentTimeMillis() + 60_000));

    String found = GradleBuildTool.ApkLocator.findApkPath(root.getAbsolutePath());
    assertEquals(apk.getAbsolutePath(), found);
  }

  @Test
  public void apkLocator_skipsFlutterIntermediateDirectory() throws IOException {
    // build/ 根层还有中间目录（如 build/intermediates）；扫描只在 build/outputs/apk
    // 下找 .apk，不会把中间产物当安装包。
    File root = tmp.newFolder("flutter-mid");
    touchEmpty(new File(root, "pubspec.yaml"));
    touchEmpty(new File(root, "android/settings.gradle.kts"));
    File stale = new File(root, "build/intermediates/flutter/debug/stale.apk");
    touch(stale, "PK");
    assertTrue(stale.setLastModified(System.currentTimeMillis() + 120_000));

    assertNull(GradleBuildTool.ApkLocator.findApkPath(root.getAbsolutePath()));
  }

  @Test
  public void isFlutterProject_stillDetectsLegacyLayout() throws IOException {
    File root = tmp.newFolder("f3");
    touchEmpty(new File(root, "pubspec.yaml"));
    touchEmpty(new File(root, "android/gradlew"));
    assertTrue(GradleBuildTool.isFlutterProject(root.getAbsolutePath()));
  }

  @Test
  public void isCrossPlatformProject_matchesResolver() throws IOException {
    File flutter = tmp.newFolder("f4");
    touchEmpty(new File(flutter, "pubspec.yaml"));
    touchEmpty(new File(flutter, "android/settings.gradle.kts"));
    assertTrue(GradleBuildTool.isCrossPlatformProject(flutter.getAbsolutePath()));

    File androidOnly = tmp.newFolder("n2");
    touchEmpty(new File(androidOnly, "settings.gradle"));
    assertFalse(GradleBuildTool.isCrossPlatformProject(androidOnly.getAbsolutePath()));
  }
}
