/*
 * This file is part of AndroidCodeStudio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 */

package com.tom.rv2ide.ai.tool;

/**
 * GrepTool 的 ripgrep 执行后端。
 *
 * <p><b>为什么抽接口</b>：GrepTool 在 ai-tool 模块（纯 Java、零 Android 依赖，
 * 563 条 JVM 测试的前提），而 rg 的调用要走 Termux shell——那在 app 层。接口
 * 让 GrepTool 只面向「能不能跑一条命令」，具体怎么跑（真 rg / 测试桩）由
 * 注入方决定。
 *
 * <p><b>回退语义</b>：后端不可用或执行失败时，GrepTool **静默回退**进程内
 * java.util.regex 实现。对模型而言搜索结果不应因「rg 在不在」而语义变化——
 * 两条路径的输出格式由 GrepTool 保证一致。
 */
public interface RgBackend {

  /** rg 二进制当前是否可执行（调用方据此决定走哪条路径，不抛异常）。 */
  boolean isAvailable();

  /**
   * 执行一条 rg 命令。
   *
   * <p>实现负责设好 PATH/LD_LIBRARY_PATH（Termux 前缀）与超时。命令串是
   * 已组装完参数的完整命令（参数含空格时由本接口的调用方负责 shell 转义）。
   *
   * @param command 完整 shell 命令串
   * @param cwd 工作目录（搜索根）
   * @param timeoutMs 超时；超时视为不可用，调用方回退进程内路径
   * @return stdout（退出码 0/1 都算正常，rg 的 1 = 无匹配）；失败返回 null
   */
  String run(String command, String cwd, long timeoutMs);
}
