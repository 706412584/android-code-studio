/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of GNU GPL v3.
 */
package com.tom.rv2ide.services.builder

import com.tom.rv2ide.utils.Environment
import java.io.File
import java.util.concurrent.TimeUnit

/**
 * RN debug 变体的 Metro dev server 生命周期（最小管理：启动/复用/停止）。
 *
 * <p>RN debug APK 不内嵌 JS bundle，启动时从 Metro（默认 127.0.0.1:8081）加载；
 * release 构建内嵌 Hermes 字节码，不依赖本类。手机本机跑 Metro 的可行性已实测
 * （run-metro.sh 配方：`node cli.js start --host 127.0.0.1 --max-workers 2`，
 * Fast Refresh 验证通过，见 memory/rn-local-build.md）。
 *
 * <p>实现为普通进程而不是常驻 Service：Metro 只在「构建/运行 RN debug」的窗口内
 * 有意义，用户关掉 IDE 后进程由 PID 文件可追溯地清理。
 */
object MetroServer {

  private const val PORT = 8081

  /** 状态文件目录：`$HOME/acs/metro`（pid + 日志）。 */
  private fun stateDir(): File = File(Environment.HOME, "acs/metro").apply { mkdirs() }

  private fun pidFile(): File = File(stateDir(), "metro.pid")

  /** 记录的 PID 仍活着且 cmdline 是本次启动的 node CLI 才算在跑。 */
  fun isRunning(): Boolean = readLivePid() != null

  /**
   * 确保 Metro 在跑（已在跑则复用）。
   *
   * @return null 表示已在跑或启动成功；否则为用户可读的失败原因。
   */
  fun ensureRunning(projectPath: String): String? {
    if (isRunning()) return null
    val node = File(Environment.PREFIX, "bin/node")
    if (!node.canExecute()) return "缺少 Node.js，无法启动 Metro（RN debug 运行需要）。"
    val cli = File(projectPath, "node_modules/@react-native-community/cli/build/bin.js")
    if (!cli.isFile) {
      return "工程里没有 @react-native-community/cli（node_modules 未安装？），无法启动 Metro。"
    }

    // 与真机验证过的 run-metro.sh 同参数：本机回环、双 worker、非交互。
    // LD_PRELOAD 必须去掉：termux-exec 会让 node 的 execPath 变 linker64。
    val pb = ProcessBuilder(
        node.absolutePath, cli.absolutePath, "start",
        "--host", "127.0.0.1", "--port", PORT.toString(),
        "--max-workers", "2", "--no-interactive")
    pb.directory(File(projectPath))
    pb.environment().apply {
      remove("LD_PRELOAD")
      put("HOME", Environment.HOME.absolutePath)
      put("PREFIX", Environment.PREFIX.absolutePath)
      put("TMPDIR", Environment.TMP_DIR.absolutePath)
      put("PATH", "${Environment.PREFIX}/bin:/system/bin:${System.getenv("PATH").orEmpty()}")
      put("LD_LIBRARY_PATH", "${Environment.PREFIX}/lib")
    }
    pb.redirectOutput(ProcessBuilder.Redirect.appendTo(File(stateDir(), "metro.log")))
    pb.redirectErrorStream(true)

    return try {
      val process = pb.start()
      pidFile().writeText(process.pid().toString())
      null
    } catch (e: Exception) {
      "无法启动 Metro：${e.message}"
    }
  }

  /** 停止当前 Metro（含其 worker 子进程）。返回是否确实停了一个进程。 */
  fun stop(): Boolean {
    val pid = readLivePid() ?: return false
    return try {
      // 先 TERM 父进程；CLI 自己会转发给 worker。等 2s，仍活着再 KILL。
      val shell = ProcessBuilder(
          "/system/bin/sh", "-c",
          "kill -TERM ${pid.first} 2>/dev/null; sleep 2; kill -KILL ${pid.first} 2>/dev/null; " +
              "pkill -KILL -P ${pid.first} 2>/dev/null; true")
      shell.environment().put("PATH", "/system/bin")
      shell.start().waitFor(5, TimeUnit.SECONDS)
      pidFile().delete()
      true
    } catch (_: Exception) {
      false
    }
  }

  /**
   * 读 pid 文件并验证进程仍活着。
   *
   * <p>必须验证而不能只信 pid 文件：PID 会被系统回收复用，旧文件指向的可能是
   * 任意进程（实测收尾时就靠 cmdline 严格核对）。返回 pid 与其 cmdline 的序对。
   */
  private fun readLivePid(): Pair<Int, String>? {
    val file = pidFile()
    if (!file.isFile) return null
    val pid = file.readText().trim().toIntOrNull() ?: run {
      file.delete()
      null
    } ?: return null
    val cmdline = try {
      File("/proc/$pid/cmdline").readText().replace('\u0000', ' ').trim()
    } catch (_: Exception) {
      return null
    }
    if (cmdline.isEmpty() || !cmdline.contains("cli")) {
      file.delete()
      return null
    }
    return pid to cmdline
  }
}
