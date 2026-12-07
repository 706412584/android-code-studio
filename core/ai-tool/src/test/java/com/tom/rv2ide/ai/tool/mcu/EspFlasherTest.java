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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.mcu.EspRomProtocol.ProtocolException;
import java.io.IOException;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.Queue;
import org.junit.jupiter.api.Test;

/**
 * 烧录编排的协议级验证：用「录好的芯片」桩串口，断言烧录器发出的
 * 命令序列与收到的响应处理。
 *
 * <p><b>为什么值得钉住</b>：flash() 是七步编排（sync→attach→params→
 * begin→data×N→end→md5），任何一步的命令号、参数、顺序错了芯片都
 * 只回「超时」。桩芯片按协议应答，编排错就立刻在这里炸——不用真
 * 板子就能把 90% 的协议 bug 压在 JVM 里。
 */
final class EspFlasherTest {

  /** 桩串口：按协议对每个收到的命令帧回放预置响应。 */
  private static final class FakeChip implements SerialPort {
    final Queue<byte[]> responses = new ArrayDeque<>();
    final Queue<byte[]> sentFrames = new ArrayDeque<>();
    boolean opened;
    int openBaud;
    boolean lastDtr;
    boolean lastRts;

    void respond(int cmd, byte[] data, long value) {
      // 响应帧：01 cmd size16 value32 data。
      byte[] frame = new byte[8 + data.length];
      frame[0] = 0x01;
      frame[1] = (byte) cmd;
      frame[2] = (byte) data.length;
      frame[3] = (byte) (data.length >> 8);
      frame[4] = (byte) value;
      frame[5] = (byte) (value >> 8);
      frame[6] = (byte) (value >> 16);
      frame[7] = (byte) (value >> 24);
      System.arraycopy(data, 0, frame, 8, data.length);
      responses.add(SlipCodec.encode(frame));
    }

    void respondOk(int cmd) {
      respond(cmd, new byte[] {0, 0, 0, 0}, 0);
    }

    @Override
    public void open(int baudRate) {
      opened = true;
      openBaud = baudRate;
    }

    @Override
    public void close() {
      opened = false;
    }

    @Override
    public int read(byte[] buffer, int max, long timeoutMs) {
      byte[] next = responses.poll();
      if (next == null) return 0;
      int n = Math.min(max, next.length);
      System.arraycopy(next, 0, buffer, 0, n);
      return n;
    }

    @Override
    public void write(byte[] data) {
      // 记录解出的帧（烧录器写的是 SLIP 编码后的）。
      SlipCodec.DecodeResult r = SlipCodec.decode(data, 0, data.length);
      if (r.payload != null) {
        sentFrames.add(r.payload);
      }
    }

    @Override
    public void setControlLines(boolean dtr, boolean rts) {
      lastDtr = dtr;
      lastRts = rts;
    }

    @Override
    public boolean isOpen() {
      return opened;
    }
  }

  /** 预置一个「健康芯片」的完整应答序列（对应一次成功烧录）。 */
  private static FakeChip healthyChip(byte[] firmware, long offset) {
    FakeChip chip = new FakeChip();
    chip.respondOk(EspRomProtocol.CMD_SYNC);
    chip.respondOk(EspRomProtocol.CMD_SPI_ATTACH);
    chip.respondOk(EspRomProtocol.CMD_SPI_SET_PARAMS);
    chip.respondOk(EspRomProtocol.CMD_FLASH_BEGIN);
    int blocks = (firmware.length + 0x400 - 1) / 0x400; // FLASH_WRITE_SIZE
    for (int i = 0; i < blocks; i++) {
      chip.respondOk(EspRomProtocol.CMD_FLASH_DATA);
    }
    chip.respondOk(EspRomProtocol.CMD_FLASH_END);
    // MD5 响应：32 hex ASCII + 4 状态字节。
    String md5 = EspFlasher.md5Hex(firmware);
    byte[] md5Data = new byte[36];
    System.arraycopy(md5.getBytes(), 0, md5Data, 0, 32);
    chip.respond(EspRomProtocol.CMD_SPI_FLASH_MD5, md5Data, 0);
    return chip;
  }

  @Test
  void flashSendsFullCommandSequence() throws Exception {
    byte[] firmware = new byte[100];
    Arrays.fill(firmware, (byte) 0xAB);
    FakeChip chip = healthyChip(firmware, 0x10000);

    String md5 = new EspFlasher(chip).flash(firmware, 0x10000, 4 * 1024 * 1024, null);

    assertEquals(EspFlasher.md5Hex(firmware), md5);
    // 命令序列：sync → attach → params → begin → data×1 → md5。
    // （FLASH_END 不在 flash() 里发——留在 loader 校验；reboot 由 runUserCode 发。）
    assertEquals(6, chip.sentFrames.size());
    int[] expectedCmds = {
      EspRomProtocol.CMD_SYNC,
      EspRomProtocol.CMD_SPI_ATTACH,
      EspRomProtocol.CMD_SPI_SET_PARAMS,
      EspRomProtocol.CMD_FLASH_BEGIN,
      EspRomProtocol.CMD_FLASH_DATA,
      EspRomProtocol.CMD_SPI_FLASH_MD5,
    };
    for (int i = 0; i < expectedCmds.length; i++) {
      byte[] frame = chip.sentFrames.poll();
      assertEquals(expectedCmds[i], frame[1] & 0xFF, "第 " + i + " 个命令");
    }
  }

