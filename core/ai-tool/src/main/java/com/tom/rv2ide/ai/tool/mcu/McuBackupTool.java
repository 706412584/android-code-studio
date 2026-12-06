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
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Base64;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 备份 ESP32 板上固件（dump flash 到项目文件）。
 *
 * <p><b>为什么需要它</b>：板上跑的往往是出厂固件或用户的现有程序，烧录
 * 会覆盖且不可恢复（除非有备份）。mcu_flash 之前的提示文案只能让模型
 * 「建议用户自己备份」——本工具让备份成为一次工具调用。
 *
 * <p><b>实现</b>：ROM loader 没有整段读命令（READ_FLASH 是 stub only），
 * 备份必须经 [EspStubLoader] 上传 esptool 官方 stub（IRAM 小程序）再
 * READ_FLASH。stub 二进制在 assets/mcu-stubs/（esptool 5.x v1 格式），
 * 由注入的 [StubImageProvider] 供给（ai-tool 模块读不了 Android assets）。
 *
 * <p><b>危险面</b>：只读不写，无破坏性；但 dump 的是用户设备上的固件
 * （可能有版权），留在项目里不外传。
 */
public final class McuBackupTool extends BaseTool {

  /** 单段读取上限：2MB。全盘 dump 分段做（RAM/超时约束）。 */
  private static final int MAX_CHUNK = 2 * 1024 * 1024;

  private final McuFlashTool.SerialPortFactory portFactory;
  private final StubImageProvider stubProvider;

  /** stub 二进制供给（app 层读 assets；测试给桩）。 */
  public interface StubImageProvider {
    /** 按芯片名给 stub（esp32/esp32s2/esp32s3/esp32c3）。 */
    EspStubLoader.StubImage stubFor(String chip) throws IOException;
  }

  public McuBackupTool(
      McuFlashTool.SerialPortFactory portFactory, StubImageProvider stubProvider) {
    this.portFactory = portFactory;
    this.stubProvider = stubProvider;
  }

  @Override
  public String getName() {
    return ToolNames.MCU_BACKUP;
  }

  @Override
  public String getDescription() {
    return "备份 ESP32 板上固件到项目文件（dump flash）。"
        + "chip 必填（esp32/esp32s2/esp32s3/esp32c3，不确定时看板子丝印或先试 esp32s3）。"
        + "默认读全盘（size_bytes 按芯片常见容量，如 4MB），输出到项目下 "
        + "backups/mcu-dump-<chip>-<时间戳>.bin。"
        + "烧录前建议先备份一次出厂固件。只读不写，对设备无风险。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.SYSTEM;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.READ;
  }

