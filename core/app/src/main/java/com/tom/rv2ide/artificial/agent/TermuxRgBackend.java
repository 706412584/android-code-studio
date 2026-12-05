/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.artificial.agent;

import android.os.Build;
import com.termux.shared.termux.TermuxConstants;
import com.tom.rv2ide.ai.tool.RgBackend;
import java.io.File;
import java.util.concurrent.TimeUnit;

/**
 * [RgBackend] 的 Termux 实现：跑 `$PREFIX/bin/rg`（`tools-debs-v1` 镜像装的
 * ripgrep 16.0.0，自编译、com.tom.rv2ide 前缀）。
 *
 * <p><b>为什么不用 TermuxShellBackend</b>：那要 bindService + 结果目录轮询，
 * 为一条 100ms 级的搜索命令付这个开销不值。GrepTool 的 rg 调用是**高频**
 * 路径（一次 agent 运行能搜十几次），走 [ProcessBuilder] 直起 `/system/bin/sh`
 * （与 NodeMirror/JdkMirror 的 dpkg 调用同款方式）足够——rg 静态链接了
 * bionic，无需 Termux 运行时环境，只要 PATH 里有它。
 *
 * <p><b>「可用」的判据</b>：`$PREFIX/bin/rg` 存在且上次代理执行成功过。
 * 不做试跑（rg 首跑可能冷加载），失败让 GrepTool 回退进程内——语义安全。
 */
public final class TermuxRgBackend implements RgBackend {

  /** rg 二进制在 Termux 前缀下的位置。 */
  private static File rgBinary() {
    return new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/rg");
  }

  @Override
  public boolean isAvailable() {
    // 仅 arm64 镜像有包；其他架构 rg 永远不在，短路掉进程 fork。
    return Build.SUPPORTED_ABIS.length > 0
        && "arm64-v8a".equals(Build.SUPPORTED_ABIS[0])
        && rgBinary().canExecute();
  }

  @Override
  public String run(String command, String cwd, long timeoutMs) {
    try {
      File prefix = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH);
      // rg 是静态二进制，但保险起见仍给 Termux 的 PATH 与库路径
      //（与镜像 deb 的 dpkg 维护脚本同环境）。
      String script =
          "export PATH='"
              + new File(prefix, "bin").getAbsolutePath()
              + ":$PATH'; "
              + "export LD_LIBRARY_PATH='"
              + new File(prefix, "lib").getAbsolutePath()
              + "'; "
              + command;
      ProcessBuilder pb = new ProcessBuilder("/system/bin/sh", "-c", script);
      if (cwd != null && !cwd.isEmpty()) {
        pb.directory(new File(cwd));
      }
      pb.redirectErrorStream(false);
      Process process = pb.start();
      // stdout 全量读；stderr 丢弃（--no-messages 已抑制无害警告）。
      byte[] out;
      try (java.io.InputStream is = process.getInputStream()) {
        out = is.readAllBytes();
      }
      // stderr 必须排空，否则缓冲区满会卡死进程。
      try (java.io.InputStream es = process.getErrorStream()) {
        es.readAllBytes();
      }
      boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
      if (!finished) {
        process.destroyForcibly();
        return null; // 超时 → 回退
      }
      int code = process.exitValue();
      // rg 退出码：0=有匹配 1=无匹配 2+=错误。只有 0/1 算成功。
      if (code != 0 && code != 1) {
        return null;
      }
      return new String(out, java.nio.charset.StandardCharsets.UTF_8);
    } catch (Exception e) {
      return null; // 任何意外都让 GrepTool 回退进程内实现。
    }
  }
}
