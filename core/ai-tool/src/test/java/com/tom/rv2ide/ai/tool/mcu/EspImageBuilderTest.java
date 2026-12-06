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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.mcu.EspImageBuilder.ElfFormatException;
import com.tom.rv2ide.ai.tool.mcu.EspImageBuilder.Image;
import com.tom.rv2ide.ai.tool.mcu.EspImageBuilder.Segment;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import org.junit.jupiter.api.Test;

/**
 * ELF → ESP app 镜像转换的字节级验证。
 *
 * <p><b>测试输入是真实产物</b>：hello-esp32s3.elf 由 espressif 官方
 * xtensa-esp32s3-elf-gcc 16.2.0 编译（WSL 里产出），entry=0x40378074、
 * 单段 text。对着它断言镜像字节 = 对着 esptool 的输出格式断言。
 */
final class EspImageBuilderTest {

  private static byte[] realElf() throws IOException {
    try (InputStream in = EspImageBuilderTest.class
        .getResourceAsStream("/mcu/hello-esp32s3.elf")) {
      assertNotNull(in, "测试资源 hello-esp32s3.elf 缺失");
      return in.readAllBytes();
    }
  }

  @Test
  void buildsValidImageFromRealElf() throws IOException {
    Image image = EspImageBuilder.build(realElf(), -1);
    // 头。
    assertEquals(0xE9, image.bytes[0] & 0xFF, "magic");
    assertEquals(1, image.bytes[1] & 0xFF, "单段");
    assertEquals(0x40378074L, image.entry, "entry 是 ELF 的 _start");
    // 段。
    assertEquals(1, image.segmentCount);
    assertEquals(1, image.segments.size());
    Segment seg = image.segments.get(0);
    assertEquals(0x40378000L, seg.address);
    assertEquals(176, seg.data.length, "text 段 176 字节（gcc 产物）");
    // 段数据与 ELF 里的 PT_LOAD 内容一致。
    ByteBuffer elfBuf = ByteBuffer.wrap(realElf()).order(ByteOrder.LITTLE_ENDIAN);
    int phoff = elfBuf.getInt(28);
    int offset = elfBuf.getInt(phoff + 4);
    byte[] expect = new byte[176];
    System.arraycopy(realElf(), offset, expect, 0, 176);
    assertArrayEquals(expect, seg.data);
  }

  @Test
  void imageLayoutMatchesEspFormat() throws IOException {
    Image image = EspImageBuilder.build(realElf(), -1);
    byte[] b = image.bytes;
    // 头 24 字节。
    assertEquals(0xE9, b[0] & 0xFF);
    assertEquals(1, b[1] & 0xFF);
    // entry 小端在 4-7。
    assertEquals(0x74, b[4] & 0xFF);
    assertEquals(0x80, b[5] & 0xFF);
    assertEquals(0x37, b[6] & 0xFF);
    assertEquals(0x40, b[7] & 0xFF);
    // wp_pin 扩展。
    assertEquals(0xEE, b[8] & 0xFF);
    // max chip rev 全 FF。
    assertEquals(0xFF, b[14] & 0xFF);
    assertEquals(0xFF, b[15] & 0xFF);
    // 段头在 24：load_addr。
    assertEquals(0x00, b[24] & 0xFF);
    assertEquals(0x80, b[25] & 0xFF);
    assertEquals(0x37, b[26] & 0xFF);
    assertEquals(0x40, b[27] & 0xFF);
    // data_len 在 28（176 = 0xB0）。
    assertEquals(0xB0, b[28] & 0xFF);
    assertEquals(0x00, b[29] & 0xFF);
    // 校验和位置：24 + 8 + 176 = 208。
    int checksum = 0xEF;
    for (int i = 32; i < 32 + 176; i++) checksum ^= (b[i] & 0xFF);
    assertEquals(checksum & 0xFF, b[208] & 0xFF, "XOR 校验和（0xEF seed）");
    // 总长 16 对齐。
    assertEquals(0, image.bytes.length % 16);
  }

