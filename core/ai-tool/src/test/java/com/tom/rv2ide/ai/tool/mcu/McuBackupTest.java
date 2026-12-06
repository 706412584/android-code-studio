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

import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolResult;
import com.tom.rv2ide.ai.tool.mcu.EspStubLoader.StubImage;
import java.io.IOException;
import java.io.UncheckedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * mcu_backup 的协议级与工具面验证。
 *
 * <p>「录好的芯片」桩同 [EspFlasherTest] 模式：stub 加载序列
 * （MEM_BEGIN/DATA/END + OHAI）与 READ_FLASH 的裸帧 + ack 节奏是
 * esptool 精确复刻，桩住序列即钉住协议。
 */
final class McuBackupTest {

  @TempDir Path home;

  /** 全协议桩串口：预置脚本化应答。 */
  private static final class ScriptedChip implements SerialPort {
    final Queue<byte[]> toDevice = new ArrayDeque<>(); // 主机发来的帧（解码后）
    final Queue<byte[]> fromDevice = new ArrayDeque<>(); // 芯片回的（SLIP 编码后）
    int baud;
    final StringBuilder writtenText = new StringBuilder();

    void respond(int cmd, byte[] data) {
      byte[] frame = new byte[8 + data.length];
      frame[0] = 0x01;
      frame[1] = (byte) cmd;
      frame[2] = (byte) data.length;
      System.arraycopy(data, 0, frame, 8, data.length);
      fromDevice.add(SlipCodec.encode(frame));
    }

    /** ROM 阶段命令（SYNC）的应答：4 字节状态（ROM 风格）。 */
    void respondRomOk(int cmd) {
      respond(cmd, new byte[] {0, 0, 0, 0});
    }

    /** stub 阶段命令（MEM/READ_FLASH）的应答：2 字节状态（stub 风格）。 */
    void respondOk(int cmd) {
      respond(cmd, new byte[] {0, 0});
    }

    void sendRaw(byte[] payload) {
      fromDevice.add(SlipCodec.encode(payload));
    }

    @Override
    public void open(int baudRate) {
      baud = baudRate;
    }

    @Override
    public void close() {}

    @Override
    public int read(byte[] buffer, int max, long timeoutMs) {
      byte[] next = fromDevice.poll();
      if (next == null) return 0;
      int n = Math.min(max, next.length);
      System.arraycopy(next, 0, buffer, 0, n);
      return n;
    }

    @Override
    public void write(byte[] data) {
      SlipCodec.DecodeResult r = SlipCodec.decode(data, 0, data.length);
      if (r.payload != null) toDevice.add(r.payload);
    }

    @Override
    public void setControlLines(boolean dtr, boolean rts) {}

    @Override
    public boolean isOpen() {
      return true;
    }
  }

  /**
   * ROM 慢读路径的芯片：SYNC → SPI_ATTACH → SET_PARAMS →
   * READ_FLASH_SLOW×N（每命令 64B+4 状态）→ SPI_FLASH_MD5。
   */
  private static ScriptedChip chipWithFlashContent(byte[] flashContent) {
    ScriptedChip chip = new ScriptedChip();
    chip.respondRomOk(EspRomProtocol.CMD_SYNC);
    chip.respondRomOk(EspRomProtocol.CMD_SPI_ATTACH);
    chip.respondRomOk(EspRomProtocol.CMD_SPI_SET_PARAMS);
    // 诊断锚点 MD5（备份流程在慢读前探测）。
    String probeMd5 = EspFlasher.md5Hex(
        java.util.Arrays.copyOfRange(flashContent, 0, Math.min(64, flashContent.length)));
    byte[] probe = new byte[36];
    System.arraycopy(probeMd5.getBytes(), 0, probe, 0, 32);
    chip.respond(EspRomProtocol.CMD_SPI_FLASH_MD5, probe);
    // READ_FLASH_SLOW：每次响应带 64B 数据 + 4B 状态（ROM 风格）。
    int blocks = (flashContent.length + 63) / 64;
    for (int i = 0; i < blocks; i++) {
      int from = i * 64;
      int len = Math.min(64, flashContent.length - from);
      byte[] payload = new byte[64 + 4];
      System.arraycopy(flashContent, from, payload, 0, len);
      // 剩余补 0（ROM 总回 64B 缓冲）。
      chip.respond(EspRomProtocol.CMD_READ_FLASH_SLOW, payload);
    }
    // MD5：32 hex ASCII + 4 状态。
    String md5 = EspFlasher.md5Hex(flashContent);
    byte[] md5Payload = new byte[36];
    System.arraycopy(md5.getBytes(), 0, md5Payload, 0, 32);
    chip.respond(EspRomProtocol.CMD_SPI_FLASH_MD5, md5Payload);
    return chip;
  }