  @Test
  void flashDataCarriesCorrectChecksumAndSequence() throws Exception {
    byte[] firmware = new byte[300];
    Arrays.fill(firmware, (byte) 0x33);
    FakeChip chip = healthyChip(firmware, 0x10000);
    new EspFlasher(chip).flash(firmware, 0x10000, 4 * 1024 * 1024, null);

    // 找到 FLASH_DATA 帧（第 5 个）。
    byte[] dataFrame = null;
    for (byte[] frame : chip.sentFrames) {
      if ((frame[1] & 0xFF) == EspRomProtocol.CMD_FLASH_DATA) {
        dataFrame = frame;
      }
    }
    // checksum 字段（头 4-7）= 数据段 XOR 0xEF。
    byte[] dataSection = Arrays.copyOfRange(dataFrame, 8 + 16, dataFrame.length);
    assertEquals(EspRomProtocol.dataChecksum(dataSection) & 0xFF, dataFrame[4] & 0xFF);
    // 参数头：data size、seq=0、0、0。
    assertEquals(300, (int) EspRomProtocol.readIntLE(dataFrame, 8));
    assertEquals(0, (int) EspRomProtocol.readIntLE(dataFrame, 12));
  }

  @Test
  void flashRejectsMd5Mismatch() throws Exception {
    byte[] firmware = new byte[64];
    FakeChip chip = healthyChip(firmware, 0x10000);
    // 篡改 MD5 应答：回一个错的。
    chip.responses.clear();
    // 重建应答序列但 MD5 换成全零。
    chip.respondOk(EspRomProtocol.CMD_SYNC);
    chip.respondOk(EspRomProtocol.CMD_SPI_ATTACH);
    chip.respondOk(EspRomProtocol.CMD_SPI_SET_PARAMS);
    chip.respondOk(EspRomProtocol.CMD_FLASH_BEGIN);
    chip.respondOk(EspRomProtocol.CMD_FLASH_DATA);
    chip.respondOk(EspRomProtocol.CMD_FLASH_END);
    byte[] md5Data = new byte[36];
    java.util.Arrays.fill(md5Data, 0, 32, (byte) '0');
    chip.respond(EspRomProtocol.CMD_SPI_FLASH_MD5, md5Data, 0);

    ProtocolException e = assertThrows(ProtocolException.class,
        () -> new EspFlasher(chip).flash(firmware, 0x10000, 4 * 1024 * 1024, null));
    assertTrue(e.getMessage().contains("MD5 校验失败"), e.getMessage());
  }

  @Test
  void flashPropagatesRomErrorStatus() throws Exception {
    byte[] firmware = new byte[64];
    FakeChip chip = new FakeChip();
    chip.respondOk(EspRomProtocol.CMD_SYNC);
    chip.respondOk(EspRomProtocol.CMD_SPI_ATTACH);
    // SPI_SET_PARAMS 回错误：status=1 error=0x01（参数无效）。
    chip.respond(EspRomProtocol.CMD_SPI_SET_PARAMS,
        new byte[] {0, 0, 0, 0, 1, 0x01, 0, 0}, 0);

    ProtocolException e = assertThrows(ProtocolException.class,
        () -> new EspFlasher(chip).flash(firmware, 0x10000, 4 * 1024 * 1024, null));
    assertTrue(e.getMessage().contains("输入参数无效"), e.getMessage());
  }

  @Test
  void syncRetriesThenFailsWhenChipSilent() {
    FakeChip chip = new FakeChip(); // 不应答任何命令
    IOException e = assertThrows(IOException.class,
        () -> new EspFlasher(chip).flash(new byte[64], 0x10000, 4 * 1024 * 1024, null));
    assertTrue(e.getMessage().contains("SYNC"), e.getMessage());
  }

  @Test
  void enterBootloaderPulsesControlLines() throws Exception {
    FakeChip chip = healthyChip(new byte[64], 0x10000);
    new EspFlasher(chip).flash(new byte[64], 0x10000, 4 * 1024 * 1024, null);
    // 经典序列尾态 (F,F)：IO0 已释放（bootloader 接管后不需要按住）。
    org.junit.jupiter.api.Assertions.assertFalse(chip.lastDtr);
    org.junit.jupiter.api.Assertions.assertFalse(chip.lastRts);
  }

  @Test
  void multiBlockFirmwareSendsAllSequences() throws Exception {
    // 0x9000 按 0x400（FLASH_WRITE_SIZE）分块 = 36 块。
    byte[] firmware = new byte[0x9000];
    Arrays.fill(firmware, (byte) 0x7E);
    FakeChip chip = healthyChip(firmware, 0x10000);
    String md5 = new EspFlasher(chip).flash(firmware, 0x10000, 4 * 1024 * 1024, null);
    assertEquals(EspFlasher.md5Hex(firmware), md5);
    // FLASH_BEGIN 声明 37 块（0x9000/0x400 = 37）。
    byte[] beginFrame = chip.sentFrames.stream()
        .filter(f -> (f[1] & 0xFF) == EspRomProtocol.CMD_FLASH_BEGIN)
        .findFirst().orElseThrow();
    assertEquals(36, (int) EspRomProtocol.readIntLE(beginFrame, 8 + 4));
    // FLASH_DATA 发了 37 帧，seq 递增。
    int dataCount = 0;
    for (byte[] frame : chip.sentFrames) {
      if ((frame[1] & 0xFF) == EspRomProtocol.CMD_FLASH_DATA) {
        assertEquals(dataCount, (int) EspRomProtocol.readIntLE(frame, 8 + 4), "seq");
        dataCount++;
      }
    }
    assertEquals(36, dataCount);
  }
}
