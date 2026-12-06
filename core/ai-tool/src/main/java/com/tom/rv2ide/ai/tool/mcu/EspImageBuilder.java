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

package com.tom.rv2ide.ai.tool.mcu;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/**
 * ELF → ESP32 app 镜像转换（ESP-IDF esptool image 格式，纯 Java）。
 *
 * <p><b>为什么需要它</b>：编译侧（proot 里的 espressif 工具链）产出的是
 * ELF；但烧到 flash 的必须是 ESP 镜像格式——24 字节镜像头（magic 0xE9、
 * 段数、entry）+ 每段 8 字节描述符 + 段数据 + XOR 校验和。这层转换在
 * ESP-IDF 里由 esptool.py 做（手机上没有）；JVM 实现 200 行，且**可以
 * 单测钉死格式**。
 *
 * <p><b>镜像格式</b>（esp_image_header_t，小端）：
 * <pre>
 *   byte 0:     magic 0xE9
 *   byte 1:     segment count
 *   byte 2:     spi_mode（0=QIO）
 *   byte 3:     spi_speed(高半字节)/spi_size(低半字节)
 *   byte 4-7:   entry 地址
 *   byte 8:     wp_pin（0xEE=扩展头）
 *   byte 9-11:  chip pin 配置（0=默认）
 *   byte 12-13: min chip rev
 *   byte 14-15: max chip rev（0xFFFF）
 *   byte 16-17: reserved
 *   byte 18:    hash_appended
 *   byte 19-23: 头 SHA（未用）
 *   段 × n:  load_addr(4B) + data_len(4B) + data + 0xFF pad(对齐4)
 *   尾:       XOR 校验和 1 字节（0xEF seed，段数据逐字节）
 * </pre>
 *
 * <p><b>只装段</b>：PROGBITS 且地址非 0 的段（.text/.data/.rodata），
 * 跳过 .bss（NOBITS）与注释段。Xtensa 的 .literal 与 .text 已在链接
 * 脚本里同段放（l32r ±256KB 约束由链接侧保证）。
 */
public final class EspImageBuilder {

  private EspImageBuilder() {}

  /** 转换结果。 */
  public static final class Image {
    public final byte[] bytes;
    public final long entry;
    public final int segmentCount;
    public final List<Segment> segments;

    Image(byte[] bytes, long entry, int segmentCount, List<Segment> segments) {
      this.bytes = bytes;
      this.entry = entry;
      this.segmentCount = segmentCount;
      this.segments = segments;
    }
  }

  /** 一个可装段。 */
  public static final class Segment {
    public final long address;
    public final byte[] data;

    Segment(long address, byte[] data) {
      this.address = address;
      this.data = data;
    }
  }

  /** ELF 不符合预期时抛出（转换器只接受已链接的 ET_EXEC）。 */
  public static final class ElfFormatException extends IOException {
    public ElfFormatException(String message) {
      super(message);
    }
  }

