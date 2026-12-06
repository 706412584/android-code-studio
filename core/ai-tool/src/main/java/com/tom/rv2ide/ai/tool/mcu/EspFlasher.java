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
 * ESP32 ROM loader 烧录编排：sync → spi_attach → spi_set_params →
 * flash_begin → flash_data×N → flash_end → md5 校验。
 *
 * <p><b>全 ROM 路径（--no-stub 语义）</b>：不上传 stub loader，只用
 * ROM 固化的命令。代价是慢（无压缩、无并行擦写），换来零额外资产与
 * 更少的失败面——手机场景一次烧一个几百 KB 的固件，慢一点无所谓。
 *
 * <p><b>进入下载模式</b>：esptool 的经典序列——先 DTR/RTS 组合脉冲
 * 复位进 bootloader（IO0 拉低 + EN 脉冲），再 SYNC。板载 USB-UART
 * （CP210x/CH340/FTDI）都遵循这个接线约定。
 *
 * <p><b>芯片代际差异</b>（进入下载模式的两条路径）：
 * <ul>
 *   <li>经典 ESP32（板载 USB-UART 芯片）：DTR/RTS 时序复位。</li>
 *   <li>ESP32-S2/S3/C3（原生 USB，无 USB-UART 芯片）：ROM 直接以
 *       USB CDC 设备枚举，进下载模式用「以 1200bps 打开串口」的
 *       触摸语义（同 Arduino/esptool 的 1200bps touch）——芯片复位
 *       并以 USB-JTAG-Serial 的下载模式重新枚举。此时无需 DTR/RTS。
 *       若板子还带自动复位电路则两条都有效，先试 SYNC 直连。</li>
 * </ul>
 * {@link UsbStyle} 由串口实现报告（CDC 设备即原生 USB），flash 编排
 * 按风格选择进入序列。
 */
public final class EspFlasher {

  /** SYNC 波特率：ESP32 ROM 固定 115200 起步。 */
  public static final int SYNC_BAUD = 115200;

  /** 原生 USB 芯片的 1200bps 复位触摸（Arduino 同款语义）。 */
  public static final int TOUCH_BAUD = 1200;

  /** 数据块大小：ROM loader 要把整块读进 RAM，16K 是 esptool 同款。 */
  private static final int BLOCK_SIZE = 0x4000;

  /** SYNC 尝试次数与间隔（esptool 同款节奏）。 */
  private static final int SYNC_ATTEMPTS = 8;
  private static final long SYNC_RETRY_DELAY_MS = 100;

  /** 单命令响应超时：普通命令 1s；flash_begin 触发擦除，给 15s。 */
  private static final long CMD_TIMEOUT_MS = 1000;
  private static final long ERASE_TIMEOUT_MS = 15_000;

  private final SerialPort port;

  public EspFlasher(SerialPort port) {
    this.port = port;
  }

  /**
   * 串口代际风格：决定进入下载模式的路径。
   *
   * <p>实现方（app 层的 USB 适配器）比协议层更知道「这条串口背后是
   * USB-UART 桥还是芯片原生 USB CDC」——CDC ACM 设备即 S2/S3/C3
   * 原生 USB 的形态特征。
   */
  public enum UsbStyle {
    /** 板载 USB-UART 桥（CP210x/CH340/FTDI）：DTR/RTS 时序进下载模式。 */
    UART_BRIDGE,
    /** 芯片原生 USB CDC（S2/S3/C3）：1200bps 触摸复位进下载模式。 */
    NATIVE_CDC
  }

  /** 本次烧录的进入路径；默认桥接式（经典 ESP32 最常见）。 */
  private UsbStyle usbStyle = UsbStyle.UART_BRIDGE;

  /** 声明串口代际（开串口前调；CDC 设备用 NATIVE_CDC）。 */
  public void setUsbStyle(UsbStyle style) {
    this.usbStyle = style == null ? UsbStyle.UART_BRIDGE : style;
  }

  /** 进度回调：0-100。 */
  public interface Progress {
    void onProgress(int percent, String stage);
  }

