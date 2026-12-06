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
import java.nio.charset.StandardCharsets;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 读单片机串口输出 / 向串口写一行（ESP32/Arduino 调试监视器）。
 *
 * <p><b>与 terminal_read 的分工</b>：那是读**内置终端**（Termux 会话），
 * 本工具读**外接 USB 设备**的串口——两条完全不同的数据通路。
 *
 * <p><b>典型闭环</b>：mcu_flash 烧录 → 本工具读 5 秒启动日志 →
 * 发现问题改代码重编 → 再烧。写一行（write_line）用于跟 REPL 或
 * 自定义串口协议交互。
 *
 * <p><b>危险面</b>：读是纯观察；写一行可能触发设备动作（取决于固件）。
 * 但与烧录（写 flash）相比面小得多，归入普通确认级。
 */
public final class McuSerialTool extends BaseTool {

  /** 默认波特率：ESP32 出厂 115200。 */
  private static final int DEFAULT_BAUD = 115200;

  /** 单次读取时长上限 60s：监视器不是常驻会话，长观察应分多次调。 */
  private static final long MAX_READ_MS = 60_000;

  /** 输出上限 32KB：与 shell_execute 对齐。 */
  private static final int MAX_OUTPUT = 32 * 1024;

  private final McuFlashTool.SerialPortFactory portFactory;

  public McuSerialTool(McuFlashTool.SerialPortFactory portFactory) {
    this.portFactory = portFactory;
  }

  @Override
  public String getName() {
    return ToolNames.MCU_SERIAL;
  }

  @Override
  public String getDescription() {
    return "读 USB 串口设备的输出（单片机调试监视器），或向串口写一行。"
        + "action=read 时读 duration_ms 毫秒的输出（默认 5000，上限 60000）；"
        + "action=write_line 时发送一行文本。"
        + "波特率默认 115200（ESP32 标准）。"
        + "典型用法：烧录后读启动日志、观察运行期输出、给固件发指令。";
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
    // 读是观察；写一行影响设备但面小于烧录。统一确认级（权限层按工具分级）。
    return true;
  }

  @Override
  public boolean isConcurrencySafe() {
    // 串口独占。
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
                    "action",
                    new JSONObject()
                        .put("type", "string")
                        .put("enum", new JSONArray().put("read").put("write_line"))
                        .put("description", "read=读输出；write_line=写一行文本"))
                .put(
                    "duration_ms",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "read 的读取时长毫秒（默认 5000，上限 60000）。"))
                .put(
                    "line",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "write_line 要发送的文本（不含换行，自动补 \\n）。"))
                .put(
                    "baud",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "波特率，默认 115200。"))
                .put(
                    "device",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "串口设备标识（多个设备时必填）。")))
        .put("required", new JSONArray().put("action"));
  }

  @Override
  public ToolResult execute(JSONObject input, com.tom.rv2ide.ai.tool.ToolContext context) {
    String action = input.optString("action", "read");
    int baud = input.optInt("baud", DEFAULT_BAUD);
    if (baud < 9600 || baud > 921600) {
      return error("波特率 " + baud + " 超出常见范围（9600-921600）");
    }
    String device = input.optString("device", "");
    java.util.List<String> devices = portFactory.listDevices();
    if (devices.isEmpty()) {
      return error("没有可用的 USB 串口设备。请连接开发板并允许 USB 权限。");
    }
    if (device.isEmpty() && devices.size() > 1) {
      return error("发现 " + devices.size() + " 个串口设备，请在 device 参数里指定: "
          + String.join(", ", devices));
    }

    try {
      SerialPort port = portFactory.open(device);
      try {
        port.open(baud);
        if ("write_line".equals(action)) {
          String line = input.optString("line", "");
          if (line.isEmpty()) {
            return error("write_line 需要非空 line 参数");
          }
          port.write((line + "\n").getBytes(StandardCharsets.UTF_8));
          return ok("已发送: " + line);
        }
        // read
        long duration = input.optLong("duration_ms", 5000);
        duration = Math.min(Math.max(duration, 100), MAX_READ_MS);
        StringBuilder out = new StringBuilder();
        byte[] chunk = new byte[4096];
        long deadline = System.currentTimeMillis() + duration;
        while (System.currentTimeMillis() < deadline) {
          int n = port.read(chunk, chunk.length, 200);
          if (n > 0) {
            out.append(new String(chunk, 0, n, StandardCharsets.UTF_8));
            if (out.length() > MAX_OUTPUT * 4) break; // 防爆内存
          }
        }
        String text = out.toString().replace("\r\n", "\n").replace("\r", "");
        if (text.isEmpty()) {
          return ok("（" + duration + "ms 内无输出。设备可能没在跑固件，或波特率不对。）");
        }
        if (text.length() > MAX_OUTPUT) {
          text = com.tom.rv2ide.ai.tool.ToolOutputSpill.middleTruncate(text, MAX_OUTPUT);
        }
        return ok(text);
      } finally {
        port.close();
      }
    } catch (IOException e) {
      return error("串口操作失败: " + e.getMessage());
    } catch (RuntimeException e) {
      com.tom.rv2ide.ai.tool.ExceptionUtils.restoreInterrupt(e);
      return error("串口异常: "
          + com.tom.rv2ide.ai.tool.ExceptionUtils.describeException(e));
    }
  }
}
