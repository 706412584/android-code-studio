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

import java.io.IOException;

/**
 * 串口抽象（mcu 包的注入边界，镜像 [RgBackend]/[PythonBackend] 的模式）。
 *
 * <p><b>为什么抽接口</b>：mcu 包在 ai-tool 模块（纯 Java、零 Android 依赖，
 * JVM 单测的前提），而 USB 串口在 Android 是 {@code android.hardware.usb}
 * API——那在 app 层。接口让烧录协议与工具只面向「字节进出 + DTR/RTS」，
 * 具体怎么开串口（usb-serial-for-android / 测试桩）由注入方决定。
 *
 * <p><b>线程语义</b>：read/write 可能被不同线程调用（读线程 vs 烧录主线程），
 * 实现自行保证安全。close 幂等。
 */
public interface SerialPort {

  /** 打开串口。已打开时重复调用是 no-op。 */
  void open(int baudRate) throws IOException;

  /** 关闭串口（幂等）。 */
  void close();

  /** 阻塞读最多 {@code max} 字节；返回实际读到的数量，0 表示超时无数据。 */
  int read(byte[] buffer, int max, long timeoutMs) throws IOException;

  /** 全量写出。 */
  void write(byte[] data) throws IOException;

  /**
   * 设置 DTR/RTS 控制线（进入/退出下载模式用）。
   *
   * <p>ESP32 的经典电路：IO0（BOOT）接 DTR 反相、EN（RESET）接 RTS 反相。
   * esptool 的进入序列依赖「DTR=false RTS=true → DTR=true RTS=false」的组合
   * 脉冲把 IO0 拉低的同时复位芯片。
   */
  void setControlLines(boolean dtr, boolean rts) throws IOException;

  /** 是否已打开。 */
  boolean isOpen();

  /**
   * 丢弃接收缓冲里的全部滞留数据（错位恢复用）。
   *
   * <p>慢读的偶发丢包会让 SLIP 帧错位：半帧残留会吞掉后续重试的
   * 响应。失败重试前 purge 再重发。
   */
  default void purge() {}
}
