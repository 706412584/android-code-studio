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

/**
 * ESP32 ROM loader 命令帧的构造与解析（协议层，不含串口 IO）。
 *
 * <p>帧格式（espressif serial-protocol 文档，全部小端）：
 * <pre>
 *   byte 0:      direction（请求 0x00 / 响应 0x01）
 *   byte 1:      command
 *   byte 2-3:    size（data 长度）
 *   byte 4-7:    checksum（仅 _DATA 命令使用，其余忽略可 0）
 *   byte 8..n:   data
 * </pre>
 *
 * <p>响应帧的 data 尾部是状态字节：ESP32 ROM loader 用 4 字节
 * （status / error / 保留 / 保留），stub loader 用 2 字节。本类按
 * ROM loader 语义解析（--no-stub 路径），烧录全程不依赖 stub。
 *
 * <p><b>为什么走 ROM 而不是 stub</b>：stub loader 要先把一段 IRAM 代码
 * MEM_BEGIN/MEM_DATA/MEM_END 传上去再执行——多三步且要维护各芯片的
 * stub 二进制。ROM 路径慢一点（无压缩、无并行擦写）但零额外资产，
 * 对「手机烧录一个固件」的量级完全够用。
 */
public final class EspRomProtocol {

  public static final int CMD_FLASH_BEGIN = 0x02;
  public static final int CMD_FLASH_DATA = 0x03;
  public static final int CMD_FLASH_END = 0x04;
  public static final int CMD_MEM_BEGIN = 0x05;
  public static final int CMD_MEM_END = 0x06;
  public static final int CMD_MEM_DATA = 0x07;
  public static final int CMD_SYNC = 0x08;
  public static final int CMD_WRITE_REG = 0x09;
  public static final int CMD_READ_REG = 0x0A;
  public static final int CMD_SPI_SET_PARAMS = 0x0B;
  public static final int CMD_SPI_ATTACH = 0x0D;
  public static final int CMD_CHANGE_BAUDRATE = 0x0F;
  public static final int CMD_SPI_FLASH_MD5 = 0x13;
  /** stub loader 的读 flash 命令（上传 stub 后可用；ROM 不认识）。 */
  public static final int CMD_READ_FLASH_STUB = 0xD2;
  /** ROM 自带慢速读（每命令 64B；esptool 在 stub 不可用时的 fallback）。 */
  public static final int CMD_READ_FLASH_SLOW = 0x0E;

  /** ESP32 ROM loader 的 SPI flash 寄存器基址（芯片识别用）。 */
  public static final long ESP32_SPI_BASE = 0x3FF42000L;

  private EspRomProtocol() {}

  // ---- 帧构造 ----

