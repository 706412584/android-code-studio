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
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.zip.ZipEntry;
import java.util.zip.ZipInputStream;

/**
 * radare2 运行时的目录布局与环境变量（纯 Java，无 Android 依赖）。
 *
 * <p>引擎目录（{@code libDir}）里有四样东西：启动器 {@code r2.so}、它依赖的 {@code libr_*.so}、
 * 反编译插件 {@code r2ghidra.so}，以及处理器规格包 {@code r2sleigh.so}（一个 zip）。
 * 引擎不随 APK 打包，而是作为可选组件在首次使用时下载，解压到
 * {@code <home>/engine-<版本>/}（见 {@link R2EngineInstaller}），直接在那里运行，不再复制。
 *
 * <p>需要落到应用数据目录的只有：
 * <ul>
 *   <li>{@code <home>/sleigh/}：r2ghidra 的处理器规格，首次使用时从规格包解压；</li>
 *   <li>{@code <home>/plugins/core_ghidra.so}：指向引擎目录里插件的符号链接。r2 会 dlopen
 *       插件目录下<b>所有</b> {@code .so}，所以插件目录必须是只放插件的独立目录，不能直接
 *       指向引擎目录（那会把引擎的全部库再 dlopen 一遍）。</li>
 * </ul>
 *
 * <p>环境变量把 r2 关在 {@code <home>} 里：{@code R2_PREFIX} 与 {@code HOME} 都指向它，
 * 于是既不会去读用户 Termux home 下的 {@code ~/.radare2rc} 和
 * {@code ~/.local/share/radare2/plugins}（外部 r2 装的插件与内置版本未必兼容），
 * 也用不上编译期写死的前缀。引擎目录按版本命名，重新安装后位置不变；
 * 插件链接在每次创建运行器时仍核对一遍目标，链接被清掉时能自己补回来。
 */
public final class R2Runtime {

  /**
   * 内置 radare2 与 r2ghidra 的版本。引擎目录名与解压标记的文件名都含它，
   * 升级后自然落到新目录、重新解压规格。
   */
  public static final String VERSION = "6.2.6";

  static final String LAUNCHER = "r2.so";
  static final String DECOMPILER_LIB = "r2ghidra.so";
  /** 处理器规格包（一个 zip），随引擎组件包一起分发。 */
  static final String SLEIGH_ARCHIVE = "r2sleigh.so";
  static final String PLUGIN_LINK = "plugins/core_ghidra.so";
  static final String MARKER = ".sleigh-" + VERSION;

  private final File libDir;
  private final File home;

  private R2Runtime(File libDir, File home) {
    this.libDir = libDir;
    this.home = home;
  }

  /**
   * @param libDir 引擎目录（引擎、插件与规格包所在）
   * @param home 应用数据目录下归 r2 使用的目录（解压出的规格与插件链接所在）
   */
  public static R2Runtime at(File libDir, File home) {
    return new R2Runtime(libDir, home);
  }

  public File launcher() {
    return new File(libDir, LAUNCHER);
  }

  /** 启动器在不在、能不能执行。能否在当前系统上真正跑起来由运行器的启动探测确认。 */
  public boolean hasEngine() {
    return isExecutable(launcher().toPath());
  }

  /** 反编译是否就位：插件库在、链接有效、规格解压完整。 */
  public boolean hasDecompiler() {
    return isExecutable(new File(libDir, DECOMPILER_LIB).toPath())
        && isExecutable(pluginLink().toPath())
        && new File(home, MARKER).isFile();
  }

  /** 交给子进程的环境变量（只含需要覆盖的项，其余继承）。 */
  public Map<String, String> environment() {
    Map<String, String> env = new LinkedHashMap<>();
    env.put("LD_LIBRARY_PATH", libDir.getAbsolutePath());
    env.put("R2_PREFIX", home.getAbsolutePath());
    env.put("R2_LIBR_PLUGINS", new File(home, "plugins").getAbsolutePath());
    env.put("SLEIGHHOME", new File(home, "sleigh").getAbsolutePath());
    env.put("HOME", home.getAbsolutePath());
    return env;
  }

  /**
   * 解压处理器规格并刷新插件链接；已就位时不做任何 I/O 写入。
   *
   * @throws IOException 规格包读不到、解压或建链接失败（此时 {@link #hasDecompiler()} 为 false）
   */
  public synchronized void install() throws IOException {
    if (!new File(home, MARKER).isFile()) {
      File sleigh = new File(home, "sleigh");
      if (!home.isDirectory() && !home.mkdirs()) {
        throw new IOException("无法创建目录 " + home);
      }
      try (ZipInputStream zip = new ZipInputStream(
          new FileInputStream(new File(libDir, SLEIGH_ARCHIVE)))) {
        for (ZipEntry entry; (entry = zip.getNextEntry()) != null; ) {
          Path target = safeTarget(sleigh, entry.getName());
          if (entry.isDirectory()) {
            Files.createDirectories(target);
          } else {
            Files.createDirectories(target.getParent());
            Files.copy(zip, target, StandardCopyOption.REPLACE_EXISTING);
          }
        }
      }
      if (!Files.isDirectory(sleigh.toPath())) {
        throw new IOException("规格包是空的：" + SLEIGH_ARCHIVE);
      }
      // 标记最后写：中途失败（断电、磁盘满）不会留下「已安装」的假象，下次会整包重来。
      Files.write(new File(home, MARKER).toPath(), new byte[0]);
    }
    linkPlugin();
  }

  /** 让 {@code <home>/plugins/core_ghidra.so} 指向本次安装的插件库。 */
  private void linkPlugin() throws IOException {
    Path target = new File(libDir, DECOMPILER_LIB).toPath().toAbsolutePath();
    if (!isExecutable(target)) {
      // 这个安装包没带插件：没有可链接的东西。
      return;
    }
    Path link = pluginLink().toPath();
    if (Files.isSymbolicLink(link) && target.equals(Files.readSymbolicLink(link).toAbsolutePath())) {
      return;
    }
    Files.createDirectories(link.getParent());
    Files.deleteIfExists(link);
    Files.createSymbolicLink(link, target);
  }

  private File pluginLink() {
    return new File(home, PLUGIN_LINK);
  }

  /** 归档里只接受归一化后仍在根目录内的相对路径；防的是打包出错，不是对抗外部输入。 */
  static Path safeTarget(File root, String name) throws IOException {
    Path target = root.toPath().resolve(name).normalize();
    if (!target.startsWith(root.toPath()) || name.indexOf('\\') >= 0) {
      throw new IOException("规格包含非法路径：" + name);
    }
    return target;
  }

  private static boolean isExecutable(Path path) {
    // 空文件（解压中断、打包出错）同样跑不起来：加载器会报错，不如这里就判为不可用。
    try {
      return Files.isRegularFile(path) && Files.size(path) > 0 && Files.isExecutable(path);
    } catch (IOException e) {
      return false;
    }
  }
}
