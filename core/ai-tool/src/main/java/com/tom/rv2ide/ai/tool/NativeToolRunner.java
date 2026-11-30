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

import java.util.List;

/**
 * 原生工具运行器：由 app 层提供内置 r2 子进程实现，JVM 测试可注入 fake。
 *
 * <p>参数用列表而不是拼接后的命令字符串，避免路径/符号里的空格与引号造成注入；
 * app 实现负责可执行文件路径、环境变量（库路径、前缀、插件目录）、超时与取消。
 *
 * <p>「可用」指这台设备上真的能运行这套二进制，而不只是文件存在；外部 r2 作为后备，
 * 内置运行器不可用时工具会自动回退。
 */
public interface NativeToolRunner {

  /** 展示名，用于错误提示（如「内置 radare2 6.2.6」）。 */
  String displayName();

  /** 运行时是否已就绪（可执行文件与依赖库都在，且能在当前系统上启动）。 */
  boolean isAvailable();

  /** 不可用的原因；可用或尚未探测时为空串。 */
  default String unavailableReason() {
    return "";
  }

  /**
   * 运行时尚未就位时把它准备好（例如下载还没装的组件）；已就位时立即返回。
   *
   * <p>默认什么都不做。{@link #isAvailable()} 只回答「现在能不能用」，不做安装——
   * 它会被反复调用，而且不带取消信号。
   *
   * @return 已就位为 true；准备失败或被取消时为 false，原因见 {@link #unavailableReason()}
   */
  default boolean prepare(ToolContext context) {
    return true;
  }

  /** 反编译（r2ghidra 的 {@code pdg}）是否随本运行时一并提供。 */
  boolean isDecompilerAvailable();

  /**
   * 执行一次工具调用。
   *
   * @param args 传给 r2 的参数（不含可执行文件本身）
   * @param cwd 工作目录，可为空
   * @param timeoutMs 超时
   * @param cancel 取消信号，可为 null
   */
  ShellRequest.ShellResult run(
      List<String> args,
      String cwd,
      long timeoutMs,
      ShellRequest.CancellationSignal cancel);
}
