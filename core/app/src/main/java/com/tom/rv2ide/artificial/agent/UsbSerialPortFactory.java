/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.artificial.agent;

import android.app.PendingIntent;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.usb.UsbDevice;
import android.hardware.usb.UsbDeviceConnection;
import android.hardware.usb.UsbManager;
import android.os.Build;
import com.hoho.android.usbserial.driver.CdcAcmSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialDriver;
import com.hoho.android.usbserial.driver.UsbSerialPort;
import com.hoho.android.usbserial.driver.UsbSerialProber;
import com.hoho.android.usbserial.util.SerialInputOutputManager;
import com.tom.rv2ide.ai.tool.mcu.McuFlashTool.SerialPortFactory;
import com.tom.rv2ide.ai.tool.mcu.SerialPort;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * [SerialPortFactory] 的 Android USB 实现（usb-serial-for-android 适配）。
 *
 * <p><b>为什么用 usb-serial-for-android</b>：CH340/CP210x/FTDI/PL2303 驱动
 * 全齐（ESP32 板载 USB-UART 就是这几种），MIT 协议，纯 Java 零 native。
 * 自己写 USB host 协议栈（bulk transfer + 各芯片初始化序列）是几千行
 * 且每种芯片一个坑——不重复造轮子。
 *
 * <p><b>权限模型</b>：Android 的 USB 设备权限是「每设备每会话弹一次」。
 * 这里用 PendingIntent + BroadcastReceiver 请求；用户拒绝后
 * listDevices 仍会列出但 open 会失败——工具层把失败转成引导文案。
 *
 * <p><b>设备标识</b>：用 "vid:pid serial" 组合（如 10C4:EA60 A503J）。
 * 模型在多设备时把这个标识传回 device 参数。
 */
public final class UsbSerialPortFactory implements SerialPortFactory {

  private final Context context;
  private final UsbManager usbManager;

  public UsbSerialPortFactory(Context context) {
    this.context = context.getApplicationContext();
    this.usbManager = (UsbManager) this.context.getSystemService(Context.USB_SERVICE);
  }

  @Override
  public List<String> listDevices() {
    List<String> out = new ArrayList<>();
    if (usbManager == null) return out;
    for (UsbSerialDriver driver : UsbSerialProber.getDefaultProber().findAllDrivers(usbManager)) {
      UsbDevice device = driver.getDevice();
      out.add(deviceId(device));
    }
    return out;
  }

  @Override
  public com.tom.rv2ide.ai.tool.mcu.EspFlasher.UsbStyle usbStyleOf(String device) {
    // CDC ACM 驱动命中的设备是芯片原生 USB（S2/S3/C3）；其余是 USB-UART 桥。
    // device 为空时按「唯一设备 / 首个 CDC 设备」推断（与 open 的空语义一致）。
    if (usbManager == null) return com.tom.rv2ide.ai.tool.mcu.EspFlasher.UsbStyle.UART_BRIDGE;
    java.util.List<UsbSerialDriver> drivers =
        UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
    if (drivers.isEmpty()) return com.tom.rv2ide.ai.tool.mcu.EspFlasher.UsbStyle.UART_BRIDGE;
    boolean singleDevice = device == null || device.isEmpty();
    for (UsbSerialDriver driver : drivers) {
      boolean match = singleDevice ? drivers.size() == 1
          : deviceId(driver.getDevice()).equals(device);
      if (match && driver instanceof CdcAcmSerialDriver) {
        return com.tom.rv2ide.ai.tool.mcu.EspFlasher.UsbStyle.NATIVE_CDC;
      }
    }
    return com.tom.rv2ide.ai.tool.mcu.EspFlasher.UsbStyle.UART_BRIDGE;
  }

  @Override
  public SerialPort open(String device) throws IOException {
    if (usbManager == null) {
      throw new IOException("设备无 USB host 支持");
    }
    return openByDeviceId(device, 0);
  }

  @Override
  public SerialPort reopen(String device) throws IOException {
    if (usbManager == null) {
      throw new IOException("设备无 USB host 支持");
    }
    // 1200bps 触摸后重新枚举：等设备回到总线上（USB 重新枚举 1-3s，
    // 触摸后已 sleep 3s，这里再带 3 次重试兜底慢枚举）。
    IOException last = null;
    for (int attempt = 0; attempt < 3; attempt++) {
      try {
        return openByDeviceId(device, 3000);
      } catch (IOException e) {
        last = e;
      }
      try {
        Thread.sleep(1000);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw last;
      }
    }
    throw last;
  }

  /**
   * 按设备标识找驱动并开串口。
   *
   * @param scanTimeoutMs 设备不在列表里时的等待时长（重新枚举场景给 >0）
   */
  private SerialPort openByDeviceId(String device, long scanTimeoutMs) throws IOException {
    UsbSerialDriver selected = findDriver(device, scanTimeoutMs);
    UsbDevice usbDevice = selected.getDevice();
    if (!usbManager.hasPermission(usbDevice)) {
      requestPermissionSync(usbDevice);
      if (!usbManager.hasPermission(usbDevice)) {
        throw new IOException("USB 权限被拒绝。重新插拔设备并在弹窗中允许。");
      }
    }
    UsbDeviceConnection connection = usbManager.openDevice(usbDevice);
    if (connection == null) {
      throw new IOException("打开 USB 设备失败（可能被其它程序占用）");
    }
    UsbSerialPort port = selected.getPorts().get(0);
    return new UsbSerialPortAdapter(context, port, connection, usbDevice);
  }

