package com.tom.rv2ide.services.builder;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import com.tom.rv2ide.services.builder.SlimBuildReport.InstallDecision;
import com.tom.rv2ide.utils.FakeApk;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.Arrays;
import java.util.Collections;
import java.util.Properties;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class SlimBuildReportTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void missingReportIsNull() {
    assertNull(SlimBuildReport.parse(new File(temp.getRoot(), "nope.properties"), "req"));
  }

  @Test
  public void reportOfAnotherRequestIsRejected() throws IOException {
    File apkDir = apkDir();
    write(apkDir, "app-debug.apk", FakeApk.withSigningBlock());
    File report = report("older-request", apkDir);
    assertNull(SlimBuildReport.parse(report, "req"));
  }

  @Test
  public void reportWithoutApksIsNull() throws IOException {
    File report = report("req", apkDir());
    assertNull(SlimBuildReport.parse(report, "req"));
  }

  @Test
  public void singleSignedApkIsInstallable() throws IOException {
    File apkDir = apkDir();
    File apk = write(apkDir, "app-debug.apk", FakeApk.withSigningBlock());
    write(apkDir, "output-metadata.json", FakeApk.metadata("File", FakeApk.element("SINGLE", "app-debug.apk")));

    SlimBuildReport report = SlimBuildReport.parse(report("req", apkDir), "req");

    assertEquals(":app", report.getModule());
    assertEquals("debug", report.getVariant());
    assertEquals("shrink", report.getMode());
    assertEquals(1, report.getApks().size());
    assertEquals(apk, report.getApks().get(0).getFile());
    assertEquals(apk.length(), report.getApks().get(0).getSizeBytes());

    InstallDecision decision = report.installDecision(Collections.singletonList("arm64-v8a"));
    assertTrue(decision instanceof InstallDecision.Install);
    assertEquals(apk, ((InstallDecision.Install) decision).getApk().getFile());
  }

  @Test
  public void unsignedApkIsNotInstallable() throws IOException {
    File apkDir = apkDir();
    write(apkDir, "app-release-unsigned.apk", FakeApk.unsigned("classes.dex"));
    write(
        apkDir,
        "output-metadata.json",
        FakeApk.metadata("File", FakeApk.element("SINGLE", "app-release-unsigned.apk")));

    SlimBuildReport report = SlimBuildReport.parse(report("req", apkDir), "req");

    assertEquals(
        InstallDecision.Blocked.UNSIGNED,
        report.installDecision(Collections.singletonList("arm64-v8a")));
  }

  @Test
  public void abiSplitsPickTheApkMatchingTheDevice() throws IOException {
    File apkDir = apkDir();
    write(apkDir, "app-arm64-v8a-debug.apk", FakeApk.withSigningBlock());
    write(apkDir, "app-x86_64-debug.apk", FakeApk.withSigningBlock());
    write(
        apkDir,
        "output-metadata.json",
        FakeApk.metadata(
            "File",
            FakeApk.element("ONE_OF_MANY", "app-x86_64-debug.apk", "x86_64"),
            FakeApk.element("ONE_OF_MANY", "app-arm64-v8a-debug.apk", "arm64-v8a")));

    SlimBuildReport report = SlimBuildReport.parse(report("req", apkDir), "req");

    assertEquals(2, report.getApks().size());
    assertEquals(Collections.singletonList("arm64-v8a"), report.getApks().get(1).getAbis());

    InstallDecision decision = report.installDecision(Arrays.asList("arm64-v8a", "armeabi-v7a"));
    assertTrue(decision instanceof InstallDecision.Install);
    assertEquals(
        "app-arm64-v8a-debug.apk",
        ((InstallDecision.Install) decision).getApk().getFile().getName());

    assertEquals(
        InstallDecision.Blocked.NO_MATCHING_ABI,
        report.installDecision(Collections.singletonList("x86")));
  }

  @Test
  public void perAbiSubdirectoriesAreListed() throws IOException {
    // 旧版 AGP 的 ABI 分包：每个 APK 连同自己的 metadata 放在以 ABI 命名的子目录里。
    File apkDir = apkDir();
    File arm64 = new File(apkDir, "arm64-v8a");
    File x64 = new File(apkDir, "x86_64");
    assertTrue(arm64.mkdirs());
    assertTrue(x64.mkdirs());
    File arm64Apk = write(arm64, "app-arm64-v8a-debug.apk", FakeApk.withSigningBlock());
    write(x64, "app-x86_64-debug.apk", FakeApk.withSigningBlock());
    write(
        arm64,
        "output-metadata.json",
        FakeApk.metadata("File", FakeApk.element("SINGLE", "app-arm64-v8a-debug.apk", "arm64-v8a")));
    write(
        x64,
        "output-metadata.json",
        FakeApk.metadata("File", FakeApk.element("SINGLE", "app-x86_64-debug.apk", "x86_64")));

    SlimBuildReport report = SlimBuildReport.parse(report("req", apkDir), "req");

    assertEquals(2, report.getApks().size());
    InstallDecision decision = report.installDecision(Collections.singletonList("arm64-v8a"));
    assertTrue(decision instanceof InstallDecision.Install);
    assertEquals(arm64Apk, ((InstallDecision.Install) decision).getApk().getFile());
  }

  @Test
  public void splitApkSetIsNeverInstallable() throws IOException {
    File apkDir = apkDir();
    write(apkDir, "base-master.apk", FakeApk.withSigningBlock());
    write(apkDir, "base-arm64_v8a.apk", FakeApk.withSigningBlock());
    write(
        apkDir,
        "output-metadata.json",
        FakeApk.metadata("File", FakeApk.element("MULTI", "base-master.apk"), FakeApk.element("MULTI", "base-arm64_v8a.apk")));

    SlimBuildReport report = SlimBuildReport.parse(report("req", apkDir), "req");

    assertTrue(report.getApks().get(0).getPartOfSplitSet());
    assertEquals(
        InstallDecision.Blocked.SPLIT_SET,
        report.installDecision(Collections.singletonList("arm64-v8a")));
  }

  @Test
  public void fallsBackToApkFilesWhenMetadataIsMissing() throws IOException {
    File apkDir = apkDir();
    write(apkDir, "a.apk", FakeApk.withSigningBlock());
    write(apkDir, "b.apk", FakeApk.withSigningBlock());
    write(apkDir, "output-metadata.json", "not json".getBytes(StandardCharsets.UTF_8));

    SlimBuildReport report = SlimBuildReport.parse(report("req", apkDir), "req");

    assertEquals(2, report.getApks().size());
    // 没有 ABI 信息，两个包都算候选：说不清装哪个，拒绝而不是乱装。
    assertEquals(
        InstallDecision.Blocked.MULTIPLE_MATCH,
        report.installDecision(Collections.singletonList("arm64-v8a")));
  }

  @Test
  public void mappingAndNoticeAreOptional() throws IOException {
    File apkDir = apkDir();
    write(apkDir, "app-debug.apk", FakeApk.withSigningBlock());
    File mapping = write(apkDir.getParentFile(), "mapping.txt", new byte[] {'a'});

    // 与 init script 一样用 Properties.store 写：Windows 路径里的反斜杠必须被转义。
    Properties extras = new Properties();
    extras.setProperty("request", "req");
    extras.setProperty("module", ":app");
    extras.setProperty("variant", "release");
    extras.setProperty("mode", "obfuscate");
    extras.setProperty("apkDir", apkDir.getAbsolutePath());
    extras.setProperty("mapping", mapping.getAbsolutePath());
    extras.setProperty("notice", "dontobfuscate");
    File withExtras = temp.newFile("extras.properties");
    try (FileOutputStream out = new FileOutputStream(withExtras)) {
      extras.store(out, null);
    }
    SlimBuildReport report = SlimBuildReport.parse(withExtras, "req");
    assertEquals(mapping, report.getMappingFile());
    assertEquals(SlimBuildReport.NOTICE_DONTOBFUSCATE, report.getNotice());

    Properties plainProps = new Properties();
    plainProps.setProperty("request", "req");
    plainProps.setProperty("apkDir", apkDir.getAbsolutePath());
    File plainFile = temp.newFile("plain.properties");
    try (FileOutputStream out = new FileOutputStream(plainFile)) {
      plainProps.store(out, null);
    }
    SlimBuildReport plain = SlimBuildReport.parse(plainFile, "req");
    assertNull(plain.getMappingFile());
    assertNull(plain.getNotice());
  }

  private File apkDir() throws IOException {
    return temp.newFolder("apk");
  }

  private File report(String requestId, File apkDir) throws IOException {
    Properties props = new Properties();
    props.setProperty("request", requestId);
    props.setProperty("module", ":app");
    props.setProperty("variant", "debug");
    props.setProperty("mode", "shrink");
    props.setProperty("apkDir", apkDir.getAbsolutePath());
    File report = temp.newFile("report.properties");
    try (FileOutputStream out = new FileOutputStream(report)) {
      props.store(out, null);
    }
    return report;
  }

  private static File write(File dir, String name, byte[] content) throws IOException {
    File file = new File(dir, name);
    Files.write(file.toPath(), content);
    return file;
  }

  private static void write(File dir, String name, String content) throws IOException {
    write(dir, name, content.getBytes(StandardCharsets.UTF_8));
  }
}
