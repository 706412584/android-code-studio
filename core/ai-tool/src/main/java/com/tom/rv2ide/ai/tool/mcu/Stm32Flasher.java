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

import com.tom.rv2ide.ai.tool.mcu.Stm32RomProtocol.LinkException;
import com.tom.rv2ide.ai.tool.mcu.Stm32RomProtocol.ProtocolException;
import java.io.ByteArrayOutputStream;
import java.io.IOException;

/**
 * STM32 ROM UART bootloader 的烧录/读取编排（AN3155）。
 *
 * <p><b>进入 bootloader</b>：STM32 无 USB（经典款），烧录走 UART。
 * 进 system memory 模式靠 BOOT0=HIGH + 复位——这需要用户拨跳线/按键，
 * 串口的 DTR/RTS 一般接不到 BOOT0（与 ESP 的自动电路不同）。
 * 本编排**假设芯片已在 bootloader**（握手 0x7F 有应答即确认）；
 * 握手失败时报错文案引导用户拨 BOOT0。
 *
 * <p><b>流程</b>（stm32flash 语义）：
 * <pre>
 *   0x7F 握手 → GET(0x00) 探能力 → [读：RM(0x11)]/[写：WM(0x31) 分块]
 *   → GO(0x21) 跳转运行
 * </pre>
 * 写之前做 mass erase（0x43 + 0xFF）。
 *
 * <p><b>为什么烧录不需要 stub**：STM32 ROM bootloader 原生带 RM
 * （读内存）命令——备份直接走协议，无 ESP 那套 stub 的坑。
 */
public final class Stm32Flasher {

  /** 握手波特率：STM32 ROM bootloader 固定 8E1（偶校验）起始。 */
  public static final int BOOT_BAUD = 115200;

  private final SerialPort port;

  public Stm32Flasher(SerialPort port) {
    this.port = port;
  }

  /** 进度回调。 */
  public interface Progress {
    void onProgress(int percent, String stage);
  }

  /** 握手 + GET：确认 bootloader 在线并回能力集。 */
  public BootInfo handshake() throws IOException, ProtocolException {
    // 0x7F 握手：BOOT0 已拉高 + 复位后 bootloader 应答 ACK。
    // 重试多轮——用户可能刚拨完 BOOT0 在复位中。
    IOException last = null;
    boolean acked = false;
    for (int attempt = 0; attempt < 5 && !acked; attempt++) {
      port.write(new byte[] {(byte) Stm32RomProtocol.CMD_INIT});
      acked = readAck(1500);
      if (!acked) {
        last = new IOException("bootloader 未应答 0x7F 握手");
        sleep(300);
      }
    }
    if (!acked) {
      throw new LinkException("STM32 bootloader 无应答。"
          + "请确认 BOOT0 拨到 1（或按住 BOOT 键）并按 RESET，"
          + "再重试。当前固件在跑时串口上没有 bootloader。"
          + (last != null ? "（" + last.getMessage() + "）" : ""));
    }

    // GET(0x00)：回 [len][bl_version][cmd...] ACK
    port.write(Stm32RomProtocol.command(Stm32RomProtocol.CMD_GET));
    int len = readByte(1000); // len = 后续字节数 - 1
    if (len < 0) throw new LinkException("GET 长度字节超时");
    int blVersion = readByte(1000);
    if (blVersion < 0) throw new LinkException("GET 版本字节超时");
    byte[] cmds = new byte[len];
    for (int i = 0; i < len; i++) {
      int b = readByte(1000);
      if (b < 0) throw new LinkException("GET 命令列表超时");
      cmds[i] = (byte) b;
    }
    if (!readAck(1000)) throw new ProtocolException("GET 尾 ACK 缺失");
    return new BootInfo(blVersion, cmds);
  }

  /** bootloader 能力信息。 */
  public static final class BootInfo {
    /** bootloader 版本（0x31 = v3.1）。 */
    public final int bootloaderVersion;
    /** 支持的命令字节列表。 */
    public final byte[] commands;

    BootInfo(int bootloaderVersion, byte[] commands) {
      this.bootloaderVersion = bootloaderVersion;
      this.commands = commands;
    }

    public boolean supports(int cmd) {
      for (byte b : commands) {
        if ((b & 0xFF) == cmd) return true;
      }
      return false;
    }
  }

  /** 全片擦除（mass erase：ER 命令对 ACK 后，发 0xFF 0x00 对，再等 ACK）。 */
  public void massErase() throws IOException, ProtocolException {
    port.write(Stm32RomProtocol.command(Stm32RomProtocol.CMD_ER));
    if (!readAck(1000)) throw new ProtocolException("erase 命令未 ACK");
    port.write(Stm32RomProtocol.command(0xFF)); // 0xFF + 0x00 = 全擦参数对
    if (!readAck(30_000)) { // 全擦耗时（大容量 flash 秒级）
      throw new ProtocolException("mass erase 未 ACK（写保护开启？）");
    }
  }