  @Override
  public boolean needsConfirmation() {
    // 只读设备，但会往项目写一个几 MB 的文件。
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
                    "chip",
                    new JSONObject()
                        .put("type", "string")
                        .put("enum", new JSONArray()
                            .put("esp32").put("esp32s2").put("esp32s3").put("esp32c3"))
                        .put("description", "芯片型号（决定 stub 与地址映射）。"))
                .put(
                    "size_bytes",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "读取字节数（默认 4MB 全盘；也可只备份应用区 0x10000 起）。"))
                .put(
                    "offset",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "起始偏移，默认 0。"))
                .put(
                    "device",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "串口设备标识（多个设备时必填）。")))
        .put("required", new JSONArray().put("chip"));
  }

  @Override
  public ToolResult execute(JSONObject input, com.tom.rv2ide.ai.tool.ToolContext context) {
    try {
      String chip = input.optString("chip", "");
      if (chip.isEmpty()) {
        return error("chip 不能为空（esp32/esp32s2/esp32s3/esp32c3）");
      }
      long offset = input.optLong("offset", 0);
      long size = input.optLong("size_bytes", 4 * 1024 * 1024L);
      if (size <= 0 || size > 16 * 1024 * 1024L) {
        return error("size_bytes 不合法（1B-16MB）");
      }
      if (offset < 0) {
        return error("offset 不能为负");
      }

      String device = input.optString("device", "");
      List<String> devices = portFactory.listDevices();
      if (devices.isEmpty()) {
        return error("没有可用的 USB 串口设备。请连接开发板并允许 USB 权限。");
      }
      if (device.isEmpty() && devices.size() > 1) {
        return error("发现 " + devices.size() + " 个串口设备，请在 device 参数里指定: "
            + String.join(", ", devices));
      }

      EspFlasher.UsbStyle style = portFactory.usbStyleOf(device);
      SerialPort port = portFactory.open(device);
      try {
        // 进入下载模式（USB-JTAG 复位会重枚举 USB——连接死后必须 reopen）。
        port.open(EspFlasher.SYNC_BAUD);
        EspFlasher flasher = new EspFlasher(port);
        flasher.setUsbStyle(style);
        flasher.enterBootloader();
        if (style == EspFlasher.UsbStyle.NATIVE_CDC) {
          port.close();
          try {
            Thread.sleep(1000); // 等重枚举稳定
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
          }
          port = portFactory.reopen(device);
          port.open(EspFlasher.SYNC_BAUD);
        }
        flasher = new EspFlasher(port);
        flasher.setUsbStyle(EspFlasher.UsbStyle.UART_BRIDGE); // 已进入，不再复位
        flasher.syncOnly();
        // SPI 初始化（ROM 要求：不 attach 则读 flash 直接失败）。
        flasher.attachSpi();
        // 诊断锚点：MD5 也走 SPI——若它超时而 0xE 不行，是 0xE 特定问题。
        com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.Response probe =
            flasher.md5Of(0, 64);

        // ROM 慢读（READ_FLASH_SLOW）：每命令 64 字节。放弃 stub 路径——
        // v1/v2 stub 在 USB-JTAG 上数据帧均收不到（stub IO 后端问题），
        // ROM 慢读全走 ROM 命令，与烧录同一信任域。
        byte[] all = flasher.romReadFlash(offset, (int) size,
            (percent, stage) -> { });
        // MD5 校验：ROM 的 SPI_FLASH_MD5。
        com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.Response md5 =
            flasher.md5Of(offset, (int) size);
        String romMd5 = EspRomProtocol.parseRomMd5(md5);
        String localMd5 = EspFlasher.md5Hex(all);
        if (!romMd5.equalsIgnoreCase(localMd5)) {
          return error("MD5 校验失败：芯片=" + romMd5 + " 本地=" + localMd5
              + "（读取数据可能损坏，请重试）");
        }

        // 落盘：项目下 backups/。
        Path backupDir = java.nio.file.Paths.get(context.getHomePath(), "backups");
        Files.createDirectories(backupDir);
        Path out = backupDir.resolve("mcu-dump-" + chip + "-" + System.currentTimeMillis() + ".bin");
        Files.write(out, all);
        return ok("备份完成: " + out.getFileName() + "（" + all.length + " 字节，"
            + "MD5 已校验）。恢复烧录时 offset=0 用 mcu_flash 写回。");
      } finally {
        port.close();
      }
    } catch (IOException | EspRomProtocol.ProtocolException e) {
      return error("备份失败: " + e.getMessage()
          + "。常见原因：芯片型号选错（chip 参数）、设备未进下载模式、串口被占用。");
    } catch (RuntimeException e) {
      com.tom.rv2ide.ai.tool.ExceptionUtils.restoreInterrupt(e);
      return error("备份异常: "
          + com.tom.rv2ide.ai.tool.ExceptionUtils.describeException(e));
    }
  }

  /** 从 esptool stub json 文本解析 [EspStubLoader.StubImage]（app 层 assets 读出后调用）。 */
  public static EspStubLoader.StubImage parseStubJson(String json) throws IOException {
    try {
      JSONObject obj = new JSONObject(json);
      return new EspStubLoader.StubImage(
          Base64.getDecoder().decode(obj.getString("text")),
          obj.getLong("text_start"),
          Base64.getDecoder().decode(obj.getString("data")),
          obj.getLong("data_start"),
          obj.getLong("entry"));
    } catch (org.json.JSONException e) {
      throw new IOException("stub json 解析失败: " + e.getMessage(), e);
    }
  }

  /** 供测试直接构桩。 */
  static EspStubLoader.StubImage stubImage(byte[] text, long textStart, long entry) {
    return new EspStubLoader.StubImage(text, textStart, new byte[0], 0, entry);
  }
}
