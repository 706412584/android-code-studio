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
import com.tom.rv2ide.ai.tool.PythonBackend;
import com.tom.rv2ide.utils.Environment;
import java.io.File;
import java.io.OutputStream;
import java.util.concurrent.TimeUnit;

/**
 * [PythonBackend] 的 Termux 实现：跑 `$PREFIX/bin/python3.14`
 * （`tools-debs-v1` 镜像装的 Python 3.14，见
 * [com.tom.rv2ide.utils.PythonMirror] 与构建环境页「工具链」标签）。
 *
 * <p><b>为什么不用 TermuxShellBackend</b>：同 [TermuxRgBackend] 的理由——
 * bindService + 结果目录轮询对一次脚本执行太重；python 是动态链接
 * Termux 库的二进制，直起 `/system/bin/sh` 并设好前缀环境即可。
 *
 * <p><b>未安装时的引导</b>：报错文案指向构建环境页的「工具链」标签
 * （一键镜像安装），而不是让模型对着「command not found」反复重试。
 */
public final class TermuxPythonBackend implements PythonBackend {

  @Override
  public boolean isAvailable() {
    // 仅 arm64 镜像有包；二进制缺失短路（isInstalled 同款判据）。
    return Build.SUPPORTED_ABIS.length > 0
        && "arm64-v8a".equals(Build.SUPPORTED_ABIS[0])
        && pythonBinary().canExecute();
  }

  @Override
  public String unavailableHint() {
    return "Python 未安装。请在「构建环境 → 工具链」标签安装 Python 3.14"
        + "（约 8MB，从 Gitee 镜像下载），或让用户在构建环境页操作。"
        + "在它装好前，临时方案：shell_execute 里也没有可用的 python。";
  }

  @Override
  public Result run(File script, File cwd, long timeoutMs, String stdin) {
    File prefix = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH);
    Process process = null;
    try {
      String scriptPath = script.getAbsolutePath();
      // Termux 库路径必须注入：python 是动态链接 Termux 前缀库的。
      // 脚本路径不转义——它由我们生成（acs-py-数字.py），无特殊字符。
      ProcessBuilder pb =
          new ProcessBuilder(
              "/system/bin/sh",
              "-c",
              "PATH='" + new File(prefix, "bin").getAbsolutePath()
                  + ":$PATH' LD_LIBRARY_PATH='"
                  + new File(prefix, "lib").getAbsolutePath()
                  + "' '"
                  + pythonBinary().getAbsolutePath()
                  + "' '"
                  + scriptPath
                  + "'");
      if (cwd != null && cwd.isDirectory()) {
        pb.directory(cwd);
      }
      pb.redirectErrorStream(true);
      process = pb.start();

      final Process p = process;
      if (stdin != null && !stdin.isEmpty()) {
        try (OutputStream os = p.getOutputStream()) {
          os.write(stdin.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        }
      } else {
        p.getOutputStream().close();
      }

      // 读输出与等待并行：waitFor 带超时，输出缓冲由进程退出保证排空。
      final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
      Thread reader =
          new Thread(
              () -> {
                try (java.io.InputStream is = p.getInputStream()) {
                  byte[] chunk = new byte[8192];
                  int n;
                  while ((n = is.read(chunk)) > 0) {
                    buffer.write(chunk, 0, n);
                  }
                } catch (Exception ignored) {
                  // 进程被杀时流断开：退出码已表达结果。
                }
              });
      reader.start();

      boolean finished = process.waitFor(timeoutMs, TimeUnit.MILLISECONDS);
      if (!finished) {
        process.destroyForcibly();
        reader.join(2000);
        return new Result("（执行超时，进程已终止）", -1);
      }
      reader.join(2000);
      String output = new String(buffer.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
      return new Result(output, process.exitValue());
    } catch (Exception e) {
      if (process != null) {
        process.destroyForcibly();
      }
      return new Result("（执行失败：" + e.getMessage() + "）", -1);
    }
  }

  private static File pythonBinary() {
    return new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/python3.14");
  }
}