  private static StubImage tinyStub() {
    // 16 字节 text、无 data 段。
    return new StubImage(new byte[16], 0x40378000L, new byte[0], 0, 0x40378010L);
  }

  @Test
  void runStubSendsMemSequenceAndWaitsOhai() throws Exception {
    ScriptedChip chip = new ScriptedChip();
    chip.respondRomOk(EspRomProtocol.CMD_SYNC);
    chip.respondOk(EspRomProtocol.CMD_MEM_BEGIN);
    chip.respondOk(EspRomProtocol.CMD_MEM_DATA);
    chip.respondOk(EspRomProtocol.CMD_MEM_END);
    chip.sendRaw("OHAI".getBytes(StandardCharsets.US_ASCII));

    new EspFlasher(chip).syncOnly();
    new EspStubLoader(chip, false).runStub(tinyStub());

    // 序列：SYNC、MEM_BEGIN、MEM_DATA、MEM_END。
    assertEquals(4, chip.toDevice.size());
    int[] cmds = {
      EspRomProtocol.CMD_SYNC,
      EspRomProtocol.CMD_MEM_BEGIN,
      EspRomProtocol.CMD_MEM_DATA,
      EspRomProtocol.CMD_MEM_END,
    };
    for (int i = 0; i < cmds.length; i++) {
      assertEquals(cmds[i], chip.toDevice.poll()[1] & 0xFF, "第 " + i + " 个命令");
    }
  }

