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
import static org.junit.jupiter.api.Assertions.assertNotNull;

import java.io.InputStream;
import org.junit.jupiter.api.Test;

/**
 * STM32 端到端模拟闭环：**真实工具链产物** × 虚拟芯片。
 *
 * <p><b>验证的链条</b>：NDK clang 编译的 STM32F4 固件（76 字节，含
 * 向量表）→ Stm32Flasher 经 AN3155 协议 mass erase + 分块写 → 协议
 * 读回（RM）→ 与原固件逐字节比对。这条链在真板上就是「烧录 + 回读
 * 校验」；桩上跑通 = 协议与编排的正确性已被真实产物压过。
 */
final class Stm32EndToEndTest {

  private static byte[] realStm32Firmware() throws Exception {
    try (InputStream in = Stm32EndToEndTest.class
        .getResourceAsStream("/mcu/stm32f4-blink.bin")) {
      assertNotNull(in, "测试资源 stm32f4-blink.bin 缺失");
      return in.readAllBytes();
    }
  }

  @Test
  void flashAndReadBackRealFirmware() throws Exception {
    byte[] firmware = realStm32Firmware();
    // 向量表头：SP + reset PC（Thumb 位）。
    assertEquals(0x20020000, Integer.toUnsignedLong(
        java.nio.ByteBuffer.wrap(firmware, 0, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt()));
    assertEquals(0x08000009, Integer.toUnsignedLong(
        java.nio.ByteBuffer.wrap(firmware, 4, 4).order(java.nio.ByteOrder.LITTLE_ENDIAN).getInt()));

    // 虚拟芯片（复用 Stm32FlasherTest 的桩——独立副本避免耦合）。
    VirtualChip chip = new VirtualChip(2 * 1024 * 1024);
    Stm32Flasher flasher = new Stm32Flasher(chip);

    flasher.handshake();
    // 预填旧数据（验证 mass erase 清干净）。
    java.util.Arrays.fill(chip.flash, 0, 256, (byte) 0xAB);
    flasher.massErase();
    assertEquals(0xFF, chip.flash[0] & 0xFF, "mass erase 后为 0xFF");

    flasher.flash(firmware, 0x08000000L, null);

    // 协议读回（RM）——烧录校验的真实路径。
    byte[] readBack = flasher.read(0x08000000L, firmware.length, null);
    assertArrayEquals(firmware, readBack, "读回与烧入一致");

    // GO 跳转 reset handler。
    flasher.go(0x08000009L);
    assertEquals(0x08000009L, chip.jumpedTo);
  }

  @Test
  void multiBlockFirmwareRoundTrips() throws Exception {
    // 造一个 600 字节固件（跨 3 个 256B 块）验证分块逻辑。
    byte[] firmware = new byte[600];
    for (int i = 0; i < firmware.length; i++) firmware[i] = (byte) (i * 7 + 3);
    VirtualChip chip = new VirtualChip(64 * 1024);
    Stm32Flasher flasher = new Stm32Flasher(chip);
    flasher.handshake();
    flasher.massErase();
    flasher.flash(firmware, 0x08000000L, null);
    byte[] back = flasher.read(0x08000000L, 600, null);
    assertArrayEquals(firmware, back);
  }

  /** 独立虚拟芯片（与 Stm32FlasherTest 同协议语义，避免测试间耦合）。 */
  private static final class VirtualChip implements SerialPort {
    final byte[] flash;
    final java.util.ArrayDeque<Byte> toHost = new java.util.ArrayDeque<>();
    long jumpedTo = -1;

    VirtualChip(int flashSize) {
      flash = new byte[flashSize];
      java.util.Arrays.fill(flash, (byte) 0xFF);
    }

    void ack() {
      toHost.add((byte) Stm32RomProtocol.ACK);
    }

    void nack() {
      toHost.add((byte) Stm32RomProtocol.NACK);
    }

    private static final long FLASH_BASE = 0x08000000L;
    private int state;
    private int pendingCmd = -1;
    private int addrBytes;
    private long pendingAddr;
    private int addrXor;
    private int xorSoFar;
    private int blockLen;
    private int rmLen;
    private final java.io.ByteArrayOutputStream scratch =
        new java.io.ByteArrayOutputStream();

    @Override
    public void write(byte[] data) {
      for (byte b : data) step(b & 0xFF);
    }

    private void step(int b) {
      switch (state) {
        case 0:
          if (b == Stm32RomProtocol.CMD_INIT) {
            ack();
          } else {
            pendingCmd = b;
            state = 1;
          }
          break;
        case 1:
          if ((b & 0xFF) != ((pendingCmd ^ 0xFF) & 0xFF)) {
            nack();
            state = 0;
            return;
          }
          handleCommand(pendingCmd);
          break;
        case 2:
          pendingAddr = (pendingAddr << 8) | b;
          addrXor ^= b;
          addrBytes++;
          if (addrBytes == 4) state = 3;
          break;
        case 3:
          if ((addrXor & 0xFF) != b) {
            nack();
            state = 0;
            return;
          }
          afterAddress();
          break;
        case 4:
          blockLen = b + 1;
          xorSoFar = b;
          scratch.reset();
          state = 5;
          break;
        case 5:
          xorSoFar ^= b;
          scratch.write(b);
          if (scratch.size() == blockLen) state = 6;
          break;
        case 6:
          if ((xorSoFar & 0xFF) != b) {
            nack();
            state = 0;
            return;
          }
          System.arraycopy(scratch.toByteArray(), 0, flash,
              (int) (pendingAddr - FLASH_BASE), scratch.size());
          ack();
          state = 0;
          break;
        case 8:
          rmLen = b;
          state = 9;
          break;
        case 9:
          if ((b & 0xFF) != ((rmLen ^ 0xFF) & 0xFF)) {
            nack();
            state = 0;
            return;
          }
          ack();
          int want = rmLen + 1;
          for (int i = 0; i < want; i++) {
            toHost.add(flash[(int) (pendingAddr - FLASH_BASE) + i]);
          }
          state = 0;
          break;
        case 10:
          if (b == 0xFF) state = 11;
          else { nack(); state = 0; }
          break;
        case 11:
          if (b == 0x00) {
            java.util.Arrays.fill(flash, (byte) 0xFF);
            ack();
          } else {
            nack();
          }
          state = 0;
          break;
        default:
          state = 0;
      }
    }

    private void handleCommand(int cmd) {
      switch (cmd) {
        case Stm32RomProtocol.CMD_GET: {
          byte[] cmds = {Stm32RomProtocol.CMD_GET, Stm32RomProtocol.CMD_GVR,
              Stm32RomProtocol.CMD_GID, Stm32RomProtocol.CMD_RM,
              Stm32RomProtocol.CMD_GO, Stm32RomProtocol.CMD_WM,
              Stm32RomProtocol.CMD_ER};
          toHost.add((byte) cmds.length);
          toHost.add((byte) 0x31);
          for (byte c : cmds) toHost.add(c);
          ack();
          state = 0;
          break;
        }
        case Stm32RomProtocol.CMD_GO:
        case Stm32RomProtocol.CMD_WM:
        case Stm32RomProtocol.CMD_RM:
          ack();
          state = 2; addrBytes = 0; pendingAddr = 0; addrXor = 0;
          pendingCmd = cmd;
          break;
        case Stm32RomProtocol.CMD_ER:
          ack();
          state = 10;
          break;
        default:
          nack();
          state = 0;
      }
    }

    private void afterAddress() {
      switch (pendingCmd) {
        case Stm32RomProtocol.CMD_GO:
          jumpedTo = pendingAddr;
          ack();
          state = 0;
          break;
        case Stm32RomProtocol.CMD_WM:
          ack();
          state = 4;
          break;
        case Stm32RomProtocol.CMD_RM:
          ack();
          state = 8;
          break;
        default:
          nack();
          state = 0;
      }
    }

    @Override
    public void open(int baudRate) {}

    @Override
    public void close() {}

    @Override
    public int read(byte[] buffer, int max, long timeoutMs) {
      int n = 0;
      while (n < max && !toHost.isEmpty()) {
        buffer[n++] = toHost.poll();
      }
      return n;
    }

    @Override
    public void setControlLines(boolean dtr, boolean rts) {}

    @Override
    public boolean isOpen() {
      return true;
    }
  }
}
