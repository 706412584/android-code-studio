/*
 * This file is part of AndroidCodeStudio.
 *
 * AndroidCodeStudio is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidCodeStudio is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.utils;

import com.tom.rv2ide.buildinfo.BuildInfo;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.io.OutputStream;
import java.net.HttpURLConnection;
import java.net.URL;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BooleanSupplier;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 不随安装包分发、首次使用时才下载的组件。
 *
 * <p>组件放在 Release 的附件里，用一个与 app 版本无关的专门 tag：GitHub 上是本项目仓库，
 * Gitee 上是 acs-lsp-mirror（主仓库的附件配额已经满了，2026-12-01 实测传不进去）。
 * Gitee 是主源：国内设备直连 GitHub 常常超时；GitHub 是回退。每个组件在这里钉死 sha256，
 * 下载来的内容对不上就不落位，所以镜像被劫持或缓存了坏文件都不会被用上。
 *
 * <p>发布或更新组件用 {@code tools/publish-optional-components.ps1}；换文件后把新的 sha256 填回这里。
 */
public final class ReleaseAssets {

  /** 一个组件：Release 附件的文件名，以及钉住的 sha256。 */
  public static final class Asset {
    public final String fileName;
    public final String sha256;
    /**
     * 多片资产：按顺序下载这些分片、拼接后与 {@link #sha256} 比对。
     *
     * <p>只用于超过镜像站单附件上限的文件（Gitee 100 MB），单文件组件为空。
     */
    public final String[] partFileNames;

    // 包内可见：同包的测试要自带哈希。
    Asset(String fileName, String sha256) {
      this(fileName, sha256, null);
    }

    Asset(String fileName, String sha256, String[] partFileNames) {
      this.fileName = fileName;
      this.sha256 = sha256;
      this.partFileNames = partFileNames == null ? new String[0] : partFileNames.clone();
    }

    public boolean isMultipart() {
      return partFileNames.length > 0;
    }
  }

  /** 下载进度：已收到的字节数与总字节数；服务器没给长度时 {@code total} 为 -1。 */
  public interface Progress {
    void onProgress(long read, long total);
  }

  /** Release 的 tag。组件有任何更新都发新 tag 并改这里，旧附件保持不动。 */
  private static final String RELEASE_TAG = "components-v1";

  private static final String GITEE_BASE =
      "https://gitee.com/wu-yongchengsvip_admin/acs-lsp-mirror/releases/download/" + RELEASE_TAG;
  private static final String GITHUB_BASE =
      "https://github.com/706412584/android-code-studio/releases/download/" + RELEASE_TAG;

  /**
   * r2 引擎组件包：radare2 + r2ghidra + 处理器规格（arm64），由
   * {@code tools/r2-bundle/build.sh} 产出。sha256 是那个脚本最后打印的值。
   */
  public static final Asset R2_ENGINE =
      new Asset("acs-r2-6.2.6-arm64-v8a.zip", "80dc0a5168e08737ca582b0bb38e3008035922ded378f834b561f928c7760a42");

  /** uiautomator2 3.7.0 自带的 server 端，供 Shizuku 启动的 u2 server 加载。 */
  public static final Asset U2_JAR =
      new Asset("u2.jar", "0b74e83c55f443539a9f76f5ce023a51466b764b1100e4097a897053fdfc0eb6");

  /** Material 图标库，图标选择器用。 */
  public static final Asset M3_ICONS =
      new Asset("icons.zip", "6bd67e8d5c470cc838ea31ded41c17fbd614c1f0cc0d9f5523d23879ac3c385c");

  /**
   * jadx 1.5.1 的 fat jar（反编译 Java 源码，apk_decompile 用）。
   *
   * <p>整体 127 MB，超过 Gitee 单附件 100 MB 的上限，所以拆成两片发布；下载后拼接再校验整体
   * sha256。文件名带版本：升级时换文件名，旧版本目录随安装清理。
   */
  public static final Asset JADX =
      new Asset(
          "jadx-1.5.1-all.jar",
          "dc717e51c08d31a66357933c8d4896755d7c4939745e03aefd02427041f9aa53",
          new String[] {"jadx-1.5.1-all.jar.part1", "jadx-1.5.1-all.jar.part2"});

  /** apktool 2.9.3（解包/回编译，apk_resources 与 apk_build 用）。 */
  public static final Asset APKTOOL =
      new Asset(
          "apktool-2.9.3.jar",
          "7956eb04194300ce0d0a84ad18771eebc94b89fb8d1ddcce8ea4c056818646f4");