  /**
   * 写一段固件到 flash（WM 分块，每块最多 256B、4 对齐）。
   *
   * @param address 起始地址（0x08000000 flash 基址，必须 4 对齐）
   */
  public void flash(byte[] firmware, long address, Progress progress)
      throws IOException, ProtocolException {
    if ((address & 0x3) != 0) {
      throw new ProtocolException("WM 地址必须 4 字节对齐: 0x"
          + Long.toHexString(address));
    }
    int written = 0;
    while (written < firmware.length) {
      int chunk = Math.min(Stm32RomProtocol.MAX_TRANSFER, firmware.length - written);
      byte[] block = java.util.Arrays.copyOfRange(firmware, written, written + chunk);
      writeBlock(address + written, block);
      written += chunk;
      if (progress != null) {
        progress.onProgress((int) (100L * written / firmware.length),
            "写入 " + written + "/" + firmware.length);
      }
    }
  }

  /** WM 单块：cmd → ack → 地址 → ack → [len data xor] → ack。 */
  private void writeBlock(long address, byte[] data)
      throws IOException, ProtocolException {
    port.write(Stm32RomProtocol.command(Stm32RomProtocol.CMD_WM));
    if (!readAck(1000)) throw new ProtocolException("WM 命令未 ACK");
    port.write(Stm32RomProtocol.address(address));
    if (!readAck(1000)) throw new ProtocolException("WM 地址未 ACK（地址非法或写保护）");
    port.write(Stm32RomProtocol.writeBlock(data));
    if (!readAck(10_000)) throw new ProtocolException("WM 数据未 ACK（块校验失败）");
  }

  /**
   * 读一段内存（RM 分块）——备份/回读校验用。
   *
   * <p>STM32 的 RM 原生可用（无 ESP 的 stub 问题），地址任意
   * （含 flash 0x08000000）。
   */
  public byte[] read(long address, int length, Progress progress)
      throws IOException, ProtocolException {
    ByteArrayOutputStream out = new ByteArrayOutputStream(length);
    while (out.size() < length) {
      int chunk = Math.min(Stm32RomProtocol.MAX_TRANSFER, length - out.size());
      byte[] block = readBlock(address + out.size(), chunk);
      out.write(block, 0, chunk);
      if (progress != null) {
        progress.onProgress((int) (100L * out.size() / Math.max(1, length)),
            "已读 " + out.size() + "/" + length);
      }
    }
    return out.toByteArray();
  }

  /** RM 单块：cmd → ack → 地址 → ack → len-1 → ack → data。 */
  private byte[] readBlock(long address, int length)
      throws IOException, ProtocolException {
    port.write(Stm32RomProtocol.command(Stm32RomProtocol.CMD_RM));
    if (!readAck(1000)) throw new ProtocolException("RM 命令未 ACK（读保护开启？）");
    port.write(Stm32RomProtocol.address(address));
    if (!readAck(1000)) throw new ProtocolException("RM 地址未 ACK");
    port.write(Stm32RomProtocol.command(Stm32RomProtocol.lengthByte(length)));
    if (!readAck(1000)) throw new ProtocolException("RM 长度未 ACK");
    byte[] data = new byte[length];
    for (int i = 0; i < length; i++) {
      int b = readByte(2000);
      if (b < 0) throw new LinkException("RM 数据超时（已收 " + i + "/" + length + "）");
      data[i] = (byte) b;
    }
    return data;
  }

  /** GO：跳转到指定地址执行（烧录后启动固件）。 */
  public void go(long address) throws IOException, ProtocolException {
    port.write(Stm32RomProtocol.command(Stm32RomProtocol.CMD_GO));
    if (!readAck(1000)) throw new ProtocolException("GO 命令未 ACK");
    port.write(Stm32RomProtocol.address(address));
    if (!readAck(1000)) throw new ProtocolException("GO 地址未 ACK");
    // GO 的第二个 ACK 后 bootloader 跳转；不再期待串口应答。
  }

  // ---- 底层 ----

  /** 读一个应答字节：true=ACK。NACK 抛 ProtocolException。 */
  private boolean readAck(long timeoutMs) throws IOException, ProtocolException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      int b = readByte(200);
      if (b == Stm32RomProtocol.ACK) return true;
      if (b == Stm32RomProtocol.NACK) {
        throw new ProtocolException("bootloader 回 NACK（命令被拒绝——"
            + "常见：读/写保护开启，或命令不支持）");
      }
      // BUSY 或垃圾字节：继续等
    }
    return false;
  }

  /** 读单字节（-1 = 超时）。 */
  private int readByte(long timeoutMs) throws IOException {
    byte[] buf = new byte[1];
    long deadline = System.currentTimeMillis() + timeoutMs;
    while (System.currentTimeMillis() < deadline) {
      int n = port.read(buf, 1, 100);
      if (n > 0) return buf[0] & 0xFF;
    }
    return -1;
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }
}
