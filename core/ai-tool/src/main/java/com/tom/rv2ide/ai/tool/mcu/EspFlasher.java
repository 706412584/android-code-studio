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
 *   <li>经典 ESP32（板载 USB-UART 芯片）：DTR/RTS 经典组合序列。</li>
 *   <li>ESP32-S2/S3/C3/P4（USB-JTAG-Serial，PID 0x1001）：另一套
 *       DTR/RTS 脉冲序列（要经过 (1,1) 态，照 esptool 的
 *       usb_jtag_bootloader_reset）。进入后 bootloader 在**同一 USB
 *       设备**上应答——不重新枚举，串口保持打开直接 SYNC。</li>
 * </ul>
 * {@link UsbStyle} 由串口实现报告（CDC ACM 设备即 USB-JTAG），flash
 * 编排按风格选择进入序列。
 */
public final class EspFlasher {

  /** SYNC 波特率：ESP32 ROM 固定 115200 起步。 */
  public static final int SYNC_BAUD = 115200;

  /**
   * FLASH_DATA 的写块大小（esptool FLASH_WRITE_SIZE 同款 1KB）。
   *
   * <p>实机验证的取值：USB-JTAG 与 UART 桥都用 0x400——这是 esptool
   * 的 FLASH_WRITE_SIZE（写 flash 的块），与 MEM 上传的块
   * （ESP_RAM_BLOCK 0x1800 / USB_OTG 0x800）是两个不同的量。
   */
  private static final int FLASH_WRITE_BLOCK = 0x400;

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
    sync();
    if (progress != null) progress.onProgress(5, "已同步");

    // ROM loader 要求先 attach 再 set_params 才能碰 flash。
    command(EspRomProtocol.CMD_SPI_ATTACH, EspRomProtocol.spiAttachData(), 0, CMD_TIMEOUT_MS);
    command(EspRomProtocol.CMD_SPI_SET_PARAMS,
        EspRomProtocol.spiSetParamsData(flashSizeBytes), 0, CMD_TIMEOUT_MS);
    if (progress != null) progress.onProgress(10, "SPI 已配置");

    // FLASH_BEGIN：ROM loader 在此擦除目标区。eraseSize 按扇区（4KB）对齐
    // （esptool 的 get_erase_size 语义：覆盖 [offset, offset+size) 的整扇区）。
    long eraseEnd = offset + firmware.length;
    long sector = 0x1000;
    long eraseSize = ((eraseEnd + sector - 1) / sector) * sector - (offset / sector) * sector;
    int blocks = (firmware.length + FLASH_WRITE_BLOCK - 1) / FLASH_WRITE_BLOCK;
    command(EspRomProtocol.CMD_FLASH_BEGIN,
        EspRomProtocol.flashBeginData(eraseSize, blocks, FLASH_WRITE_BLOCK, offset), 0,
        ERASE_TIMEOUT_MS);

    // FLASH_DATA × N：每块 16 字节参数头 + 数据，checksum 只算数据段。
    // 块间 50ms 节流：USB-JTAG ROM 持续大流量会端点断链（rc=-1，
    // 实机 273KB 固件在第 N 块后断——224B 测试不可见）。50ms 给
    // ROM 的 flash 写周期留足时间。
    for (int seq = 0; seq < blocks; seq++) {
      if (seq > 0) sleep(50);
      int from = seq * FLASH_WRITE_BLOCK;
      int len = Math.min(FLASH_WRITE_BLOCK, firmware.length - from);
      byte[] block = new byte[len];
      System.arraycopy(firmware, from, block, 0, len);
      byte[] header = EspRomProtocol.flashDataHeader(len, seq);
      ByteArrayOutputStream frame = new ByteArrayOutputStream(16 + len);
      frame.write(header, 0, header.length);
      frame.write(block, 0, len);
      writeDataBlockWithRetry(frame.toByteArray(),
          EspRomProtocol.dataChecksum(block), seq);
      if (progress != null) {
        progress.onProgress(10 + (int) (80.0 * (seq + 1) / blocks), "写入 " + (seq + 1) + "/" + blocks);
      }
    }

    // 文档：想留在 loader 就**不发** FLASH_END——MD5 校验不需要它。
    // （实机两轮踩坑：发 1（跳用户代码）会被 ROM 校验 app 入口报
    // error=6；写完直接校验即可。）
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

