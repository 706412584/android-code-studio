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
import java.io.IOException;
import java.nio.file.Files;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * STM32 烧录 / 备份（ROM UART bootloader，AN3155 协议）。
 *
 * <p><b>与 mcu_flash（ESP32）的分工</b>：两个工具族协议完全不同
 * （ESP 是 SLIP+小端结构体+USB；STM32 是裸字节+大端地址+UART 8E1），
 * 分开比塞一个工具带 family 参数清晰——模型选错的代价是砖，宁可
 * 工具名里就带上芯片家族。
 *
 * <p><b>STM32 的进入方式</b>：BOOT0 拨 1 + 复位进 system memory
 * bootloader。多数开发板有 BOOT0 跳线或按键；串口适配器（CH340/CP210x
 * 经 OTG）的 DTR/RTS 不接 STM32 的 BOOT0/RESET（与 ESP 自动电路不同），
 * 所以**需要用户物理操作**——工具握手失败时给明确引导。
 *
 * <p><b>为什么 STM32 不需要单独的备份工具</b>：ROM 的 RM（读内存）
 * 原生可用，本工具的 action=backup 直接读（无 ESP 的 stub 坑）。
 */
public final class McuStm32Tool extends BaseTool {

  /** flash 基址：所有主循环内 STM32 都从这里开始。 */
  private static final long FLASH_BASE = 0x08000000L;

  /** 固件大小上限 2MB（主流 STM32F4 是 1-2MB flash）。 */
  private static final int MAX_FIRMWARE = 2 * 1024 * 1024;

  private final McuFlashTool.SerialPortFactory portFactory;

  public McuStm32Tool(McuFlashTool.SerialPortFactory portFactory) {
    this.portFactory = portFactory;
  }

  @Override
  public String getName() {
    return ToolNames.MCU_STM32;
  }

  @Override
  public String getDescription() {
    return "STM32 单片机烧录/备份/回读（ROM UART bootloader 协议）。"
        + "action=flash 烧固件（firmware_path 的 .bin 写到 flash 基址 0x08000000，"
        + "先全擦）；action=backup 备份 flash 到项目 backups/；"
        + "action=verify 回读比对。"
        + "使用前需让芯片进 bootloader：BOOT0 拨到 1（或按住 BOOT）按 RESET，"
        + "串口板（CH340/CP210x）连 STM32 的 USART1（PA9/PA10）。"
        + "波特率 115200。";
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
    // flash 全片擦除；backup 只读。统一确认（与 ESP 族同级）。
    return true;
  }

  @Override
  public boolean isConcurrencySafe() {
    return false; // 串口独占
  }

  @Override
  public JSONObject getParameters() throws org.json.JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put(
                    "action",
                    new JSONObject()
                        .put("type", "string")
                        .put("enum", new JSONArray()
                            .put("flash").put("backup").put("verify"))
                        .put("description", "flash=烧录；backup=备份；verify=回读比对"))
                .put(
                    "firmware_path",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "固件 .bin（flash 命令必填）。"))
                .put(
                    "size_bytes",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "backup/verify 的字节数（默认 512KB）"))
                .put(
                    "device",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "串口设备标识（多个设备时必填）")))
        .put("required", new JSONArray().put("action"));
  }

  @Override
  public ToolResult execute(JSONObject input, com.tom.rv2ide.ai.tool.ToolContext context) {
    String action = input.optString("action", "");
    String device = input.optString("device", "");
    try {
      List<String> devices = portFactory.listDevices();
      if (devices.isEmpty()) {
        return error("没有可用的 USB 串口设备。请把串口适配器（CH340/CP210x）"
            + "经 OTG 连到手机，USART1 接 STM32 的 PA9(TX)/PA10(RX)。");
      }
      if (device.isEmpty() && devices.size() > 1) {
        return error("发现 " + devices.size() + " 个串口设备，请在 device 参数里指定: "
            + String.join(", ", devices));
      }

      switch (action) {
        case "flash": {
          String fwPath = input.optString("firmware_path", "");
          if (fwPath.isEmpty()) return error("flash 需要 firmware_path");
          java.io.File fw = com.tom.rv2ide.ai.tool.FileToolPathPolicy.resolve(context, fwPath);
          if (!fw.isFile()) return error("固件不存在: " + fw);
          if (fw.length() == 0 || fw.length() > MAX_FIRMWARE) {
            return error("固件大小非法（1B-" + MAX_FIRMWARE + "）: " + fw.length());
          }
          byte[] firmware = Files.readAllBytes(fw.toPath());

          SerialPort port = portFactory.open(device);
          try {
            port.open(Stm32Flasher.BOOT_BAUD);
            Stm32Flasher flasher = new Stm32Flasher(port);
            flasher.handshake();
            flasher.massErase();
            flasher.flash(firmware, FLASH_BASE, (p, s) -> { });
            flasher.go(FLASH_BASE + 4); // 向量表[1] 是 reset handler
            return ok("烧录完成（" + firmware.length + " 字节 → 0x08000000，"
                + "全擦后写入，已跳转运行）。用 mcu_serial 可看 UART 输出。");
          } finally {
            port.close();
          }
        }
        case "backup":
        case "verify": {
          long size = input.optLong("size_bytes", 512 * 1024L);
          if (size <= 0 || size > MAX_FIRMWARE) {
            return error("size_bytes 不合法（1-" + MAX_FIRMWARE + "）");
          }
          SerialPort port = portFactory.open(device);
          try {
            port.open(Stm32Flasher.BOOT_BAUD);
            Stm32Flasher flasher = new Stm32Flasher(port);
            flasher.handshake();
            byte[] data = flasher.read(FLASH_BASE, (int) size, (p, s) -> { });
            if ("verify".equals(action)) {
              String fwPath = input.optString("firmware_path", "");
              if (fwPath.isEmpty()) return error("verify 需要 firmware_path");
              java.io.File fw = com.tom.rv2ide.ai.tool.FileToolPathPolicy.resolve(context, fwPath);
              byte[] expect = Files.readAllBytes(fw.toPath());
              boolean same = java.util.Arrays.equals(
                  java.util.Arrays.copyOf(data, Math.min(expect.length, data.length)), expect);
              return ok(same ? "回读一致（" + expect.length + " 字节）"
                  : "回读不一致！flash 内容与固件文件有差异（前 " + data.length + " 字节比对）");
            }
            java.nio.file.Path dir = java.nio.file.Paths.get(context.getHomePath(), "backups");
            Files.createDirectories(dir);
            java.nio.file.Path out = dir.resolve(
                "mcu-stm32-dump-" + System.currentTimeMillis() + ".bin");
            Files.write(out, data);
            return ok("备份完成: " + out.getFileName() + "（" + data.length + " 字节）。"
                + "恢复时 mcu_stm32 flash 烧回即可。");
          } finally {
            port.close();
          }
        }
        default:
          return error("action 必须是 flash/backup/verify");
      }
    } catch (IOException | com.tom.rv2ide.ai.tool.mcu.Stm32RomProtocol.ProtocolException e) {
      return error("STM32 操作失败: " + e.getMessage());
    } catch (RuntimeException e) {
      com.tom.rv2ide.ai.tool.ExceptionUtils.restoreInterrupt(e);
      return error("STM32 异常: "
          + com.tom.rv2ide.ai.tool.ExceptionUtils.describeException(e));
    }
  }
}
