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
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class R2RuntimeTest {

  @TempDir Path temp;

  private File libDir;
  private File home;
  private File launcher;
  private File plugin;
  private File archive;
  private R2Runtime runtime;

  @BeforeEach
  void setUp() throws IOException {
    libDir = Files.createDirectory(temp.resolve("lib")).toFile();
    home = Files.createDirectory(temp.resolve("home")).toFile();
    launcher = new File(libDir, "r2.so");
    plugin = new File(libDir, "r2ghidra.so");
    archive = new File(libDir, "r2sleigh.so");
    runtime = R2Runtime.at(libDir, home);
  }

  @Test
  void environmentKeepsTheEngineInsideItsOwnDirectory() {
    Map<String, String> env = runtime.environment();
    assertEquals(libDir.getAbsolutePath(), env.get("LD_LIBRARY_PATH"));
    assertEquals(home.getAbsolutePath(), env.get("R2_PREFIX"));
    assertEquals(new File(home, "plugins").getAbsolutePath(), env.get("R2_LIBR_PLUGINS"));
    assertEquals(new File(home, "sleigh").getAbsolutePath(), env.get("SLEIGHHOME"));
    assertEquals(home.getAbsolutePath(), env.get("HOME"));
    assertEquals(5, env.size());
  }

  @Test
  void engineNeedsANonEmptyLauncher() throws IOException {
    assertFalse(runtime.hasEngine());
    Files.write(launcher.toPath(), new byte[] {1});
    launcher.setExecutable(true);
    assertTrue(runtime.hasEngine());
    Files.write(launcher.toPath(), new byte[0]);
    assertFalse(runtime.hasEngine(), "空文件不算可用的启动器");
  }

  @Test
  void installExtractsTheSpecsOnceAndThenWorksOnlyFromTheMarker() throws Exception {
    writeArchive(archive, "AARCH64.sla", "AARCH64.cspec", "x86.ldefs", "sub/x86-64.sla");
    assertFalse(runtime.hasDecompiler());

    runtime.install();

    assertEquals("AARCH64.sla", read(new File(home, "sleigh/AARCH64.sla")));
    assertEquals("sub/x86-64.sla", read(new File(home, "sleigh/sub/x86-64.sla")));
    assertTrue(new File(home, R2Runtime.MARKER).isFile());

    // 已解压过就不再碰规格包：删掉它也不会重新解压。
    assertTrue(archive.delete());
    runtime.install();
    assertTrue(new File(home, "sleigh/AARCH64.sla").isFile());
  }

  @Test
  void missingOrBrokenArchiveLeavesTheDecompilerUnavailableUntilItIsFixed() throws Exception {
    assertThrows(IOException.class, () -> runtime.install(), "规格包不存在");
    assertFalse(runtime.hasDecompiler());

    Files.write(archive.toPath(), "not a zip".getBytes(StandardCharsets.UTF_8));
    assertThrows(IOException.class, () -> runtime.install(), "规格包不是 zip");
    assertFalse(new File(home, R2Runtime.MARKER).isFile(), "失败后不能留下「已安装」标记");

    writeArchive(archive, "AARCH64.sla");
    runtime.install();
    assertTrue(new File(home, R2Runtime.MARKER).isFile());
  }

  @Test
  void installPointsThePluginLinkAtTheBundledLibraryAndFollowsItWhenItMoves()
      throws Exception {
    Path probe = temp.resolve("probe");
    try {
      Files.createSymbolicLink(probe, home.toPath());
      Files.delete(probe);
    } catch (IOException | UnsupportedOperationException e) {
      Assumptions.assumeTrue(false, "this host cannot create symbolic links");
    }
    writeArchive(archive, "AARCH64.sla");
    Path link = new File(home, "plugins/core_ghidra.so").toPath();
    Files.write(plugin.toPath(), new byte[] {1});
    plugin.setExecutable(true);

    runtime.install();
    assertTrue(Files.isSymbolicLink(link));
    assertEquals(plugin.toPath().toAbsolutePath(), Files.readSymbolicLink(link));
    assertTrue(runtime.hasDecompiler());

    // 应用升级后 nativeLibraryDir 会换路径：同一个 home 目录要改指新的插件库。
    File newLibDir = Files.createDirectory(temp.resolve("lib-new")).toFile();
    File newPlugin = new File(newLibDir, "r2ghidra.so");
    Files.write(newPlugin.toPath(), new byte[] {2});
    newPlugin.setExecutable(true);

    R2Runtime.at(newLibDir, home).install();
    assertEquals(newPlugin.toPath().toAbsolutePath(), Files.readSymbolicLink(link));
    assertTrue(R2Runtime.at(newLibDir, home).hasDecompiler());
  }

  @Test
  void installWithoutABundledPluginCreatesNoLink() throws Exception {
    writeArchive(archive, "AARCH64.sla");
    runtime.install();
    assertFalse(Files.exists(new File(home, "plugins/core_ghidra.so").toPath()),
        "没带插件的安装包没有可链接的东西");
  }

  @Test
  void installRejectsArchiveEntriesThatEscapeTheSleighDirectory() throws Exception {
    writeArchive(archive, "../evil", "AARCH64.sla");
    assertThrows(IOException.class, () -> runtime.install());
    assertFalse(temp.resolve("evil").toFile().exists());
    assertFalse(new File(home, R2Runtime.MARKER).isFile(), "失败后不能留下「已安装」标记");
  }

  private static void writeArchive(File file, String... names) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      for (String name : names) {
        zip.putNextEntry(new ZipEntry(name));
        zip.write(name.getBytes(StandardCharsets.UTF_8));
        zip.closeEntry();
      }
    }
    Files.write(file.toPath(), bytes.toByteArray());
  }

  private static String read(File file) throws IOException {
    return new String(Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
  }
}
