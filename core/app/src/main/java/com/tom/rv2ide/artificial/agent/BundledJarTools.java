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

package com.tom.rv2ide.artificial.agent;

import android.content.Context;
import com.tom.rv2ide.ai.tool.JarToolRuntime;
import com.tom.rv2ide.ai.tool.ToolContext;
import com.tom.rv2ide.utils.Environment;
import com.tom.rv2ide.utils.ReleaseAssets;
import java.io.File;
import java.io.IOException;
import java.util.Locale;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 把 jadx / apktool 的 jar 接给工具层（app 层胶水）。
 *
 * <p>与内置 r2 一样，这两个工具不随 APK 打包：第一次有人要用时经 {@link ReleaseAssets} 下载
 * （Gitee 主源、GitHub 回退，sha256 钉死），放到 {@code ~/.androidide/<工具>/}，用 `java -jar`
 * 启动。jadx 的 fat jar 超过镜像站单附件上限，组件是两片拼起来的（见 {@link ReleaseAssets#JADX}）。
 *
 * <p>下载发生在工具调用的线程上（{@link JarToolRuntime#prepare}），进度经工具上下文报给界面，
 * 用户点停止会中止下载。装不上时工具照常回退到外部安装（Termux / /sdcard/lib），
 * 只把原因告诉模型。
 */
final class BundledJarTools {

  private static final Logger LOG = LoggerFactory.getLogger(BundledJarTools.class);
  private static final double MIB = 1024.0 * 1024.0;

  private BundledJarTools() {}

  /** 内置 jadx（约 121 MiB，首次用到 apk_decompile 时下载）。 */
  static JarToolRuntime jadx(Context app) {
    return new Runtime(
        "内置 jadx 1.5.1",
        ReleaseAssets.JADX,
        new File(Environment.ANDROIDIDE_HOME, "jadx/jadx-1.5.1-all.jar"),
        new File(app.getCacheDir(), "jadx-jar"));
  }

  /** 内置 apktool（约 22 MiB，首次用到 apk_resources / apk_build 时下载）。 */
  static JarToolRuntime apktool(Context app) {
    return new Runtime(
        "内置 apktool 2.9.3",
        ReleaseAssets.APKTOOL,
        new File(Environment.ANDROIDIDE_HOME, "apktool/apktool-2.9.3.jar"),
        new File(app.getCacheDir(), "apktool-jar"));
  }

  private static final class Runtime implements JarToolRuntime {
    private final String displayName;
    private final ReleaseAssets.Asset asset;
    private final File target;
    private final File downloads;
    private volatile String failure = "";
    private int lastPercent = -1;

    Runtime(String displayName, ReleaseAssets.Asset asset, File target, File downloads) {
      this.displayName = displayName;
      this.asset = asset;
      this.target = target;
      this.downloads = downloads;
    }

    @Override
    public String displayName() {
      return displayName;
    }

    @Override
    public boolean isInstalled() {
      return target.isFile() && target.length() > 0;
    }

    @Override
    public String unavailableReason() {
      if (isInstalled()) {
        return "";
      }
      String size = String.format(Locale.ROOT, "约 %.0f MiB", packageSizeMiB());
      return failure.isEmpty()
          ? "尚未下载（" + size + "），首次使用自动下载，需要联网"
          : "自动下载失败（" + failure + "）。" + size + "，网络恢复后重试即可";
    }

    @Override
    public boolean prepare(ToolContext context) {
      if (isInstalled()) {
        return true;
      }
      long started = System.currentTimeMillis();
      ToolContext.CancellationSignal signal = context == null ? null : context.getCancellation();
      BooleanSupplier cancelled = signal == null ? null : signal::isCancelled;
      try {
        lastPercent = -1;
        ReleaseAssets.ensure(
            asset,
            target,
            (read, total) -> report(context, downloadText(read, total)),
            cancelled);
        cleanupOldVersions();
        LOG.info(
            "Installed {} in {} ms", displayName, System.currentTimeMillis() - started);
        return true;
      } catch (IOException e) {
        failure = e.getMessage() == null ? e.toString() : e.getMessage();
        LOG.warn("Could not install {}: {}", displayName, failure);
        return false;
      }
    }

    /** 组件只有当前版本有用；升级换文件名后把同目录的旧版本清掉。 */
    private void cleanupOldVersions() {
      File dir = target.getParentFile();
      File[] siblings = dir == null ? null : dir.listFiles();
      if (siblings == null) {
        return;
      }
      for (File sibling : siblings) {
        if (!sibling.equals(target) && sibling.isFile()) {
          //noinspection ResultOfMethodCallIgnored
          sibling.delete();
        }
      }
    }

    private String downloadText(long read, long total) {
      if (total <= 0) {
        return String.format(Locale.ROOT, "正在下载%s（%.1f MiB）", displayName, read / MIB);
      }
      int percent = (int) (read * 100 / total);
      if (percent == lastPercent) {
        return "正在下载" + displayName + " " + percent + "%";
      }
      lastPercent = percent;
      return String.format(
          Locale.ROOT,
          "正在下载%s %d%%（%.1f / %.1f MiB）",
          displayName,
          percent,
          read / MIB,
          total / MIB);
    }

    /** 组件包大小近似值：用来告诉用户首次下载要多少流量。 */
    private double packageSizeMiB() {
      if (asset.isMultipart()) {
        // jadx 1.5.1：95 MiB + 27 MiB
        return 121;
      }
      return 22;
    }

    private static void report(ToolContext context, String message) {
      if (context != null) {
        context.reportProgress(message);
      }
    }

    @Override
    public File jar() {
      return target;
    }
  }
}
