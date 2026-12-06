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

import java.io.IOException;

/**
 * STM32 ROM UART bootloader 协议（ST AN3155）。
 *
 * <p><b>与 ESP32 协议的根本差异</b>（为什么不能复用 EspRomProtocol）：
 * <ul>
 *   <li>帧不是 SLIP——每个命令是「命令字节 + 补码」两字节裸发</li>
 *   <li>ACK 是单字节 0x79（NACK 0x1F、BUSY 0x76）</li>
 *   <li>地址跟 4 字节大端 + XOR 校验（ESP 是小端结构体）</li>
 *   <li>写数据块自带 XOR 校验（ESP 是 0xEF seed 的帧头 checksum）</li>
 * </ul>
 *
 * <p><b>协议事实来源</b>：AN3155 文档语义 + stm32flash（GPL，语义参考
 * 非代码复制）逐行核对。命令字节：
 * <pre>
 *   0x7F init（握手，回 ACK）
 *   0x00 GET（版本+支持命令列表）
 *   0x01 GVR、0x02 GID
 *   0x11 RM   read memory（地址 + 长度-1）
 *   0x21 GO   跳转执行
 *   0x31 WM   write memory（地址 + [len-1 + data + pad + xor]）
 *   0x43 ER   erase（0xFF 全擦）
 *   0x92 RP / 0x73 UW（读/写保护，本工具族不碰）
 * </pre>
 */
public final class Stm32RomProtocol {

  /** 握手字节：bootloader 收到后回 ACK。 */
  public static final int CMD_INIT = 0x7F;

  public static final int CMD_GET = 0x00;
  public static final int CMD_GVR = 0x01;
  public static final int CMD_GID = 0x02;
  public static final int CMD_RM = 0x11;
  public static final int CMD_GO = 0x21;
  public static final int CMD_WM = 0x31;
  public static final int CMD_ER = 0x43;

  /** bootloader 应答。 */
  public static final int ACK = 0x79;
  public static final int NACK = 0x1F;
  public static final int BUSY = 0x76;

  /** RM/WM 单次传输上限（协议规定 256）。 */
  public static final int MAX_TRANSFER = 256;

  private Stm32RomProtocol() {}

  /** 命令帧：cmd + 补码（两字节）。 */
  public static byte[] command(int cmd) {
    return new byte[] {(byte) cmd, (byte) (cmd ^ 0xFF)};
  }

  /** 地址帧：4 字节大端 + XOR 校验。 */
  public static byte[] address(long addr) {
    byte b0 = (byte) (addr >> 24);
    byte b1 = (byte) (addr >> 16);
    byte b2 = (byte) (addr >> 8);
    byte b3 = (byte) addr;
    return new byte[] {b0, b1, b2, b3, (byte) (b0 ^ b1 ^ b2 ^ b3)};
  }

  /**
   * WM 数据帧：[len-1][data...][pad 0xFF 到 4 对齐][XOR 校验]。
   *
   * <p>len-1 是协议语义（长度 0 表示 1 字节）；补齐到 4 对齐是
   * stm32flash 的做法（STM32 ROM 要求字对齐写）。
   */
  public static byte[] writeBlock(byte[] data) {
    int aligned = (data.length + 3) & ~3;
    byte[] out = new byte[1 + aligned + 1];
    out[0] = (byte) (aligned - 1);
    int cs = aligned - 1;
    for (int i = 0; i < aligned; i++) {
      byte b = i < data.length ? data[i] : (byte) 0xFF;
      out[i + 1] = b;
      cs ^= (b & 0xFF);
    }
    out[1 + aligned] = (byte) cs;
    return out;
  }

  /** RM 的长度字节：实际长度 - 1。 */
  public static byte lengthByte(int length) {
    if (length < 1 || length > MAX_TRANSFER) {
      throw new IllegalArgumentException("RM 长度必须在 1-256: " + length);
    }
    return (byte) (length - 1);
  }

  /** 协议异常（语义同 EspRomProtocol.ProtocolException：可读失败原因）。 */
  public static final class ProtocolException extends Exception {
    public ProtocolException(String message) {
      super(message);
    }
  }

  /** 交互超时/IO 失败。 */
  public static final class LinkException extends IOException {
    public LinkException(String message) {
      super(message);
    }
  }
}
