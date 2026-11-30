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
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.AtomicMoveNotSupportedException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.locks.ReentrantLock;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * 内置 r2 引擎的按需安装（纯 Java，无 Android 依赖）。
 *
 * <p>引擎不随 APK 打包，而是作为一个组件包发布：第一次有人要用时由 app 层下载
 * （{@link PackageSource}），这里负责校验、解压并启用。
 *
 * <p>目录布局（{@code home} 是 r2 的运行目录，见 {@link R2Runtime}）：
 * <pre>
 *   home/engine-&lt;版本&gt;.staging/   解压中的半成品
 *   home/engine-&lt;版本&gt;/           启动器、引擎库、插件、规格包，即 R2Runtime 的引擎目录
 * </pre>
 * 引擎目录只在全部文件落位后由 staging 目录一次改名而来，所以它存在即完整；
 * 中途失败（断电、进程被杀）最多留下一个 staging 目录，下次安装前会清掉。
 *
 * <p>组件包的 sha256 由调用方钉死，对不上就不解压：下载源是镜像站，内容必须与发布时一致。
 */
public final class R2EngineInstaller {

  /** 取组件包：返回已下载到本地的 zip，用完由安装器删除。 */
  public interface PackageSource {
    /**
     * @param progress 阶段说明的接收者，可为 null
     * @param cancelled 可为 null；为 true 时应尽快中止并抛 {@link IOException}
     */
    File fetch(Consumer<String> progress, BooleanSupplier cancelled) throws IOException;
  }

  private static final String ENGINE_PREFIX = "engine-";
  private static final String STAGING_SUFFIX = ".staging";
  private static final long LOCK_POLL_MS = 250L;

  private final File home;
  private final String packageSha256;
  private final ReentrantLock lock = new ReentrantLock();
  private volatile String failure = "";

  /**
   * @param home r2 的运行目录
   * @param packageSha256 组件包的 sha256，与发布时一致
   */
  public R2EngineInstaller(File home, String packageSha256) {
    this.home = home;
    this.packageSha256 = packageSha256;
  }

  /** 引擎目录：已安装时就是 {@link R2Runtime} 的引擎目录。 */
  public File engineDir() {
    return engineDir(home);
  }

  /** 引擎是否已安装。只看启动器在不在：引擎目录只在完整解压后才出现。 */
  public boolean isInstalled() {
    return R2Runtime.at(engineDir(), home).hasEngine();
  }

  /** 最近一次安装失败的原因；装好后为空串。 */
  public String failure() {
    return failure;
  }

  /**
   * 确保引擎已安装；已安装时立即返回。并发调用只有一个真的去取组件包，其余等它装完。
   *
   * @param progress 阶段说明的接收者，可为 null
   * @param cancelled 可为 null；取包或等待期间为 true 时放弃
   * @return 已安装为 true；取包、解压失败或被取消时为 false，原因见 {@link #failure()}
   */
  public boolean ensure(
      PackageSource source, Consumer<String> progress, BooleanSupplier cancelled) {
    if (isInstalled()) {
      return true;
    }
    if (!awaitTurn(cancelled)) {
      return false;
    }
    try {
      if (isInstalled()) {
        return true;
      }
      failure = "";
      File zip = null;
      try {
        zip = source.fetch(progress, cancelled);
        if (progress != null) {
          progress.accept("正在解压引擎");
        }
        install(zip, home, packageSha256);
        return true;
      } catch (IOException e) {
        failure = e.getMessage() == null ? e.toString() : e.getMessage();
        return false;
      } finally {
        if (zip != null && !zip.delete()) {
          zip.deleteOnExit();
        }
        deleteQuietly(stagingDir(home));
      }
    } finally {
      lock.unlock();
    }
  }

  /** 等到轮到自己安装；等待期间响应取消与中断。 */
  private boolean awaitTurn(BooleanSupplier cancelled) {
    while (true) {
      try {
        if (lock.tryLock(LOCK_POLL_MS, TimeUnit.MILLISECONDS)) {
          return true;
        }
        if (isCancelled(cancelled)) {
          failure = "等待安装时被取消";
          return false;
        }
      } catch (InterruptedException e) {
        Thread.currentThread().interrupt();
        failure = "等待安装时被中断";
        return false;
      }
    }
  }

