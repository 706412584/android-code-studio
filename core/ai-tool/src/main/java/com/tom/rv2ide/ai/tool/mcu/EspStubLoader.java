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

import com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.ProtocolException;
import com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.Response;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * 上传并运行 esptool 的 stub flasher，补 ROM loader 缺的「整段读 flash」。
 *
 * <p><b>为什么烧录不用 stub、备份却要用</b>：烧录走 ROM 命令就够（FLASH_BEGIN/
 * FLASH_DATA/FLASH_END）；但 ROM **没有**整段读命令（READ_FLASH 0xD2 是 stub
 * only），要 dump 出厂固件只能上 stub——它是一段 esptool 官方编译的 IRAM
 * 小程序（5KB 左右），经 MEM_BEGIN/MEM_DATA/MEM_END 装进 RAM 执行。
 *
 * <p><b>stub 的通信差异</b>（对 ROM）：
 * <ul>
 *   <li>状态字节 2 字节（ROM 是 4 字节）</li>
 *   <li>启动时主动发 {@code OHAI} 问候帧（0xC0 "OHAI" 0xC0）</li>
 *   <li>READ_FLASH 后发**裸 SLIP 数据帧**（无命令头），主机每收到一段
 *       回 4 字节小端 ack（累计字节数），最后发 16 字节裸 MD5</li>
 *   <li>OTG 芯片（S2/S3/C3 原生 USB）的 RAM block 上限 0x800（非 0x1800）</li>
 * </ul>
 *
 * <p>stub 二进制来自 esptool 5.x 的 stub_flasher v1 json（assets/
 * mcu-stubs/），段布局 {text, text_start, data, data_start, entry}。
 */
public final class EspStubLoader {

  /** 普通 UART 的 RAM 块大小（esptool ESP_RAM_BLOCK）。 */
  private static final int RAM_BLOCK_UART = 0x1800;

  /** 原生 USB（OTG）芯片的 RAM 块大小（esptool USB_OTG_BLOCK_SIZE）。 */
  private static final int RAM_BLOCK_OTG = 0x800;

  private final SerialPort port;
  private final boolean nativeUsb;

  public EspStubLoader(SerialPort port, boolean nativeUsb) {
    this.port = port;
    this.nativeUsb = nativeUsb;
  }

  /** 一段 stub 的内存布局（从 assets json 解析）。 */
  public static final class StubImage {
    public final byte[] text;
    public final long textStart;
    public final byte[] data;
    public final long dataStart;
    public final long entry;

    public StubImage(byte[] text, long textStart, byte[] data, long dataStart, long entry) {
      this.text = text;
      this.textStart = textStart;
      this.data = data;
      this.dataStart = dataStart;
      this.entry = entry;
    }
  }

  /**
   * 上传并启动 stub：MEM 序列传 text/data 两段 → MEM_END 跳 entry → 等 OHAI。
   *
   * <p>调用前提：串口已 SYNC（ROM loader 在应答状态）。
   */
  public void runStub(StubImage stub) throws IOException, ProtocolException {
    int blockSize = nativeUsb ? RAM_BLOCK_OTG : RAM_BLOCK_UART;
    uploadSegment(stub.text, stub.textStart, blockSize);
    if (stub.data != null && stub.data.length > 0) {
      uploadSegment(stub.data, stub.dataStart, blockSize);
    }
    // MEM_END(entry)：ROM 对 MEM_END 的应答时序不稳（代码可能改 UART），
    // esptool 对 ROM 走短超时+忽略错误；成功信号改为等 OHAI。
    writeFrame(EspRomProtocol.command(EspRomProtocol.CMD_MEM_END,
        EspRomProtocol.memEndData(stub.entry), 0));
    waitForOhai(3000);
  }

