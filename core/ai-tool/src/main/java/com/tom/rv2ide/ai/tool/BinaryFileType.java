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

import com.j256.simplemagic.ContentInfo;
import com.j256.simplemagic.ContentInfoUtil;
import java.nio.charset.StandardCharsets;

/** 按文件前缀识别格式；ELF 只补充头部字段，不读取表或依赖。 */
final class BinaryFileType {

  static final class Info {
    final String name;
    final String mime;
    final String message;
    final String elfHeader;
    final String note;

    Info(String name, String mime, String message, String elfHeader, String note) {
      this.name = name;
      this.mime = mime;
      this.message = message;
      this.elfHeader = elfHeader;
      this.note = note;
    }
  }

  private static final class MagicHolder {
    static final ContentInfoUtil INSTANCE;

    static {
      ContentInfoUtil util;
      try {
        util = new ContentInfoUtil();
      } catch (RuntimeException | LinkageError e) {
        util = null;
      }
      INSTANCE = util;
    }
  }

  private BinaryFileType() {}

  static Info detect(byte[] data, String fileName) {
    if (data.length == 0) {
      return new Info("空文件", "", "", "", "");
    }
    String name;
    String mime;
    String message;
    String elfHeader = "";
    if (ElfFile.hasMagic(data)) {
      ElfFile elf = ElfFile.parseHeader(data);
      name = "ELF";
      mime = "application/x-elf";
      message = elf == null ? "ELF 标识有效，但头部截断、损坏或非小端" : "";
      elfHeader = elf == null ? "" : elf.headerDescription();
    } else {
      ContentInfo magic = matchMagic(data);
      if (magic != null && !safe(magic.getName()).isEmpty()) {
        name = magic.getName();
        mime = safe(magic.getMimeType());
        message = safe(magic.getMessage());
      } else {
        Fallback fallback = fallback(data);
        name = fallback.name;
        mime = fallback.mime;
        message = fallback.message;
      }
    }
    String ext = extension(fileName);
    String note = ext.isEmpty() || looksCompatible(ext, name, mime)
        ? "" : "扩展名 ." + ext + " 与内容不一致，已按内容判定";
    return new Info(name, mime, message, elfHeader, note);
  }

  private static ContentInfo matchMagic(byte[] data) {
    ContentInfoUtil util = MagicHolder.INSTANCE;
    if (util == null) {
      return null;
    }
    try {
      return util.findMatch(data);
    } catch (RuntimeException | LinkageError e) {
      return null;
    }
  }

  private static final class Fallback {
    final String name;
    final String mime;
    final String message;

    Fallback(String name, String mime, String message) {
      this.name = name;
      this.mime = mime;
      this.message = message;
    }
  }

  private static Fallback fallback(byte[] d) {
    if (startsWith(d, 0x4d, 0x5a)) {
      return new Fallback("PE", "application/vnd.microsoft.portable-executable", "MZ 头");
    }
    if (startsWith(d, 0x50, 0x4b, 0x03, 0x04)
        || startsWith(d, 0x50, 0x4b, 0x05, 0x06)
        || startsWith(d, 0x50, 0x4b, 0x07, 0x08)) {
      return new Fallback("ZIP/APK/JAR", "application/zip", "PK 头");
    }
    if (startsWith(d, 'd', 'e', 'x', '\n')) {
      return new Fallback("Android DEX", "application/x-dex", "dex magic");
    }
    if (startsWith(d, 0x02, 0x00, 0x0c, 0x00)) {
      return new Fallback("Android resources.arsc", "application/x-arsc", "RES_TABLE_TYPE");
    }
    if (startsWith(d, 0x89, 0x50, 0x4e, 0x47)) {
      return new Fallback("PNG 图片", "image/png", "");
    }
    if (startsWith(d, 0xff, 0xd8, 0xff)) {
      return new Fallback("JPEG 图片", "image/jpeg", "");
    }
    if (startsWith(d, 'G', 'I', 'F', '8')) {
      return new Fallback("GIF 图片", "image/gif", "");
    }
    if (startsWith(d, 'R', 'I', 'F', 'F') && d.length >= 12
        && d[8] == 'W' && d[9] == 'E' && d[10] == 'B' && d[11] == 'P') {
      return new Fallback("WebP 图片", "image/webp", "");
    }
    if (startsWith(d, 0x1f, 0x8b)) {
      return new Fallback("gzip", "application/gzip", "");
    }
    if (startsWith(d, 0xfd, '7', 'z', 'X', 'Z', 0x00)) {
      return new Fallback("xz", "application/x-xz", "");
    }
    if (startsWith(d, 0x28, 0xb5, 0x2f, 0xfd)) {
      return new Fallback("zstd", "application/zstd", "");
    }
    if (startsWith(d, 'B', 'Z', 'h')) {
      return new Fallback("bzip2", "application/x-bzip2", "");
    }
    if (startsWith(d, '#', '!')) {
      return new Fallback("脚本", "text/x-script", shebang(d));
    }
    if (looksText(d)) {
      return new Fallback("文本", "text/plain", "");
    }
    return new Fallback("data (未识别)", "application/octet-stream", "前 16 字节 "
        + ParseUtil.hex(prefix(d, 16)));
  }

  private static boolean looksText(byte[] d) {
    int sample = Math.min(d.length, 4096);
    int printable = 0;
    for (int i = 0; i < sample; i++) {
      int b = d[i] & 0xff;
      if (b == 0) {
        return false;
      }
      if (b == '\n' || b == '\r' || b == '\t' || (b >= 0x20 && b < 0x7f)) {
        printable++;
      } else if (b >= 0x80) {
        printable++; // 粗略把 UTF-8 多字节算作可打印；二进制块通常含 0
      }
    }
    return sample > 0 && printable * 100 / sample >= 90;
  }

  private static String shebang(byte[] d) {
    int end = 0;
    while (end < d.length && end < 200 && d[end] != '\n' && d[end] != '\r') {
      end++;
    }
    return new String(d, 0, end, StandardCharsets.UTF_8);
  }

  private static String extension(String fileName) {
    if (fileName == null) {
      return "";
    }
    int dot = fileName.lastIndexOf('.');
    if (dot < 0 || dot == fileName.length() - 1) {
      return "";
    }
    return fileName.substring(dot + 1).toLowerCase(java.util.Locale.ROOT);
  }

  private static boolean looksCompatible(String ext, String name, String mime) {
    if (ext.equals("so") || ext.equals("elf")) {
      return name.toUpperCase(java.util.Locale.ROOT).contains("ELF");
    }
    if (ext.equals("apk")) {
      return name.toUpperCase(java.util.Locale.ROOT).contains("ZIP")
          || name.toUpperCase(java.util.Locale.ROOT).contains("APK");
    }
    if (ext.equals("png")) {
      return mime.equals("image/png");
    }
    if (ext.equals("jpg") || ext.equals("jpeg")) {
      return mime.equals("image/jpeg");
    }
    if (ext.equals("sh")) {
      return name.contains("脚本") || mime.startsWith("text/");
    }
    return true;
  }

  private static boolean startsWith(byte[] d, int... values) {
    if (d.length < values.length) {
      return false;
    }
    for (int i = 0; i < values.length; i++) {
      if ((d[i] & 0xff) != (values[i] & 0xff)) {
        return false;
      }
    }
    return true;
  }

  private static byte[] prefix(byte[] d, int n) {
    int len = Math.min(n, d.length);
    byte[] out = new byte[len];
    System.arraycopy(d, 0, out, 0, len);
    return out;
  }

  private static String safe(String value) {
    return value == null ? "" : value;
  }
}
