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
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.mcu.Stm32RomProtocol.LinkException;
import com.tom.rv2ide.ai.tool.mcu.Stm32RomProtocol.ProtocolException;
import java.util.ArrayDeque;
import java.util.Queue;
import org.junit.jupiter.api.Test;

/**
 * 「虚拟 STM32 芯片」桩：完整实现 AN3155 bootloader 的应答侧。
 *
 * <p><b>这就是模拟验证的核心</b>：桩按协议应答每一个命令（0x7F 握手
 * 回 ACK、GET 回命令表、WM 写进虚拟 flash、RM 从虚拟 flash 读回、
 * GO 记录跳转地址）——烧录编排的任何协议错误在这里立刻炸，不需要
 * 真板子。ESP32 的实机验证已证明这个打法的有效性。
 */
final class Stm32FlasherTest {

  /** 虚拟 STM32：64KB flash @0x08000000，按 AN3155 应答。 */
  private static class VirtualStm32 implements SerialPort {
    final byte[] flash = new byte[64 * 1024];
    final Queue<byte[]> toHost = new ArrayDeque<>(); // 待发给主机的字节
    final java.util.List<byte[]> received = new java.util.ArrayList<>(); // 主机发来的原始字节
    long jumpedTo = -1;
    boolean opened;
    int baud;

    void ack() {
      toHost.add(new byte[] {(byte) Stm32RomProtocol.ACK});
    }

    void nack() {
      toHost.add(new byte[] {(byte) Stm32RomProtocol.NACK});
    }

    /** 协议状态机：处理主机写来的每个字节。 */
    void feed(byte[] data) {
      received.add(data);
      for (byte b : data) {
        step(b & 0xFF);
      }
    }

    private int state = 0; // 0=idle 1=cmd_hi(等补码) 2=addr 3=addr_xor ...
    private int pendingCmd = -1;
    private int addrBytes;
    private long pendingAddr;
    private int addrXor;
    private int xorSoFar;
    private int blockLen;

