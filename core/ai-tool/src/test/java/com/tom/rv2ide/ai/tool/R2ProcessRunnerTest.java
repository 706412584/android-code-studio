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
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.atomic.AtomicBoolean;
import org.junit.jupiter.api.Assumptions;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 用当前 JVM 冒充 r2，验证子进程运行器的探测、参数传递、环境、超时、取消与内存上限。 */
class R2ProcessRunnerTest {

  @TempDir Path temp;

  private static String java() {
    boolean windows = System.getProperty("os.name").toLowerCase(Locale.ROOT).contains("win");
    return System.getProperty("java.home") + File.separator + "bin" + File.separator
        + (windows ? "java.exe" : "java");
  }

  /** 探测参数换成 {@code -version}：JVM 认它且退出码为 0。 */
  private static R2ProcessRunner runner(String executable, Map<String, String> environment,
      long maxRssBytes, List<String> probe) {
    return new R2ProcessRunner("测试 r2", executable, environment, () -> true, maxRssBytes, probe);
  }

  private static List<String> process(String... args) {
    List<String> argv = new ArrayList<>(Arrays.asList(
        "-cp", System.getProperty("java.class.path"), R2TestProcess.class.getName()));
    Collections.addAll(argv, args);
    return argv;
  }

  @Test
  void probePassesOnceAndAvailabilitySticks() {
    R2ProcessRunner runner = runner(java(), Collections.emptyMap(), 0, Arrays.asList("-version"));
    assertTrue(runner.isAvailable());
    assertTrue(runner.isAvailable());
    assertEquals("", runner.unavailableReason());
    assertTrue(runner.isDecompilerAvailable());
  }

  @Test
  void probeFailureIsExplainedAndNotCached() throws IOException {
    Path broken = Files.write(temp.resolve("r2.so"), new byte[] {1, 2, 3});
    R2ProcessRunner runner = runner(broken.toString(), Collections.emptyMap(), 0,
        Arrays.asList("-version"));
    assertFalse(runner.isAvailable());
    assertFalse(runner.isAvailable(), "失败不该被缓存成永久结果");
    assertFalse(runner.unavailableReason().isEmpty());
    assertFalse(runner.isDecompilerAvailable());
  }

  @Test
  void probeFailureKeepsTheLoaderMessage() {
    R2ProcessRunner runner = runner(java(), Collections.emptyMap(), 0, Arrays.asList("-NotAnOption"));
    assertFalse(runner.isAvailable());
    // 探测失败时把子进程的报错原样带出来：真机上这就是链接器的 "cannot locate symbol"。
    assertTrue(runner.unavailableReason().contains("Unrecognized option"), runner.unavailableReason());
  }

  @Test
  void decompilerAvailabilityFollowsTheRuntime() {
    R2ProcessRunner runner = new R2ProcessRunner("测试 r2", java(), Collections.emptyMap(),
        () -> false, 0, Arrays.asList("-version"));
    assertTrue(runner.isAvailable());
    assertFalse(runner.isDecompilerAvailable());
  }

  @Test
  void argumentsAndEnvironmentReachTheProcessWithoutAShell() {
    R2ProcessRunner runner = runner(java(), Collections.singletonMap("ACS_R2_TEST", "a b;c"), 0,
        Arrays.asList("-version"));
    ShellRequest.ShellResult result = runner.run(process("a b", "c;d", "-N", "$HOME"), null, 30_000, null);
    assertTrue(result.isSuccess(), result.getStderr());
    assertEquals("ARG=a b\nARG=c;d\nARG=-N\nARG=$HOME\nENV=a b;c\n", result.getStdout());
  }

  @Test
  void runTimesOutAndKillsTheProcess() {
    R2ProcessRunner runner = runner(java(), Collections.emptyMap(), 0, Arrays.asList("-version"));
    long started = System.nanoTime();
    ShellRequest.ShellResult result = runner.run(process("--sleep=30000"), null, 500, null);
    assertTrue(result.isTimedOut());
    assertTrue(System.nanoTime() - started < 20_000_000_000L, "超时后进程应被终止");
  }

  @Test
  void cancellationStopsTheProcess() {
    R2ProcessRunner runner = runner(java(), Collections.emptyMap(), 0, Arrays.asList("-version"));
    ShellRequest.ShellResult result = runner.run(process("--sleep=30000"), null, 30_000, () -> true);
    assertFalse(result.isSuccess());
    assertTrue(result.getStderr().contains("操作已取消"), result.getStderr());
  }

  @Test
  void processIsKilledWhenItExceedsTheMemoryLimit() {
    Assumptions.assumeTrue(ChildMemory.isSupported(), "needs /proc to read a child's RSS");
    R2ProcessRunner runner = runner(java(), Collections.emptyMap(), 32L * 1024 * 1024,
        Arrays.asList("-version"));
    ShellRequest.ShellResult result = runner.run(process("--hog"), null, 30_000, null);
    assertFalse(result.isSuccess());
    assertTrue(result.getStderr().contains("内存占用超过上限（32 MiB）"), result.getStderr());
  }

  @Test
  void busySlotsAreReportedInsteadOfQueueingForever() throws Exception {
    R2ProcessRunner runner = runner(java(), Collections.emptyMap(), 0, Arrays.asList("-version"));
    AtomicBoolean stop = new AtomicBoolean();
    Thread first = new Thread(() -> runner.run(process("--sleep=8000"), null, 30_000, stop::get));
    Thread second = new Thread(() -> runner.run(process("--sleep=8000"), null, 30_000, stop::get));
    first.start();
    second.start();
    // 名额在启动子进程之前就被占住，所以线程一起跑就不用再等。
    Thread.sleep(500);
    try {
      ShellRequest.ShellResult result = runner.run(process("--sleep=100"), null, 500, null);
      assertFalse(result.isSuccess());
      assertTrue(result.getStderr().contains("正忙"), result.getStderr());
    } finally {
      stop.set(true);
      first.join(10_000);
      second.join(10_000);
    }
  }
}
