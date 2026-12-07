/*
 * AndroidCodeStudio is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidCodeStudio is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent

import android.content.Context
import com.tom.rv2ide.ai.tool.BackgroundShellPort
import com.tom.rv2ide.ai.tool.ShellBackend
import com.tom.rv2ide.ai.tool.ShellBackendRegistry
import com.tom.rv2ide.ai.tool.ShellRequest
import java.io.File
import java.io.FileOutputStream
import java.io.OutputStream
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicLong
import org.slf4j.LoggerFactory

/**
 * [BackgroundShellPort] 的 app 层实现：把一条命令丢到后台线程执行，输出写入文件。
 *
 * <p>后台持有前台审批产生的单次票据，固定后端和真实身份，不再重新解析用户偏好。
 *
 * <p><b>输出落盘</b>：命令输出写进 `filesDir/ai_bg_tasks/&lt;id&gt;.log`，而不是留在内存里。
 * 后台命令可能输出几十 MB（构建日志），留在内存会 OOM；落盘后 `task_output` 只读尾部片段，
 * 需要完整输出时模型可以用 `file_read` 按路径读。
 *
 * <p><b>已知限制</b>：现有的 [ShellBackend] 实现是「命令结束后一次性交付输出」，
 * 不是流式——因此构建进行中 `task_output block=false` 看不到中间输出，只有结束
 * （或超时/取消）后输出文件才有内容。本期的目标是「不阻塞循环 + 完成通知」，
 * 流式输出留待后端改造。
 *
 * <p><b>完成回调在线程池线程上调用</b>：调用方必须保证线程安全且不阻塞
 * （通常只是往一个队列里投一条通知）。
 */