  /** 扫驱动列表找目标设备；找不到时在 scanTimeoutMs 内轮询重试。 */
  private UsbSerialDriver findDriver(String device, long scanTimeoutMs) throws IOException {
    long deadline = System.currentTimeMillis() + scanTimeoutMs;
    while (true) {
      List<UsbSerialDriver> drivers =
          UsbSerialProber.getDefaultProber().findAllDrivers(usbManager);
      if (drivers.isEmpty()) {
        if (System.currentTimeMillis() >= deadline) {
          throw new IOException("没有已连接的 USB 串口设备（检查线缆与 OTG）");
        }
      } else if (device == null || device.isEmpty()) {
        if (drivers.size() > 1) {
          throw new IOException("发现 " + drivers.size() + " 个设备，需指定其一");
        }
        return drivers.get(0);
      } else {
        for (UsbSerialDriver driver : drivers) {
          if (deviceId(driver.getDevice()).equals(device)) {
            return driver;
          }
        }
        if (System.currentTimeMillis() >= deadline) {
          throw new IOException("指定设备 " + device + " 不在可用列表中");
        }
      }
      try {
        Thread.sleep(500);
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        throw new IOException("等待设备枚举被中断");
      }
    }
  }

  /** 同步等一次权限弹窗（最长 30s）。 */
  private void requestPermissionSync(UsbDevice device) throws IOException {
    final Object lock = new Object();
    final String action = "com.tom.rv2ide.USB_PERMISSION";
    BroadcastReceiver receiver = new BroadcastReceiver() {
      @Override
      public void onReceive(Context ctx, Intent intent) {
        if (action.equals(intent.getAction())) {
          synchronized (lock) {
            lock.notifyAll();
          }
        }
      }
    };
    int flags = Build.VERSION.SDK_INT >= 31 ? PendingIntent.FLAG_MUTABLE : 0;
    PendingIntent permissionIntent =
        PendingIntent.getBroadcast(context, 0, new Intent(action), flags);
    if (Build.VERSION.SDK_INT >= 33) {
      context.registerReceiver(receiver, new IntentFilter(action), Context.RECEIVER_NOT_EXPORTED);
    } else {
      context.registerReceiver(receiver, new IntentFilter(action));
    }
    try {
      usbManager.requestPermission(device, permissionIntent);
      synchronized (lock) {
        try {
          lock.wait(30_000);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    } finally {
      try {
        context.unregisterReceiver(receiver);
      } catch (IllegalArgumentException ignored) {
        // 已注销
      }
    }
  }

  static String deviceId(UsbDevice device) {
    String serial;
    try {
      serial = device.getSerialNumber();
    } catch (SecurityException e) {
      serial = null; // 无权限时 API 29+ 抛 SecurityException
    }
    String id = String.format("%04X:%04X", device.getVendorId(), device.getProductId());
    if (serial != null && !serial.isEmpty()) {
      id += " " + serial;
    }
    return id;
  }

  /** 单个串口的 usb-serial-for-android 适配。 */
  private static final class UsbSerialPortAdapter implements SerialPort {

    private final Context context;
    private final UsbSerialPort port;
    private final UsbDeviceConnection connection;
    private final UsbDevice device;
    private volatile boolean open;
    // 读缓冲：SerialInputIOManager 的监听线程往里塞，read() 从里取。
    private final ConcurrentLinkedQueue<Byte> readBuffer = new ConcurrentLinkedQueue<>();
    private SerialInputOutputManager ioManager;

    UsbSerialPortAdapter(
        Context context, UsbSerialPort port, UsbDeviceConnection connection, UsbDevice device) {
      this.context = context;
      this.port = port;
      this.connection = connection;
      this.device = device;
    }

    @Override
    public void open(int baudRate) throws IOException {
      if (open) return;
      port.open(connection);
      port.setParameters(baudRate, 8, UsbSerialPort.STOPBITS_1, UsbSerialPort.PARITY_NONE);
      // 读线程：usb-serial-for-android 的标准用法（SerialInputIOManager）。
      ioManager = new SerialInputOutputManager(port, new SerialInputOutputManager.Listener() {
        @Override
        public void onNewData(byte[] data) {
          for (byte b : data) {
            readBuffer.add(b);
          }
        }

        @Override
        public void onRunError(Exception e) {
          // 读线程挂了（拔线/断开）：后续 read 返回 0，close 幂等。
        }
      });
      // 3.12.0：start() 自管读线程（旧版是 Runnable 要自己 new Thread）。
      ioManager.start();
      open = true;
    }

    @Override
    public void close() {
      if (!open) return;
      open = false;
      if (ioManager != null) {
        ioManager.stop();
      }
      try {
        port.close();
      } catch (IOException ignored) {
      }
    }

    @Override
    public int read(byte[] buffer, int max, long timeoutMs) {
      long deadline = System.currentTimeMillis() + timeoutMs;
      int n = 0;
      while (n == 0 && System.currentTimeMillis() < deadline) {
        Byte b;
        while (n < max && (b = readBuffer.poll()) != null) {
          buffer[n++] = b;
        }
        if (n == 0) {
          try {
            Thread.sleep(10);
          } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            break;
          }
        }
      }
      return n;
    }

    @Override
    public void write(byte[] data) throws IOException {
      if (!open) throw new IOException("串口未打开");
      port.write(data, 5000);
    }

    @Override
    public void setControlLines(boolean dtr, boolean rts) throws IOException {
      if (!open) throw new IOException("串口未打开");
      // usb-serial-for-android 的 DTR/RTS 语义：setDTR(true) 拉低 DTR 线（有效电平）。
      port.setDTR(dtr);
      port.setRTS(rts);
    }

    @Override
    public boolean isOpen() {
      return open;
    }
  }
}
