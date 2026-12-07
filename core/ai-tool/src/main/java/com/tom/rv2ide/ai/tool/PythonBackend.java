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

/**
 * PythonTool 的执行后端（镜像 [RgBackend] 的注入模式）。
 *
 * <p><b>为什么抽接口</b>：PythonTool 在 ai-tool 模块（纯 Java、零 Android 依赖，
 * JVM 单测的前提），而 python3.14 在 Termux 前缀——那在 app 层。接口让
 * PythonTool 只面向「能不能跑一段 python」，具体进程怎么起由注入方决定。
 */
public interface PythonBackend {

  /** python3.14 当前是否可执行（未装时工具返回安装引导而不是报错）。 */
  boolean isAvailable();

  /** python 不在时的引导文案（告诉用户/模型怎么装——由 app 层填具体路径）。 */
  String unavailableHint();

  /**
   * 执行一个 python 脚本文件。
   *
   * @param script 已写好的 .py 文件
   * @param cwd 工作目录（脚本 os.getcwd() 的位置，通常是项目根）
   * @param timeoutMs 超时；超时杀进程并视为失败
   * @param stdin 标准输入内容（可为空串）
   * @return 合并输出（stdout + stderr，带退出码）
   */
  Result run(File script, File cwd, long timeoutMs, String stdin) throws java.io.IOException;

  default Result runControlled(File script, File cwd, long timeoutMs, String stdin,
      ToolContext context, String expectedDigest) throws java.io.IOException {
    return new Result("Python 后端未接入单次审批，拒绝执行。", -1);
  }

  /** 一次执行的结果。 */
  final class Result {
    /** 合并输出。 */
    public final String output;
    /** 进程退出码（-1 = 启动失败/超时）。 */
    public final int exitCode;

    public Result(String output, int exitCode) {
      this.output = output == null ? "" : output;
      this.exitCode = exitCode;
    }
  }
}
