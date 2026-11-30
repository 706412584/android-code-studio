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

import java.io.InterruptedIOException;
import java.nio.charset.Charset;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** 离线扫描可打印文本。ELF 默认仅扫描有文件内容的 alloc 区段。 */
final class BinaryStrings {

  private static final int MAX_PREVIEW_CODE_POINTS = 256;

  static final class Entry {
    final int fileOffset;
    final String section;
    final String encoding;
    final String text;

    Entry(int fileOffset, String section, String encoding, String text) {
      this.fileOffset = fileOffset;
      this.section = section;
      this.encoding = encoding;
      this.text = text;
    }
  }

  static final class Options {
    boolean ascii;
    boolean utf8;
    boolean utf16le;
    boolean utf16be;
    int minLength;
    int maxResults;
    String section = "";

    void encodings(String raw) {
      String value = raw.trim().toLowerCase(Locale.ROOT);
      if (value.isEmpty()) {
        value = "ascii,utf8";
      }
      if (value.equals("all")) {
        ascii = utf8 = utf16le = utf16be = true;
        return;
      }
      for (String part : value.split("[,\\s]+", -1)) {
        switch (part) {
          case "ascii": ascii = true; break;
          case "utf8": case "utf-8": utf8 = true; break;
          case "utf16le": case "utf-16le": utf16le = true; break;
          case "utf16be": case "utf-16be": utf16be = true; break;
          default: throw new IllegalArgumentException("未知 encoding：" + part);
        }
      }
    }
  }

  private static final class Range {
    final int start;
    final int end;
    final String section;

    Range(long start, long size, String section) {
      this.start = (int) start;
      this.end = (int) (start + size);
      this.section = section;
    }
  }

  private BinaryStrings() {}

  static List<Entry> scan(byte[] data, ElfFile elf, Options options,
      ToolContext.CancellationSignal cancellation) throws InterruptedIOException {
    List<Entry> result = new ArrayList<>();
    List<Range> ranges = ranges(data, elf, options.section);
    ranges.sort(Comparator.comparingInt(range -> range.start));
    int coveredEnd = 0;
    for (Range range : ranges) {
      // 即使 ELF 区段或 LOAD 段重叠，每种编码也不重复扫描同一范围。
      int start = Math.max(coveredEnd, range.start);
      coveredEnd = Math.max(coveredEnd, range.end);
      if (options.utf8 || options.ascii) {
        scanRange(data, start, range, options, result, cancellation,
            options.utf8 ? StandardCharsets.UTF_8 : StandardCharsets.US_ASCII);
      }
      if (options.utf16le) {
        scanRange(data, start, range, options, result, cancellation, StandardCharsets.UTF_16LE);
      }
      if (options.utf16be) {
        scanRange(data, start, range, options, result, cancellation, StandardCharsets.UTF_16BE);
      }
      if (result.size() >= options.maxResults) {
        break;
      }
    }
    ParseUtil.checkCancelled(cancellation);
    result.sort(Comparator.comparingInt(entry -> entry.fileOffset));
    return result;
  }

  private static List<Range> ranges(byte[] data, ElfFile elf, String wanted) {
    List<Range> ranges = new ArrayList<>();
    if (!wanted.isEmpty()) {
      ElfFile.Section s = elf == null ? null : elf.section(wanted);
      if (s == null || !hasSectionData(data, s)) {
        throw new IllegalArgumentException("未找到可扫描的 ELF 区段：" + wanted);
      }
      ranges.add(new Range(s.offset, s.size, s.name));
    } else if (elf == null) {
      ranges.add(new Range(0, data.length, ""));
    } else if (elf.sections.isEmpty()) {
      for (ElfFile.Segment s : elf.segments) {
        if (s.type == ElfFile.PT_LOAD && s.filesz > 0 && ElfFile.inFile(data, s.offset, s.filesz)) {
          ranges.add(new Range(s.offset, s.filesz, ""));
        }
      }
    } else {
      for (ElfFile.Section s : elf.sections) {
        if (s.allocated() && hasSectionData(data, s)) {
          ranges.add(new Range(s.offset, s.size, s.name));
        }
      }
    }
    return ranges;
  }

  private static boolean hasSectionData(byte[] data, ElfFile.Section s) {
    return s.type != ElfFile.SHT_NOBITS && s.size > 0 && ElfFile.inFile(data, s.offset, s.size);
  }

