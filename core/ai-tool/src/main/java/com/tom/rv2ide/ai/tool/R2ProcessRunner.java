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
import java.io.InputStream;
import java.io.InputStreamReader;
import java.io.Reader;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Semaphore;
import java.util.concurrent.TimeUnit;
import java.util.function.BooleanSupplier;

/**
 * 以子进程方式运行 radare2 的 {@link NativeToolRunner}（纯 Java，无 Android 依赖）。
 *
 * <p>参数按列表交给 {@link ProcessBuilder}，不经过 shell——路径与符号里的空格、引号、
 * 分号都不需要转义，也不存在命令注入面。
 *
 * <p>进程处理沿用本模块其它后端验证过的做法：两路输出各自用线程排空（否则子进程写满
 * 管道后会卡住，而我们还在 waitFor，直接死锁）；轮询等待以便响应取消与超时；
 * 每路输出设上限，避免异常大的输出把堆打爆。
 *
 * <p><b>启动探测</b>：文件在、有执行位，不等于这台设备能跑它（例如系统版本缺少某个
 * 符号）。所以 {@link #isAvailable()} 第一次调用会真的启动一次 {@code r2 -v}，
 * 成功才缓存为可用；失败不缓存，并把加载器的报错留给 {@link #unavailableReason()}。
 *
 * <p><b>并发闸</b>：r2 的全量分析在几 MiB 的库上能吃掉几百 MiB 原生内存，模型一次并行
 * 发多个分析调用时，几份叠加会触发系统低内存查杀（死的是整个 IDE 进程，不只是 r2）。
 * 因此同时最多跑 {@value #MAX_CONCURRENT} 个，其余排队等一小段时间，等不到就明确报忙。
 * 单个进程另有常驻内存上限（{@link #maxRssBytes}），超过即终止并明确报错。
 */
public final class R2ProcessRunner implements NativeToolRunner {

  /** 单路输出最多保留的字符数；超出部分丢弃（反汇编/伪代码远用不到这么多）。 */
  static final int MAX_STREAM_CHARS = 2 * 1024 * 1024;

  /** 同时运行的分析进程上限。 */
  static final int MAX_CONCURRENT = 2;

  /** 单个分析进程的常驻内存上限：实测 4.1 MiB 的库全量分析峰值约 300 MiB。 */
  public static final long DEFAULT_MAX_RSS_BYTES = 512L * 1024 * 1024;

  private static final long POLL_MS = 100L;
  private static final long KILL_GRACE_MS = 500L;
  private static final long PROBE_TIMEOUT_MS = 10_000L;
  private static final List<String> PROBE_ARGS = Collections.unmodifiableList(Arrays.asList("-N", "-v"));

  private final String displayName;
  private final String executable;
  private final Map<String, String> environment;
  private final BooleanSupplier decompilerAvailable;
  private final long maxRssBytes;
  private final List<String> probeArgs;
  private final Semaphore slots = new Semaphore(MAX_CONCURRENT);
  private final Object probeLock = new Object();

  private boolean probePassed;
  private volatile String probeFailure = "";

  /**
   * @param displayName 提示里用的名字
   * @param executable r2 启动器的绝对路径
   * @param environment 启动时追加/覆盖的环境变量（库路径、前缀、插件目录等）
   * @param decompilerAvailable 反编译插件是否就位；每次调用时求值，安装/升级后无需重建运行器
   * @param maxRssBytes 单个进程常驻内存上限，0 表示不限制
   */
  public R2ProcessRunner(
      String displayName,
      String executable,
      Map<String, String> environment,
      BooleanSupplier decompilerAvailable,
      long maxRssBytes) {
    this(displayName, executable, environment, decompilerAvailable, maxRssBytes, PROBE_ARGS);
  }

  /** 测试用：换掉启动探测的参数，好拿别的可执行文件冒充 r2。 */
  R2ProcessRunner(
      String displayName,
      String executable,
      Map<String, String> environment,
      BooleanSupplier decompilerAvailable,
      long maxRssBytes,
      List<String> probeArgs) {
    this.displayName = displayName;
    this.executable = executable;
    this.environment = new LinkedHashMap<>(environment);
    this.decompilerAvailable = decompilerAvailable;
    this.maxRssBytes = maxRssBytes;
    this.probeArgs = new ArrayList<>(probeArgs);
  }