  /**
   * 校验组件包并解压启用。失败时原有的引擎目录保持不动。
   *
   * @throws IOException 校验不过、解压或改名失败
   */
  static void install(File zip, File home, String expectedSha256) throws IOException {
    String actual = sha256(zip);
    if (!expectedSha256.equalsIgnoreCase(actual)) {
      throw new IOException(
          "组件包校验失败：sha256 应为 " + expectedSha256 + "，实际 " + actual);
    }
    File staging = stagingDir(home);
    deleteQuietly(staging);
    if (!home.isDirectory() && !home.mkdirs()) {
      throw new IOException("无法创建目录 " + home);
    }
    try {
      extract(zip, staging);
      if (!R2Runtime.at(staging, home).hasEngine()) {
        throw new IOException("组件包里没有启动器 " + R2Runtime.LAUNCHER);
      }
      File engine = engineDir(home);
      // 走到这里说明现有目录不可用（缺启动器）：先清掉，再把解压好的目录改名过来。
      if (engine.exists() && !deleteRecursively(engine)) {
        throw new IOException("无法删除旧的引擎目录 " + engine);
      }
      try {
        Files.move(staging.toPath(), engine.toPath(), StandardCopyOption.ATOMIC_MOVE);
      } catch (AtomicMoveNotSupportedException e) {
        Files.move(staging.toPath(), engine.toPath());
      }
      try {
        R2Runtime.at(engine, home).install();
      } catch (IOException | RuntimeException e) {
        // 引擎到这里已经装好了，这一步只是反编译插件的规格与链接。装不上只是不能反编译
        // （r2 本身照常可用），所以不算安装失败：hasDecompiler() 如实报告，
        // 之后每次问「能不能反编译」都会再试一次。
      }
    } catch (IOException e) {
      deleteQuietly(staging);
      throw e;
    }
    // 升级后旧版本的引擎目录不再有人用。
    File[] others =
        home.listFiles((dir, name) -> name.startsWith(ENGINE_PREFIX) && !name.equals(engineDir(home).getName()));
    if (others != null) {
      for (File other : others) {
        deleteQuietly(other);
      }
    }
  }

  private static void extract(File zip, File staging) throws IOException {
    try (ZipInputStream in = new ZipInputStream(new FileInputStream(zip))) {
      for (ZipEntry entry; (entry = in.getNextEntry()) != null; ) {
        Path target = R2Runtime.safeTarget(staging, entry.getName());
        if (entry.isDirectory()) {
          Files.createDirectories(target);
          continue;
        }
        Files.createDirectories(target.getParent());
        Files.copy(in, target, StandardCopyOption.REPLACE_EXISTING);
        // 应用数据目录里新建的文件默认只有属主可读写：启动器要能执行，库要能被 dlopen。
        if (!target.toFile().setExecutable(true, true)) {
          throw new IOException("无法设置执行权限：" + target);
        }
      }
    }
  }

  static File engineDir(File home) {
    return new File(home, ENGINE_PREFIX + R2Runtime.VERSION);
  }

  static File stagingDir(File home) {
    return new File(home, ENGINE_PREFIX + R2Runtime.VERSION + STAGING_SUFFIX);
  }

  private static boolean isCancelled(BooleanSupplier cancelled) {
    return cancelled != null && cancelled.getAsBoolean();
  }

  private static void deleteQuietly(File file) {
    //noinspection ResultOfMethodCallIgnored
    deleteRecursively(file);
  }

  private static boolean deleteRecursively(File file) {
    if (!file.exists()) {
      return true;
    }
    File[] children = file.listFiles();
    if (children != null) {
      for (File child : children) {
        if (!deleteRecursively(child)) {
          return false;
        }
      }
    }
    return file.delete();
  }

  private static String sha256(File file) throws IOException {
    try (InputStream in = new FileInputStream(file)) {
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
    } catch (NoSuchAlgorithmException e) {
      // SHA-256 是 JDK 必备算法，缺失属环境异常。
      throw new IOException("SHA-256 不可用", e);
    }
  }
}