  /**
   * aapt2 36.0.0（AArch64）：“内置 aapt2”里的按需下载版本。
   *
   * <p>37.0.0 随 APK 打包、34.0.4 是最终回退；36.0.0 只在用户明确选择时下载。文件与独立
   * Release {@code aapt2-36.0.0} 里的同名附件一致，放进 components-v1 是为了复用同一套
   * Gitee → GitHub 回退与 sha256 校验。
   */
  public static final Asset AAPT2_36 =
      new Asset(
          "aapt2-36.0.0-aarch64",
          "dba2b602107ba2325af43a20c0651c169cabdbdd6ce41d2b331df31c5ef77493");

  /** ARM64 可选 CMake，按 {@code tools/cmake-bundle/build.sh} 构建。 */
  public static final Asset CMAKE_451 =
      new Asset("cmake-4.5.1-android-arm64-v8a.tar.xz", "b7808a5d7c78117180c796bb6480c0f0358ec04ca42e1dfa2307617870f88bd4");

  private static final long CONNECT_TIMEOUT_MS = 15_000L;
  private static final long READ_TIMEOUT_MS = 60_000L;
  private static final long PROGRESS_INTERVAL_MS = 300L;
  private static final String USER_AGENT = "AndroidCodeStudio/" + BuildInfo.VERSION_NAME;

  private static final Logger LOG = LoggerFactory.getLogger(ReleaseAssets.class);
  private static final ReleaseAssets DEFAULT = new ReleaseAssets(GITEE_BASE, GITHUB_BASE);
  /** 同一个目标文件的并发请求只下载一次。 */
  private static final Map<String, Object> LOCKS = new ConcurrentHashMap<>();

  private final List<String> bases;

  /** @param bases 下载地址的前缀，按尝试顺序排列 */
  ReleaseAssets(String... bases) {
    this.bases = Collections.unmodifiableList(Arrays.asList(bases));
  }

  /**
   * 确保组件已在 {@code target}：文件在且校验通过就直接用，否则下载、校验，再替换到位。
   *
   * @param progress 可为 null
   * @param cancelled 可为 null；为 true 时中止下载并抛 {@link InterruptedIOException}
   * @throws IOException 所有下载地址都失败、内容校验不过，或写文件失败；此时 target 不会被改动
   */
  public static File ensure(
      Asset asset, File target, Progress progress, BooleanSupplier cancelled) throws IOException {
    return DEFAULT.ensureInstalled(asset, target, progress, cancelled);
  }

  /**
   * 只下载并校验，返回落在 {@code workDir} 里的文件，由调用方删除。还要自己解压或安排落位的组件用这个。
   */
  public static File download(
      Asset asset, File workDir, Progress progress, BooleanSupplier cancelled) throws IOException {
    return DEFAULT.fetch(asset, workDir, progress, cancelled);
  }

  /** 文件的 sha256（小写十六进制）；读不了时返回空串。 */
  public static String sha256(File file) {
    if (file == null || !file.isFile()) {
      return "";
    }
    try (InputStream in = new FileInputStream(file)) {
      return sha256(in);
    } catch (Exception e) {
      return "";
    }
  }

  private static String sha256(InputStream in) throws Exception {
    MessageDigest digest = MessageDigest.getInstance("SHA-256");
    byte[] buffer = new byte[64 * 1024];
    int read;
    while ((read = in.read(buffer)) != -1) {
      digest.update(buffer, 0, read);
    }
    StringBuilder hex = new StringBuilder(64);
    for (byte b : digest.digest()) {
      hex.append(Character.forDigit((b >> 4) & 0xF, 16));
      hex.append(Character.forDigit(b & 0xF, 16));
    }
    return hex.toString();
  }

  File ensureInstalled(
      Asset asset, File target, Progress progress, BooleanSupplier cancelled) throws IOException {
    File absolute = target.getAbsoluteFile();
    synchronized (LOCKS.computeIfAbsent(absolute.getPath(), key -> new Object())) {
      if (absolute.isFile() && asset.sha256.equalsIgnoreCase(sha256(absolute))) {
        return absolute;
      }
      File dir = absolute.getParentFile();
      if (!dir.isDirectory() && !dir.mkdirs()) {
        throw new IOException("无法创建目录 " + dir);
      }
      File part = fetch(asset, dir, progress, cancelled);
      try {
        try {
          Files.move(part.toPath(), absolute.toPath(), StandardCopyOption.ATOMIC_MOVE,
              StandardCopyOption.REPLACE_EXISTING);
        } catch (AtomicMoveNotSupportedException e) {
          // 外部存储（sdcardfs/FUSE）不支持原子重命名：退回普通移动，内容已经校验过。
          Files.move(part.toPath(), absolute.toPath(), StandardCopyOption.REPLACE_EXISTING);
        }
      } finally {
        //noinspection ResultOfMethodCallIgnored
        part.delete();
      }
      return absolute;
    }
  }

