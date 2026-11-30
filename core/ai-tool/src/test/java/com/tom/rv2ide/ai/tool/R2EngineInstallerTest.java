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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 引擎组件包的校验、解压与并发：装好的目录才算数，装不上时什么都不留下。
 *
 * <p>组件包是现拼的小 zip：内容是不是真的 ELF 不重要，安装器只认文件名与 sha256。
 */
class R2EngineInstallerTest {

  private static final String ENGINE = "engine-" + R2Runtime.VERSION;
  private static final String STAGING = ENGINE + ".staging";

  @TempDir Path temp;
  private Path home;
  private File zip;

  @BeforeEach
  void setUp() throws IOException {
    home = temp.resolve("radare2");
    Map<String, byte[]> entries = new LinkedHashMap<>();
    entries.put("r2.so", "launcher".getBytes(StandardCharsets.UTF_8));
    entries.put("libr_core.so", "engine".getBytes(StandardCharsets.UTF_8));
    entries.put("r2ghidra.so", "plugin".getBytes(StandardCharsets.UTF_8));
    entries.put("r2sleigh.so", sleighArchive());
    entries.put("NOTICE", "licenses".getBytes(StandardCharsets.UTF_8));
    zip = packageOf(entries);
  }

  @Test
  void installsThePackageIntoItsOwnDirectoryAndCleansUpAfterItself() throws Exception {
    R2EngineInstaller installer = installerFor(zip);

    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());