  /**
   * SPI flash 初始化（SPI_ATTACH + SPI_SET_PARAMS，stub 阶段）。
   *
   * <p><b>为什么必须</b>：ROM loader 不自动初始化 flash controller——
   * stub 的 SPIRead 在未 attach 时直接失败，且失败路径是「发不出数据帧
   * 卡在等主机 ack」的死锁（主机又在等数据帧）。esptool 的 attach_flash
   * 在 stub 模式跳过是因为它的 UART 流程里 ROM 阶段已 attach 过；
   * 我们 runStub 前只做了 SYNC（没走烧录序列的 attach），所以要补。
   * stub_commands 对重复 attach 幂等。
   */
  public void attachSpi() throws IOException, ProtocolException {
    transactStub(EspRomProtocol.CMD_SPI_ATTACH, EspRomProtocol.spiAttachData());
    transactStub(EspRomProtocol.CMD_SPI_SET_PARAMS,
        EspRomProtocol.spiSetParamsData(4 * 1024 * 1024L));
  }

  private void uploadSegment(byte[] segment, long address, int blockSize)
      throws IOException, ProtocolException {
    int blocks = (segment.length + blockSize - 1) / blockSize;
    writeFrame(EspRomProtocol.command(EspRomProtocol.CMD_MEM_BEGIN,
        EspRomProtocol.memBeginData(segment.length, blocks, blockSize, address), 0));
    for (int seq = 0; seq < blocks; seq++) {
      int from = seq * blockSize;
      int len = Math.min(blockSize, segment.length - from);
      byte[] chunk = new byte[len];
      System.arraycopy(segment, from, chunk, 0, len);
      ByteArrayOutputStream frame = new ByteArrayOutputStream(16 + len);
      frame.write(EspRomProtocol.flashDataHeader(len, seq), 0, 16);
      frame.write(chunk, 0, len);
      writeFrame(EspRomProtocol.command(EspRomProtocol.CMD_MEM_DATA,
          frame.toByteArray(), EspRomProtocol.dataChecksum(chunk)));
    }
  }

