package com.tom.rv2ide.utils;

import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import com.android.apksig.ApkSigner;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.security.KeyStore;
import java.security.PrivateKey;
import java.security.cert.X509Certificate;
import java.util.Base64;
import java.util.Collections;
import java.util.zip.CRC32;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;
import org.junit.BeforeClass;
import org.junit.ClassRule;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class UpdateApkVerifierTest {
  @ClassRule public static TemporaryFolder keys = new TemporaryFolder();
  @Rule public TemporaryFolder temp = new TemporaryFolder();
  private static PrivateKey key;
  private static X509Certificate certificate;
  // aapt2 link 生成的最小测试 Manifest：独立包名、minSdk 26、无代码，不依赖本机 SDK。
  private static final String MANIFEST =
      "AwAIAIwEAAABABwAtAIAABIAAAAAAAAAAAAAAGQAAAAAAAAAAAAAABIAAAAwAAAASgAAAGQAAACIAAAArgAAAOQAAADsAAAA8gAAAAQBAAAeAQAAVgEAAK4BAADCAQAA1AEAAAgCAAA8AgAABwBoAGEAcwBDAG8AZABlAAAADQBtAGkAbgBTAGQAawBWAGUAcgBzAGkAbwBuAAAACwB2AGUAcgBzAGkAbwBuAEMAbwBkAGUAAAALAHYAZQByAHMAaQBvAG4ATgBhAG0AZQAAABAAdABhAHIAZwBlAHQAUwBkAGsAVgBlAHIAcwBpAG8AbgAAABEAYwBvAG0AcABpAGwAZQBTAGQAawBWAGUAcgBzAGkAbwBuAAAAGQBjAG8AbQBwAGkAbABlAFMAZABrAFYAZQByAHMAaQBvAG4AQwBvAGQAZQBuAGEAbQBlAAAAAgAxADcAAAABADIAAAAHAGEAbgBkAHIAbwBpAGQAAAALAGEAcABwAGwAaQBjAGEAdABpAG8AbgAAABoAYwBvAG0ALgB0AG8AbQAuAHIAdgAyAGkAZABlAC4AdABlAHMAdAAuAHUAcABkAGEAdABlAAAAKgBoAHQAdABwADoALwAvAHMAYwBoAGUAbQBhAHMALgBhAG4AZAByAG8AaQBkAC4AYwBvAG0ALwBhAHAAawAvAHIAZQBzAC8AYQBuAGQAcgBvAGkAZAAAAAgAbQBhAG4AaQBmAGUAcwB0AAAABwBwAGEAYwBrAGEAZwBlAAAAGABwAGwAYQB0AGYAbwByAG0AQgB1AGkAbABkAFYAZQByAHMAaQBvAG4AQwBvAGQAZQAAABgAcABsAGEAdABmAG8AcgBtAEIAdQBpAGwAZABWAGUAcgBzAGkAbwBuAE4AYQBtAGUAAAAIAHUAcwBlAHMALQBzAGQAawAAAIABCAAkAAAADAABAQwCAQEbAgEBHAIBAXACAQFyBQEBcwUBAQABEAAYAAAAAQAAAP////8JAAAADAAAAAIBEACwAAAAAQAAAP//////////DQAAABQAFAAHAAAAAAAAAAwAAAACAAAA/////wgAABACAAAADAAAAAMAAAAIAAAACAAAAwgAAAAMAAAABQAAAP////8IAAAQJQAAAAwAAAAGAAAABwAAAAgAAAMHAAAA/////w4AAAALAAAACAAAAwsAAAD/////DwAAAP////8IAAAQJQAAAP////8QAAAA/////wgAABARAAAAAgEQAEwAAAABAAAA//////////8RAAAAFAAUAAIAAAAAAAAADAAAAAEAAAD/////CAAAEBoAAAAMAAAABAAAAP////8IAAAQHAAAAAMBEAAYAAAAAQAAAP//////////EQAAAAIBEAA4AAAAAQAAAP//////////CgAAABQAFAABAAAAAAAAAAwAAAAAAAAA/////wgAABIAAAAAAwEQABgAAAABAAAA//////////8KAAAAAwEQABgAAAABAAAA//////////8NAAAAAQEQABgAAAABAAAA/////wkAAAAMAAAA";
  private static final byte[] PAYLOAD = "acs-verification-test-payload".getBytes(StandardCharsets.UTF_8);

  @BeforeClass public static void createTestKey() throws Exception {
    File store = new File(keys.getRoot(), "test.p12");
    String executable = System.getProperty("os.name").startsWith("Windows") ? "keytool.exe" : "keytool";
    Process process = new ProcessBuilder(new File(System.getProperty("java.home"), "bin/" + executable).getPath(),
        "-genkeypair", "-alias", "test", "-keyalg", "RSA", "-keysize", "2048",
        "-dname", "CN=ACS Update Unit Test", "-validity", "3650", "-storetype", "PKCS12",
        "-keystore", store.getPath(), "-storepass", "test-password", "-keypass", "test-password",
        "-noprompt").redirectErrorStream(true).inheritIO().start();
    assertTrue("测试密钥生成必须成功", process.waitFor(30, java.util.concurrent.TimeUnit.SECONDS));
    org.junit.Assert.assertEquals(0, process.exitValue());
    KeyStore keyStore = KeyStore.getInstance("PKCS12");
    try (FileInputStream input = new FileInputStream(store)) {
      keyStore.load(input, "test-password".toCharArray());
    }
    key = (PrivateKey) keyStore.getKey("test", "test-password".toCharArray());
    certificate = (X509Certificate) keyStore.getCertificate("test");
  }

  @Test public void acceptsOnlyTheVerifiedInstalledSigner() throws Exception {
    File signed = signedApk();
    UpdateApkVerifier.verify(signed, 26, Collections.singletonList(certificate.getEncoded()));
    UpdateApkVerifier.verify(signed, 29, Collections.singletonList(certificate.getEncoded()));
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.verify(signed, 29, Collections.singletonList(new byte[] {1, 2, 3})));
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.verify(signed, 29, Collections.emptyList()));
  }

  @Test public void rejectsUnsignedAndFakeSigningBlocks() throws Exception {
    File unsigned = unsignedApk();
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.verify(unsigned, 29, Collections.singletonList(certificate.getEncoded())));
    File fake = temp.newFile("fake.apk");
    Files.write(fake.toPath(), FakeApk.withSigningBlock());
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.verify(fake, 29, Collections.singletonList(certificate.getEncoded())));
  }

  @Test public void changingPayloadInvalidatesAnOtherwiseMatchingCertificate() throws Exception {
    File signed = signedApk();
    byte[] data = Files.readAllBytes(signed.toPath());
    int offset = -1;
    outer: for (int i = 0; i <= data.length - PAYLOAD.length; i++) {
      for (int j = 0; j < PAYLOAD.length; j++) if (data[i + j] != PAYLOAD[j]) continue outer;
      offset = i;
      break;
    }
    assertTrue(offset >= 0);
    data[offset] ^= 1;
    Files.write(signed.toPath(), data);
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.verify(signed, 29, Collections.singletonList(certificate.getEncoded())));
  }

  @Test public void packageAndExactTargetVersionAreMandatory() throws Exception {
    UpdateApkVerifier.checkMetadata("com.tom.rv2ide", 1, "com.tom.rv2ide", 2, 2);
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.checkMetadata("com.tom.rv2ide", 1, "other.package", 2, 2));
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.checkMetadata("com.tom.rv2ide", 1, "com.tom.rv2ide", 3, 2));
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.checkMetadata("com.tom.rv2ide", 2, "com.tom.rv2ide", 2, 2));
    assertThrows(IOException.class,
        () -> UpdateApkVerifier.checkMetadata("com.tom.rv2ide", 3, "com.tom.rv2ide", 2, 2));
  }

  private File signedApk() throws Exception {
    File output = new File(temp.getRoot(), "signed.apk");
    ApkSigner.SignerConfig signer = new ApkSigner.SignerConfig.Builder(
        "test", key, Collections.singletonList(certificate)).build();
    new ApkSigner.Builder(Collections.singletonList(signer)).setInputApk(unsignedApk())
        .setOutputApk(output).setMinSdkVersion(26).setV1SigningEnabled(false)
        .setV2SigningEnabled(true).setV3SigningEnabled(false).setV4SigningEnabled(false).build().sign();
    return output;
  }

  private File unsignedApk() throws IOException {
    File file = new File(temp.getRoot(), "unsigned.apk");
    try (ZipOutputStream zip = new ZipOutputStream(new FileOutputStream(file))) {
      entry(zip, "AndroidManifest.xml", Base64.getDecoder().decode(MANIFEST));
      entry(zip, "assets/payload", PAYLOAD);
    }
    return file;
  }

  private static void entry(ZipOutputStream zip, String name, byte[] bytes) throws IOException {
    ZipEntry entry = new ZipEntry(name);
    CRC32 crc = new CRC32();
    crc.update(bytes);
    entry.setMethod(ZipEntry.STORED);
    entry.setSize(bytes.length);
    entry.setCrc(crc.getValue());
    zip.putNextEntry(entry);
    zip.write(bytes);
    zip.closeEntry();
  }
}