  @Test
  void rejectsNonElfInput() {
    assertThrows(ElfFormatException.class,
        () -> EspImageBuilder.build(new byte[] {1, 2, 3, 4}, -1));
  }

  @Test
  void rejectsNotLinkedObject() throws IOException {
    // 构造 ET_REL 的假 ELF32 头（type=1）。
    byte[] elf = realElf();
    ByteBuffer buf = ByteBuffer.wrap(elf).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort(16, (short) 1); // ET_REL
    assertThrows(ElfFormatException.class, () -> EspImageBuilder.build(elf, -1));
  }

  @Test
  void entryOverrideWins() throws IOException {
    Image image = EspImageBuilder.build(realElf(), 0x12345678L);
    assertEquals(0x12345678L, image.entry);
  }

  @Test
  void segmentsAreSortedByAddress() throws IOException {
    // 真实 ELF 只有单段；排序逻辑用两段 ELF32 验证——构造一个。
    // 最小合法 ELF32：头 52 + 2 个 program header（32 each）+ 段数据。
    ByteBuffer elf = ByteBuffer.allocate(52 + 64 + 64).order(ByteOrder.LITTLE_ENDIAN);
    elf.put(new byte[] {0x7F, 'E', 'L', 'F'});
    elf.put(4, (byte) 1);   // ELF32
    elf.put(5, (byte) 1);   // LE
    elf.putShort(16, (short) 2);  // ET_EXEC
    elf.putInt(24, 0x40000000);   // entry
    elf.putInt(28, 52);           // phoff
    elf.putShort(42, (short) 32); // phentsize
    elf.putShort(44, (short) 2);  // phnum
    // 段 2（高地址）在前（乱序放）。数据区在两个 phdr 之后（116 起）。
    putPhdr(elf, 52, 0x40100000, 116 + 16, 16);
    putPhdr(elf, 52 + 32, 0x40000000, 116, 16);
    // 数据：低地址段 0x11×16 @116；高地址段 0x22×16 @132。
    for (int i = 0; i < 16; i++) elf.put(116 + i, (byte) 0x11);
    for (int i = 0; i < 16; i++) elf.put(116 + 16 + i, (byte) 0x22);

    Image image = EspImageBuilder.build(elf.array(), -1);
    assertEquals(2, image.segments.size());
    // 排序后低地址在前。
    assertTrue(image.segments.get(0).address < image.segments.get(1).address,
        "段按地址升序");
    assertEquals(0x40000000L, image.segments.get(0).address);
    assertEquals((byte) 0x11, image.segments.get(0).data[0]);
    assertEquals((byte) 0x22, image.segments.get(1).data[0]);
  }

  private static void putPhdr(ByteBuffer elf, int off, long vaddr, int fileOff, int size) {
    elf.putInt(off, 1);          // PT_LOAD
    elf.putInt(off + 4, fileOff);
    elf.putInt(off + 8, (int) vaddr);
    elf.putInt(off + 16, size);
  }

  @Test
  void chipOfImageRecognizesKnownIds() {
    // 构造带 chip_id 的镜像头。
    for (int[] pair : new int[][] {{0, 0}, {2, 2}, {5, 5}, {9, 9}}) {
      byte[] image = new byte[32];
      image[0] = (byte) 0xE9;
      image[0x18] = (byte) pair[0];
      String chip = EspImageBuilder.chipOfImage(image);
      String expected = pair[1] == 0 ? "esp32"
          : pair[1] == 2 ? "esp32s2"
          : pair[1] == 5 ? "esp32c3" : "esp32s3";
      assertEquals(expected, chip);
    }
  }

  @Test
  void chipOfImageRejectsGarbage() {
    assertEquals(null, EspImageBuilder.chipOfImage(new byte[8]));
    assertEquals(null, EspImageBuilder.chipOfImage(null));
    byte[] notEsp = new byte[32];
    notEsp[0] = 0x42;
    assertEquals(null, EspImageBuilder.chipOfImage(notEsp));
  }
}