  /** 等 stub 的 OHAI 问候（0xC0 4F 48 41 49 0xC0；stub 启动后主动发）。 */
  private void waitForOhai(long timeoutMs) throws IOException, ProtocolException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    ByteArrayOutputStream pending = new ByteArrayOutputStream();
    byte[] chunk = new byte[256];
    while (System.currentTimeMillis() < deadline) {
      int n = port.read(chunk, chunk.length, 100);
      if (n <= 0) continue;
      pending.write(chunk, 0, n);
      byte[] buf = pending.toByteArray();
      // 直接找 OHAI 特征（可能粘着别的帧）。
      for (int i = 0; i + 4 < buf.length; i++) {
        if (buf[i] == 'O' && buf[i + 1] == 'H' && buf[i + 2] == 'A' && buf[i + 3] == 'I') {
          return;
        }
      }
      // 防无限增长。
      if (buf.length > 4096) {
        pending.reset();
        pending.write(buf, buf.length - 64, 64);
      }
    }
    throw new IOException("stub 未在 " + timeoutMs + "ms 内应答 OHAI");
  }

  /**
   * stub 的 READ_FLASH：读一段 flash 内容。
   *
   * <p>流程（esptool read_flash 同款）：先发标准命令帧（stub 会回一个
   * 常规响应），随后 stub 连发裸 SLIP 数据帧，主机每段回 4 字节 ack
   * （累计字节数），最后收到 16 字节裸 MD5。MD5 不匹配抛异常。
   *
   * @param offset flash 内偏移
   * @param length 读取字节数
   */
  public byte[] readFlash(long offset, int length) throws IOException, ProtocolException {
    // 1. 标准命令帧 + 常规响应（stub 回 2 字节状态）。
    Response ack = transactStub(EspRomProtocol.CMD_READ_FLASH_STUB,
        EspRomProtocol.readFlashStubData(offset, length));
    EspRomProtocol.checkStubStatus(ack);

    // 2. 收裸数据帧直到凑满 length；每段回累计 ack。
    ByteArrayOutputStream data = new ByteArrayOutputStream(length);
    byte[] chunk = new byte[4096];
    long deadline = System.currentTimeMillis() + 30_000;
    while (data.size() < length && System.currentTimeMillis() < deadline) {
      byte[] frame = readRawSlipFrame(5000);
      if (frame == null) {
        throw new IOException("READ_FLASH 数据帧超时（已收 " + data.size() + "/" + length + "）");
      }
      data.write(frame, 0, frame.length);
      // ack：4 字节小端累计数。
      byte[] ackBytes = new byte[4];
      long total = data.size();
      ackBytes[0] = (byte) total;
      ackBytes[1] = (byte) (total >> 8);
      ackBytes[2] = (byte) (total >> 16);
      ackBytes[3] = (byte) (total >> 24);
      port.write(SlipCodec.encode(ackBytes));
    }
    if (data.size() != length) {
      throw new IOException("READ_FLASH 长度不符：期望 " + length + " 实收 " + data.size());
    }

    // 3. 16 字节裸 MD5 帧。
    byte[] digest = readRawSlipFrame(5000);
    if (digest == null || digest.length != 16) {
      throw new IOException("READ_FLASH 的 MD5 帧异常: "
          + (digest == null ? "null" : digest.length + " 字节"));
    }
    byte[] expected = EspFlasher.md5(data.toByteArray());
    for (int i = 0; i < 16; i++) {
      if (expected[i] != digest[i]) {
        throw new ProtocolException("READ_FLASH MD5 不匹配（数据可能损坏，重试或换线）");
      }
    }
    return data.toByteArray();
  }

  /** 发一帧 + 读匹配命令的响应（stub 阶段：跳过 OHAI 等无关帧）。 */
  private Response transactStub(int cmd, byte[] data) throws IOException, ProtocolException {
    writeFrame(EspRomProtocol.command(cmd, data, 0));
    long deadline = System.currentTimeMillis() + 10_000;
    ByteArrayOutputStream pending = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    while (System.currentTimeMillis() < deadline) {
      int n = port.read(chunk, chunk.length, 200);
      if (n <= 0) continue;
      pending.write(chunk, 0, n);
      byte[] buf = pending.toByteArray();
      int off = 0;
      while (off < buf.length) {
        SlipCodec.DecodeResult r = SlipCodec.decode(buf, off, buf.length - off);
        off += r.consumed;
        if (r.payload != null && r.payload.length >= 8 && (r.payload[0] & 0xFF) == 0x01) {
          Response response = EspRomProtocol.parseResponse(r.payload);
          if (response.command == cmd) {
            return response;
          }
        }
      }
      pending.reset();
      if (off < buf.length) {
        pending.write(buf, off, buf.length - off);
      }
    }
    throw new IOException("等待 stub 命令 0x" + Integer.toHexString(cmd) + " 响应超时");
  }

  /** 读一个裸 SLIP 帧（无命令头，READ_FLASH 数据用）。 */
  private byte[] readRawSlipFrame(long timeoutMs) throws IOException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    ByteArrayOutputStream pending = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    while (System.currentTimeMillis() < deadline) {
      int n = port.read(chunk, chunk.length, 200);
      if (n <= 0) continue;
      pending.write(chunk, 0, n);
      byte[] buf = pending.toByteArray();
      SlipCodec.DecodeResult r = SlipCodec.decode(buf, 0, buf.length);
      if (r.payload != null) {
        return r.payload;
      }
      // 不完整：保留等更多数据（丢掉已判垃圾的前缀）。
      if (r.consumed > 0) {
        byte[] rest = new byte[buf.length - r.consumed];
        System.arraycopy(buf, r.consumed, rest, 0, rest.length);
        pending.reset();
        pending.write(rest, 0, rest.length);
      }
    }
    return null;
  }

  private void writeFrame(byte[] frame) throws IOException {
    port.write(SlipCodec.encode(frame));
  }
}
