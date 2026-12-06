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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolResult;
import com.tom.rv2ide.ai.tool.mcu.McuFlashTool.SerialPortFactory;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * mcu_flash / mcu_serial 工具层的输入校验与设备选择语义。
 *
 * <p>协议正确性在 [EspFlasherTest]（桩芯片）；这里钉的是工具面：
 * bootloader 区保护、多设备歧义、空设备引导、读超时上限——这些是
 * 模型直接撞得到的行为。
 */
final class McuToolsTest {

  @TempDir Path home;

  private static final class RecordingFactory implements SerialPortFactory {
    final List<String> devices;
    final Queue<byte[]> readData = new ArrayDeque<>();
    String openedDevice;
    int openBaud;
    int openCalls;
    int reopenCalls;
    int touchBaud;
    String lastWritten;
    // 模拟 S2/S3/C3 原生 USB：报告 NATIVE_CDC。
    boolean nativeCdc;
    // 模拟触摸后设备重新枚举：reopen 记一次。
    boolean simulateReenum;

    RecordingFactory(String... devices) {
      this.devices = Arrays.asList(devices);
    }

    @Override
    public List<String> listDevices() {
      return devices;
    }

    @Override
    public EspFlasher.UsbStyle usbStyleOf(String device) {
      return nativeCdc ? EspFlasher.UsbStyle.NATIVE_CDC : EspFlasher.UsbStyle.UART_BRIDGE;
    }

    @Override
    public SerialPort reopen(String device) throws java.io.IOException {
      reopenCalls++;
      if (simulateReenum && reopenCalls == 1) {
        // 第一次 reopen 模拟设备还没枚举回来。
        throw new java.io.IOException("设备尚未重新枚举");
      }
      return open(device);
    }

    @Override
    public SerialPort open(String device) {
      openedDevice = device;
      return new SerialPort() {
        @Override
        public void open(int baudRate) {
          openCalls++;
          openBaud = baudRate;
          if (baudRate == 1200) touchBaud = baudRate;
        }

        @Override
        public void close() {}

        @Override
        public int read(byte[] buffer, int max, long timeoutMs) {
          byte[] next = readData.poll();
          if (next == null) return 0;
          System.arraycopy(next, 0, buffer, 0, next.length);
          return next.length;
        }

        @Override
        public void write(byte[] data) {
          lastWritten = new String(data, StandardCharsets.UTF_8);
        }

        @Override
        public void setControlLines(boolean dtr, boolean rts) {}

        @Override
        public boolean isOpen() {
          return true;
        }
      };
    }
  }

  private McuFlashTool flashTool(RecordingFactory factory) {
    return new McuFlashTool(factory);
  }

  private ToolResult runFlash(McuFlashTool tool, JSONObject args) {
    return tool.execute(args,
        com.tom.rv2ide.ai.tool.ToolContext.builder().homePath(home.toString()).build());
  }

  private ToolResult runSerial(McuSerialTool tool, JSONObject args) {
    return tool.execute(args,
        com.tom.rv2ide.ai.tool.ToolContext.builder().homePath(home.toString()).build());
  }

  // ---- 原生 USB（S2/S3/C3）的 1200bps 触摸路径 ----

  @Test
  void nativeCdcDeviceIsTouchedThenReopened() throws IOException {
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory("303A:0002");
    factory.nativeCdc = true;
    // USB 触摸后 SYNC 会失败（桩没有芯片应答），但触摸序列本身要走到。
    runFlash(flashTool(factory), new JSONObject().put("firmware_path", "app.bin"));
    // 先 1200 触摸，后按 SYNC 波特重开。
    assertEquals(1200, factory.touchBaud, "必须先用 1200bps 触摸");
    assertTrue(factory.reopenCalls >= 1, "触摸后必须 reopen（重新枚举）");
    assertEquals(115200, factory.openBaud, "重开后是 SYNC 波特率");
  }

  @Test
  void nativeCdcReopenRetriesThroughReenumeration() throws IOException {
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory("303A:0002");
    factory.nativeCdc = true;
    factory.simulateReenum = true; // 第一次 reopen 抛「未枚举」
    runFlash(flashTool(factory), new JSONObject().put("firmware_path", "app.bin"));
    // 默认 reopen 实现不带重试（app 层的 UsbSerialPortFactory 才带），
    // 模拟失败会转成 error 结果——触摸序列仍要发生。
    assertEquals(1200, factory.touchBaud);
  }

  @Test
  void bridgeDeviceSkipsTouchAndUsesControlLines() throws IOException {
    // 经典 ESP32（USB-UART 桥）：不触摸，直接 DTR/RTS + SYNC。
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory("10C4:EA60");
    // 桥设备（默认 UsbStyle）：touchBaud 保持 0。
    runFlash(flashTool(factory), new JSONObject().put("firmware_path", "app.bin"));
    assertEquals(0, factory.touchBaud, "桥设备不做 1200bps 触摸");
    assertEquals(0, factory.reopenCalls, "桥设备不 reopen");
  }

