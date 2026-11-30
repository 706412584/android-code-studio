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

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * 纯 Java 的 ELF 读取器：header / program headers / section headers / symbols / dynamic。
 *
 * <p>仅支持小端 ELF32/ELF64。头表和字符串表有读取上限；损坏或不支持的布局返回
 * null，无法完整读取的符号和动态依赖由调用方明确标记。
 *
 * <p>刻意只做**读取**，不做反汇编、不做函数发现——那些交给 r2。
 */
final class ElfFile {

  /** 在 Android 堆内解析时允许整读的最大文件。 */
  static final int MAX_FILE_BYTES = 32 * 1024 * 1024;
  private static final int MAX_HEADERS = 8192;
  private static final int MAX_SYMBOL_RECORDS = 65_536;
  private static final int MAX_SYMBOL_NAME_CHARS = 2 * 1024 * 1024;
  private static final int MAX_DYNAMIC_RECORDS = 4096;
  private static final int MAX_STRING_BYTES = 1024;

  static final int ET_REL = 1;
  static final int ET_EXEC = 2;
  static final int ET_DYN = 3;
  static final int ET_CORE = 4;

  static final int PT_LOAD = 1;
  static final int PT_DYNAMIC = 2;

  static final int SHT_SYMTAB = 2;
  static final int SHT_STRTAB = 3;
  static final int SHT_DYNAMIC = 6;
  static final int SHT_NOBITS = 8;
  static final int SHT_DYNSYM = 11;

  static final int DT_NULL = 0;
  static final int DT_NEEDED = 1;
  static final int DT_STRTAB = 5;
  static final int DT_STRSZ = 10;
  static final int DT_SONAME = 14;
  static final int DT_RPATH = 15;
  static final int DT_RUNPATH = 29;

  static final class Section {
    final String name;
    final int type;
    final long flags;
    final long addr;
    final long offset;
    final long size;
    final int link;
    final int info;
    final long addralign;
    final long entsize;

    Section(
        String name,
        int type,
        long flags,
        long addr,
        long offset,
        long size,
        int link,
        int info,
        long addralign,
        long entsize) {
      this.name = name == null ? "" : name;
      this.type = type;
      this.flags = flags;
      this.addr = addr;
      this.offset = offset;
      this.size = size;
      this.link = link;
      this.info = info;
      this.addralign = addralign;
      this.entsize = entsize;
    }

    boolean allocated() {
      return (flags & 0x2L) != 0; // SHF_ALLOC
    }

    boolean executable() {
      return (flags & 0x4L) != 0; // SHF_EXECINSTR
    }

  }

  static final class Segment {
    final int type;
    final long flags;
    final long offset;
    final long vaddr;
    final long paddr;
    final long filesz;
    final long memsz;
    final long align;

    Segment(
        int type, long flags, long offset, long vaddr, long paddr, long filesz, long memsz,
        long align) {
      this.type = type;
      this.flags = flags;
      this.offset = offset;
      this.vaddr = vaddr;
      this.paddr = paddr;
      this.filesz = filesz;
      this.memsz = memsz;
      this.align = align;
    }
  }

  static final class Symbol {
    final String name;
    final long value;
    final long size;
    final int info;
    final int other;
    final int shndx;
    final String table;

    Symbol(String name, long value, long size, int info, int other, int shndx, String table) {
      this.name = name == null ? "" : name;
      this.value = value;
      this.size = size;
      this.info = info;
      this.other = other;
      this.shndx = shndx;
      this.table = table == null ? "" : table;
    }

    boolean defined() {
      return shndx != 0;
    }

    boolean function() {
      return (info & 0xf) == 2; // STT_FUNC
    }

    int bind() {
      return (info >> 4) & 0xf;
    }
  }

  private static final class RawSection {
    int nameOffset;
    int type;
    long flags;
    long addr;
    long offset;
    long size;
    int link;
    int info;
    long addralign;
    long entsize;
    String name = "";
  }

  private static final class DynamicEntry {
    final long tag;
    final long value;

    DynamicEntry(long tag, long value) {
      this.tag = tag;
      this.value = value;
    }
  }

  final boolean is64;
  final int type;
  final int machine;
  final long entry;
  final long flags;
  final int osabi;
  final List<Section> sections = new ArrayList<>();
  final List<Segment> segments = new ArrayList<>();
  final List<Symbol> symbols = new ArrayList<>();
  final List<String> needed = new ArrayList<>();
  boolean symbolsLimited;
  boolean hasDynamic;
  boolean dynamicIncomplete;
  final Map<String, Section> sectionsByName = new LinkedHashMap<>();
  String soname = "";
  String rpath = "";
  String runpath = "";

