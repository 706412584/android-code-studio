package com.tom.rv2ide.utils;

import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.junit.Rule;
import org.junit.Test;
import org.junit.rules.TemporaryFolder;

public class ApkSignatureTest {

  @Rule public TemporaryFolder temp = new TemporaryFolder();

  @Test
  public void plainZipIsNotSigned() throws IOException {
    assertFalse(ApkSignature.isSigned(write("unsigned.apk", FakeApk.unsigned("classes.dex"))));
  }

  @Test
  public void v1SignatureEntryCountsAsSigned() throws IOException {
    File apk = write("v1.apk", FakeApk.v1Signed());
    assertTrue(ApkSignature.hasV1Signature(apk));
    assertFalse(ApkSignature.hasSigningBlock(apk));
    assertTrue(ApkSignature.isSigned(apk));
  }

  @Test
  public void signingBlockCountsAsSigned() throws IOException {
    File apk = write("v2.apk", FakeApk.withSigningBlock());
    assertFalse(ApkSignature.hasV1Signature(apk));
    assertTrue(ApkSignature.hasSigningBlock(apk));
    assertTrue(ApkSignature.isSigned(apk));
  }

  @Test
  public void missingOrGarbageFileIsNotSigned() throws IOException {
    assertFalse(ApkSignature.isSigned(new File(temp.getRoot(), "nope.apk")));
    File garbage = temp.newFile("garbage.apk");
    Files.write(garbage.toPath(), new byte[] {1, 2, 3});
    assertFalse(ApkSignature.isSigned(garbage));
  }

  @Test
  public void zipCommentHoldingAFakeEocdSignatureIsIgnored() throws IOException {
    // 注释里伪造一个 EOCD 签名：只有「注释长度」能对上文件尾的那个才是真 EOCD。
    // 0x05 与 0x06 不是可打印字符，用转义写；其余保持 ASCII，UTF-8 编码后仍是单字节。
    String comment = "abcd\u0050\u004b\u0005\u0006" + "0".repeat(22);

    assertFalse(
        ApkSignature.isSigned(
            write("comment-unsigned.apk", FakeApk.unsignedWithComment(comment, "classes.dex"))));
    assertTrue(
        ApkSignature.isSigned(
            write(
                "comment-signed.apk",
                FakeApk.withSigningBlock(FakeApk.unsignedWithComment(comment, "classes.dex")))));
  }

  private File write(String name, byte[] content) throws IOException {
    File file = new File(temp.getRoot(), name);
    Files.write(file.toPath(), content);
    return file;
  }
}