  /** 构造一个命令请求帧（未 SLIP 编码）。 */
  public static byte[] command(int cmd, byte[] data, int checksum) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(8 + (data == null ? 0 : data.length));
    out.write(0x00);
    out.write(cmd);
    out.write(data == null ? 0 : data.length & 0xFF);
    out.write(data == null ? 0 : (data.length >> 8) & 0xFF);
    writeIntLE(out, checksum);
    if (data != null) {
      out.write(data, 0, data.length);
    }
    return out.toByteArray();
  }

  /** SYNC 帧：36 字节（07 07 12 20 + 32×0x55）。 */
  public static byte[] syncData() {
    byte[] data = new byte[36];
    data[0] = 0x07;
    data[1] = 0x07;
    data[2] = 0x12;
    data[3] = 0x20;
    for (int i = 4; i < 36; i++) {
      data[i] = 0x55;
    }
    return data;
  }

  /**
   * FLASH_BEGIN 参数：擦除大小、包数、单包大小、flash 偏移、加密标志。
   *
   * <p>第 5 个 word（encrypted_write）是 ESP32-S2/S3/C3 及之后 ROM 的
   * 扩展格式——实机踩坑：只发 16 字节时 S3 ROM 按 20 字节期待解帧，
   * 直接回 error=5「消息格式无效」（经典 ESP32/ESP8266 才是 16 字节）。
   */
  public static byte[] flashBeginData(long eraseSize, int blockCount, int blockSize, long offset) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(20);
    writeIntLE(out, (int) eraseSize);
    writeIntLE(out, blockCount);
    writeIntLE(out, blockSize);
    writeIntLE(out, (int) offset);
    writeIntLE(out, 0); // encrypted_write = 0
    return out.toByteArray();
  }

  /** FLASH_DATA 参数头：data 大小、序号、0、0（后接实际数据）。 */
  public static byte[] flashDataHeader(int dataSize, int seq) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(16);
    writeIntLE(out, dataSize);
    writeIntLE(out, seq);
    writeIntLE(out, 0);
    writeIntLE(out, 0);
    return out.toByteArray();
  }

  /** SPI_SET_PARAMS：id、总大小、块、扇区、页、状态掩码（6 字）。 */
  public static byte[] spiSetParamsData(long flashSize) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(24);
    writeIntLE(out, 0); // id
    writeIntLE(out, (int) flashSize);
    writeIntLE(out, 0x10000); // block 64K
    writeIntLE(out, 0x1000); // sector 4K
    writeIntLE(out, 0x100); // page 256
    writeIntLE(out, 0xFFFF); // status mask
    return out.toByteArray();
  }

  /** SPI_ATTACH（ROM loader 8 字节：连接值 + legacy 标志 0）。 */
  public static byte[] spiAttachData() {
    ByteArrayOutputStream out = new ByteArrayOutputStream(8);
    writeIntLE(out, 0); // 默认 SPI 引脚
    writeIntLE(out, 0); // legacy flash mode flag
    return out.toByteArray();
  }

  /** SPI_FLASH_MD5 参数：地址、大小、0、0。 */
  public static byte[] md5Data(long address, long size) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(16);
    writeIntLE(out, (int) address);
    writeIntLE(out, (int) size);
    writeIntLE(out, 0);
    writeIntLE(out, 0);
    return out.toByteArray();
  }

  /** _DATA 命令的校验和：seed 0xEF 与数据逐字节 XOR（8 位）。 */
  public static int dataChecksum(byte[] data) {
    int checksum = 0xEF;
    for (byte b : data) {
      checksum ^= (b & 0xFF);
    }
    return checksum & 0xFF;
  }

  /** MEM_BEGIN 参数：总大小、包数、单包大小、内存偏移。 */
  public static byte[] memBeginData(int size, int blocks, int blockSize, long offset) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(16);
    writeIntLE(out, size);
    writeIntLE(out, blocks);
    writeIntLE(out, blockSize);
    writeIntLE(out, (int) offset);
    return out.toByteArray();
  }

  /** MEM_END 参数：执行标志（0=跳转 entry，1=留在 loader）、入口地址。 */
  public static byte[] memEndData(long entryPoint) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(8);
    writeIntLE(out, entryPoint == 0 ? 1 : 0);
    writeIntLE(out, (int) entryPoint);
    return out.toByteArray();
  }

  /** READ_FLASH_SLOW（ROM）参数：偏移 + 长度（响应 data 直接带 64 字节块）。 */
  public static byte[] readFlashSlowData(long offset, int length) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(8);
    writeIntLE(out, (int) offset);
    writeIntLE(out, length);
    return out.toByteArray();
  }

  /** CHANGE_BAUDRATE 参数：新波特率 + 0（对 ROM）。 */
  public static byte[] changeBaudData(int baud) {
    ByteArrayOutputStream out = new ByteArrayOutputStream(8);
    writeIntLE(out, baud);
    writeIntLE(out, 0);
    return out.toByteArray();
  }

  /** stub 的 READ_FLASH 参数（esptool 同款）：偏移、长度、扇区大小、包大小。 */
  public static byte[] readFlashStubData(long offset, long length) {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(16);
    writeIntLE(out, (int) offset);
    writeIntLE(out, (int) length);
    writeIntLE(out, 0x1000); // FLASH_SECTOR_SIZE
    writeIntLE(out, 64);     // esptool 硬编码 64 字节粒度
    return out.toByteArray();
  }

  // ---- 帧解析 ----

  /** 响应帧：解析出命令号、value 与 data。 */
  public static Response parseResponse(byte[] frame) throws ProtocolException {
    if (frame == null || frame.length < 8) {
      throw new ProtocolException("响应帧过短: " + (frame == null ? 0 : frame.length));
    }
    if ((frame[0] & 0xFF) != 0x01) {
      throw new ProtocolException("响应帧 direction 错误: " + (frame[0] & 0xFF));
    }
    int cmd = frame[1] & 0xFF;
    int size = (frame[2] & 0xFF) | ((frame[3] & 0xFF) << 8);
    long value = readIntLE(frame, 4);
    byte[] data = new byte[Math.min(size, frame.length - 8)];
    System.arraycopy(frame, 8, data, 0, data.length);
    return new Response(cmd, value, data);
  }

  /**
   * 校验 ROM loader 响应的状态字节（data 尾部 4 字节：status/error/保留/保留）。
   *
   * @throws ProtocolException status 非 0 时带 ROM 错误码语义
   */
  public static void checkStatus(Response response) throws ProtocolException {
    byte[] data = response.data;
    if (data == null || data.length < 4) {
      throw new ProtocolException("响应 data 不足 4 字节，无法读状态");
    }
    int status = data[data.length - 4] & 0xFF;
    int error = data[data.length - 3] & 0xFF;
    if (status != 0) {
      throw new ProtocolException("ROM loader 报错 status=" + status + " error=" + error
          + "（" + romErrorText(error) + "）");
    }
  }

  /**
   * 校验 stub loader 响应的状态字节（data 尾部 2 字节：status/error）。
   *
   * <p>stub 的错误码语义与 ROM 完全不同（0xC* 系列），这里只报码不翻译——
   * stub 错误罕见且多与流程相关（如 0xC1 checksum 错），原文码更利于排查。
   */
  public static void checkStubStatus(Response response) throws ProtocolException {
    byte[] data = response.data;
    if (data == null || data.length < 2) {
      throw new ProtocolException("stub 响应 data 不足 2 字节");
    }
    int status = data[data.length - 2] & 0xFF;
    int error = data[data.length - 1] & 0xFF;
    if (status != 0) {
      throw new ProtocolException("stub loader 报错 status=" + status
          + " error=0x" + Integer.toHexString(error));
    }
  }

  /** ESP32 ROM loader 的 MD5 返回是 32 字节 hex ASCII（stub 是 16 字节裸 MD5）。 */
  public static String parseRomMd5(Response response) throws ProtocolException {
    // data = 32 hex ASCII + 4 状态字节。
    if (response.data.length < 36) {
      throw new ProtocolException("MD5 响应过短: " + response.data.length);
    }
    return new String(response.data, 0, 32, java.nio.charset.StandardCharsets.US_ASCII);
  }

  /** ROM loader 错误码的可读文本（文档列表）。 */
  public static String romErrorText(int error) {
    switch (error) {
      case 0x00: return "未定义错误";
      case 0x01: return "输入参数无效";
      case 0x02: return "内存分配失败";
      case 0x03: return "发送消息失败";
      case 0x04: return "接收消息失败";
      case 0x05: return "收到的消息格式无效";
      case 0x06: return "执行结果错误";
      case 0x07: return "校验和错误";
      case 0x08: return "flash 写入错误（写后读回校验失败）";
      case 0x09: return "flash 读取错误";
      case 0x0A: return "flash 读取长度错误";
      case 0x0B: return "解压失败";
      case 0x0C: return "解压 Adler32 错误";
      case 0x0D: return "解压参数错误";
      case 0x0E: return "RAM 二进制大小无效";
      case 0x0F: return "RAM 二进制地址无效";
      case 0x64: return "无效参数";
      case 0x65: return "无效格式";
      case 0x66: return "描述过长";
      case 0x67: return "编码描述错误";
      case 0x69: return "存储不足";
      default: return "未知错误 0x" + Integer.toHexString(error);
    }
  }

  // ---- 小端读写 ----

  static void writeIntLE(ByteArrayOutputStream out, int value) {
    out.write(value & 0xFF);
    out.write((value >> 8) & 0xFF);
    out.write((value >> 16) & 0xFF);
    out.write((value >> 24) & 0xFF);
  }

  static long readIntLE(byte[] buf, int off) {
    return ((buf[off] & 0xFFL)
        | ((buf[off + 1] & 0xFFL) << 8)
        | ((buf[off + 2] & 0xFFL) << 16)
        | ((buf[off + 3] & 0xFFL) << 24));
  }

  /** 响应帧的解析结果。 */
  public static final class Response {
    /** 响应的命令号（与请求一致）。 */
    public final int command;
    /** value 字段（READ_REG 的返回值）。 */
    public final long value;
    /** data 载荷（含尾部状态字节）。 */
    public final byte[] data;

    Response(int command, long value, byte[] data) {
      this.command = command;
      this.value = value;
      this.data = data;
    }
  }

  /** 协议异常：携带可读的失败语义（给工具层转成模型能理解的报错）。 */
  public static final class ProtocolException extends Exception {
    public ProtocolException(String message) {
      super(message);
    }
  }
}
