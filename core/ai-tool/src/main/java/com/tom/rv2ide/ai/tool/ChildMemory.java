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

package com.tom.rv2ide.ai.tool;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;

/**
 * 通过 {@code /proc} 找到刚启动的子进程并读取它的常驻内存（仅 Linux/Android）。
 *
 * <p>为什么需要它：{@code java.lang.Process.pid()} 在 Android 上到 API 37.2 才有，
 * 而 r2 的全量分析在几 MiB 的库上就能吃掉几百 MiB 原生内存；没有上限的话，
 * 模型对一个很大的文件发起分析，被低内存查杀的可能是整个 IDE 进程。
 *
 * <p>为什么扫 {@code /proc} 而不是解析 {@code Process.toString()}：后者是没有约定的
 * 字符串格式。这里只依赖稳定的内核接口：{@code /proc/<pid>/stat} 的 ppid 与
 * starttime、{@code /proc/<pid>/cmdline}。读不到（非 Linux、被 SELinux 拒绝、
 * 进程已退出）一律返回 -1，调用方据此关闭看门狗，不影响分析本身。
 */
final class ChildMemory {

  private static final Path PROC = Paths.get("/proc");
  private static final int MAX_PROC_BYTES = 8192;

  private ChildMemory() {}

  /**
   * 找本进程刚启动的、命令行以 {@code executable} 开头的子进程。
   *
   * @return pid；找不到返回 -1
   */
  static long findPid(String executable) {
    String self = read(PROC.resolve("self/stat"));
    int space = self.indexOf(' ');
    if (space <= 0) {
      return -1;
    }
    long parent;
    try {
      parent = Long.parseLong(self.substring(0, space));
    } catch (NumberFormatException e) {
      return -1;
    }
    String[] names = PROC.toFile().list();
    if (names == null) {
      return -1;
    }
    long newest = -1;
    long newestStart = -1;
    for (String name : names) {
      long pid;
      try {
        pid = Long.parseLong(name);
      } catch (NumberFormatException e) {
        continue;
      }
      String stat = read(PROC.resolve(name).resolve("stat"));
      // 同一个可执行文件可能并发跑着上一次的分析；取 starttime 最新的，即刚启动的这个。
      long start = startTimeOfChild(stat, parent);
      if (start < 0 || start <= newestStart) {
        continue;
      }
      String cmdline = read(PROC.resolve(name).resolve("cmdline"));
      if (cmdline.startsWith(executable) && (cmdline.length() == executable.length()
          || cmdline.charAt(executable.length()) == '\0')) {
        newest = pid;
        newestStart = start;
      }
    }
    return newest;
  }

  /** 常驻内存（kB）；读不到返回 -1。 */
  static long residentKb(long pid) {
    return parseResidentKb(read(PROC.resolve(Long.toString(pid)).resolve("status")));
  }

  /** 从 {@code /proc/<pid>/status} 的文本里取 VmRSS 的 kB 值；没有这一行时返回 -1。 */
  static long parseResidentKb(String status) {
    for (String line : status.split("\n")) {
      if (line.startsWith("VmRSS:")) {
        String[] parts = line.trim().split("\\s+");
        if (parts.length < 2) {
          return -1;
        }
        try {
          return Long.parseLong(parts[1]);
        } catch (NumberFormatException e) {
          return -1;
        }
      }
    }
    return -1;
  }

  /**
   * 解析 {@code /proc/<pid>/stat}：{@code pid (comm) state ppid ... starttime ...}。
   * comm 里可以含空格和括号，所以从最后一个 {@code )} 之后开始数字段。
   *
   * @return 子进程的 starttime；不是 {@code parent} 的子进程或格式不符时返回 -1
   */
  static long startTimeOfChild(String stat, long parent) {
    int end = stat.lastIndexOf(')');
    if (end < 0) {
      return -1;
    }
    String[] fields = stat.substring(end + 1).trim().split("\\s+");
    // fields[0] 是第 3 项 state，ppid 是第 4 项，starttime 是第 22 项。
    if (fields.length < 20) {
      return -1;
    }
    try {
      return Long.parseLong(fields[1]) == parent ? Long.parseLong(fields[19]) : -1;
    } catch (NumberFormatException e) {
      return -1;
    }
  }

  private static String read(Path file) {
    try {
      byte[] all = Files.readAllBytes(file);
      return new String(all, 0, Math.min(all.length, MAX_PROC_BYTES), StandardCharsets.UTF_8);
    } catch (IOException | RuntimeException e) {
      // 别的 uid 的进程、已经退出的进程、非 Linux 平台：都当作读不到。
      return "";
    }
  }

  static boolean isSupported() {
    File self = PROC.resolve("self/stat").toFile();
    return self.canRead();
  }
}
