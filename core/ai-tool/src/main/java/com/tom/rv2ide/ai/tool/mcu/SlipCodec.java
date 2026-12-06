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

/**
 * ESP ROM 串口烧录协议的 SLIP 帧编解码。
 *
 * <p><b>为什么自己写而不是引库</b>：ESP32 ROM loader 的 SLIP 是标准 RFC 1055
 * 变体（0xC0 定界、0xDB 转义），编解码共 40 行；引整个 esp-serial-flasher
 * 要 JNI + NDK 构建 + ABI 管理，为 40 行代码不值得。协议是 ROM 固化的
 * （永不升级），照 espressif 公开协议文档实现即可。
 *
 * <p>规则（espressif serial-protocol 文档）：
 * <ul>
 *   <li>每帧以 0xC0 开始与结束</li>
 *   <li>包内 0xC0 → 0xDB 0xDC，0xDB → 0xDB 0xDD</li>
 *   <li>转义在 checksum 与长度计算**之后**做（线上帧可长于 size 字段）</li>
 * </ul>
 */
public final class SlipCodec {

  public static final int END = 0xC0;
  public static final int ESC = 0xDB;
  public static final int ESC_END = 0xDC;
  public static final int ESC_ESC = 0xDD;

  private SlipCodec() {}

  /** 编码：payload → 线上帧（含首尾 0xC0 与转义）。 */
  public static byte[] encode(byte[] payload) {
    int escapes = 0;
    for (byte b : payload) {
      int v = b & 0xFF;
      if (v == END || v == ESC) escapes++;
    }
    byte[] out = new byte[payload.length + escapes + 2];
    int i = 0;
    out[i++] = (byte) END;
    for (byte b : payload) {
      int v = b & 0xFF;
      if (v == END) {
        out[i++] = (byte) ESC;
        out[i++] = (byte) ESC_END;
      } else if (v == ESC) {
        out[i++] = (byte) ESC;
        out[i++] = (byte) ESC_ESC;
      } else {
        out[i++] = b;
      }
    }
    out[i] = (byte) END;
    return out;
  }

  /**
   * 解码：从 {@code buf} 的 {@code off} 起找一帧完整 payload。
   *
   * @return null 表示还没有完整帧（继续读）；否则 [payload, consumed]，
   *     consumed 为本次消费掉的线上字节数（含两端的 0xC0）。
   */
  public static DecodeResult decode(byte[] buf, int off, int len) {
    int start = -1;
    for (int i = off; i < off + len; i++) {
      if ((buf[i] & 0xFF) == END) {
        start = i;
        break;
      }
    }
    if (start < 0) {
      // 连起始 0xC0 都没有：全部消费掉（垃圾字节）。
      return new DecodeResult(null, len);
    }
    int end = -1;
    for (int i = start + 1; i < off + len; i++) {
      if ((buf[i] & 0xFF) == END) {
        end = i;
        break;
      }
    }
    if (end < 0) {
      // 有头无尾：消费掉头之前的垃圾，等更多数据。
      return new DecodeResult(null, start - off + 1);
    }
    // 去转义。
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(end - start);
    for (int i = start + 1; i < end; i++) {
      int v = buf[i] & 0xFF;
      if (v == ESC && i + 1 < end) {
        int next = buf[i + 1] & 0xFF;
        if (next == ESC_END) {
          out.write(END);
          i++;
          continue;
        }
        if (next == ESC_ESC) {
          out.write(ESC);
          i++;
          continue;
        }
      }
      out.write(v);
    }
    return new DecodeResult(out.toByteArray(), end - off + 1);
  }

  /** 一次解码的结果：payload 为 null 表示数据不完整。 */
  public static final class DecodeResult {
    /** 解出的 payload；数据不足时为 null。 */
    public final byte[] payload;
    /** 本次应从缓冲区丢弃的线上字节数。 */
    public final int consumed;

    DecodeResult(byte[] payload, int consumed) {
      this.payload = payload;
      this.consumed = consumed;
    }
  }
}
