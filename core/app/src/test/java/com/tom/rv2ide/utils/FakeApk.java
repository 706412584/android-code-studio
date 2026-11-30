package com.tom.rv2ide.utils;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipOutputStream;

/** 测试用的假 APK：只构造签名检测需要的结构，不是真正可安装的包。 */
public final class FakeApk {

  private static final byte[] SIGNING_BLOCK_MAGIC =
      "APK Sig Block 42".getBytes(StandardCharsets.US_ASCII);

  private FakeApk() {}

  /** 未签名的 zip，只含给定的条目。 */
  public static byte[] unsigned(String... entries) throws IOException {
    return unsignedWithComment(null, entries);
  }

  /** 带 EOCD 注释的未签名 zip；注释里可以塞入伪造的 EOCD 签名（只放 ASCII 字符）。 */
  public static byte[] unsignedWithComment(String comment, String... entries) throws IOException {
    ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    try (ZipOutputStream zip = new ZipOutputStream(bytes)) {
      if (comment != null) {
        zip.setComment(comment);
      }
      for (String entry : entries) {
        zip.putNextEntry(new ZipEntry(entry));
        zip.write(new byte[] {1, 2, 3});
        zip.closeEntry();
      }
    }
    return bytes.toByteArray();
  }

  /** 带 v1 签名项的 zip。 */
  public static byte[] v1Signed() throws IOException {
    return unsigned("classes.dex", "META-INF/CERT.RSA");
  }

  /**
   * 在中央目录之前插入一段只有魔数的 APK Signing Block，并把 EOCD 里的中央目录偏移改过去。
   * 签名检测只看魔数，所以不需要真正的内容。
   */
  public static byte[] withSigningBlock() throws IOException {
    return withSigningBlock(unsigned("classes.dex"));
  }

  public static byte[] withSigningBlock(byte[] zip) throws IOException {
    // 真 EOCD 的「注释长度」能对上文件尾；注释里伪造的签名不算。
    int eocd = -1;
    for (int i = zip.length - 22; i >= 0; i--) {
      if (zip[i] == 0x50 && zip[i + 1] == 0x4b && zip[i + 2] == 0x05 && zip[i + 3] == 0x06) {
        int commentLength = (zip[i + 20] & 0xff) | ((zip[i + 21] & 0xff) << 8);
        if (i + 22 + commentLength == zip.length) {
          eocd = i;
          break;
        }
      }
    }
    if (eocd < 0) {
      throw new IllegalStateException("EOCD not found");
    }
    int centralDirOffset = readInt(zip, eocd + 16);

    // size(8) + size(8) + magic(16)：没有 ID-value 对，长度字段填 24
    byte[] block = new byte[32];
    writeInt(block, 0, 24);
    writeInt(block, 8, 24);
    System.arraycopy(SIGNING_BLOCK_MAGIC, 0, block, 16, SIGNING_BLOCK_MAGIC.length);

    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(zip, 0, centralDirOffset);
    out.write(block);
    out.write(zip, centralDirOffset, zip.length - centralDirOffset);
    byte[] result = out.toByteArray();
    writeInt(result, eocd + block.length + 16, centralDirOffset + block.length);
    return result;
  }

  /** AGP 的 output-metadata.json 内容。 */
  public static String metadata(String elementType, Map<String, String>... elements)
      throws IOException {
    StringBuilder json = new StringBuilder();
    json.append("{\"version\":3,\"artifactType\":{\"type\":\"APK\"},\"elementType\":\"")
        .append(elementType)
        .append("\",\"elements\":[");
    for (int i = 0; i < elements.length; i++) {
      if (i > 0) {
        json.append(',');
      }
      Map<String, String> element = elements[i];
      json.append("{\"type\":\"").append(element.get("type")).append("\",\"outputFile\":\"")
          .append(element.get("outputFile")).append("\",\"filters\":[");
      String abi = element.get("abi");
      if (abi != null) {
        json.append("{\"filterType\":\"ABI\",\"value\":\"").append(abi).append("\"}");
      }
      json.append("]}");
    }
    return json.append("]}").toString();
  }

  public static Map<String, String> element(String type, String outputFile) {
    return element(type, outputFile, null);
  }

  public static Map<String, String> element(String type, String outputFile, String abi) {
    Map<String, String> element = new LinkedHashMap<>();
    element.put("type", type);
    element.put("outputFile", outputFile);
    element.put("abi", abi);
    return element;
  }

  private static int readInt(byte[] bytes, int offset) {
    return bytes[offset] & 0xff
        | (bytes[offset + 1] & 0xff) << 8
        | (bytes[offset + 2] & 0xff) << 16
        | (bytes[offset + 3] & 0xff) << 24;
  }

  private static void writeInt(byte[] bytes, int offset, int value) {
    bytes[offset] = (byte) value;
    bytes[offset + 1] = (byte) (value >>> 8);
    bytes[offset + 2] = (byte) (value >>> 16);
    bytes[offset + 3] = (byte) (value >>> 24);
  }
}
