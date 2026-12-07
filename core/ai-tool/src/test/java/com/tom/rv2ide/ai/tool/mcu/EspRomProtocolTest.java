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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.ProtocolException;
import com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.Response;
import java.io.ByteArrayOutputStream;
import org.junit.jupiter.api.Test;

/**
 * ESP32 ROM loader 命令帧的字节级布局。
 *
 * <p><b>为什么值得钉住</b>：帧头 8 字节的字段顺序、小端、checksum 语义
 * 全部是 ROM 固化协议——错一个字节芯片不应答，且错误只表现为「超时」。
 * 这些断言对着 espressif 协议文档的示例帧（READ_REG trace）写，
 * 一次钉住永不漂移。
 */
final class EspRomProtocolTest {

  @Test
  void commandFrameLayoutMatchesDoc() {
    // 文档 trace 示例：READ_REG(0x0a)，data=00100040（地址 0x40001000），
    // 线上帧 c0 00 0a 04 00000000 00100040 c0。
    byte[] frame = EspRomProtocol.command(EspRomProtocol.CMD_READ_REG,
        new byte[] {0x00, 0x10, 0x00, 0x40}, 0);
    byte[] expected = {0x00, 0x0A, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x10, 0x00, 0x40};
    assertArrayEquals(expected, frame);
    // SLIP 编码后与文档 trace 完全一致。
    byte[] wire = SlipCodec.encode(frame);
    assertArrayEquals(
        new byte[] {(byte) 0xC0, 0x00, 0x0A, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00,
            0x00, 0x10, 0x00, 0x40, (byte) 0xC0},
        wire);
  }

  @Test
  void syncDataMatchesDoc() {
    // 36 字节：07 07 12 20 + 32×0x55（文档原文）。
    byte[] data = EspRomProtocol.syncData();
    assertEquals(36, data.length);
    assertArrayEquals(new byte[] {0x07, 0x07, 0x12, 0x20},
        java.util.Arrays.copyOf(data, 4));
    for (int i = 4; i < 36; i++) {
      assertEquals(0x55, data[i] & 0xFF, "byte " + i);
    }
  }

  @Test
  void flashBeginDataIsLittleEndianWordsWithEncryptedFlag() {
    // S3 扩展格式：5 个 word（含尾部 encrypted=0）。
    byte[] data = EspRomProtocol.flashBeginData(0x8000, 2, 0x400, 0x10000);
    assertEquals(20, data.length);
    assertEquals(0x8000, (int) EspRomProtocol.readIntLE(data, 0));
    assertEquals(2, (int) EspRomProtocol.readIntLE(data, 4));
    assertEquals(0x400, (int) EspRomProtocol.readIntLE(data, 8));
    assertEquals(0x10000, (int) EspRomProtocol.readIntLE(data, 12));
    assertEquals(0, (int) EspRomProtocol.readIntLE(data, 16), "encrypted=0");
  }

  @Test
  void dataChecksumIsXorWithEfSeed() {
    // 文档：seed 0xEF，逐字节 XOR，8 位结果。
    // "AB" = 0x41 0x42 → 0xEF^0x41^0x42 = 0xEC。
    assertEquals(0xEC, EspRomProtocol.dataChecksum(new byte[] {'A', 'B'}));
    // 空数据 = seed 本身。
    assertEquals(0xEF, EspRomProtocol.dataChecksum(new byte[0]));
  }

  @Test
  void parseResponseReadsDirectionCommandSizeValue() throws Exception {
    // 文档 trace 的响应：01 0a 04 00 0000 0000（READ_REG 回 0）。
    byte[] frame = {0x01, 0x0A, 0x04, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00, 0x00};
    Response response = EspRomProtocol.parseResponse(frame);
    assertEquals(0x0A, response.command);
    assertEquals(0, response.value);
    assertEquals(4, response.data.length);
  }

  @Test
  void parseResponseRejectsWrongDirection() throws Exception {
    byte[] frame = new byte[8];
    frame[0] = 0x00; // 请求方向，不是响应
    assertThrows(ProtocolException.class, () -> EspRomProtocol.parseResponse(frame));
  }

  @Test
  void checkStatusThrowsWithRomErrorText() throws Exception {
    // status=1 error=0x08（flash 写错误）→ 异常文案要带可读语义。
    // 帧头 8 字节 + data 8 字节；data 尾部 4 字节 = status/error/保留/保留。
    Response bad = EspRomProtocol.parseResponse(
        new byte[] {0x01, 0x02, 0x08, 0x00, 0, 0, 0, 0, 0, 0, 0, 0, 1, 0x08, 0, 0});
    ProtocolException e =
        assertThrows(ProtocolException.class, () -> EspRomProtocol.checkStatus(bad));
    assertTrue(e.getMessage().contains("flash 写入错误"), e.getMessage());
  }

  @Test
  void parseRomMd5Takes32HexAsciiBytes() throws Exception {
    // ESP32 ROM 的 MD5 响应是 32 字节 hex ASCII + 4 状态字节（stub 才是 16 裸字节）。
    String hex = "0123456789abcdef0123456789abcdef";
    ByteArrayOutputStream data = new ByteArrayOutputStream();
    data.write(hex.getBytes(java.nio.charset.StandardCharsets.US_ASCII), 0, 32);
    data.write(new byte[] {0, 0, 0, 0}, 0, 4);
    byte[] frame = new byte[8 + 36];
    frame[0] = 0x01;
    frame[1] = 0x13;
    frame[2] = 36;
    System.arraycopy(data.toByteArray(), 0, frame, 8, 36);
    Response response = EspRomProtocol.parseResponse(frame);
    assertEquals(hex, EspRomProtocol.parseRomMd5(response));
  }

  @Test
  void spiSetParamsSendsEsptoolValues() {
    byte[] data = EspRomProtocol.spiSetParamsData(4 * 1024 * 1024);
    assertEquals(24, data.length);
    assertEquals(0, (int) EspRomProtocol.readIntLE(data, 0)); // id
    assertEquals(4 * 1024 * 1024, (int) EspRomProtocol.readIntLE(data, 4)); // 总大小
    assertEquals(0x10000, (int) EspRomProtocol.readIntLE(data, 8)); // block 64K
    assertEquals(0x1000, (int) EspRomProtocol.readIntLE(data, 12)); // sector 4K
    assertEquals(0x100, (int) EspRomProtocol.readIntLE(data, 16)); // page 256
    assertEquals(0xFFFF, (int) EspRomProtocol.readIntLE(data, 20)); // status mask
  }

  @Test
  void spiAttachIsEightBytesForRomLoader() {
    // ROM loader 要 8 字节（连接值 + legacy 标志），stub 只要 4——这里钉 ROM。
    assertEquals(8, EspRomProtocol.spiAttachData().length);
  }
}