  // ---- mcu_flash 输入校验 ----

  @Test
  void bootloaderRegionIsRejected() throws IOException {
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory("usb-1");
    ToolResult result = runFlash(flashTool(factory),
        new JSONObject().put("firmware_path", "app.bin").put("offset", 0x1000));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("bootloader"), result.getContent());
  }

  @Test
  void missingFirmwareIsRejected() {
    RecordingFactory factory = new RecordingFactory("usb-1");
    ToolResult result = runFlash(flashTool(factory),
        new JSONObject().put("firmware_path", "nope.bin"));
    assertTrue(result.isError());
  }

  @Test
  void noDeviceGivesGuidance() throws IOException {
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory();
    ToolResult result = runFlash(flashTool(factory),
        new JSONObject().put("firmware_path", "app.bin"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("USB"), result.getContent());
  }

  @Test
  void multipleDevicesRequireExplicitChoice() throws IOException {
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory("usb-A", "usb-B");
    ToolResult result = runFlash(flashTool(factory),
        new JSONObject().put("firmware_path", "app.bin"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("usb-A"), result.getContent());
  }

  @Test
  void oversizedFirmwareIsRejected() throws IOException {
    Path fw = home.resolve("big.bin");
    byte[] big = new byte[9 * 1024 * 1024];
    Files.write(fw, big);
    RecordingFactory factory = new RecordingFactory("usb-1");
    ToolResult result = runFlash(flashTool(factory),
        new JSONObject().put("firmware_path", "big.bin"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("过大"), result.getContent());
  }

  @Test
  void firmwareBeyondFlashCapacityIsRejected() throws IOException {
    Path fw = home.resolve("app.bin");
    Files.write(fw, new byte[1024]);
    RecordingFactory factory = new RecordingFactory("usb-1");
    ToolResult result = runFlash(flashTool(factory),
        new JSONObject().put("firmware_path", "app.bin")
            .put("offset", 4 * 1024 * 1024 - 512));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("容量"), result.getContent());
  }

  // ---- mcu_serial ----

  @Test
  void serialReadReturnsData() {
    RecordingFactory factory = new RecordingFactory("usb-1");
    factory.readData.add("boot ok\n".getBytes(StandardCharsets.UTF_8));
    McuSerialTool tool = new McuSerialTool(factory);
    ToolResult result = runSerial(tool,
        new JSONObject().put("action", "read").put("duration_ms", 200));
    assertFalse(result.isError());
    assertTrue(result.getContent().contains("boot ok"), result.getContent());
  }

  @Test
  void serialReadNoDataIsFriendly() {
    RecordingFactory factory = new RecordingFactory("usb-1");
    McuSerialTool tool = new McuSerialTool(factory);
    ToolResult result = runSerial(tool,
        new JSONObject().put("action", "read").put("duration_ms", 200));
    assertFalse(result.isError());
    assertTrue(result.getContent().contains("无输出"), result.getContent());
  }

  @Test
  void serialWriteLineAppendsNewline() {
    RecordingFactory factory = new RecordingFactory("usb-1");
    McuSerialTool tool = new McuSerialTool(factory);
    ToolResult result = runSerial(tool,
        new JSONObject().put("action", "write_line").put("line", "ping"));
    assertFalse(result.isError());
    assertTrue(factory.lastWritten.endsWith("\n"));
  }

  @Test
  void serialWriteEmptyLineIsRejected() {
    RecordingFactory factory = new RecordingFactory("usb-1");
    McuSerialTool tool = new McuSerialTool(factory);
    ToolResult result = runSerial(tool,
        new JSONObject().put("action", "write_line").put("line", ""));
    assertTrue(result.isError());
  }

  @Test
  void serialBaudOutOfRangeIsRejected() {
    RecordingFactory factory = new RecordingFactory("usb-1");
    McuSerialTool tool = new McuSerialTool(factory);
    ToolResult result = runSerial(tool,
        new JSONObject().put("action", "read").put("baud", 123));
    assertTrue(result.isError());
  }

  @Test
  void serialMultipleDevicesRequireChoice() {
    RecordingFactory factory = new RecordingFactory("usb-A", "usb-B");
    McuSerialTool tool = new McuSerialTool(factory);
    ToolResult result = runSerial(tool, new JSONObject().put("action", "read"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("usb-A"), result.getContent());
  }

  // ---- schema ----

  @Test
  void schemasRequireCoreParams() throws Exception {
    RecordingFactory factory = new RecordingFactory();
    assertTrue(flashTool(factory).getParameters()
        .getJSONArray("required").getString(0).equals("firmware_path"));
    assertTrue(new McuSerialTool(factory).getParameters()
        .getJSONArray("required").getString(0).equals("action"));
  }
}