  private ElfFile(int type, int machine, long entry, long flags, int osabi, boolean is64) {
    this.type = type;
    this.machine = machine;
    this.entry = entry;
    this.flags = flags;
    this.osabi = osabi;
    this.is64 = is64;
  }

  static boolean hasMagic(byte[] d) {
    return d != null && d.length >= 4 && d[0] == 0x7f && d[1] == 'E'
        && d[2] == 'L' && d[3] == 'F';
  }

  /** 只读固定头部，不要求整个文件已加载。 */
  static ElfFile parseHeader(byte[] d) {
    if (!hasMagic(d) || d.length < 52 || d[5] != 1 || d[6] != 1 || u32(d, 0x14) != 1) {
      return null;
    }
    boolean is64 = d[4] == 2;
    if ((!is64 && d[4] != 1) || (is64 && d.length < 64)
        || u16(d, is64 ? 0x34 : 0x28) < (is64 ? 64 : 52)) {
      return null;
    }
    return new ElfFile(u16(d, 0x10), u16(d, 0x12), is64 ? u64(d, 0x18) : u32(d, 0x18),
        is64 ? u32(d, 0x30) : u32(d, 0x24), d[7] & 0xff, is64);
  }

  static ElfFile parseLayout(byte[] d) {
    ElfFile elf = parseHeader(d);
    if (elf == null || d.length > MAX_FILE_BYTES) {
      return null;
    }
    return elf.readSections(d) && elf.readSegments(d) ? elf : null;
  }

  /** 解析小端 ELF 元数据；默认包含符号表。 */
  static ElfFile parse(byte[] d) {
    return parse(d, true);
  }

  static ElfFile parse(byte[] d, boolean includeSymbols) {
    ElfFile elf = parseLayout(d);
    if (elf != null) {
      if (includeSymbols) {
        elf.readSymbols(d);
      }
      elf.readDynamic(d);
    }
    return elf;
  }

  Section section(String name) {
    return sectionsByName.get(name);
  }

  Section sectionAt(int index) {
    return index >= 0 && index < sections.size() ? sections.get(index) : null;
  }

  List<Symbol> functionSymbols(boolean definedOnly) {
    List<Symbol> result = new ArrayList<>();
    for (Symbol s : symbols) {
      if (!s.name.isEmpty() && s.function() && (!definedOnly || s.defined())) {
        result.add(s);
      }
    }
    return result;
  }

  String machineName() {
    switch (machine) {
      case 3:
        return "x86";
      case 8:
        return "MIPS";
      case 20:
        return "PowerPC";
      case 21:
        return "PowerPC64";
      case 40:
        return "ARM";
      case 62:
        return "x86-64";
      case 183:
        return "ARM aarch64";
      case 243:
        return "RISC-V";
      case 2:
        return "SPARC";
      case 50:
        return "IA-64";
      default:
        return "machine " + machine;
    }
  }

  String typeName() {
    switch (type) {
      case ET_REL:
        return "ET_REL (可重定位目标)";
      case ET_EXEC:
        return "ET_EXEC (可执行)";
      case ET_DYN:
        return "ET_DYN (共享对象/PIE)";
      case ET_CORE:
        return "ET_CORE (core dump)";
      default:
        return "type " + type;
    }
  }

  String osabiName() {
    switch (osabi) {
      case 0:
        return "System V/Android";
      case 3:
        return "Linux";
      case 6:
        return "Solaris";
      case 9:
        return "FreeBSD";
      case 12:
        return "OpenBSD";
      default:
        return "OSABI " + osabi;
    }
  }

  String headerDescription() {
    return String.format(Locale.ROOT, "ELF%d 小端, %s, %s, %s, entry=0x%x",
        is64 ? 64 : 32, typeName(), machineName(), osabiName(), entry);
  }

  String headerLine() {
    return headerDescription() + ", sections=" + sections.size() + ", segments=" + segments.size();
  }

  String sectionTypeName(int t) {
    switch (t) {
      case 0:
        return "NULL";
      case 1:
        return "PROGBITS";
      case 2:
        return "SYMTAB";
      case 3:
        return "STRTAB";
      case 4:
        return "RELA";
      case 5:
        return "HASH";
      case 6:
        return "DYNAMIC";
      case 7:
        return "NOTE";
      case 8:
        return "NOBITS";
      case 9:
        return "REL";
      case 11:
        return "DYNSYM";
      case 14:
        return "INIT_ARRAY";
      case 15:
        return "FINI_ARRAY";
      case 16:
        return "PREINIT_ARRAY";
      case 17:
        return "GROUP";
      case 0x6ffffff6:
        return "GNU_HASH";
      case 0x6ffffffe:
        return "VERNEED";
      case 0x6fffffff:
        return "VERSYM";
      default:
        return String.format(Locale.ROOT, "0x%x", t);
    }
  }

