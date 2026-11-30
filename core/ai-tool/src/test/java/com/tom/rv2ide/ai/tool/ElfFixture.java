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

import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * 测试里按位拼出来的小端 ELF（32/64 位），供纯 Java 侦察用例使用——仓库里不放二进制夹具。
 *
 * <p>布局：ELF 头 + 3 个程序头（PT_LOAD rx / PT_LOAD r / PT_DYNAMIC），区段依次为
 * .text .rodata .dynstr .dynsym .dynamic .symtab .strtab .comment .shstrtab。
 * 所有偏移都由代码计算，不手填。
 */
final class ElfFixture {

  /** 文件偏移 0 对应的虚拟地址。 */
  static final int BASE = 0x10000;
  static final int EM_AARCH64 = 183;

  static final int ET_DYN = 3;
  static final int PT_LOAD = 1;
  static final int PT_DYNAMIC = 2;

  static final int SHT_PROGBITS = 1;
  static final int SHT_SYMTAB = 2;
  static final int SHT_STRTAB = 3;
  static final int SHT_DYNAMIC = 6;
  static final int SHT_DYNSYM = 11;

  static final long SHF_WRITE = 0x1L;
  static final long SHF_ALLOC = 0x2L;
  static final long SHF_EXECINSTR = 0x4L;
  static final long SHF_STRINGS = 0x20L;

  static final int SHN_ABS = 0xfff1;

  static final int STT_FUNC = 2;
  static final int STT_FILE = 4;
  static final int STB_GLOBAL = 1;
  static final int STB_WEAK = 2;

  static final int DT_NEEDED = 1;
  static final int DT_STRTAB = 5;
  static final int DT_STRSZ = 10;
  static final int DT_SONAME = 14;
  static final int DT_RUNPATH = 29;

  /** 区段索引（0 是 NULL 区段）。 */
  static final int SEC_TEXT = 1;
  static final int SEC_RODATA = 2;
  static final int SEC_DYNSTR = 3;
  static final int SEC_DYNSYM = 4;
  static final int SEC_DYNAMIC = 5;
  static final int SEC_STRTAB = 7;

  /** .rodata 的内容：ASCII、UTF-8 中文、UTF-16LE 中文与不足长度的碎片各一段。 */
  static final byte[] RODATA =
      concat(
          bytes("Build ready\0"),
          bytes("构建完成\0"),
          new byte[] {0, 0, 0},
          "资源加载".getBytes(StandardCharsets.UTF_16LE),
          new byte[] {0, 0},
          bytes("Short\0ab\0"));

  static final int UTF8_OFFSET_IN_RODATA = bytes("Build ready\0").length;

  final boolean is64;
  final int machine;
  final boolean withSections;

  private final StrTab dynstr = new StrTab();
  private final StrTab strtab = new StrTab();
  private final List<String> sectionNames = new ArrayList<>();
  private final List<byte[]> sectionData = new ArrayList<>();
  /** 每个区段的 {type, flags, link, entsize}。 */
  private final List<int[]> sectionMeta = new ArrayList<>();

  private int dynamicOffset;
  private int dynamicSize;

  ElfFixture(boolean is64, boolean withSections) {
    this(is64, withSections, EM_AARCH64);
  }

  ElfFixture(boolean is64, boolean withSections, int machine) {
    this.is64 = is64;
    this.withSections = withSections;
    this.machine = machine;
  }

  /** .dynamic 的文件偏移；需在 {@link #build()} 之后读。 */
  int dynamicOffset() {
    return dynamicOffset;
  }

  int dynamicSize() {
    return dynamicSize;
  }