  /**
   * 烧录一段固件到 flash 指定偏移，返回 MD5 校验结果。
   *
   * @param firmware 固件字节（bin，非 ELF）
   * @param offset flash 内偏移（ESP32 应用区 0x10000）
   * @param flashSizeBytes 芯片 flash 总大小（SPI_SET_PARAMS 用，如 4MB）
   * @param progress 进度回调（可 null）
   */
  public String flash(byte[] firmware, long offset, long flashSizeBytes, Progress progress)
      throws IOException, ProtocolException {
    enterBootloader();
    sync();
    if (progress != null) progress.onProgress(5, "已同步");

    // ROM loader 要求先 attach 再 set_params 才能碰 flash。
    command(EspRomProtocol.CMD_SPI_ATTACH, EspRomProtocol.spiAttachData(), 0, CMD_TIMEOUT_MS);
    command(EspRomProtocol.CMD_SPI_SET_PARAMS,
        EspRomProtocol.spiSetParamsData(flashSizeBytes), 0, CMD_TIMEOUT_MS);
    if (progress != null) progress.onProgress(10, "SPI 已配置");

    // FLASH_BEGIN：ROM loader 在此擦除目标区（eraseSize 按块对齐向上取整）。
    int blocks = (firmware.length + BLOCK_SIZE - 1) / BLOCK_SIZE;
    long eraseSize = ((long) blocks) * BLOCK_SIZE;
    command(EspRomProtocol.CMD_FLASH_BEGIN,
        EspRomProtocol.flashBeginData(eraseSize, blocks, BLOCK_SIZE, offset), 0, ERASE_TIMEOUT_MS);

    // FLASH_DATA × N：每块 16 字节参数头 + 数据，checksum 只算数据段。
    for (int seq = 0; seq < blocks; seq++) {
      int from = seq * BLOCK_SIZE;
      int len = Math.min(BLOCK_SIZE, firmware.length - from);
      byte[] block = new byte[len];
      System.arraycopy(firmware, from, block, 0, len);
      byte[] header = EspRomProtocol.flashDataHeader(len, seq);
      ByteArrayOutputStream frame = new ByteArrayOutputStream(16 + len);
      frame.write(header, 0, header.length);
      frame.write(block, 0, len);
      command(EspRomProtocol.CMD_FLASH_DATA, frame.toByteArray(),
          EspRomProtocol.dataChecksum(block), CMD_TIMEOUT_MS * 5);
      if (progress != null) {
        progress.onProgress(10 + (int) (80.0 * (seq + 1) / blocks), "写入 " + (seq + 1) + "/" + blocks);
      }
    }

    // FLASH_END(0)：留在 loader（还要做 MD5 校验，不能先重启）。
    command(EspRomProtocol.CMD_FLASH_END, new byte[] {0, 0, 0, 0}, 0, CMD_TIMEOUT_MS);
    if (progress != null) progress.onProgress(92, "写入完成，校验中");

    // MD5 校验：ROM 返回 32 字节 hex ASCII。
    Response md5 = command(EspRomProtocol.CMD_SPI_FLASH_MD5,
        EspRomProtocol.md5Data(offset, firmware.length), 0, CMD_TIMEOUT_MS * 5);
    EspRomProtocol.checkStatus(md5);
    String romMd5 = EspRomProtocol.parseRomMd5(md5);
    String localMd5 = md5Hex(firmware);
    if (progress != null) progress.onProgress(100, "校验完成");
    if (!romMd5.equalsIgnoreCase(localMd5)) {
      throw new ProtocolException("MD5 校验失败：芯片=" + romMd5 + " 本地=" + localMd5);
    }
    return romMd5;
  }

  /** 烧录后重启运行用户代码（FLASH_END(1) 语义）。 */
  public void runUserCode() throws IOException, ProtocolException {
    command(EspRomProtocol.CMD_FLASH_END, new byte[] {1, 0, 0, 0}, 0, CMD_TIMEOUT_MS);
  }

  /** 按串口代际选择进入下载模式的序列。 */
  private void enterBootloader() throws IOException {
    if (usbStyle == UsbStyle.NATIVE_CDC) {
      enterBootloaderNativeCdc();
    } else {
      enterBootloaderBridge();
    }
  }

  /** esptool 经典进入序列（USB-UART 桥）：组合脉冲复位进 bootloader。 */
  private void enterBootloaderBridge() throws IOException {
    // IO0=LOW（DTR=true）+ EN 脉冲（RTS 翻转）。
    port.setControlLines(true, false);
    sleep(100);
    port.setControlLines(true, true);
    sleep(100);
    port.setControlLines(true, false);
    sleep(50);
  }