  String segmentTypeName(int t) {
    switch (t) {
      case 0:
        return "NULL";
      case 1:
        return "LOAD";
      case 2:
        return "DYNAMIC";
      case 3:
        return "INTERP";
      case 4:
        return "NOTE";
      case 6:
        return "PHDR";
      case 7:
        return "TLS";
      case 0x6474e550:
        return "GNU_EH_FRAME";
      case 0x6474e551:
        return "GNU_STACK";
      case 0x6474e552:
        return "GNU_RELRO";
      default:
        return String.format(Locale.ROOT, "0x%x", t);
    }
  }

  String sectionFlags(long value) {
    StringBuilder sb = new StringBuilder(4);
    if ((value & 0x2L) != 0) sb.append('A');
    if ((value & 0x4L) != 0) sb.append('X');
    if ((value & 0x1L) != 0) sb.append('W');
    if ((value & 0x20L) != 0) sb.append('S');
    if ((value & 0x40L) != 0) sb.append('I');
    if ((value & 0x10L) != 0) sb.append('M');
    if ((value & 0x80L) != 0) sb.append('L');
    return sb.length() == 0 ? "-" : sb.toString();
  }

  String segmentFlags(long value) {
    StringBuilder sb = new StringBuilder(3);
    if ((value & 0x4L) != 0) sb.append('R');
    if ((value & 0x2L) != 0) sb.append('W');
    if ((value & 0x1L) != 0) sb.append('X');
    return sb.length() == 0 ? "-" : sb.toString();
  }

  String symbolTypeName(int info) {
    switch (info & 0xf) {
      case 0:
        return "NOTYPE";
      case 1:
        return "OBJECT";
      case 2:
        return "FUNC";
      case 3:
        return "SECTION";
      case 4:
        return "FILE";
      case 5:
        return "COMMON";
      case 6:
        return "TLS";
      case 10:
        return "IFUNC";
      default:
        return "TYPE" + (info & 0xf);
    }
  }

  String symbolBindName(int info) {
    switch ((info >> 4) & 0xf) {
      case 0:
        return "LOCAL";
      case 1:
        return "GLOBAL";
      case 2:
        return "WEAK";
      case 10:
        return "UNIQUE";
      default:
        return "BIND" + ((info >> 4) & 0xf);
    }
  }

  private boolean readSections(byte[] d) {
    long shoff = is64 ? u64(d, 0x28) : u32(d, 0x20);
    int shentsize = u16(d, is64 ? 0x3a : 0x2e);
    int shnum = u16(d, is64 ? 0x3c : 0x30);
    int shstrndx = u16(d, is64 ? 0x3e : 0x32);
    if (shoff == 0) {
      return shnum == 0 && shstrndx == 0;
    }
    if (shnum == 0 || shnum > MAX_HEADERS || shstrndx >= shnum
        || shentsize < (is64 ? 64 : 40) || shoff < (is64 ? 64 : 52)
        || !inFile(d, shoff, (long) shnum * shentsize)) {
      return false;
    }
    List<RawSection> raw = new ArrayList<>(shnum);
    for (int i = 0; i < shnum; i++) {
      int base = (int) (shoff + (long) i * shentsize);
      RawSection s = new RawSection();
      s.nameOffset = (int) u32(d, base);
      s.type = (int) u32(d, base + 4);
      if (is64) {
        s.flags = u64(d, base + 8);
        s.addr = u64(d, base + 0x10);
        s.offset = u64(d, base + 0x18);
        s.size = u64(d, base + 0x20);
        s.link = (int) u32(d, base + 0x28);
        s.info = (int) u32(d, base + 0x2c);
        s.addralign = u64(d, base + 0x30);
        s.entsize = u64(d, base + 0x38);
      } else {
        s.flags = u32(d, base + 8);
        s.addr = u32(d, base + 0x0c);
        s.offset = u32(d, base + 0x10);
        s.size = u32(d, base + 0x14);
        s.link = (int) u32(d, base + 0x18);
        s.info = (int) u32(d, base + 0x1c);
        s.addralign = u32(d, base + 0x20);
        s.entsize = u32(d, base + 0x24);
      }
      raw.add(s);
    }
    if (shstrndx != 0) {
      RawSection str = raw.get(shstrndx);
      if (str.type != SHT_STRTAB || !inFile(d, str.offset, str.size)) {
        return false;
      }
      for (RawSection s : raw) {
        s.name = tableString(d, str.offset, str.size, s.nameOffset);
        if (s.name == null) {
          return false;
        }
      }
    }
    for (RawSection s : raw) {
      Section section =
          new Section(
              s.name, s.type, s.flags, s.addr, s.offset, s.size, s.link, s.info, s.addralign,
              s.entsize);
      sections.add(section);
      if (!section.name.isEmpty() && !sectionsByName.containsKey(section.name)) {
        sectionsByName.put(section.name, section);
      }
    }
    return true;
  }