  @Test
  void runStubTimesOutWithoutOhai() throws Exception {
    ScriptedChip chip = new ScriptedChip();
    chip.respondRomOk(EspRomProtocol.CMD_SYNC);
    chip.respondOk(EspRomProtocol.CMD_MEM_BEGIN);
    chip.respondOk(EspRomProtocol.CMD_MEM_DATA);
    // 不给 MEM_END 应答也不给 OHAI → 超时。
    new EspFlasher(chip).syncOnly();
    // MEM_END 的响应按 esptool 语义可忽略（等 OHAI 为准），所以只卡 OHAI。
    chip.respondOk(EspRomProtocol.CMD_MEM_END);
    IOException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            IOException.class,
            () -> new EspStubLoader(chip, false).runStub(tinyStub()));
    assertTrue(e.getMessage().contains("OHAI"), e.getMessage());
  }

  /** stub 路径专用桩（stub loader 单元测试用，与 ROM 慢读桩分离）。 */
  private static ScriptedChip chipWithStubRead(byte[] flashContent) {
    ScriptedChip chip = new ScriptedChip();
    chip.respondRomOk(EspRomProtocol.CMD_SYNC);
    chip.respondOk(EspRomProtocol.CMD_MEM_BEGIN);
    chip.respondOk(EspRomProtocol.CMD_MEM_DATA);
    chip.respondOk(EspRomProtocol.CMD_MEM_END);
    chip.sendRaw("OHAI".getBytes(StandardCharsets.US_ASCII));
    chip.respondOk(EspRomProtocol.CMD_SPI_ATTACH);
    chip.respondOk(EspRomProtocol.CMD_SPI_SET_PARAMS);
    chip.respondOk(EspRomProtocol.CMD_READ_FLASH_STUB);
    chip.sendRaw(flashContent);
    chip.sendRaw(EspFlasher.md5(flashContent));
    return chip;
  }

  @Test
  void readFlashReceivesDataVerifiesMd5AndAcks() throws Exception {
    byte[] flash = new byte[256];
    Arrays.fill(flash, (byte) 0xA5);
    ScriptedChip chip = chipWithStubRead(flash);

    new EspFlasher(chip).syncOnly();
    EspStubLoader loader = new EspStubLoader(chip, false);
    loader.runStub(tinyStub());
    byte[] out = loader.readFlash(0, flash.length);

    assertArrayEquals(flash, out);
    // 主机在数据帧后应发过 4 字节 ack（累计数）。
    // toDevice 队列尾段应含 ack（裸 SLIP 帧）。
    boolean sawAck = false;
    for (byte[] frame : chip.toDevice) {
      if (frame.length == 4) {
        sawAck = true;
      }
    }
    assertTrue(sawAck, "数据帧后必须回 4 字节累计 ack");
  }

  @Test
  void readFlashRejectsCorruptData() throws Exception {
    byte[] flash = new byte[128];
    Arrays.fill(flash, (byte) 0x5A);
    ScriptedChip chip = chipWithStubRead(flash);
    // 篡改回放的数据帧（队列倒数第 2 个：...READ_ACK, data, md5）。
    // 不动队头（SYNC 应答是 syncOnly 的第一个消费对象）。
    java.util.ArrayList<byte[]> frames = new java.util.ArrayList<>(chip.fromDevice);
    byte[] md5Frame = frames.remove(frames.size() - 1); // md5
    frames.remove(frames.size() - 1); // 原 data
    byte[] wrong = new byte[flash.length];
    Arrays.fill(wrong, (byte) 0x11); // 内容不同
    frames.add(SlipCodec.encode(wrong));
    frames.add(md5Frame); // MD5 还是原内容的 → 不匹配
    chip.fromDevice.clear();
    chip.fromDevice.addAll(frames);

    new EspFlasher(chip).syncOnly();
    EspStubLoader loader = new EspStubLoader(chip, false);
    loader.runStub(tinyStub());
    EspRomProtocol.ProtocolException e =
        org.junit.jupiter.api.Assertions.assertThrows(
            EspRomProtocol.ProtocolException.class, () -> loader.readFlash(0, 128));
    assertTrue(e.getMessage().contains("MD5"), e.getMessage());
  }

  // ---- 工具面 ----

  private static final class StubProvider implements McuBackupTool.StubImageProvider {
    @Override
    public StubImage stubFor(String chip) {
      return tinyStub();
    }
  }

  private static final class NoDevices implements McuFlashTool.SerialPortFactory {
    @Override
    public java.util.List<String> listDevices() {
      return java.util.Collections.emptyList();
    }

    @Override
    public SerialPort open(String device) {
      throw new UncheckedIOException(new IOException("no devices"));
    }
  }

  private ToolResult runBackup(McuBackupTool tool, JSONObject args) {
    return tool.execute(args,
        com.tom.rv2ide.ai.tool.ToolContext.builder().homePath(home.toString()).build());
  }

  @Test
  void noDeviceGivesGuidance() {
    McuBackupTool tool = new McuBackupTool(new NoDevices(), new StubProvider());
    ToolResult result = runBackup(tool, new JSONObject().put("chip", "esp32s3"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("USB"), result.getContent());
  }

  @Test
  void unsupportedChipIsRejected() {
    McuBackupTool tool = new McuBackupTool(new NoDevices(), new StubProvider());
    ToolResult result = runBackup(tool, new JSONObject().put("chip", "esp32p4"));
    assertTrue(result.isError());
  }

  @Test
  void emptyChipIsRejected() {
    McuBackupTool tool = new McuBackupTool(new NoDevices(), new StubProvider());
    ToolResult result = runBackup(tool, new JSONObject());
    assertTrue(result.isError());
  }

  @Test
  void parseStubJsonRoundTripsEsptoolFormat() throws Exception {
    // 与 assets/mcu-stubs 的格式一致（esptool v1 stub json）。
    String json = new JSONObject()
        .put("text", java.util.Base64.getEncoder().encodeToString(new byte[] {1, 2, 3, 4}))
        .put("text_start", 0x40378000L)
        .put("data", java.util.Base64.getEncoder().encodeToString(new byte[] {9}))
        .put("data_start", 0x3FCB0000L)
        .put("entry", 0x40378010L)
        .toString();
    StubImage image = McuBackupTool.parseStubJson(json);
    assertArrayEquals(new byte[] {1, 2, 3, 4}, image.text);
    assertEquals(0x40378000L, image.textStart);
    assertArrayEquals(new byte[] {9}, image.data);
    assertEquals(0x40378010L, image.entry);
  }

  @Test
  void backupWritesFileToProject() throws Exception {
    // 完整闭环：芯片有 256 字节内容，备份落盘项目 backups/。
    byte[] flash = new byte[256];
    Arrays.fill(flash, (byte) 0x3C);
    ScriptedChip chip = chipWithFlashContent(flash);

    McuBackupTool tool =
        new McuBackupTool(new SingleDeviceFactory(chip), new StubProvider());
    ToolResult result = runBackup(tool,
        new JSONObject().put("chip", "esp32s3").put("size_bytes", 256));
    assertFalse(result.isError(), result.getContent());
    assertTrue(result.getContent().contains("备份完成"), result.getContent());
    // 备份文件存在且内容一致。
    try (var files = Files.list(home.resolve("backups"))) {
      Path dump = files.findAny().orElseThrow();
      assertEquals(256, Files.size(dump));
      assertArrayEquals(flash, Files.readAllBytes(dump));
    }
  }

  /** 单设备工厂：open 返回预置的脚本芯片。 */
  private static final class SingleDeviceFactory implements McuFlashTool.SerialPortFactory {
    final ScriptedChip chip;

    SingleDeviceFactory(ScriptedChip chip) {
      this.chip = chip;
    }

    @Override
    public java.util.List<String> listDevices() {
      return java.util.Collections.singletonList("303A:1001 test");
    }

    @Override
    public SerialPort open(String device) {
      return chip;
    }

    @Override
    public EspFlasher.UsbStyle usbStyleOf(String device) {
      return EspFlasher.UsbStyle.UART_BRIDGE;
    }
  }
}
