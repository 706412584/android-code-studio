/*
 * This file is part of AndroidCodeStudio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent.tool;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

/**
 * Flutter 工程判据：根目录有 pubspec.yaml（Dart 包根）且 android/ 下有 gradlew
 * （Flutter 工具链的固定布局）。
 *
 * <p>判错的后果：非 Flutter 工程被建议走 shell（绕过 Tooling API），或 Flutter
 * 工程拿到「尚未建立构建连接」的通用错误、模型据此反复重试。
 */
public class GradleBuildToolFlutterTest {

  @Rule public TemporaryFolder tmp = new TemporaryFolder();

  private static void write(File dir, String name) throws Exception {
    File file = new File(dir, name);
    assertTrue("应能创建父目录 " + file.getParentFile(), file.getParentFile().isDirectory()
        || file.getParentFile().mkdirs());
    assertTrue(file.createNewFile());
  }

  @Test
  public void flutterLayoutIsDetected() throws Exception {
    File root = tmp.newFolder("flutterApp");
    write(root, "pubspec.yaml");
    write(root, "android/gradlew");

    assertTrue(GradleBuildTool.isFlutterProject(root.getAbsolutePath()));
  }

  @Test
  public void plainDartPackageIsNotAFlutterProject() throws Exception {
    // 只有 pubspec.yaml（纯 Dart 包）：没有 android/ 构建链。
    File root = tmp.newFolder("dartPkg");
    write(root, "pubspec.yaml");

    assertFalse(GradleBuildTool.isFlutterProject(root.getAbsolutePath()));
  }

  @Test
  public void androidProjectWithoutPubspecIsNotAFlutterProject() throws Exception {
    // React Native 等：有 android/gradlew 但没有 pubspec.yaml（RN 的是 package.json）。
    File root = tmp.newFolder("rnApp");
    write(root, "android/gradlew");

    assertFalse(GradleBuildTool.isFlutterProject(root.getAbsolutePath()));
  }

  @Test
  public void missingDirectoryIsNotAFlutterProject() {
    assertFalse(GradleBuildTool.isFlutterProject(new File(tmp.getRoot(), "absent").getAbsolutePath()));
  }
}