  /**
   * 烧录完成后让芯片重启运行新固件（FLASH_END 参数 0 = reboot）。
   *
   * <p>唯一一次 FLASH_END：MD5 校验通过后调用。参数 0 = reboot
   * （芯片复位后从 flash 启动新固件）；1 = 跳用户代码（ROM 校验
   * app 入口，实机会报 error=6，不要用）。
   */
  public void runUserCode() throws IOException, ProtocolException {
    // FLASH_END(0)=reboot：部分 ROM/板型会回 error=6（reboot 被拒——
    // 实测数据已写入且 MD5 一致，拒绝无害）。失败时降级为 DTR/RTS
    // 硬复位（等价用户按 RST 键）——芯片从 flash 冷启动跑新固件。
    try {
      command(EspRomProtocol.CMD_FLASH_END, new byte[] {0, 0, 0, 0}, 0, CMD_TIMEOUT_MS);
    } catch (ProtocolException e) {
      // 数据已在 flash，硬复位让芯片从 flash 启动。
      hardReset();
    }
  }

  /** DTR/RTS 硬复位（等价按板上 RST 键）：脉冲 EN 拉低。 */
  private void hardReset() throws IOException {
    port.setControlLines(false, false);
    sleep(50);
    port.setControlLines(false, true);   // EN=LOW（复位）
    sleep(100);
    port.setControlLines(false, false);  // 释放
  }

  /**
   * ROM 慢速读 flash（READ_FLASH_SLOW 0x0E）：每命令最多 64 字节，
   * 响应的 data 段直接带数据 + 4 字节状态。
   *
   * <p>esptool 的 fallback 路径——不依赖 stub。慢（115200 下约
   * 8KB/min）但确定可靠；配合 {@link #changeBaud} 提速。
   *
   * @param progress 每 4KB 回调一次（可 null）
   */
  public byte[] romReadFlash(long offset, int length, Progress progress)
      throws IOException, ProtocolException {
    java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream(length);
    IOException last = null;
    int consecutiveFailures = 0;
    while (out.size() < length) {
      long pos = offset + out.size();
      int want = Math.min(64, length - out.size());
      Response response = null;
      try {
        response = command(EspRomProtocol.CMD_READ_FLASH_SLOW,
            EspRomProtocol.readFlashSlowData(pos, 64), 0, 10_000);
      } catch (IOException e) {
        // 单块超时偶发（USB bulk 丢包 → SLIP 帧错位）：
        // 清掉滞留半帧再重发；连续 3 块失败才放弃。
        consecutiveFailures++;
        if (consecutiveFailures >= 3) {
          throw new IOException("READ_FLASH_SLOW 在 offset 0x"
              + Long.toHexString(pos) + " 连续失败: " + e.getMessage());
        }
        port.purge();
        continue;
      }
      consecutiveFailures = 0;
      EspRomProtocol.checkStatus(response);
      byte[] payload = response.data;
      if (payload.length < 64) {
        throw new ProtocolException("READ_FLASH_SLOW 响应过短: " + payload.length);
      }
      out.write(payload, 0, Math.min(want, 64));
      if (progress != null && (out.size() % 4096 == 0 || out.size() >= length)) {
        progress.onProgress((int) (100L * out.size() / Math.max(1, length)),
            "已读 " + out.size() + "/" + length);
      }
    }
    return out.toByteArray();
  }

  /** SPI 初始化（ROM 命令 SPI_ATTACH + SPI_SET_PARAMS；备份读取前调）。 */
  public void attachSpi() throws IOException, ProtocolException {
    command(EspRomProtocol.CMD_SPI_ATTACH, EspRomProtocol.spiAttachData(), 0, CMD_TIMEOUT_MS);
    command(EspRomProtocol.CMD_SPI_SET_PARAMS,
        EspRomProtocol.spiSetParamsData(4 * 1024 * 1024L), 0, CMD_TIMEOUT_MS);
  }

  /** ROM 的 SPI_FLASH_MD5 命令（返回 Response，含 32 hex ASCII + 状态）。 */
  public com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.Response md5Of(long offset, int length)
      throws IOException, ProtocolException {
    return command(EspRomProtocol.CMD_SPI_FLASH_MD5,
        EspRomProtocol.md5Data(offset, length), 0, CMD_TIMEOUT_MS * 5);
  }

  /** 提速：CHANGE_BAUDRATE（ROM 支持；烧录/读取前调）。 */
  public void changeBaud(int baud) throws IOException, ProtocolException {
    command(EspRomProtocol.CMD_CHANGE_BAUDRATE, EspRomProtocol.changeBaudData(baud), 0,
        CMD_TIMEOUT_MS);
    sleep(50);
  }