  private boolean readSegments(byte[] d) {
    long phoff = is64 ? u64(d, 0x20) : u32(d, 0x1c);
    int phentsize = u16(d, is64 ? 0x36 : 0x2a);
    int phnum = u16(d, is64 ? 0x38 : 0x2c);
    if (phoff == 0) {
      return phnum == 0;
    }
    if (phnum == 0 || phnum > MAX_HEADERS || phentsize < (is64 ? 56 : 32)
        || phoff < (is64 ? 64 : 52) || !inFile(d, phoff, (long) phnum * phentsize)) {
      return false;
    }
    for (int i = 0; i < phnum; i++) {
      int base = (int) (phoff + (long) i * phentsize);
      int type = (int) u32(d, base);
      long flags;
      long offset;
      long vaddr;
      long paddr;
      long filesz;
      long memsz;
      long align;
      if (is64) {
        flags = u32(d, base + 4);
        offset = u64(d, base + 8);
        vaddr = u64(d, base + 0x10);
        paddr = u64(d, base + 0x18);
        filesz = u64(d, base + 0x20);
        memsz = u64(d, base + 0x28);
        align = u64(d, base + 0x30);
      } else {
        offset = u32(d, base + 4);
        vaddr = u32(d, base + 8);
        paddr = u32(d, base + 0xc);
        filesz = u32(d, base + 0x10);
        memsz = u32(d, base + 0x14);
        flags = u32(d, base + 0x18);
        align = u32(d, base + 0x1c);
      }
      segments.add(new Segment(type, flags, offset, vaddr, paddr, filesz, memsz, align));
    }
    return true;
  }

  private void readSymbols(byte[] d) {
    int recordsLeft = MAX_SYMBOL_RECORDS;
    int nameCharsLeft = MAX_SYMBOL_NAME_CHARS;
    int minEntrySize = is64 ? 24 : 16;
    for (Section sec : sections) {
      if (sec.type != SHT_SYMTAB && sec.type != SHT_DYNSYM) {
        continue;
      }
      long entrySize = sec.entsize == 0 ? minEntrySize : sec.entsize;
      Section str = sectionAt(sec.link);
      if (entrySize < minEntrySize || !inFile(d, sec.offset, sec.size)
          || sec.size % entrySize != 0 || !isStringTable(d, str)) {
        symbolsLimited = true;
        continue;
      }
      String table = sec.name.isEmpty() ? (sec.type == SHT_DYNSYM ? ".dynsym" : ".symtab") : sec.name;
      for (long i = 1; i < sec.size / entrySize; i++) {
        if (recordsLeft-- == 0) {
          symbolsLimited = true;
          return;
        }
        int base = (int) (sec.offset + i * entrySize);
        long nameOffset = u32(d, base);
        if (nameOffset == 0) {
          continue;
        }
        String name = tableString(d, str.offset, str.size, nameOffset);
        if (name == null) {
          symbolsLimited = true;
          continue;
        }
        if (name.isEmpty()) {
          continue;
        }
        nameCharsLeft -= name.length();
        if (nameCharsLeft < 0) {
          symbolsLimited = true;
          return;
        }
        long value = is64 ? u64(d, base + 8) : u32(d, base + 4);
        long size = is64 ? u64(d, base + 16) : u32(d, base + 8);
        int info = d[base + (is64 ? 4 : 12)] & 0xff;
        int other = d[base + (is64 ? 5 : 13)] & 0xff;
        int shndx = u16(d, base + (is64 ? 6 : 14));
        symbols.add(new Symbol(name, value, size, info, other, shndx, table));
      }
    }
  }

