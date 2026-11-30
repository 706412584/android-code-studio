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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;

class ChildMemoryTest {

  // 字段依次是：state ppid pgrp session tty_nr tpgid flags minflt cminflt majflt cmajflt utime
  // stime cutime cstime priority nice num_threads itrealvalue starttime vsize
  private static final String STAT =
      "4242 (r2 (worker) x) R 1234 1234 1234 0 0 0 0 0 0 0 0 0 0 0 20 0 1 0 987654 0";

  @Test
  void parsesStartTimeWhoseCommandNameContainsSpacesAndParens() {
    assertEquals(987654L, ChildMemory.startTimeOfChild(STAT, 1234));
    assertEquals(-1L, ChildMemory.startTimeOfChild(STAT, 99), "不是本进程的子进程");
    assertEquals(-1L, ChildMemory.startTimeOfChild("no parens here", 1234));
    assertEquals(-1L, ChildMemory.startTimeOfChild("1 (x) S", 1), "字段不足");
  }

  @Test
  void parsesResidentMemory() {
    String status = "Name:\tr2.so\nUmask:\t0022\nVmPeak:\t   300 kB\nVmRSS:\t   204484 kB\nRssAnon:\t 1 kB\n";
    assertEquals(204484L, ChildMemory.parseResidentKb(status));
    assertEquals(-1L, ChildMemory.parseResidentKb("Name:\tzombie\n"), "退出中的进程没有 VmRSS");
    assertEquals(-1L, ChildMemory.parseResidentKb("VmRSS:\tnope kB\n"));
    assertEquals(-1L, ChildMemory.parseResidentKb(""));
  }

  @Test
  void findsTheChildThatWasJustStartedAndReadsItsMemory() throws Exception {
    Assumptions.assumeTrue(ChildMemory.isSupported(), "needs /proc");
    Process child = new ProcessBuilder("sleep", "30").start();
    try {
      long pid = ChildMemory.findPid("sleep");
      assertTrue(pid > 0, "找不到刚启动的 sleep");
      assertTrue(ChildMemory.residentKb(pid) > 0);
      assertEquals(-1L, ChildMemory.findPid("/no/such/executable"));
    } finally {
      child.destroyForcibly();
      child.waitFor();
    }
  }
}
