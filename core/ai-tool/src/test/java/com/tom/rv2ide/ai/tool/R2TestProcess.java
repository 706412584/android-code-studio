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

import java.util.Arrays;

/**
 * 测试里冒充 r2 的可执行程序（用当前 JVM 跑）：原样回显参数与一个环境变量，
 * 再按参数睡一会儿或吃内存——用来验证子进程运行器的参数传递、环境、超时、取消与内存上限。
 */
public final class R2TestProcess {

  private R2TestProcess() {}

  public static void main(String[] args) throws Exception {
    StringBuilder out = new StringBuilder();
    for (String arg : args) {
      out.append("ARG=").append(arg).append('\n');
    }
    out.append("ENV=").append(System.getenv("ACS_R2_TEST")).append('\n');
    System.out.print(out);
    System.out.flush();
    for (String arg : args) {
      if (arg.startsWith("--sleep=")) {
        Thread.sleep(Long.parseLong(arg.substring("--sleep=".length())));
      } else if (arg.equals("--hog")) {
        // 触碰每一页，RSS 才会真的涨起来（新分配的数组是零页，不计入常驻内存）。
        byte[][] hold = new byte[24][];
        for (int i = 0; i < hold.length; i++) {
          hold[i] = new byte[4 << 20];
          Arrays.fill(hold[i], (byte) 1);
        }
        Thread.sleep(10_000);
      }
    }
  }
}