  private static void scanRange(byte[] data, int start, Range range, Options options,
      List<Entry> result, ToolContext.CancellationSignal cancellation, Charset charset)
      throws InterruptedIOException {
    boolean utf8 = charset.equals(StandardCharsets.UTF_8);
    boolean ascii = charset.equals(StandardCharsets.US_ASCII);
    boolean littleEndian = charset.equals(StandardCharsets.UTF_16LE);
    int step = utf8 || ascii ? 1 : 2;
    int pos = start;
    if (step == 2 && ((pos - range.start) & 1) != 0) {
      pos++;
    }
    int runStart = pos;
    int previewEnd = pos;
    int length = 0;
    int nextCheck = pos;
    boolean nonAscii = false;
    while (pos <= range.end - step && result.size() < options.maxResults) {
      if (pos >= nextCheck) {
        ParseUtil.checkCancelled(cancellation);
        nextCheck = pos + 8192;
      }
      int bytes;
      if (ascii) {
        int b = data[pos] & 0xff;
        bytes = b >= 0x20 && b <= 0x7e ? 1 : 0;
      } else if (utf8) {
        int n = utf8Length(data, pos, range.end);
        bytes = n > 0 && printableCodePoint(utf8CodePoint(data, pos, n)) ? n : 0;
      } else {
        bytes = utf16Length(data, pos, range.end, littleEndian);
      }
      if (bytes != 0) {
        pos += bytes;
        if (++length <= MAX_PREVIEW_CODE_POINTS) {
          previewEnd = pos;
        }
        nonAscii |= bytes > 1;
        continue;
      }
      addEntry(data, range, options, result, charset, runStart, previewEnd, length, nonAscii);
      pos += step;
      runStart = pos;
      length = 0;
      nonAscii = false;
    }
    addEntry(data, range, options, result, charset, runStart, previewEnd, length, nonAscii);
  }

  private static void addEntry(byte[] data, Range range, Options options, List<Entry> result,
      Charset charset, int start, int end, int length, boolean nonAscii) {
    if (length < options.minLength || result.size() >= options.maxResults) {
      return;
    }
    String text = new String(data, start, end - start, charset);
    if (length > MAX_PREVIEW_CODE_POINTS) {
      text += "…";
    }
    String encoding;
    if (charset.equals(StandardCharsets.US_ASCII)
        || (charset.equals(StandardCharsets.UTF_8) && options.ascii && !nonAscii)) {
      encoding = "ascii";
    } else if (charset.equals(StandardCharsets.UTF_8)) {
      encoding = "utf8";
    } else {
      encoding = charset.equals(StandardCharsets.UTF_16LE) ? "utf16le" : "utf16be";
    }
    result.add(new Entry(start, range.section, encoding, text));
  }

  private static boolean printableCodePoint(int cp) {
    return !Character.isISOControl(cp) && cp != 0xfeff && cp != 0xfffe && cp != 0xffff;
  }

  private static int utf8Length(byte[] d, int i, int end) {
    int b = d[i] & 0xff;
    if (b < 0x80) {
      return 1;
    }
    if (b >= 0xc2 && b <= 0xdf && i + 1 < end && continuation(d[i + 1])) {
      return 2;
    }
    if (b >= 0xe0 && b <= 0xef && i + 2 < end
        && continuation(d[i + 1]) && continuation(d[i + 2])) {
      int cp = ((b & 0x0f) << 12) | ((d[i + 1] & 0x3f) << 6) | (d[i + 2] & 0x3f);
      if (cp >= 0x800 && (cp < 0xd800 || cp > 0xdfff)) {
        return 3;
      }
    }
    if (b >= 0xf0 && b <= 0xf4 && i + 3 < end
        && continuation(d[i + 1]) && continuation(d[i + 2]) && continuation(d[i + 3])) {
      int cp =
          ((b & 0x07) << 18)
              | ((d[i + 1] & 0x3f) << 12)
              | ((d[i + 2] & 0x3f) << 6)
              | (d[i + 3] & 0x3f);
      if (cp >= 0x10000 && cp <= 0x10ffff) {
        return 4;
      }
    }
    return -1;
  }

  private static int utf8CodePoint(byte[] d, int i, int len) {
    int b = d[i] & 0xff;
    if (len == 1) {
      return b;
    }
    if (len == 2) {
      return ((b & 0x1f) << 6) | (d[i + 1] & 0x3f);
    }
    if (len == 3) {
      return ((b & 0x0f) << 12) | ((d[i + 1] & 0x3f) << 6) | (d[i + 2] & 0x3f);
    }
    return ((b & 0x07) << 18)
        | ((d[i + 1] & 0x3f) << 12)
        | ((d[i + 2] & 0x3f) << 6)
        | (d[i + 3] & 0x3f);
  }

  private static boolean continuation(byte b) {
    return (b & 0xc0) == 0x80;
  }

  private static int utf16Length(byte[] data, int pos, int end, boolean littleEndian) {
    char first = utf16Unit(data, pos, littleEndian);
    if (Character.isHighSurrogate(first)) {
      if (end - pos >= 4 && Character.isLowSurrogate(utf16Unit(data, pos + 2, littleEndian))) {
        return 4;
      }
      return 0;
    }
    return !Character.isLowSurrogate(first) && printableCodePoint(first) ? 2 : 0;
  }

  private static char utf16Unit(byte[] data, int pos, boolean littleEndian) {
    int a = data[pos] & 0xff;
    int b = data[pos + 1] & 0xff;
    return (char) (littleEndian ? a | (b << 8) : (a << 8) | b);
  }
}