  byte[] build() {
    int ehsize = is64 ? 64 : 52;
    int phentsize = is64 ? 56 : 32;
    int phnum = 3;
    int symEnt = is64 ? 24 : 16;
    int dynEnt = is64 ? 16 : 8;
    int textOffset = ehsize + phentsize * phnum;
    int entry = textOffset + 4;

    int nameJni = dynstr.add("JNI_OnLoad");
    int nameInit = dynstr.add("Java_com_example_Native_init");
    int nameLog = dynstr.add("__android_log_print");
    int nameWeak = dynstr.add("native_weak_hook");
    int nameLibc = dynstr.add("libc.so");
    int nameLibm = dynstr.add("libm.so");
    int nameSoname = dynstr.add("libfoo.so");
    int nameRunpath = dynstr.add("$ORIGIN/../lib");

    ByteArrayOutputStream dynsym = new ByteArrayOutputStream();
    sym(dynsym, 0, 0, 0, 0, 0);
    sym(dynsym, nameJni, BASE + textOffset, 8, (STB_GLOBAL << 4) | STT_FUNC, SEC_TEXT);
    sym(dynsym, nameInit, BASE + textOffset + 8, 20, (STB_GLOBAL << 4) | STT_FUNC, SEC_TEXT);
    sym(dynsym, nameLog, 0, 0, STB_GLOBAL << 4, 0);
    sym(dynsym, nameWeak, 0, 0, (STB_WEAK << 4) | STT_FUNC, 0);

    ByteArrayOutputStream dynamic = new ByteArrayOutputStream();
    dynEntry(dynamic, DT_NEEDED, nameLibc, dynEnt);
    dynEntry(dynamic, DT_NEEDED, nameLibm, dynEnt);
    dynEntry(dynamic, DT_SONAME, nameSoname, dynEnt);
    dynEntry(dynamic, DT_RUNPATH, nameRunpath, dynEnt);
    dynEntry(dynamic, DT_STRTAB, BASE + align4(align4(textOffset + 64) + RODATA.length), dynEnt);
    dynEntry(dynamic, DT_STRSZ, dynstr.bytes().length, dynEnt);
    dynEntry(dynamic, 0, 0, dynEnt);

    int strFile = strtab.add("foo.c");
    int strHelper = strtab.add("helper");
    int strMalloc = strtab.add("malloc");
    int strJni = strtab.add("JNI_OnLoad");
    ByteArrayOutputStream symtab = new ByteArrayOutputStream();
    sym(symtab, 0, 0, 0, 0, 0);
    sym(symtab, strFile, 0, 0, STT_FILE, SHN_ABS);
    sym(symtab, strHelper, BASE + textOffset + 32, 8, STT_FUNC, SEC_TEXT);
    sym(symtab, strMalloc, 0, 0, STB_GLOBAL << 4, 0);
    sym(symtab, strJni, BASE + textOffset, 8, (STB_GLOBAL << 4) | STT_FUNC, SEC_TEXT);

    addSection(".text", SHT_PROGBITS, SHF_ALLOC | SHF_EXECINSTR, new byte[64], 0, 0);
    addSection(".rodata", SHT_PROGBITS, SHF_ALLOC, RODATA, 0, 0);
    addSection(".dynstr", SHT_STRTAB, SHF_ALLOC | SHF_STRINGS, dynstr.bytes(), 0, 0);
    addSection(".dynsym", SHT_DYNSYM, SHF_ALLOC, dynsym.toByteArray(), SEC_DYNSTR, symEnt);
    addSection(".dynamic", SHT_DYNAMIC, SHF_ALLOC | SHF_WRITE, dynamic.toByteArray(),
        SEC_DYNSTR, dynEnt);
    addSection(".symtab", SHT_SYMTAB, 0, symtab.toByteArray(), SEC_STRTAB, symEnt);
    addSection(".strtab", SHT_STRTAB, 0, strtab.bytes(), 0, 0);
    // 非 alloc 区段：里面的 "malloc" 是巧合的 ASCII，默认不应被当成程序字符串。
    addSection(".comment", SHT_PROGBITS, SHF_STRINGS,
        bytes("Android (clang)\0malloc\0"), 0, 0);

    int sections = sectionData.size();
    int[] offsets = new int[sections + 1];
    int[] sizes = new int[sections + 1];
    ByteArrayOutputStream out = new ByteArrayOutputStream();
    out.write(new byte[textOffset], 0, textOffset);
    for (int i = 1; i <= sections; i++) {
      while (out.size() % 4 != 0) {
        out.write(0);
      }
      offsets[i] = out.size();
      byte[] data = sectionData.get(i - 1);
      sizes[i] = data.length;
      out.write(data, 0, data.length);
    }
    dynamicOffset = offsets[SEC_DYNAMIC];
    dynamicSize = sizes[SEC_DYNAMIC];

    // 程序头：第一个 LOAD 覆盖 .text/.rodata，第二个覆盖其后的 alloc 区段。
    int load1End = offsets[SEC_RODATA] + sizes[SEC_RODATA];
    int load2Start = load1End - 1; // 与第一个 LOAD 重叠一个字节
    int load2End = offsets[SEC_DYNAMIC] + sizes[SEC_DYNAMIC];

    int shoff = 0;
    int shnum = 0;
    int shstrndx = 0;
    if (withSections) {
      StrTab shstrtab = new StrTab();
      int[] nameOffsets = new int[sections];
      for (int i = 0; i < sections; i++) {
        nameOffsets[i] = shstrtab.add(sectionNames.get(i));
      }
      int shstrName = shstrtab.add(".shstrtab");
      while (out.size() % 8 != 0) {
        out.write(0);
      }
      byte[] names = shstrtab.bytes();
      int shstrOffset = out.size();
      out.write(names, 0, names.length);
      while (out.size() % 8 != 0) {
        out.write(0);
      }
      shoff = out.size();
      shstrndx = sections + 1;
      shnum = sections + 2;
      shdr(out, 0, 0, 0, 0, 0, 0, 0, 0);
      for (int i = 1; i <= sections; i++) {
        int[] meta = sectionMeta.get(i - 1);
        shdr(out, nameOffsets[i - 1], meta[0], meta[1], BASE + offsets[i], offsets[i], sizes[i],
            meta[2], meta[3]);
      }
      shdr(out, shstrName, SHT_STRTAB, 0, 0, shstrOffset, names.length, 0, 0);
    }

    byte[] image = out.toByteArray();
    byte[] head =
        header(ehsize, phentsize, shoff, shnum, shstrndx, entry, load1End, load2Start, load2End);
    System.arraycopy(head, 0, image, 0, head.length);
    return image;
  }