  @Override
  public String displayName() {
    return displayName;
  }

  @Override
  public boolean isAvailable() {
    if (!isExecutableFile()) {
      return false;
    }
    synchronized (probeLock) {
      if (!probePassed) {
        ShellRequest.ShellResult probe = runLocked(probeArgs, null, PROBE_TIMEOUT_MS, null);
        probePassed = probe.isSuccess();
        probeFailure = probePassed ? "" : failureText(probe);
      }
      return probePassed;
    }
  }

  @Override
  public String unavailableReason() {
    if (executable == null || executable.isEmpty()) {
      return "未配置可执行文件";
    }
    File bin = new File(executable);
    if (!bin.isFile() || bin.length() == 0) {
      return "找不到 " + executable;
    }
    if (!bin.canExecute()) {
      return executable + " 没有执行权限";
    }
    return probeFailure;
  }

  @Override
  public boolean isDecompilerAvailable() {
    return isAvailable() && decompilerAvailable.getAsBoolean();
  }

  @Override
  public ShellRequest.ShellResult run(
      List<String> args, String cwd, long timeoutMs, ShellRequest.CancellationSignal cancel) {
    long timeout = timeoutMs <= 0 ? ShellRequest.DEFAULT_TIMEOUT_MS : timeoutMs;
    boolean acquired;
    try {
      // 排队也计入本次调用的时限；最多等 30 秒，免得把整个超时预算耗在排队上。
      acquired = slots.tryAcquire(Math.min(timeout, 30_000L), TimeUnit.MILLISECONDS);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      return ShellRequest.ShellResult.error("等待 " + displayName + " 时被中断");
    }
    if (!acquired) {
      return ShellRequest.ShellResult.error(
          displayName + " 正忙（已有 " + MAX_CONCURRENT + " 个分析在跑），请稍后重试。");
    }
    try {
      return runLocked(args, cwd, timeout, cancel);
    } finally {
      slots.release();
    }
  }

  private boolean isExecutableFile() {
    if (executable == null || executable.isEmpty()) {
      return false;
    }
    File bin = new File(executable);
    return bin.isFile() && bin.length() > 0 && bin.canExecute();
  }

  private ShellRequest.ShellResult runLocked(
      List<String> args, String cwd, long timeoutMs, ShellRequest.CancellationSignal cancel) {
    List<String> argv = new ArrayList<>(args.size() + 1);
    argv.add(executable);
    argv.addAll(args);
    Process process;
    long pid = -1;
    try {
      ProcessBuilder builder = new ProcessBuilder(argv);
      File dir = cwd == null ? null : new File(cwd);
      if (dir != null && dir.isDirectory()) {
        builder.directory(dir);
      }
      if (!environment.isEmpty()) {
        builder.environment().putAll(environment);
      }
      process = builder.start();
      // start() 返回时子进程已经完成 exec，命令行就是 argv；之后它随时可能退出，所以现在就找 pid。
      if (maxRssBytes > 0) {
        pid = ChildMemory.findPid(executable);
      }
    } catch (IOException | RuntimeException e) {
      return ShellRequest.ShellResult.error("无法启动 " + displayName + "：" + e.getMessage());
    }

    StreamDrain out = new StreamDrain(process.getInputStream());
    StreamDrain err = new StreamDrain(process.getErrorStream());
    Thread outThread = out.start();
    Thread errThread = err.start();
    try {
      process.getOutputStream().close();
    } catch (IOException ignored) {
      // 子进程不读 stdin、提前退出时写端已失效，属正常路径。
    }

    long deadline = System.currentTimeMillis() + timeoutMs;
    boolean timedOut = false;
    boolean cancelled = false;
    boolean interrupted = false;
    boolean overMemory = false;
    boolean exited = false;
    try {
      while (true) {
        if (process.waitFor(POLL_MS, TimeUnit.MILLISECONDS)) {
          exited = true;
          break;
        }
        if (cancel != null && cancel.isCancelled()) {
          cancelled = true;
          break;
        }
        if (pid > 0 && ChildMemory.residentKb(pid) > maxRssBytes / 1024) {
          overMemory = true;
          break;
        }
        if (System.currentTimeMillis() >= deadline) {
          timedOut = true;
          break;
        }
      }
    } catch (InterruptedException e) {
      interrupted = true;
      Thread.currentThread().interrupt();
    } finally {
      if (!exited) {
        kill(process);
      }
      await(outThread);
      await(errThread);
    }

    boolean truncated = out.isTruncated() || err.isTruncated();
    if (cancelled) {
      return new ShellRequest.ShellResult(
          -1, out.text(), "操作已取消" + tailNote(err.text()), false, truncated);
    }
    if (interrupted) {
      return new ShellRequest.ShellResult(
          -1, out.text(), "操作被中断" + tailNote(err.text()), false, truncated);
    }
    if (overMemory) {
      return new ShellRequest.ShellResult(-1, out.text(),
          "内存占用超过上限（" + (maxRssBytes / (1024 * 1024)) + " MiB），已终止", false, truncated);
    }
    if (timedOut) {
      return new ShellRequest.ShellResult(-1, out.text(), err.text(), true, truncated);
    }
    return new ShellRequest.ShellResult(
        process.exitValue(), out.text(), err.text(), false, truncated);
  }