  /**
   * 原生 USB（S2/S3/C3）的进入序列：1200bps 触摸复位。
   *
   * <p>语义：把串口以 1200bps 打开再关闭，芯片识别到该「波特率触摸」
   * 后复位并重新以 USB-JTAG-Serial 的下载模式枚举。重新枚举意味着
   * 主机侧的 USB 设备会消失再出现——调用方（工具层）在触摸后要
   * 重新扫设备、重新开串口，所以本方法只做「触摸」，不做后续。
   */
  private void enterBootloaderNativeCdc() throws IOException {
    port.open(TOUCH_BAUD);
    port.close();
    // 芯片复位 + 重新枚举需要时间（实测 1-3s）。
    sleep(3000);
  }

  /** 只做 SYNC（不走烧录序列）：备份工具上 stub 前用。 */
  void syncOnly() throws IOException, ProtocolException {
    sync();
  }

  /** 反复发 SYNC 直到芯片应答（芯片可能刚上电需要几轮）。 */
  private void sync() throws IOException, ProtocolException {
    byte[] frame = SlipCodec.encode(
        EspRomProtocol.command(EspRomProtocol.CMD_SYNC, EspRomProtocol.syncData(), 0));
    IOException last = null;
    for (int attempt = 0; attempt < SYNC_ATTEMPTS; attempt++) {
      try {
        port.write(frame);
        Response response = readResponse(EspRomProtocol.CMD_SYNC, 500);
        // SYNC 的响应 data 就是同步字回显，状态字节在尾部。
        EspRomProtocol.checkStatus(response);
        return;
      } catch (IOException | ProtocolException e) {
        last = new IOException("SYNC 第 " + (attempt + 1) + " 次未应答: " + e.getMessage());
      }
      sleep(SYNC_RETRY_DELAY_MS);
    }
    throw last != null ? last : new IOException("SYNC 失败");
  }

  /** 发一个命令并等它的响应（跳过路上的其它帧，如 boot 消息）。 */
  private Response command(int cmd, byte[] data, int checksum, long timeoutMs)
      throws IOException, ProtocolException {
    port.write(SlipCodec.encode(EspRomProtocol.command(cmd, data, checksum)));
    Response response = readResponse(cmd, timeoutMs);
    EspRomProtocol.checkStatus(response);
    return response;
  }

  /**
   * 读串口直到拿到 command 匹配的响应帧。
   *
   * <p>为什么要「跳过」：复位后的 boot ROM 会往串口吐启动日志（非 SLIP），
   * 读循环必须能容忍垃圾字节直到出现 0xC0 起头的完整帧。
   */
  private Response readResponse(int expectedCmd, long timeoutMs)
      throws IOException, ProtocolException {
    long deadline = System.currentTimeMillis() + timeoutMs;
    ByteArrayOutputStream pending = new ByteArrayOutputStream();
    byte[] chunk = new byte[4096];
    while (System.currentTimeMillis() < deadline) {
      int n = port.read(chunk, chunk.length, 200);
      if (n > 0) {
        pending.write(chunk, 0, n);
        byte[] buf = pending.toByteArray();
        int off = 0;
        while (off < buf.length) {
          SlipCodec.DecodeResult result = SlipCodec.decode(buf, off, buf.length - off);
          off += result.consumed;
          if (result.payload != null) {
            Response response = EspRomProtocol.parseResponse(result.payload);
            if (response.command == expectedCmd) {
              return response;
            }
            // 别的帧（如重复 SYNC 应答）：丢弃继续等。
          }
        }
        pending.reset();
        if (off < buf.length) {
          pending.write(buf, off, buf.length - off);
        }
      }
    }
    throw new IOException("等待命令 0x" + Integer.toHexString(expectedCmd)
        + " 响应超时（" + timeoutMs + "ms）");
  }

  private static void sleep(long ms) {
    try {
      Thread.sleep(ms);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** 标准 MD5 裸字节（stub 的 READ_FLASH 校验用）。 */
  static byte[] md5(byte[] data) {
    try {
      return java.security.MessageDigest.getInstance("MD5").digest(data);
    } catch (java.security.NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  /** 标准 MD5 hex（小写）。 */
  static String md5Hex(byte[] data) {
    byte[] digest = md5(data);
    StringBuilder sb = new StringBuilder(32);
    for (byte b : digest) {
      sb.append(String.format("%02x", b));
    }
    return sb.toString();
  }
}