  private void addSection(
      String name, int type, long flags, byte[] data, int link, int entsize) {
    sectionNames.add(name);
    sectionData.add(data);
    sectionMeta.add(new int[] {type, (int) flags, link, entsize});
  }

  private byte[] header(
      int ehsize,
      int phentsize,
      int shoff,
      int shnum,
      int shstrndx,
      int entry,
      int load1End,
      int load2Start,
      int load2End) {
    ByteArrayOutputStream h = new ByteArrayOutputStream();
    h.write(0x7f);
    h.write('E');
    h.write('L');
    h.write('F');
    h.write(is64 ? 2 : 1);
    h.write(1); // ELFDATA2LSB
    h.write(1); // EV_CURRENT
    for (int i = 7; i < 16; i++) {
      h.write(0);
    }
    u16(h, ET_DYN);
    u16(h, machine);
    u32(h, 1);
    addr(h, BASE + entry);
    addr(h, ehsize);
    addr(h, shoff);
    u32(h, 0);
    u16(h, ehsize);
    u16(h, phentsize);
    u16(h, 3);
    u16(h, is64 ? 64 : 40);
    u16(h, shnum);
    u16(h, shstrndx);

    phdr(h, PT_LOAD, 5, 0, BASE, load1End);
    phdr(h, PT_LOAD, 4, load2Start, BASE + load2Start, load2End - load2Start);
    phdr(h, PT_DYNAMIC, 4, dynamicOffset, BASE + dynamicOffset, dynamicSize);
    return h.toByteArray();
  }

  private void phdr(ByteArrayOutputStream out, int type, int flags, int offset, long vaddr,
      int filesz) {
    u32(out, type);
    if (is64) {
      u32(out, flags);
      addr(out, offset);
      addr(out, vaddr);
      addr(out, vaddr);
      addr(out, filesz);
      addr(out, filesz);
      addr(out, 0x1000);
    } else {
      addr(out, offset);
      addr(out, vaddr);
      addr(out, vaddr);
      addr(out, filesz);
      addr(out, filesz);
      u32(out, flags);
      addr(out, 0x1000);
    }
  }

  private void shdr(
      ByteArrayOutputStream out,
      int name,
      int type,
      long flags,
      long addr,
      int offset,
      int size,
      int link,
      int entsize) {
    u32(out, name);
    u32(out, type);
    if (is64) {
      u64(out, flags);
      u64(out, addr);
      u64(out, offset);
      u64(out, size);
      u32(out, link);
      u32(out, 0);
      u64(out, 1);
      u64(out, entsize);
    } else {
      u32(out, flags);
      u32(out, addr);
      u32(out, offset);
      u32(out, size);
      u32(out, link);
      u32(out, 0);
      u32(out, 1);
      u32(out, entsize);
    }
  }

  private void sym(ByteArrayOutputStream out, int name, long value, long size, int info,
      int shndx) {
    u32(out, name);
    if (is64) {
      out.write(info);
      out.write(0);
      u16(out, shndx);
      u64(out, value);
      u64(out, size);
    } else {
      u32(out, value);
      u32(out, size);
      out.write(info);
      out.write(0);
      u16(out, shndx);
    }
  }

  private void dynEntry(ByteArrayOutputStream out, int tag, long value, int entsize) {
    if (entsize == 16) {
      u64(out, tag);
      u64(out, value);
    } else {
      u32(out, tag);
      u32(out, value);
    }
  }

  private static int align4(int size) {
    return (size + 3) & ~3;
  }

  private static void u16(ByteArrayOutputStream out, int value) {
    out.write(value);
    out.write(value >>> 8);
  }

  private static void u32(ByteArrayOutputStream out, long value) {
    out.write((int) value);
    out.write((int) (value >>> 8));
    out.write((int) (value >>> 16));
    out.write((int) (value >>> 24));
  }

  private static void u64(ByteArrayOutputStream out, long value) {
    u32(out, value & 0xffffffffL);
    u32(out, value >>> 32);
  }

  private void addr(ByteArrayOutputStream out, long value) {
    if (is64) {
      u64(out, value);
    } else {
      u32(out, value);
    }
  }

  private static byte[] bytes(String text) {
    return text.getBytes(StandardCharsets.UTF_8);
  }

  private static byte[] concat(byte[]... parts) {
    int total = 0;
    for (byte[] part : parts) {
      total += part.length;
    }
    byte[] out = new byte[total];
    int pos = 0;
    for (byte[] part : parts) {
      System.arraycopy(part, 0, out, pos, part.length);
      pos += part.length;
    }
    return out;
  }

  /** 简单的 NUL 分隔字符串表，登记时返回名字在表内的偏移。 */
  private static final class StrTab {
    private final StringBuilder text = new StringBuilder("\0");

    int add(String name) {
      int offset = text.length();
      text.append(name).append('\0');
      return offset;
    }

    byte[] bytes() {
      return text.toString().getBytes(StandardCharsets.UTF_8);
    }
  }
}