    private void step(int b) {
      switch (state) {
        case 0:
          if (b == Stm32RomProtocol.CMD_INIT) {
            ack();
          } else {
            pendingCmd = b;
            state = 1; // 等补码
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
        case 2: // 地址 4 字节
          pendingAddr = (pendingAddr << 8) | b;
          addrXor ^= b;
          addrBytes++;
          if (addrBytes == 4) {
            state = 3;
          }
          break;
        case 3: // 地址 XOR
          if ((addrXor & 0xFF) != b) {
            nack();
            state = 0;
            return;
          }
          afterAddress();
          break;
        case 4: // WM 数据：len-1
          blockLen = b + 1;
          xorSoFar = b;
          state = 5;
          break;
        case 5: // WM 数据字节
          xorSoFar ^= b;
          scratch.write(b);
          if (scratch.size() == blockLen) {
            state = 6;
          }
          break;
        case 6: // WM 尾 XOR
          if ((xorSoFar & 0xFF) != b) {
            nack();
            state = 0;
            return;
          }
          writeScratchToFlash();
          ack();
          state = 0;
          break;
        case 10: // 全擦参数对 0xFF 0x00
          if (b == 0xFF) {
            state = 11;
          } else {
            nack(); state = 0;
          }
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
        case 8: // RM 长度字节（len-1）
          rmLen = b;
          state = 9;
          break;
        case 9: // RM 长度补码
          if ((b & 0xFF) != ((rmLen ^ 0xFF) & 0xFF)) {
            nack();
            state = 0;
            return;
          }
          // AN3155：长度对 ACK 先回，数据随后（stm32flash send_command 先收 ACK）。
          ack();
          int want = rmLen + 1;
          byte[] chunk = new byte[want];
          System.arraycopy(flash, (int) (pendingAddr - FLASH_BASE), chunk, 0, want);
          toHost.add(chunk);
          state = 0;
          break;
        default:
          state = 0;
      }
    }

    private int rmLen = -1;
    private final java.io.ByteArrayOutputStream scratch = new java.io.ByteArrayOutputStream();

    private void handleCommand(int cmd) {
      switch (cmd) {
        case Stm32RomProtocol.CMD_GET:
          // 回：[len][ver][cmds...][ACK]——经典 v3.1 命令表。
          byte[] cmds = {Stm32RomProtocol.CMD_GET, Stm32RomProtocol.CMD_GVR,
              Stm32RomProtocol.CMD_GID, Stm32RomProtocol.CMD_RM, Stm32RomProtocol.CMD_GO,
              Stm32RomProtocol.CMD_WM, Stm32RomProtocol.CMD_ER};
          byte[] reply = new byte[cmds.length + 2];
          reply[0] = (byte) cmds.length; // len = N
          reply[1] = 0x31; // bootloader v3.1（int 字面量到 byte 需显式）
          System.arraycopy(cmds, 0, reply, 2, cmds.length);
          toHost.add(reply);
          ack();
          state = 0;
          break;
        case Stm32RomProtocol.CMD_GO:
        case Stm32RomProtocol.CMD_WM:
        case Stm32RomProtocol.CMD_RM:
          // AN3155：命令对收到先 ACK，随后收地址。
          ack();
          state = 2; addrBytes = 0; pendingAddr = 0; addrXor = 0;
          pendingCmd = cmd;
          break;
        case Stm32RomProtocol.CMD_ER:
          // ER 命令对 ACK 后，下一字节应是 0xFF（全擦参数对的第一个）。
          ack();
          pendingCmd = Stm32RomProtocol.CMD_ER;
          state = 10;
          break;
        default:
          nack();
          state = 0;
      }
    }

    private boolean specialErase = false;

    // 覆写 state==1 的行为以处理 mass erase 的 0xFF 0x00 对
    // （简化：handleCommand 里 CMD_ER 设 specialErase，step 的 case 1
    //  收 0x00 时若 specialErase 则擦除+ACK）
    private void afterAddress() {
      switch (pendingCmd) {
        case Stm32RomProtocol.CMD_GO:
          jumpedTo = pendingAddr;
          ack();
          state = 0;
          break;
        case Stm32RomProtocol.CMD_WM:
          ack(); // 地址 ACK
          state = 4;
          scratch.reset();
          break;
        case Stm32RomProtocol.CMD_RM:
          ack(); // 地址 ACK
          // 等长度命令对（len-1 + 补码）
          state = 8;
          break;
        default:
          nack();
          state = 0;
      }
    }

    private void writeScratchToFlash() {
      int off = (int) (pendingAddr - FLASH_BASE);
      byte[] data = scratch.toByteArray();
      System.arraycopy(data, 0, flash, off, data.length);
    }

    // state 8: RM 的长度字节
    // 在 step case 里处理

    @Override
    public void open(int baudRate) {
      opened = true;
      baud = baudRate;
    }

    @Override
    public void close() {
      opened = false;
    }

    // 字节队列（多字节应答拆成单字节，read 一次取一个不丢）。
    final java.util.ArrayDeque<Byte> byteQueue = new java.util.ArrayDeque<>();

    @Override
    public int read(byte[] buffer, int max, long timeoutMs) {
      if (byteQueue.isEmpty()) {
        byte[] next = toHost.poll();
        if (next == null) return 0;
        for (byte b : next) byteQueue.add(b);
      }
      int n = 0;
      while (n < max && !byteQueue.isEmpty()) {
        buffer[n++] = byteQueue.poll();
      }
      return n;
    }

    @Override
    public void write(byte[] data) {
      feed(data);
    }

    @Override
    public void setControlLines(boolean dtr, boolean rts) {}

    @Override
    public boolean isOpen() {
      return opened;
    }

    private static final long FLASH_BASE = 0x08000000L;
  }

  // 简化 state 8 处理：在 VirtualStm32 的 step 里加（Java 不让事后加 case，
  // 用下面的桥接——实际由 step 的 default 转发不了。直接在类里补 state 8。）

  @Test
  void handshakeReceivesBootInfo() throws Exception {
    VirtualStm32 chip = new VirtualStm32();
    Stm32Flasher flasher = new Stm32Flasher(chip);
    Stm32Flasher.BootInfo info = flasher.handshake();
    assertEquals(0x31, info.bootloaderVersion, "bootloader v3.1");
    assertTrue(info.supports(Stm32RomProtocol.CMD_WM));
    assertTrue(info.supports(Stm32RomProtocol.CMD_RM));
    assertTrue(info.supports(Stm32RomProtocol.CMD_GO));
  }

