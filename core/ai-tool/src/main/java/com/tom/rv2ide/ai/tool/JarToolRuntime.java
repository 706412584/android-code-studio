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

/**
 * 以 jar 形态分发、可随应用自动下载的外部工具（jadx / apktool）。
 *
 * <p>与 {@link NativeToolRunner} 同一思路：ai-tool 是纯 JVM 模块，下载与落位由 app 层实现；
 * 工具只在真正调用时才 {@link #prepare(ToolContext)}，首次使用才联网。
 *
 * <p>{@link #isInstalled()} 只回答「现在能不能用」，不做下载——它会被反复调用。
 * 已安装时 {@link #jar()} 给出 jar 的绝对路径，调用方用 `java -jar` 启动。
 */
public interface JarToolRuntime {

  /** 展示名，用于错误提示（如「内置 jadx 1.5.1」）。 */
  String displayName();

  /** jar 是否已就位。 */
  boolean isInstalled();

  /** 不可用的原因；可用或尚未探测时为空串。 */
  String unavailableReason();

  /**
   * 确保 jar 已就位；已就位时立即返回。
   *
   * @return 已就位为 true；下载或校验失败、被取消时为 false，原因见 {@link #unavailableReason()}
   */
  boolean prepare(ToolContext context);

  /** jar 的绝对路径；未安装时值无意义。 */
  File jar();
}