    assertTrue(installer.isInstalled());
    assertEquals("", installer.failure());
    Path engine = home.resolve(ENGINE);
    assertArrayEquals("launcher".getBytes(StandardCharsets.UTF_8), Files.readAllBytes(engine.resolve("r2.so")));
    assertArrayEquals(sleighArchive(), Files.readAllBytes(engine.resolve("r2sleigh.so")));
    assertTrue(Files.isExecutable(engine.resolve("r2.so")), "the launcher must be executable");
    assertTrue(
        Files.isRegularFile(home.resolve("sleigh/AARCH64.sla")),
        "the specs are unpacked next to the engine");
    assertFalse(Files.exists(home.resolve(STAGING)), "the staging directory is gone");
    assertFalse(zip.exists(), "the downloaded package is removed");
  }

  @Test
  void linksTheDecompilerPluginThatShippedInThePackage() throws Exception {
    Assumptions.assumeTrue(canCreateSymbolicLinks(temp), "this host cannot create symbolic links");
    R2EngineInstaller installer = installerFor(zip);

    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());

    Path link = home.resolve(R2Runtime.PLUGIN_LINK);
    assertTrue(Files.isSymbolicLink(link));
    assertEquals(home.resolve(ENGINE).resolve("r2ghidra.so"), Files.readSymbolicLink(link));
    assertTrue(R2Runtime.at(installer.engineDir(), home.toFile()).hasDecompiler());
  }

  @Test
  void anAlreadyInstalledEngineIsNotDownloadedAgain() throws Exception {
    R2EngineInstaller installer = installerFor(zip);
    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());
    R2EngineInstaller.PackageSource mustNotBeUsed = (progress, cancelled) -> {
      throw new IOException("the engine is already installed");
    };

    assertTrue(installer.ensure(mustNotBeUsed, null, null));

    assertEquals("", installer.failure());
  }

  @Test
  void anEngineWhosePluginCannotBeLinkedIsStillInstalled() throws Exception {
    // 在插件链接的位置放一个非空目录：R2Runtime 删不掉它，也就建不了链接。
    Path occupied = home.resolve("plugins/core_ghidra.so");
    Files.createDirectories(occupied);
    Files.write(occupied.resolve("occupied"), "x".getBytes(StandardCharsets.UTF_8));
    R2EngineInstaller installer = installerFor(zip);

    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());

    assertTrue(installer.isInstalled(), "r2 itself works without the decompiler plugin");
    assertFalse(
        R2Runtime.at(installer.engineDir(), home.toFile()).hasDecompiler(),
        "decompiling is reported as unavailable rather than the whole engine missing");
  }

  @Test
  void aPackageWhoseHashDoesNotMatchIsRejectedWithoutTouchingTheEngineDirectory() {
    R2EngineInstaller installer = new R2EngineInstaller(home.toFile(), "0".repeat(64));

    assertFalse(installer.ensure((progress, cancelled) -> zip, null, null));

    assertTrue(installer.failure().contains("sha256"), installer.failure());
    assertFalse(installer.isInstalled());
    assertFalse(Files.exists(home.resolve(ENGINE)), "nothing is left that could be run by mistake");
    assertFalse(Files.exists(home.resolve(STAGING)));
  }

  @Test
  void aPackageWithoutALauncherIsNotActivated() throws Exception {
    File noLauncher = packageOf(Map.of("libr_core.so", "engine".getBytes(StandardCharsets.UTF_8)));
    R2EngineInstaller installer = installerFor(noLauncher);

    assertFalse(installer.ensure((progress, cancelled) -> noLauncher, null, null));

    assertTrue(installer.failure().contains(R2Runtime.LAUNCHER), installer.failure());
    assertFalse(Files.exists(home.resolve(ENGINE)));
    assertFalse(Files.exists(home.resolve(STAGING)));
  }

  @Test
  void entriesThatEscapeTheEngineDirectoryAreRejected() throws Exception {
    File evil = packageOf(Map.of("../evil", "x".getBytes(StandardCharsets.UTF_8)));
    R2EngineInstaller installer = installerFor(evil);

    assertFalse(installer.ensure((progress, cancelled) -> evil, null, null));

    assertFalse(Files.exists(temp.resolve("evil")));
    assertFalse(Files.exists(home.resolve(ENGINE)));
  }

  @Test
  void anIncompleteEngineDirectoryIsReplaced() throws Exception {
    Files.createDirectories(home.resolve(ENGINE));
    Files.write(home.resolve(ENGINE).resolve("leftover"), "half a file".getBytes(StandardCharsets.UTF_8));
    R2EngineInstaller installer = installerFor(zip);

    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());

    assertFalse(Files.exists(home.resolve(ENGINE).resolve("leftover")));
    assertTrue(Files.isRegularFile(home.resolve(ENGINE).resolve("r2.so")));
  }

  @Test
  void engineDirectoriesOfOtherVersionsAreRemovedAfterAnUpgrade() throws Exception {
    Path old = home.resolve("engine-0.0.1");
    Files.createDirectories(old);
    Files.write(old.resolve("r2.so"), "outdated".getBytes(StandardCharsets.UTF_8));
    R2EngineInstaller installer = installerFor(zip);

    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());

    assertFalse(Files.exists(old));
    assertTrue(Files.exists(home.resolve(ENGINE)));
  }

  @Test
  void aFailedDownloadIsReportedAndCanSimplyBeRetried() throws Exception {
    AtomicInteger attempts = new AtomicInteger();
    R2EngineInstaller.PackageSource failing = (progress, cancelled) -> {
      attempts.incrementAndGet();
      throw new IOException("HTTP 404");
    };
    R2EngineInstaller installer = installerFor(zip);

    assertFalse(installer.ensure(failing, null, null));
    assertEquals("HTTP 404", installer.failure());
    assertFalse(installer.isInstalled());

    assertTrue(installer.ensure((progress, cancelled) -> zip, null, null), installer.failure());
    assertEquals("", installer.failure());
    assertEquals(1, attempts.get());
  }

  @Test
  void concurrentCallersShareOneDownload() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    AtomicInteger fetches = new AtomicInteger();
    R2EngineInstaller installer = installerFor(zip);
    R2EngineInstaller.PackageSource slow = (progress, cancelled) -> {
      fetches.incrementAndGet();
      entered.countDown();
      sleep(600);
      return zip;
    };
    boolean[] results = new boolean[3];
    Thread[] callers = new Thread[3];
    for (int i = 0; i < callers.length; i++) {
      final int index = i;
      callers[i] = new Thread(() -> results[index] = installer.ensure(slow, null, null));
    }
    for (Thread caller : callers) {
      caller.start();
    }
    assertTrue(entered.await(5, TimeUnit.SECONDS));
    for (Thread caller : callers) {
      caller.join(TimeUnit.SECONDS.toMillis(10));
    }

    for (boolean result : results) {
      assertTrue(result, installer.failure());
    }
    assertEquals(1, fetches.get());
  }

  @Test
  void aCallerThatIsCancelledWhileWaitingForAnotherInstallerGivesUpWithoutDownloading()
      throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    AtomicInteger fetches = new AtomicInteger();
    R2EngineInstaller installer = installerFor(zip);
    R2EngineInstaller.PackageSource slow = (progress, cancelled) -> {
      fetches.incrementAndGet();
      entered.countDown();
      sleep(600);
      return zip;
    };
    AtomicBoolean firstResult = new AtomicBoolean();
    Thread first = new Thread(() -> firstResult.set(installer.ensure(slow, null, null)));
    first.start();
    assertTrue(entered.await(5, TimeUnit.SECONDS));

    long started = System.nanoTime();
    boolean second = installer.ensure(slow, null, () -> true);

    assertFalse(second);
    assertTrue(installer.failure().contains("取消"), installer.failure());
    assertTrue(
        System.nanoTime() - started < TimeUnit.MILLISECONDS.toNanos(500),
        "giving up must not wait for the other installer to finish");
    first.join(TimeUnit.SECONDS.toMillis(10));
    assertTrue(firstResult.get(), installer.failure());
    assertEquals(1, fetches.get());
  }

  @Test
  void progressIsPassedThrough() throws Exception {
    List<String> stages = new ArrayList<>();
    R2EngineInstaller installer = installerFor(zip);

    assertTrue(installer.ensure(
        (progress, cancelled) -> {
          progress.accept("下载 100%");
          return zip;
        },
        stages::add,
        null));

    assertEquals(List.of("下载 100%", "正在解压引擎"), stages);
  }

  private R2EngineInstaller installerFor(File file) throws IOException {
    return new R2EngineInstaller(home.toFile(), sha256(file));
  }

  /** 让「正在下载」持续一会儿，好让并发与取消的用例有时间插进来。 */
  private static void sleep(long millis) {
    try {
      Thread.sleep(millis);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  private File packageOf(Map<String, byte[]> entries) throws IOException {
    File file = Files.createTempFile(temp, "acs-r2", ".zip").toFile();
    try (ZipOutputStream out = new ZipOutputStream(new FileOutputStream(file))) {
      for (Map.Entry<String, byte[]> entry : entries.entrySet()) {
        out.putNextEntry(new ZipEntry(entry.getKey()));
        out.write(entry.getValue());
        out.closeEntry();
      }
    }
    return file;
  }

  private static byte[] sleighArchive() throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream out = new ZipOutputStream(bytes)) {
      out.putNextEntry(new ZipEntry("AARCH64.sla"));
      out.write("spec".getBytes(StandardCharsets.UTF_8));
      out.closeEntry();
    }
    return bytes.toByteArray();
  }

  private static String sha256(File file) throws IOException {
    try (InputStream in = new FileInputStream(file)) {
      byte[] hash = MessageDigest.getInstance("SHA-256").digest(in.readAllBytes());
      StringBuilder hex = new StringBuilder(64);
      for (byte b : hash) {
        hex.append(String.format("%02x", b));
      }
      return hex.toString();
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IOException(e);
    }
  }

  private static boolean canCreateSymbolicLinks(Path dir) {
    try {
      Files.createSymbolicLink(dir.resolve("probe"), dir);
      Files.delete(dir.resolve("probe"));
      return true;
    } catch (IOException | UnsupportedOperationException e) {
      return false;
    }
  }
}