  /**
   * 按串口代际选择进入下载模式的序列。
   *
   * <p><b>USB-JTAG 注意</b>：复位会导致芯片 USB 重新枚举——当前连接
   * 失效，调用方必须 close + reopen 后再 SYNC（esptool 同款循环）。
   * 桥设备不重枚举，连接保持有效。
   */
  public void enterBootloader() throws IOException {
    if (usbStyle == UsbStyle.NATIVE_CDC) {
      enterBootloaderUsbJtag();
    } else {
      enterBootloaderBridge();
    }
  }

  /**
   * esptool 经典进入序列（USB-UART 桥）——{@code classic_bootloader_reset}
   * 逐句翻译。极性同 [enterBootloaderUsbJtag]（true=线有效=低）。
   *
   * <pre>
   *   (F,T) IO0 释放 + EN=LOW 复位
   *   (T,F) IO0=LOW + EN 释放（芯片带着 IO0=LOW 启动）
   *   (F,F) IO0 释放（bootloader 已接管）
   * </pre>
   */
  private void enterBootloaderBridge() throws IOException {
    port.setControlLines(false, true);  // EN=LOW 复位
    sleep(100);
    port.setControlLines(true, false);  // IO0=LOW，EN 释放
    sleep(100);
    port.setControlLines(false, false); // IO0 释放
    sleep(50);
  }

  /**
   * USB-JTAG-Serial（S2/S3/C3/P4，PID 0x1001）的进入序列：DTR/RTS 脉冲。
   *
   * <p>照 esptool 的 {@code usb_jtag_bootloader_reset} 逐句翻译。极性注意：
   * esptool 的 {@code PIN_HIGH=False}（线无效/高）、{@code PIN_LOW=True}
   * （线有效/低）——即 pyserial 布尔 {@code true} = 线有效。本接口的
   * {@code setControlLines(dtr, rts)} 同语义（true=有效=线低）。
   *
   * <p>序列（0.1s settle；复位脉冲时 (dtr,rts)=(T,T)，IO0 释放时 (F,T)）：
   * <pre>
   *   (F,F) idle
   *   (T,F) IO0=LOW（DTR 有效）
   *   (T,F) RTS 重申（值同上，触发 SET_CONTROL_LINE_STATE 下发）
   *   (T,T) EN 复位脉冲（RTS 有效）
   *   (F,T) IO0 释放（DTR 无效）
   *   (F,T) RTS 重写（Windows usbser.sys 的下发 hack，无害于其它栈）
   *   (F,F) 出复位
   * </pre>
   * 进入后 bootloader 在**同一 USB 设备**上应答——不重新枚举，直接 SYNC。
   */
  private void enterBootloaderUsbJtag() throws IOException {
    port.setControlLines(false, false);  // idle
    sleep(100);
    port.setControlLines(true, false);   // IO0=LOW
    port.setControlLines(true, false);   // RTS 重申
    sleep(100);
    port.setControlLines(true, true);    // EN 复位脉冲
    port.setControlLines(false, true);   // IO0 释放
    port.setControlLines(false, true);   // RTS 重写
    sleep(100);
    port.setControlLines(false, false);  // 出复位
  }

  /**
   * FLASH_DATA 块写，带断链自愈：USB-JTAG 大流量下端点偶发断链
   * （rc=-1），purge 接收缓冲后重发本块（最多 3 次）。
   */
  private void writeDataBlockWithRetry(byte[] frame, int checksum, int seq)
      throws IOException, ProtocolException {
    IOException last = null;
    for (int attempt = 0; attempt < 3; attempt++) {
      try {
        command(EspRomProtocol.CMD_FLASH_DATA, frame, checksum, CMD_TIMEOUT_MS * 5);
        return;
      } catch (IOException e) {
        last = e;
        // 断链自愈：丢掉错位残留，给端点恢复时间再重发。
        port.purge();
        sleep(200);
      }
    }
    throw new IOException("FLASH_DATA 块 " + seq + " 连续 3 次失败: "
        + (last != null ? last.getMessage() : ""));
  }

  /**

/** 只做 SYNC（进入序列由调用方先做：USB-JTAG 要 close→reopen）。 */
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
    // 临时诊断（error=5 定位）：打印每条命令的应答状态。
    System.err.println("acs-mcu: cmd=0x" + Integer.toHexString(cmd)
        + " statusBytes=" + (response.data == null ? 0 : response.data.length)
        + " cmd0x" + Integer.toHexString(response.command));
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