  /** 依次试各个下载地址；全部失败时抛出最后一个原因。 */
  File fetch(Asset asset, File workDir, Progress progress, BooleanSupplier cancelled)
      throws IOException {
    if (!workDir.isDirectory() && !workDir.mkdirs()) {
      throw new IOException("无法创建目录 " + workDir);
    }
    IOException last = null;
    for (String base : bases) {
      File part = new File(workDir, asset.fileName + ".part");
      try {
        if (asset.isMultipart()) {
          copyParts(base, asset, part, progress, cancelled);
        } else {
          copy(new URL(base + "/" + asset.fileName), part, progress, cancelled);
        }
        String actual = sha256(part);
        if (!asset.sha256.equalsIgnoreCase(actual)) {
          throw new IOException(
              asset.fileName + " 校验失败：sha256 应为 " + asset.sha256 + "，实际 " + actual);
        }
        return part;
      } catch (InterruptedIOException e) {
        // 用户取消：换地址也没用。
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        throw e;
      } catch (IOException | RuntimeException e) {
        //noinspection ResultOfMethodCallIgnored
        part.delete();
        last = e instanceof IOException ? (IOException) e : new IOException(e);
        LOG.warn("Download of {} from {} failed: {}", asset.fileName, base, e.toString());
      }
    }
    throw last != null ? last : new IOException(asset.fileName + " 没有可用的下载地址");
  }

  /**
   * 多片资产：逐片下载并拼接到 {@code target}，进度按整体字节数报告。
   *
   * <p>每片先落到临时文件，下载完再追加进目标：中途失败只需删目标与临时文件，
   * 不会把半片当成完整片。
   */
  private static void copyParts(
      String base, Asset asset, File target, Progress progress, BooleanSupplier cancelled)
      throws IOException {
    long received = 0;
    try (OutputStream out =
        new java.io.BufferedOutputStream(new FileOutputStream(target))) {
      for (String partName : asset.partFileNames) {
        File piece = File.createTempFile("acs-part-", ".bin", target.getParentFile());
        try {
          long baseOffset = received;
          copy(
              new URL(base + "/" + partName),
              piece,
              progress == null
                  ? null
                  : (read, total) ->
                      progress.onProgress(
                          baseOffset + read, total > 0 ? baseOffset + total : -1),
              cancelled);
          received += piece.length();
          try (InputStream in = new FileInputStream(piece)) {
            byte[] buffer = new byte[64 * 1024];
            int read;
            while ((read = in.read(buffer)) != -1) {
              out.write(buffer, 0, read);
            }
          }
        } finally {
          //noinspection ResultOfMethodCallIgnored
          piece.delete();
        }
      }
    }
  }

  private static void copy(
      URL url, File part, Progress progress, BooleanSupplier cancelled) throws IOException {
    HttpURLConnection connection = (HttpURLConnection) url.openConnection();
    connection.setConnectTimeout((int) CONNECT_TIMEOUT_MS);
    connection.setReadTimeout((int) READ_TIMEOUT_MS);
    // 有些镜像站对 Dalvik 默认 UA 返回 403。
    connection.setRequestProperty("User-Agent", USER_AGENT);
    try {
      int code = connection.getResponseCode();
      if (code < 200 || code >= 300) {
        throw new IOException("HTTP " + code);
      }
      long total = connection.getContentLengthLong();
      long read = 0;
      long reportedAt = System.currentTimeMillis();
      try (InputStream in = connection.getInputStream();
          OutputStream out = new FileOutputStream(part)) {
        byte[] buffer = new byte[64 * 1024];
        int count;
        while ((count = in.read(buffer)) != -1) {
          out.write(buffer, 0, count);
          read += count;
          long now = System.currentTimeMillis();
          if (progress != null && now - reportedAt >= PROGRESS_INTERVAL_MS) {
            reportedAt = now;
            progress.onProgress(read, total);
          }
          if (cancelled != null && cancelled.getAsBoolean()) {
            throw new InterruptedIOException("下载已取消");
          }
        }
      }
      if (part.length() == 0) {
        throw new IOException("下载到的文件是空的");
      }
    } finally {
      connection.disconnect();
    }
  }
}