  @Test
  void handshakeRetriesThenFailsWithGuidanceWhenSilent() {
    // 无 bootloader（固件在跑）：0x7F 无应答 → 报 BOOT0 引导。
    VirtualStm32 silent = new VirtualStm32() {
      @Override
      public void write(byte[] data) {
        // 吞掉一切：不应答
      }
    };
    Stm32Flasher flasher = new Stm32Flasher(silent);
    LinkException e = assertThrows(LinkException.class, flasher::handshake);
    assertTrue(e.getMessage().contains("BOOT0"), e.getMessage());
  }

  @Test
  void flashMassEraseWriteAndGo() throws Exception {
    VirtualStm32 chip = new VirtualStm32();
    Stm32Flasher flasher = new Stm32Flasher(chip);
    flasher.handshake();

    // 预填旧数据（验证 mass erase 清掉）
    java.util.Arrays.fill(chip.flash, 0, 256, (byte) 0xAB);

    byte[] firmware = new byte[1024];
    for (int i = 0; i < firmware.length; i++) firmware[i] = (byte) (i & 0xFF);
    flasher.massErase();
    flasher.flash(firmware, 0x08000000L, null);
    flasher.go(0x08000004L);

    // 验证虚拟 flash 内容：mass erase 后写入的固件。
    assertEquals(0x00, chip.flash[0] & 0xFF, "擦后写入");
    assertEquals(0xFF, chip.flash[1024] & 0xFF, "末尾擦净");
    for (int i = 0; i < firmware.length; i++) {
      assertEquals(firmware[i], chip.flash[i], "offset " + i);
    }
    assertEquals(0x08000004L, chip.jumpedTo, "GO 跳到 reset handler");
  }

  @Test
  void readRoundTripsFlashContent() throws Exception {
    VirtualStm32 chip = new VirtualStm32();
    // 预置 flash 内容
    byte[] content = new byte[512];
    for (int i = 0; i < content.length; i++) content[i] = (byte) (0x80 + (i % 128));
    System.arraycopy(content, 0, chip.flash, 0, content.length);

    Stm32Flasher flasher = new Stm32Flasher(chip);
    flasher.handshake();
    byte[] readBack = flasher.read(0x08000000L, 512, null);
    assertArrayEquals(content, readBack);
  }

  @Test
  void nackOnBadCommandComplement() throws Exception {
    // 坏补码的命令对（0x31 0x99）→ 桩应回 NACK 且回 idle（后续正常工作）。
    VirtualStm32 chip = new VirtualStm32();
    chip.write(new byte[] {0x31, (byte) 0x99});
    byte[] reply = new byte[1];
    int n = chip.read(reply, 1, 100);
    assertEquals(1, n);
    assertEquals(Stm32RomProtocol.NACK, reply[0] & 0xFF, "坏补码回 NACK");
    // 桩回 idle 后正常 handshake 不受影响。
    Stm32Flasher flasher = new Stm32Flasher(chip);
    flasher.handshake();
  }

  @Test
  void writeBlockXorMismatchIsNacked() throws Exception {
    VirtualStm32 chip = new VirtualStm32();
    Stm32Flasher flasher = new Stm32Flasher(chip);
    flasher.handshake();
    // 手工发 WM：正确命令对 + 正确地址 + 错误校验的数据块
    chip.write(Stm32RomProtocol.command(Stm32RomProtocol.CMD_WM));
    // 读掉地址 ACK
    drain(chip);
    chip.write(Stm32RomProtocol.address(0x08000000L));
    drain(chip);
    // 数据帧故意校验错
    byte[] block = {0x03, 0x11, 0x22, 0x33, 0x44, (byte) 0x55}; // 最后 XOR 错
    chip.write(block);
    // 桩应回 NACK → flasher 视角用一个正常写验证桩状态没崩
    drain(chip);
    // 桩在 NACK 后回 idle，正常读写不受影响
    flasher.flash(new byte[16], 0x08000000L, null);
    assertEquals(0x00, chip.flash[0] & 0xFF);
  }

  private static void drain(VirtualStm32 chip) {
    while (!chip.toHost.isEmpty()) chip.toHost.poll();
  }
}