  /** 启动失败时把加载器的报错（通常在 stderr）整理成一行。 */
  private String failureText(ShellRequest.ShellResult result) {
    String err = result.getStderr().trim();
    if (err.isEmpty()) {
      err = result.getStdout().trim();
    }
    return err.isEmpty() ? "退出码 " + result.getExitCode() : ReverseToolSupport.truncate(err, 500);
  }

  /** r2 的 INFO 刷屏没有价值，被取消/中断时只保留它最后写出的错误行。 */
  private static String tailNote(String stderr) {
    if (stderr == null || stderr.isEmpty()) {
      return "";
    }
    String tail = stderr.trim();
    return tail.isEmpty() ? "" : "\n" + ReverseToolSupport.truncate(tail, 2000);
  }

  private static void kill(Process process) {
    // 先 TERM 再 KILL：r2 收到 TERM 会自己收拾子进程与临时文件；不退再强杀。
    process.destroy();
    try {
      if (!process.waitFor(KILL_GRACE_MS, TimeUnit.MILLISECONDS)) {
        process.destroyForcibly();
        process.waitFor(KILL_GRACE_MS, TimeUnit.MILLISECONDS);
      }
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      process.destroyForcibly();
    }
  }

  private static void await(Thread thread) {
    try {
      // 进程已退出，流很快 EOF；不无限等——万一手里有仍持有写端的孙进程，不能被它拖住。
      thread.join(2000L);
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
    }
  }

  /** 后台读一路输出，边读边累积，超过上限后只丢弃不再增长。 */
  private static final class StreamDrain implements Runnable {
    private final InputStream input;
    private final StringBuilder buffer = new StringBuilder();
    private boolean truncated;
    private Thread thread;

    StreamDrain(InputStream input) {
      this.input = input;
    }

    Thread start() {
      thread = new Thread(this, "r2-drain");
      thread.setDaemon(true);
      thread.start();
      return thread;
    }

    @Override
    public void run() {
      char[] chunk = new char[4096];
      try (Reader reader = new InputStreamReader(input, StandardCharsets.UTF_8)) {
        int read;
        while ((read = reader.read(chunk)) != -1) {
          synchronized (this) {
            if (buffer.length() < MAX_STREAM_CHARS) {
              int allowed = Math.min(read, MAX_STREAM_CHARS - buffer.length());
              buffer.append(chunk, 0, allowed);
              truncated |= allowed < read;
            } else {
              truncated = true;
            }
          }
        }
      } catch (IOException ignored) {
        // 进程被杀时读会抛，属正常路径。
      }
    }

    synchronized String text() {
      return buffer.toString();
    }

    synchronized boolean isTruncated() {
      return truncated;
    }
  }
}
