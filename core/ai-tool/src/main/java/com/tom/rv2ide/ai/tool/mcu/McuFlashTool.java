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

import com.tom.rv2ide.ai.tool.BaseTool;
import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolDisplayCategory;
import com.tom.rv2ide.ai.tool.api.ToolNames;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 烧录固件到 ESP32（经 USB 串口 + ROM loader 协议，纯 Java 实现）。
 *
 * <p><b>为什么是独立工具而不是 shell_execute 跑 esptool</b>：esptool
 * 官方不支持 Android（无 /dev/ttyUSB 节点、依赖 pyserial）；手机上拿
 * USB 串口权限必须走 Android USB API。本工具经 [EspFlasher] 直接说
 * ROM 协议，全程零外部二进制。
 *
 * <p><b>与 mcu_serial 的分工</b>：烧录是「写 flash + 校验 + 重启」的
 * 一次性动作；串口监视是「读运行日志 / 发一行输入」的持续交互。烧录
 * 完成后用 mcu_serial 看启动输出是标准闭环。
 *
 * <p><b>危险面</b>：写的是物理设备的 flash——写错偏移可能覆盖 bootloader
 * 区导致变砖（可救但要用外部工具）。因此 needsConfirmation=true，且
 * offset 不允许落在 0x0-0x8000（bootloader 区）。
 */
public final class McuFlashTool extends BaseTool {

  /** bootloader 区保护：0x0-0x8000 是 ESP32 bootloader+分区表，误写必砖。 */
  private static final long BOOTLOADER_GUARD = 0x8000L;

  /** 固件大小上限：16MB flash 都装得下，但单次工具调用不该传这么大。 */
  private static final int MAX_FIRMWARE = 8 * 1024 * 1024;

  private final SerialPortFactory portFactory;

  /** 串口工厂：按设备标识（USB device id 或路径）开一个串口。 */
  public interface SerialPortFactory {
    /** 打开指定串口；device 未指定时开唯一可用的。找不到或多个时抛 IOException。 */
    SerialPort open(String device) throws IOException;

    /** 当前可用的串口设备标识列表（供模型先探测）。 */
    java.util.List<String> listDevices();

    /**
     * 设备的 USB 代际：CDC ACM 设备（VID 303A）是 USB-JTAG-Serial
     * （S2/S3/C3/P4），用 USB-JTAG 脉冲序列进下载模式；USB-UART 桥
     * （CP210x/CH340 等）是经典 ESP32，用经典 DTR/RTS 序列。
     * 默认返回 {@link EspFlasher.UsbStyle#UART_BRIDGE}（未知设备按桥处理）。
     */
    default EspFlasher.UsbStyle usbStyleOf(String device) {
      return EspFlasher.UsbStyle.UART_BRIDGE;
    }

    /**
     * 保留接口：历史上为 1200bps 触摸后的重新枚举准备。USB-JTAG 模式
     * 确认**不换描述符**（bootloader 同设备应答）后已不使用，但留着以备
     * ROM 直连场景（真有换描述符的板型）。
     */
    default SerialPort reopen(String device) throws IOException {
      return open(device);
    }
  }

  public McuFlashTool(SerialPortFactory portFactory) {
    this.portFactory = portFactory;
  }

  @Override
  public String getName() {
    return ToolNames.MCU_FLASH;
  }

  @Override
  public String getDescription() {
    return "烧录固件到 ESP32（经 USB 串口，ROM loader 协议）。"
        + "firmware_path 指向 .bin 文件（不是 ELF），offset 默认 0x10000（应用区）。"
        + "烧录后自动 MD5 校验，校验通过才重启运行。"
        + "烧录前设备需已进入下载模式或板卡支持自动复位（DTR/RTS 接线）。"
        + "烧完用 mcu_serial 看启动日志。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.SYSTEM;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.SHELL;
  }

  @Override
  public boolean needsConfirmation() {
    // 写物理设备 flash，最高危险面。
    return true;
  }

  @Override
  public boolean isConcurrencySafe() {
    // 串口是独占资源。
    return false;
  }

