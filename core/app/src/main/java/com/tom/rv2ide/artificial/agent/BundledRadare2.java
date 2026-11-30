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
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent;

import android.content.Context;
import android.os.Build;
import android.os.Process;
import com.tom.rv2ide.ai.tool.NativeToolRunner;
import com.tom.rv2ide.ai.tool.R2EngineInstaller;
import com.tom.rv2ide.ai.tool.R2ProcessRunner;
import com.tom.rv2ide.ai.tool.R2Runtime;
import com.tom.rv2ide.ai.tool.ShellRequest;
import com.tom.rv2ide.ai.tool.ToolContext;
import com.tom.rv2ide.utils.Environment;
import com.tom.rv2ide.utils.ReleaseAssets;
import java.io.File;
import java.io.IOException;
import java.util.List;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 radare2 引擎接给工具层（app 层胶水）。
 *
 * <p>引擎不随 APK 打包，而是作为可选组件在第一次有人要用时下载（{@link ReleaseAssets#R2_ENGINE}），
 * 由 {@link R2EngineInstaller} 校验并解压到 {@code ~/.androidide/radare2/engine-<版本>/}，
 * 直接在那里运行。所以创建运行器只做几次 stat；下载发生在工具调用的线程上
 * （{@link NativeToolRunner#prepare}），进度经工具上下文报给界面，用户点停止会中止下载。
 *
 * <p>下载下来的引擎要在应用数据目录里执行。这与 aapt2、Termux 的做法一样，依赖 targetSdk 28：
 * 29 起系统禁止执行应用数据目录里的文件。
 *
 * <p>只有 arm64 设备有引擎组件包；其它 ABI 上 {@link #create} 返回 null，
 * {@code binary_disasm} 自动回退到外部 r2 或纯 Java 能力。
 */
final class BundledRadare2 {

  private static final Logger LOG = LoggerFactory.getLogger(BundledRadare2.class);
  private static final double MIB = 1024.0 * 1024.0;

  private BundledRadare2() {}

  /** @return 内置引擎的运行器；这台设备没有对应的引擎组件包时返回 null */
  static NativeToolRunner create(Context app) {
    if (!hasEnginePackage()) {
      LOG.info("No radare2 engine package for this device; binary_disasm will fall back");
      return null;
    }
    File home = new File(Environment.ANDROIDIDE_HOME, "radare2");
    R2EngineInstaller installer = new R2EngineInstaller(home, ReleaseAssets.R2_ENGINE.sha256);
    R2Runtime runtime = R2Runtime.at(installer.engineDir(), home);
    R2ProcessRunner runner = new R2ProcessRunner(
        "内置 radare2 " + R2Runtime.VERSION,
        runtime.launcher().getPath(),
        runtime.environment(),
        () -> decompilerReady(runtime),
        R2ProcessRunner.DEFAULT_MAX_RSS_BYTES);
    return new Engine(installer, runner, new File(app.getCacheDir(), "r2-engine"));
  }

  /** 引擎组件包只有 arm64 的，而且进程本身得是 64 位才跑得动它。 */
  private static boolean hasEnginePackage() {
    if (!Process.is64Bit()) {
      return false;
    }
    for (String abi : Build.SUPPORTED_ABIS) {
      if ("arm64-v8a".equals(abi)) {
        return true;
      }
    }
    return false;
  }

  private static boolean decompilerReady(R2Runtime runtime) {
    try {
      runtime.install();
      return true;
    } catch (IOException | RuntimeException e) {
      LOG.warn("Bundled r2ghidra is unavailable: {}", e.toString());
      return false;
    }
  }

  /** 运行器本体在创建时就定好了路径；这里只负责在它被用到之前把引擎装好。 */
  private static final class Engine implements NativeToolRunner {
    private final R2EngineInstaller installer;
    private final R2ProcessRunner runner;
    private final File downloads;
    /** 上一次报给界面的下载进度（整数），用来去重。只在安装线程上读写。 */
    private int lastPercent = -1;

    Engine(R2EngineInstaller installer, R2ProcessRunner runner, File downloads) {
      this.installer = installer;
      this.runner = runner;
      this.downloads = downloads;
    }

    @Override
    public String displayName() {
      return runner.displayName();
    }

    @Override
    public boolean prepare(ToolContext context) {
      if (installer.isInstalled()) {
        return true;
      }
      long started = System.currentTimeMillis();
      ToolContext.CancellationSignal signal = context == null ? null : context.getCancellation();
      BooleanSupplier cancelled = signal == null ? null : signal::isCancelled;
      boolean ready = installer.ensure(this::fetch, message -> report(context, message), cancelled);
      if (ready) {
        LOG.info("Installed the radare2 engine in {} ms", System.currentTimeMillis() - started);
      } else {
        LOG.warn("The radare2 engine could not be installed: {}", installer.failure());
      }
      return ready;
    }

    /** 下载组件包，把字节数换算成给界面看的进度；每个整数百分比只报一次。 */
    private File fetch(Consumer<String> progress, BooleanSupplier cancelled) throws IOException {
      lastPercent = -1;
      return ReleaseAssets.download(
          ReleaseAssets.R2_ENGINE,
          downloads,
          (read, total) -> {
            int percent = total > 0 ? (int) (read * 100 / total) : (int) (read / (256 * 1024));
            if (percent != lastPercent) {
              lastPercent = percent;
              progress.accept(downloadText(read, total));
            }
          },
          cancelled);
    }

    private static String downloadText(long read, long total) {
      if (total <= 0) {
        return String.format(Locale.ROOT, "正在下载内置 r2 引擎（%.1f MiB）", read / MIB);
      }
      return String.format(
          Locale.ROOT,
          "正在下载内置 r2 引擎 %d%%（%.1f / %.1f MiB）",
          read * 100 / total,
          read / MIB,
          total / MIB);
    }

    private static void report(ToolContext context, String message) {
      if (context != null) {
        context.reportProgress(message);
      }
    }

    @Override
    public boolean isAvailable() {
      return runner.isAvailable();
    }

    @Override
    public String unavailableReason() {
      if (!installer.isInstalled()) {
        // 引擎约 10 MiB，首次使用才下载：把「为什么没有」和「怎么办」一次说清，模型据此决定重试还是换办法。
        return installer.failure().isEmpty()
            ? "尚未安装，下次用到时自动下载（约 10 MiB，需要联网）"
            : "尚未安装，自动下载失败（" + installer.failure() + "）。"
                + "引擎约 10 MiB，首次使用才下载；网络恢复后重试即可";
      }
      return runner.unavailableReason();
    }

    @Override
    public boolean isDecompilerAvailable() {
      return runner.isDecompilerAvailable();
    }

    @Override
    public ShellRequest.ShellResult run(
        List<String> args, String cwd, long timeoutMs, ShellRequest.CancellationSignal cancel) {
      return runner.run(args, cwd, timeoutMs, cancel);
    }
  }
}