  /**
   * 把 Xtensa/RISC-V ELF 转成可烧的 ESP app 镜像。
   *
   * @param elf ELF 字节（ET_EXEC，非 PIE）
   * @param entry 入口地址（ELF 的 e_entry；传 -1 用 ELF 自带值）
   */
  public static Image build(byte[] elf, long entryOverride) throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN);
    // ---- ELF 头 ----
    if (elf.length < 52 || elf[0] != 0x7F || elf[1] != 'E' || elf[2] != 'L' || elf[3] != 'F') {
      throw new ElfFormatException("不是 ELF 文件");
    }
    int eiClass = elf[4] & 0xFF;
    if (eiClass == 1) { // ELF32（Xtensa ESP 工具链是 32 位）
      if (elf.length < 52) throw new ElfFormatException("ELF32 头不完整");
      short type = buf.getShort(16);
      if (type != 2) {
        throw new ElfFormatException("不是 ET_EXEC（可执行文件）——PIE/目标文件不能转镜像，先链接");
      }
      long entry = entryOverride >= 0 ? entryOverride : Integer.toUnsignedLong(buf.getInt(24));
      int phoff = buf.getInt(28);
      short phentsize = buf.getShort(42);
      short phnum = buf.getShort(44);
      return assemble(elf, entry, phoff, phentsize, phnum, true);
    }
    if (eiClass == 2) { // ELF64（RISC-V 工具链有 64 位 host 产物；目标文件仍 32 位，兜底）
      if (elf.length < 64) throw new ElfFormatException("ELF64 头不完整");
      short type = buf.getShort(16);
      if (type != 2) {
        throw new ElfFormatException("不是 ET_EXEC——先链接");
      }
      long entry = entryOverride >= 0 ? entryOverride : buf.getLong(24);
      long phoff = buf.getLong(32);
      short phentsize = buf.getShort(54);
      short phnum = buf.getShort(56);
      return assemble(elf, entry, (int) phoff, phentsize, phnum, false);
    }
    throw new ElfFormatException("未知 ELF class " + eiClass);
  }

  /** 遍历 program header 收集 PT_LOAD 段并拼镜像。 */
  private static Image assemble(byte[] elf, long entry, int phoff, int phentsize, int phnum,
      boolean elf32) throws IOException {
    ByteBuffer buf = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN);
    List<Segment> segments = new ArrayList<>();
    for (int i = 0; i < phnum; i++) {
      int off = phoff + i * phentsize;
      if (off + (elf32 ? 32 : 56) > elf.length) {
        throw new ElfFormatException("program header 越界");
      }
      int pType = buf.getInt(off);
      if (pType != 1) continue; // 只要 PT_LOAD
      long vaddr;
      long offset;
      long filesz;
      if (elf32) {
        offset = Integer.toUnsignedLong(buf.getInt(off + 4));
        vaddr = Integer.toUnsignedLong(buf.getInt(off + 8));
        filesz = Integer.toUnsignedLong(buf.getInt(off + 16));
      } else {
        offset = buf.getLong(off + 8);
        vaddr = buf.getLong(off + 16);
        filesz = buf.getLong(off + 32);
      }
      if (filesz == 0 || vaddr == 0) continue; // 空段与 0 地址段跳过
      if (offset + filesz > elf.length) {
        throw new ElfFormatException("段数据越界: offset=" + offset + " size=" + filesz);
      }
      byte[] data = new byte[(int) filesz];
      System.arraycopy(elf, (int) offset, data, 0, (int) filesz);
      segments.add(new Segment(vaddr, data));
    }
    if (segments.isEmpty()) {
      throw new ElfFormatException("没有可装载段（PT_LOAD 为空）");
    }
    // 段按地址排序（镜像段顺序要求递增）。
    segments.sort((a, b) -> Long.compare(a.address, b.address));

    // ---- 镜像头 ----
    ByteArrayOutputStream out = new ByteArrayOutputStream(64 + segments.stream()
        .mapToInt(s -> 8 + s.data.length + 4).sum());
    out.write(0xE9);
    out.write(segments.size());
    out.write(0);   // spi_mode QIO
    out.write(0x1F); // DIO + size nibble（保守组合，与出厂 bootloader 兼容面最大）
    writeIntLE(out, (int) entry);
    out.write(0xEE); // wp_pin extended
    out.write(0); out.write(0); out.write(0); // chip pins 默认
    writeShortLE(out, 0);        // min chip rev
    writeShortLE(out, 0xFFFF);   // max chip rev
    writeShortLE(out, 0);        // reserved
    out.write(0);   // hash_appended
    out.write(0); out.write(0); out.write(0); out.write(0); out.write(0); // 头 SHA 占位

    // ---- 段 ----
    int checksum = 0xEF;
    for (Segment seg : segments) {
      writeIntLE(out, (int) seg.address);
      writeIntLE(out, seg.data.length);
      out.write(seg.data, 0, seg.data.length);
      int pad = (4 - seg.data.length % 4) % 4; // Java 负数取模陷阱：(-n)%4 为负
      for (int p = 0; p < pad; p++) out.write(0xFF);
      for (byte b : seg.data) checksum ^= (b & 0xFF);
      for (int p = 0; p < pad; p++) checksum ^= 0xFF;
    }
    out.write(checksum & 0xFF);
    // 16 字节对齐填充（flash 写粒度）。
    byte[] body = out.toByteArray();
    int pad16 = (16 - body.length % 16) % 16;
    byte[] image = new byte[body.length + pad16];
    System.arraycopy(body, 0, image, 0, body.length);
    for (int i = body.length; i < image.length; i++) image[i] = (byte) 0xFF;
    return new Image(image, entry, segments.size(), segments);
  }

  private static void writeIntLE(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >> 8) & 0xFF);
    out.write((value >> 16) & 0xFF);
    out.write((value >> 24) & 0xFF);
  }

  private static void writeShortLE(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >> 8) & 0xFF);
  }

  /** 简单探测镜像 chip_id（扩展头 0x18 偏移；ESP-IDF v4+）。已知：esp32=0,s2=2,c3=5,s3=9。 */
  public static String chipOfImage(byte[] appImage) {
    if (appImage == null || appImage.length < 0x20 || (appImage[0] & 0xFF) != 0xE9) {
      return null;
    }
    int chipId = (appImage[0x18] & 0xFF) | ((appImage[0x19] & 0xFF) << 8);
    switch (chipId) {
      case 0: return "esp32";
      case 2: return "esp32s2";
      case 5: return "esp32c3";
      case 9: return "esp32s3";
      default: return null;
    }
  }

  /** XOR 校验和算法复述（校验已有镜像；测试用）。 */
  static int xorChecksum(byte[] data) {
    int checksum = 0xEF;
    for (byte b : data) checksum ^= (b & 0xFF);
    return checksum & 0xFF;
  }

  static String ascii(byte[] data, int off, int len) {
    return new String(data, off, len, StandardCharsets.US_ASCII);
  }
}
