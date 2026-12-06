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
 * You should have received a copy of the GNU General General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.tool.mcu;

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

/**
 * AN3155 协议帧的字节级布局（对照 stm32flash 逐字节核对）。
 */
final class Stm32RomProtocolTest {

  @Test
  void commandIsBytePlusComplement() {
    // 命令帧 = cmd ^ 0xFF（stm32flash: buf[1] = cmd ^ 0xFF）。
    assertArrayEquals(new byte[] {0x00, (byte) 0xFF}, Stm32RomProtocol.command(0x00));
    assertArrayEquals(new byte[] {0x31, (byte) 0xCE}, Stm32RomProtocol.command(0x31));
    assertArrayEquals(new byte[] {0x43, (byte) 0xBC}, Stm32RomProtocol.command(0x43));
  }

  @Test
  void addressIsBigEndianPlusXor() {
    // 0x08000000 → 08 00 00 00 08（大端 + 4 字节 XOR）。
    assertArrayEquals(new byte[] {0x08, 0x00, 0x00, 0x00, 0x08},
        Stm32RomProtocol.address(0x08000000L));
    // 0x08000123 → 08 00 01 23 ^ = 0x2A。
    assertArrayEquals(new byte[] {0x08, 0x00, 0x01, 0x23, 0x2A},
        Stm32RomProtocol.address(0x08000123L));
  }

  @Test
  void writeBlockCarriesLengthMinusOneAndXor() {
    // 4 字节数据 [AA BB CC DD]：帧 = [03][AA BB CC DD][03^AA^BB^CC^DD]。
    byte[] out = Stm32RomProtocol.writeBlock(new byte[] {(byte) 0xAA, (byte) 0xBB,
        (byte) 0xCC, (byte) 0xDD});
    assertArrayEquals(new byte[] {0x03, (byte) 0xAA, (byte) 0xBB, (byte) 0xCC,
        (byte) 0xDD, 0x03 ^ 0xAA ^ 0xBB ^ 0xCC ^ 0xDD}, out);
  }

  @Test
  void writeBlockPadsToFourWithFFAndXorIncludesPad() {
    // 2 字节数据 [01 02]：对齐补 FF → [01 02 FF FF]，校验含 pad（stm32flash 同款）。
    byte[] out = Stm32RomProtocol.writeBlock(new byte[] {0x01, 0x02});
    assertEquals(6, out.length); // 总长 = 1 + 4 + 1
    assertArrayEquals(new byte[] {0x03, 0x01, 0x02, (byte) 0xFF, (byte) 0xFF,
        (byte) (0x03 ^ 0x01 ^ 0x02 ^ 0xFF ^ 0xFF)}, out);
  }

  @Test
  void writeBlockMaxLengthIs256() {
    byte[] data = new byte[256];
    byte[] out = Stm32RomProtocol.writeBlock(data);
    assertEquals(0xFF, out[0] & 0xFF);
    assertEquals(258, out.length); // 1 + 256 + 1
  }

  @Test
  void lengthByteIsMinusOne() {
    assertEquals(0x00, Stm32RomProtocol.lengthByte(1));
    assertEquals((byte) 0xFF, Stm32RomProtocol.lengthByte(256));
    assertEquals(0x0F, Stm32RomProtocol.lengthByte(16));
  }

  @Test
  void lengthByteRejectsOutOfRange() {
    assertThrows(IllegalArgumentException.class, () -> Stm32RomProtocol.lengthByte(0));
    assertThrows(IllegalArgumentException.class, () -> Stm32RomProtocol.lengthByte(257));
  }

  @Test
  void ackBytesMatchSpec() {
    assertEquals(0x79, Stm32RomProtocol.ACK);
    assertEquals(0x1F, Stm32RomProtocol.NACK);
    assertEquals(0x76, Stm32RomProtocol.BUSY);
    assertEquals(0x7F, Stm32RomProtocol.CMD_INIT);
  }
}
