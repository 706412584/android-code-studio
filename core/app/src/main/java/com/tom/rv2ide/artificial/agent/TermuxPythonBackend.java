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
    return new Result("Python 执行必须通过单次审批入口。", -1);
  }

  @Override
  public Result runControlled(File script, File cwd, long timeoutMs, String stdin,
      com.tom.rv2ide.ai.tool.ToolContext context, String expectedDigest) throws java.io.IOException {
    if (script.length() > 256 * 1024) return new Result("脚本过大，拒绝读入。", -1);
    String code = new String(java.nio.file.Files.readAllBytes(script.toPath()),
        java.nio.charset.StandardCharsets.UTF_8);
    if (!com.tom.rv2ide.ai.tool.ToolExecutionScope.fingerprint(code).equals(expectedDigest)
        || !com.tom.rv2ide.ai.tool.ControlledShellBackend.confirmCode(context, "python",
            android.os.Process.myUid(), code, cwd.getCanonicalPath())) {
      return new Result("脚本已改变、含已知提权操作或未获单次批准，未执行。", -1);
    }
    String current = new String(java.nio.file.Files.readAllBytes(script.toPath()),
        java.nio.charset.StandardCharsets.UTF_8);
    if (!com.tom.rv2ide.ai.tool.ToolExecutionScope.fingerprint(current).equals(expectedDigest)) {
      return new Result("审批后脚本内容发生变化，未执行。", -1);
    }
    File prefix = new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH);
    Process process = null;
    try {
      // 执行已审批的内存快照，避免审批后替换临时脚本，也不通过 shell 拼路径。
      ProcessBuilder pb = new ProcessBuilder(pythonBinary().getAbsolutePath(), "-c", code);
      pb.environment().put("PATH", new File(prefix, "bin").getAbsolutePath()
          + ":" + pb.environment().getOrDefault("PATH", "/system/bin"));
      pb.environment().put("LD_LIBRARY_PATH", new File(prefix, "lib").getAbsolutePath());
      if (cwd != null && cwd.isDirectory()) {
        pb.directory(cwd);
      }
      pb.redirectErrorStream(true);
      context.getExecutionScope().requireActive();
      context.getExecutionScope().record(com.tom.rv2ide.ai.tool.ToolExecutionAuditPort.Stage.DISPATCHING,
          new org.json.JSONObject().put("backend", "python").put("uid", android.os.Process.myUid())
              .put("cwd", cwd.getCanonicalPath()).put("fingerprint", expectedDigest));
      process = pb.start();

      final Process p = process;
      Thread writer = new Thread(() -> {
        try (OutputStream os = p.getOutputStream()) {
          if (stdin != null && !stdin.isEmpty()) os.write(stdin.getBytes(java.nio.charset.StandardCharsets.UTF_8));
        } catch (java.io.IOException ignored) {
          // 取消或子进程提前关闭输入。
        }
      }, "ai-python-stdin");
      writer.setDaemon(true);
      writer.start();

      // 输出始终排空，但只保留有界前缀，避免脚本打爆应用内存。
      final java.io.ByteArrayOutputStream buffer = new java.io.ByteArrayOutputStream();
      Thread reader =
          new Thread(
              () -> {
                try (java.io.InputStream is = p.getInputStream()) {
                  byte[] chunk = new byte[8192];
                  int n;
                  while ((n = is.read(chunk)) > 0) {
                    synchronized (buffer) {
                      int keep = Math.min(n, 4 * 1024 * 1024 - buffer.size());
                      if (keep > 0) buffer.write(chunk, 0, keep);
                    }
                  }
                } catch (Exception ignored) {
                  // 进程被杀时流断开：退出码已表达结果。
                }
              });
      reader.setDaemon(true);
      reader.start();

      long deadline = System.currentTimeMillis() + timeoutMs;
      boolean finished = false;
      while (!context.getExecutionScope().isCancelled() && System.currentTimeMillis() < deadline) {
        if (process.waitFor(Math.min(250L, Math.max(1L, deadline - System.currentTimeMillis())),
            TimeUnit.MILLISECONDS)) { finished = true; break; }
      }
      if (!finished) {
        process.destroyForcibly();
        reader.join(2000);
        return new Result(context.getExecutionScope().isCancelled()
            ? "（执行已取消，已尝试终止进程；不能撤销已发生的修改）" : "（执行超时，已尝试终止进程）", -1);
      }
      reader.join(2000);
      String output = new String(buffer.toByteArray(), java.nio.charset.StandardCharsets.UTF_8);
      if (buffer.size() >= 4 * 1024 * 1024) output += "\n（输出已截断）";
      return new Result(output, process.exitValue());
    } catch (com.tom.rv2ide.ai.tool.ToolExecutionScope.AuditFailure e) {
      throw e;
    } catch (Exception e) {
      if (process != null) {
        process.destroyForcibly();
      }
      if (e instanceof InterruptedException) Thread.currentThread().interrupt();
      return new Result("（执行失败：" + e.getMessage() + "）", -1);
    } finally {
      if (process != null) process.destroyForcibly();
    }
  }

  private static File pythonBinary() {
    return new File(TermuxConstants.TERMUX_PREFIX_DIR_PATH, "bin/python3.14");
  }
}
