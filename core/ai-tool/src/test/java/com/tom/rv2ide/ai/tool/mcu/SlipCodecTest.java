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
import static org.junit.jupiter.api.Assertions.assertNull;

import java.util.Random;
import org.junit.jupiter.api.Test;

/**
 * SLIP 编解码的往返正确性。
 *
 * <p><b>为什么值得钉住</b>：烧录协议的每一帧都过这里——转义错一个字节，
 * 芯片就回校验错或直接不应答，且现场排查极难（症状只是「SYNC 失败」）。
 * 协议是 ROM 固化的永不升级，这些测试一次写对就永远有效。
 */
final class SlipCodecTest {

  @Test
  void encodeWrapsWithEndMarkers() {
    byte[] out = SlipCodec.encode(new byte[] {0x01, 0x02});
    assertArrayEquals(new byte[] {(byte) 0xC0, 0x01, 0x02, (byte) 0xC0}, out);
  }

  @Test
  void encodeEscapesEndAndEsc() {
    // 0xC0 → DB DC，0xDB → DB DD（协议文档原文）。
    byte[] out = SlipCodec.encode(new byte[] {(byte) 0xC0, (byte) 0xDB, 0x55});
    assertArrayEquals(
        new byte[] {(byte) 0xC0, (byte) 0xDB, (byte) 0xDC, (byte) 0xDB, (byte) 0xDD, 0x55,
            (byte) 0xC0},
        out);
  }

  @Test
  void decodeRoundTripsRandomPayloads() {
    // 全字节值域随机：转义必须对任何字节组合往返无损。
    Random random = new Random(42);
    for (int round = 0; round < 200; round++) {
      byte[] payload = new byte[round % 97 + 1];
      random.nextBytes(payload);
      byte[] wire = SlipCodec.encode(payload);
      SlipCodec.DecodeResult result = SlipCodec.decode(wire, 0, wire.length);
      assertArrayEquals(payload, result.payload, "round " + round);
      assertEquals(wire.length, result.consumed);
    }
  }

  @Test
  void decodeSkipsGarbageBeforeFrameStart() {
    // 复位后 boot ROM 会吐非 SLIP 启动日志，读循环必须能跳过垃圾。
    byte[] wire = SlipCodec.encode(new byte[] {0x07, 0x07, 0x12, 0x20});
    byte[] withGarbage = new byte[wire.length + 5];
    withGarbage[0] = 'r';
    withGarbage[1] = 's';
    withGarbage[2] = 't';
    withGarbage[3] = ':';
    withGarbage[4] = '\n';
    System.arraycopy(wire, 0, withGarbage, 5, wire.length);
    SlipCodec.DecodeResult result = SlipCodec.decode(withGarbage, 0, withGarbage.length);
    assertArrayEquals(new byte[] {0x07, 0x07, 0x12, 0x20}, result.payload);
    assertEquals(withGarbage.length, result.consumed);
  }

  @Test
  void decodeReturnsNullWhenFrameIncomplete() {
    byte[] wire = SlipCodec.encode(new byte[] {1, 2, 3, 4, 5});
    // 只有前半：有头无尾。
    byte[] half = java.util.Arrays.copyOf(wire, 4);
    SlipCodec.DecodeResult result = SlipCodec.decode(half, 0, half.length);
    assertNull(result.payload);
    // 消费掉的是垃圾 + 头（1 字节）。
    assertEquals(1, result.consumed);
  }

  @Test
  void decodeConsumesAllWhenNoStartMarker() {
    byte[] garbage = {0x41, 0x42, 0x43};
    SlipCodec.DecodeResult result = SlipCodec.decode(garbage, 0, garbage.length);
    assertNull(result.payload);
    assertEquals(3, result.consumed);
  }

  @Test
  void decodeHandlesTwoFramesInOneBuffer() {
    // SYNC 应答常成串出现（芯片连发多帧），一次读进一 buffer 要能逐帧解。
    byte[] frame1 = SlipCodec.encode(new byte[] {1, 2});
    byte[] frame2 = SlipCodec.encode(new byte[] {3, 4});
    byte[] both = new byte[frame1.length + frame2.length];
    System.arraycopy(frame1, 0, both, 0, frame1.length);
    System.arraycopy(frame2, 0, both, frame1.length, frame2.length);
    SlipCodec.DecodeResult first = SlipCodec.decode(both, 0, both.length);
    assertArrayEquals(new byte[] {1, 2}, first.payload);
    SlipCodec.DecodeResult second =
        SlipCodec.decode(both, first.consumed, both.length - first.consumed);
    assertArrayEquals(new byte[] {3, 4}, second.payload);
  }
}