class BackgroundShellRunner(
  private val appContext: Context,
  /** 任务结束时回调（后台线程）；参数为任务终态。 */
  private val onFinished: (BackgroundShellPort.TaskStatus) -> Unit = {}
) : BackgroundShellPort {

  private val log = LoggerFactory.getLogger(BackgroundShellRunner::class.java)

  private val counter = AtomicLong(0)

  /** 一次后台任务的可变状态。字段跨线程读写，因此全部 volatile。 */
  private class Task(
    val id: String,
    val command: String,
    val outputFile: File,
    val cancel: AtomicBoolean
  ) {
    val startedAt = System.currentTimeMillis()

    @Volatile var state: BackgroundShellPort.State = BackgroundShellPort.State.RUNNING

    @Volatile var exitCode = -1

    @Volatile var hasExitCode = false

    @Volatile var error = ""

    @Volatile var finishedAt = 0L

    /** 任务结束（无论成败）时放行；[await] 用它等待，避免忙等。 */
    val done = CountDownLatch(1)
  }

  private val tasks = ConcurrentHashMap<String, Task>()

  override fun start(
    command: String?,
    cwd: String?,
    backendId: String?,
    timeoutMs: Long
  ): BackgroundShellPort.TaskStatus {
    return BackgroundShellPort.TaskStatus.startFailed(command.orEmpty(), "必须先完成单次执行审批")
  }

  override fun startPrepared(
    prepared: com.tom.rv2ide.ai.tool.ControlledShellBackend.Prepared,
    timeoutMs: Long
  ): BackgroundShellPort.TaskStatus {
    val cmd = prepared.command

    val dir = File(appContext.filesDir, "ai_bg_tasks")
    if (!dir.exists() && !dir.mkdirs()) {
      return BackgroundShellPort.TaskStatus.startFailed(cmd, "无法创建后台任务输出目录")
    }
    val id = "bg_" + System.currentTimeMillis().toString(36) + "_" + counter.incrementAndGet()
    val outputFile = File(dir, "$id.log")

    val cancel = AtomicBoolean(false)
    val task = Task(id, cmd, outputFile, cancel)
    val effectiveTimeout = if (timeoutMs <= 0) ShellRequest.DEFAULT_TIMEOUT_MS else timeoutMs
    prepared.scope.record(com.tom.rv2ide.ai.tool.ToolExecutionAuditPort.Stage.BACKGROUND_STARTED,
      org.json.JSONObject().put("taskId", id).put("outputFile", outputFile.absolutePath))
    prepared.scope.startBackground()
    tasks[id] = task

    val thread =
      Thread(
        {
          var out: OutputStream? = null
          try {
            out = FileOutputStream(outputFile)
            val stream = out
            val sink =
              ShellRequest.ShellOutputSink { chunk ->
                if (chunk != null && chunk.isNotEmpty()) {
                  synchronized(stream) {
                    stream.write(chunk.toByteArray(Charsets.UTF_8))
                    stream.flush()
                  }
                }
              }
            val result = prepared.execute(sink) { cancel.get() }
            task.exitCode = result.exitCode
            task.hasExitCode = result.exitCode >= 0
            when {
              cancel.get() -> task.state = BackgroundShellPort.State.STOPPED
              result.isTimedOut -> {
                task.state = BackgroundShellPort.State.FAILED
                task.error = "命令超时（${effectiveTimeout / 1000}s）"
              }
              result.exitCode == 0 -> task.state = BackgroundShellPort.State.DONE
              else -> {
                task.state = BackgroundShellPort.State.FAILED
                task.error = "退出码 ${result.exitCode}"
              }
            }
            // stderr 追加到输出文件尾部，让 task_output 一处就能看到全部诊断。
            if (result.stderr.isNotEmpty()) {
              synchronized(stream) {
                stream.write("\n--- stderr ---\n".toByteArray(Charsets.UTF_8))
                stream.write(result.stderr.toByteArray(Charsets.UTF_8))
                stream.flush()
              }
            }
          } catch (t: Throwable) {
            task.state = BackgroundShellPort.State.FAILED
            task.error = t.message ?: t.javaClass.simpleName
            if (t !is com.tom.rv2ide.ai.tool.ToolExecutionScope.AuditFailure) {
              try {
                prepared.scope.record(com.tom.rv2ide.ai.tool.ToolExecutionAuditPort.Stage.FINISHED,
                  org.json.JSONObject().put("taskId", id).put("error", true).put("content", task.error))
              } catch (_: com.tom.rv2ide.ai.tool.ToolExecutionScope.AuditFailure) {
                task.error = "后台结果保存失败，结果未知，勿自动重跑。"
              }
            }
          } finally {
            prepared.scope.finishBackground()
            try {
              out?.close()
            } catch (_: Throwable) {
              // 关闭失败不影响任务结论
            }
            task.finishedAt = System.currentTimeMillis()
            task.done.countDown()
            try {
              onFinished(statusOf(task))
            } catch (t: Throwable) {
              log.warn("后台任务完成回调失败: {}", id, t)
            }
            // 保活释放：必须在最外层 finally 的**最后**——前面任何一步抛异常
            // （回调失败、关闭失败）都不能让它跳过，否则 wakelock 与前台服务
            // 会一直挂着。与下面的 acquire 严格配对。
            AgentKeepAlive.release()
          }
        },
        "bg-shell-$id"
      )
    thread.isDaemon = true
    // 保活申请放在 start() 之前：任务一旦开跑就需要防息屏冻结，
    // 放 start() 之后会留下一个「线程已在跑但 wakelock 还没持」的窗口。
    // acquire 内部 post 到主线程，与 finally 里的 release 经同一 Handler 串行，
    // 顺序天然保证（acquire 先于 release 入队）。
    AgentKeepAlive.acquire()
    try {
      thread.start()
    } catch (t: Throwable) {
      // start() 几乎不会失败（OOM 级别），但失败时线程不会跑、finally 不会执行，
      // 上面那次 acquire 就永远没人释放——回滚掉，别让 wakelock 泄漏到重启。
      AgentKeepAlive.release()
      prepared.scope.finishBackground()
      tasks.remove(id)
      prepared.scope.record(com.tom.rv2ide.ai.tool.ToolExecutionAuditPort.Stage.DENIED,
        org.json.JSONObject().put("taskId", id).put("reason", "后台线程未能启动"))
      return BackgroundShellPort.TaskStatus.startFailed(
        cmd, t.message ?: t.javaClass.simpleName)
    }

    return statusOf(task)
  }

  override fun status(taskId: String?): BackgroundShellPort.TaskStatus {
    val task = taskId?.let { tasks[it] } ?: return unknown(taskId)
    return statusOf(task)
  }

  override fun await(taskId: String?, timeoutMs: Long): BackgroundShellPort.TaskStatus {
    val task = taskId?.let { tasks[it] } ?: return unknown(taskId)
    if (task.state == BackgroundShellPort.State.RUNNING) {
      try {
        task.done.await(if (timeoutMs <= 0) 0L else timeoutMs, TimeUnit.MILLISECONDS)
      } catch (e: InterruptedException) {
        Thread.currentThread().interrupt()
      }
    }
    return statusOf(task)
  }

  override fun stop(taskId: String?): Boolean {
    val task = taskId?.let { tasks[it] } ?: return false
    if (task.state != BackgroundShellPort.State.RUNNING) {
      return false
    }
    // 只置标志：后端的等待循环会看到并终止进程，随后正常走收尾路径。
    task.cancel.set(true)
    return true
  }

  /**
   * 停止本 runner 上所有仍在运行的后台任务。
   *
   * <p>用途：保活通知的「停止」按钮（见 [com.tom.rv2ide.services.AgentRunService]）。
   * 后台任务能独立于 agent 运行存活，只取消运行会让它们继续跑下去。
   *
   * <p>语义与 [stop] 一致：只置取消标志，让后端等待循环自行终止进程并走收尾路径
   * （状态置 STOPPED、`onFinished` 回调、保活释放都在那条路径里），
   * 这里不碰状态字段——否则会与任务线程的收尾写竞争。
   *
   * @return 实际置了取消标志的任务数
   */
  fun stopAll(): Int {
    var count = 0
    for (task in tasks.values) {
      if (task.state == BackgroundShellPort.State.RUNNING && task.cancel.compareAndSet(false, true)) {
        count++
      }
    }
    return count
  }

  override fun isAvailable(): Boolean = newRegistry().available().isNotEmpty()

  override fun unavailableReason(): String =
    if (isAvailable()) "" else "没有可用的 shell 后端"

  /** 构造一个全新的后端注册表（Termux + Shizuku + Root）。 */
  private fun newRegistry(): ShellBackendRegistry {
    val registry = ShellBackendRegistry()
    try {
      registry.register(TermuxShellBackend(appContext))
    } catch (t: Throwable) {
      log.debug("注册 Termux 后端失败", t)
    }
    try {
      registry.register(ShizukuShellBackend(appContext))
    } catch (t: Throwable) {
      log.debug("注册 Shizuku 后端失败", t)
    }
    try {
      // 共享实例：探测缓存跨任务复用，避免每个后台任务都重新 fork 一次 su。
      registry.register(com.tom.rv2ide.ai.tool.RootShellBackend.shared())
    } catch (t: Throwable) {
      log.debug("注册 Root 后端失败", t)
    }
    // 必须应用用户设置的后端：不设置时 registry 的 activeId 退化为**注册顺序第一个**
    // （Termux），于是后台命令永远走 Termux，用户在设置里选 Shizuku/root 后
    // shell_execute 走的是新后端、run_in_background 却还是旧后端。
    try {
      registry.setActiveId(AgentToolSettings(appContext).getShellBackendId())
    } catch (t: Throwable) {
      log.debug("读取 shell 后端设置失败，使用注册顺序默认值", t)
    }
    return registry.forCall(null)
  }

  private fun statusOf(task: Task): BackgroundShellPort.TaskStatus =
    BackgroundShellPort.TaskStatus(
      task.id,
      task.command,
      task.state,
      task.exitCode,
      task.hasExitCode,
      task.outputFile.absolutePath,
      task.startedAt,
      task.finishedAt,
      task.error
    )

  private fun unknown(taskId: String?): BackgroundShellPort.TaskStatus =
    BackgroundShellPort.TaskStatus(
      taskId.orEmpty(),
      "",
      BackgroundShellPort.State.UNKNOWN,
      -1,
      false,
      "",
      0L,
      0L,
      ""
    )
}