  private void readDynamic(byte[] d) {
    int entrySize = is64 ? 16 : 8;
    // 对装载器来说，动态表来自程序头，不应被区段表中的另一份数据覆盖。
    for (Segment segment : segments) {
      if (segment.type == PT_DYNAMIC) {
        hasDynamic = true;
        if (segment.offset >= 0 && segment.filesz >= entrySize && segment.filesz % entrySize == 0
            && mappedOffset(d, segment.vaddr, segment.filesz) == segment.offset) {
          parseDynamicEntries(d, segment.offset, segment.filesz, null);
        } else {
          dynamicIncomplete = true;
        }
        return;
      }
    }
    for (Section section : sections) {
      if (section.type == SHT_DYNAMIC) {
        hasDynamic = true;
        Section str = sectionAt(section.link);
        if (type != ET_EXEC && type != ET_DYN && section.size >= entrySize
            && inFile(d, section.offset, section.size) && isStringTable(d, str)) {
          parseDynamicEntries(d, section.offset, section.size, str);
          return;
        }
      }
    }
    dynamicIncomplete = hasDynamic;
  }

  private void parseDynamicEntries(byte[] d, long offset, long size, Section stringSection) {
    int entrySize = is64 ? 16 : 8;
    long strtabAddr = 0;
    long strtabSize = 0;
    boolean hasStrtabAddr = false;
    boolean terminated = false;
    List<DynamicEntry> strings = new ArrayList<>();
    for (long i = 0; i < Math.min(size / entrySize, MAX_DYNAMIC_RECORDS); i++) {
      int base = (int) (offset + i * entrySize);
      long tag = is64 ? u64(d, base) : u32(d, base);
      if (tag == DT_NULL) {
        terminated = true;
        break;
      }
      long value = is64 ? u64(d, base + 8) : u32(d, base + 4);
      if (tag == DT_STRTAB) {
        strtabAddr = value;
        hasStrtabAddr = true;
      } else if (tag == DT_STRSZ) {
        strtabSize = value;
      } else if (tag == DT_NEEDED || tag == DT_SONAME || tag == DT_RPATH || tag == DT_RUNPATH) {
        strings.add(new DynamicEntry(tag, value));
      }
    }
    dynamicIncomplete = !terminated;
    if (strings.isEmpty()) {
      return;
    }
    long strOffset;
    if (stringSection != null) {
      strOffset = stringSection.offset;
      strtabSize = stringSection.size;
    } else {
      strOffset = hasStrtabAddr ? mappedOffset(d, strtabAddr, strtabSize) : -1;
    }
    if (strOffset < 0) {
      dynamicIncomplete = true;
      return;
    }
    for (DynamicEntry item : strings) {
      String value = tableString(d, strOffset, strtabSize, item.value);
      if (value == null || (value.isEmpty() && item.tag == DT_NEEDED)) {
        dynamicIncomplete = true;
        continue;
      }
      if (item.tag == DT_NEEDED) {
        needed.add(value);
      } else if (item.tag == DT_SONAME && soname.isEmpty()) {
        soname = value;
      } else if (item.tag == DT_RPATH && rpath.isEmpty()) {
        rpath = value;
      } else if (item.tag == DT_RUNPATH && runpath.isEmpty()) {
        runpath = value;
      }
    }
  }

  private long mappedOffset(byte[] d, long address, long size) {
    if (size <= 0) {
      return -1;
    }
    for (Segment s : segments) {
      long delta = address - s.vaddr;
      if (s.type == PT_LOAD && inFile(d, s.offset, s.filesz)
          && Long.compareUnsigned(address, s.vaddr) >= 0
          && size <= s.filesz && Long.compareUnsigned(delta, s.filesz - size) <= 0) {
        return s.offset + delta;
      }
    }
    return -1;
  }

  static boolean inFile(byte[] data, long offset, long size) {
    return offset >= 0 && size >= 0 && offset <= data.length && size <= data.length - offset;
  }

  private static boolean isStringTable(byte[] d, Section section) {
    return section != null && section.type == SHT_STRTAB && inFile(d, section.offset, section.size);
  }

  /** 只读表内完整、有终止符且未超过上限的字符串。 */
  private static String tableString(byte[] d, long offset, long size, long index) {
    if (index < 0 || index >= size) {
      return null;
    }
    int start = (int) (offset + index);
    int end = (int) Math.min(offset + size, (long) start + MAX_STRING_BYTES + 1);
    for (int pos = start; pos < end; pos++) {
      if (d[pos] == 0) {
        return new String(d, start, pos - start, StandardCharsets.UTF_8);
      }
    }
    return null;
  }

  private static int u16(byte[] d, int off) {
    return ParseUtil.u16(d, off);
  }

  private static long u32(byte[] d, int off) {
    return ParseUtil.u32(d, off) & 0xffffffffL;
  }

  private static long u64(byte[] d, int off) {
    return ParseUtil.u64(d, off);
  }

}