  @Override
  public JSONObject getParameters() throws org.json.JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put(
                    "firmware_path",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "固件 .bin 文件路径（项目内）。"))
                .put(
                    "offset",
                    new JSONObject()
                        .put("type", "number")
                        .put("description",
                            "flash 内偏移，默认 0x10000（ESP32 应用区）。禁止 0x0-0x8000（bootloader 区）。"))
                .put(
                    "flash_size",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "芯片 flash 总大小字节，默认 4MB（4194304）。"))
                .put(
                    "device",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "串口设备标识（多个设备时必填；省略时用唯一设备）。")))
        .put("required", new JSONArray().put("firmware_path"));
  }

  @Override
  public ToolResult execute(JSONObject input, com.tom.rv2ide.ai.tool.ToolContext context) {
    try {
      String firmwarePath = input.optString("firmware_path", "");
      if (firmwarePath.isEmpty()) {
        return error("firmware_path 不能为空");
      }
      File firmware = com.tom.rv2ide.ai.tool.FileToolPathPolicy.resolve(context, firmwarePath);
      if (!firmware.isFile()) {
        return error("固件不存在: " + firmware);
      }
      long size = firmware.length();
      if (size == 0) {
        return error("固件是空文件");
      }
      if (size > MAX_FIRMWARE) {
        return error("固件过大（" + size + " 字节，上限 " + MAX_FIRMWARE + "）");
      }
      byte[] data = Files.readAllBytes(firmware.toPath());

      long offset = input.optLong("offset", 0x10000L);
      if (offset < BOOTLOADER_GUARD) {
        return error("offset 0x" + Long.toHexString(offset) + " 落在 bootloader 区（<0x8000），拒绝写入。"
            + "应用固件请用默认 0x10000。");
      }
      long flashSize = input.optLong("flash_size", 4 * 1024 * 1024L);
      if (offset + size > flashSize) {
        return error("固件超出 flash 容量：offset=" + offset + " size=" + size + " flash=" + flashSize);
      }

      String device = input.optString("device", "");
      java.util.List<String> devices = portFactory.listDevices();
      if (devices.isEmpty()) {
        return error("没有可用的 USB 串口设备。请把开发板用 USB 线连到手机，"
            + "并在弹出的权限对话框里允许。");
      }
      if (device.isEmpty() && devices.size() > 1) {
        return error("发现 " + devices.size() + " 个串口设备，请在 device 参数里指定一个: "
            + String.join(", ", devices));
      }

      SerialPort port = portFactory.open(device);
      try {
        // 串口代际：USB-JTAG-Serial（S2/S3/C3，CDC 设备）用 USB-JTAG 脉冲序列
        // 进下载模式；USB-UART 桥（经典 ESP32）用 DTR/RTS 经典序列。
        // 两者都不换 USB 描述符——bootloader 在同一设备上应答，无需 reopen。
        EspFlasher.UsbStyle style = portFactory.usbStyleOf(device);
        port.open(EspFlasher.SYNC_BAUD);
        EspFlasher flasher = new EspFlasher(port);
        flasher.setUsbStyle(style);
        flasher.enterBootloader();
        if (style == EspFlasher.UsbStyle.NATIVE_CDC) {
          port.close();
          try {
            Thread.sleep(1000); // 复位重枚举等待
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          port = portFactory.reopen(device);
          port.open(EspFlasher.SYNC_BAUD);
        }
        flasher = new EspFlasher(port);
        flasher.setUsbStyle(EspFlasher.UsbStyle.UART_BRIDGE); // 已进入
        StringBuilder report = new StringBuilder();
        String md5 = flasher.flash(data, offset, flashSize, (percent, stage) ->
            report.setLength(0));
        flasher.runUserCode();
        return ok("烧录成功（" + size + " 字节 → offset 0x" + Long.toHexString(offset)
            + "，MD5 校验一致: " + md5 + "）。设备已重启运行新固件，"
            + "用 mcu_serial 可看启动日志。");
      } finally {
        port.close();
      }
    } catch (IOException | com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.ProtocolException e) {
      return error("烧录失败: " + e.getMessage()
          + "。常见原因：设备未进下载模式（按住 BOOT 再按 RST）、串口被其它程序占用、"
          + "波特率不稳（换根 USB 线）。");
    } catch (RuntimeException e) {
      com.tom.rv2ide.ai.tool.ExceptionUtils.restoreInterrupt(e);
      return error("烧录异常: "
          + com.tom.rv2ide.ai.tool.ExceptionUtils.describeException(e));
    }
  }
}
