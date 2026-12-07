/*
 * This file is part of AndroidCodeStudio.
 *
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

package com.tom.rv2ide.services.builder

import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.projects.builder.BuildOutcome
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.projects.builder.BuildOutputBuffer
import com.tom.rv2ide.tooling.api.CrossPlatformProject
import com.tom.rv2ide.tooling.api.ForwardingToolingApiClient
import com.tom.rv2ide.tooling.api.IProject
import com.tom.rv2ide.tooling.api.IToolingApiClient
import com.tom.rv2ide.tooling.api.IToolingApiServer
import com.tom.rv2ide.tooling.api.messages.InitializeProjectParams
import com.tom.rv2ide.tooling.api.messages.LogMessageParams
import com.tom.rv2ide.tooling.api.messages.TaskExecutionMessage
import com.tom.rv2ide.tooling.api.messages.result.BuildCancellationRequestResult
import com.tom.rv2ide.tooling.api.messages.result.BuildInfo
import com.tom.rv2ide.tooling.api.messages.result.BuildResult
import com.tom.rv2ide.tooling.api.messages.result.InitializeResult
import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult
import com.tom.rv2ide.tooling.api.models.ToolingServerMetadata
import com.tom.rv2ide.tooling.events.ProgressEvent
import java.io.InputStream
import java.util.Objects
import java.util.concurrent.CompletableFuture
import java.util.concurrent.CompletionException
import java.util.concurrent.TimeUnit
import kotlinx.coroutines.CancellationException
import kotlinx.coroutines.CoroutineName
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch
import org.slf4j.LoggerFactory

/**
 * 一个项目 ↔ 一个 tooling JVM 子进程。
 *
 * <p><b>为什么需要它</b>：`GradleBuildService` 是 Android 前台 Service，而 Service
 * 在同进程内恒为单例（多次 bindService 只触发一次 onCreate）。但 tooling server
 * 本身是普通 JVM 子进程，可以并存。把「runner + 构建状态 + 输出缓冲」抽到本类后，
 * 注册表可以按项目持有多个连接，而 Service 只作为其中一个连接的宿主。
 *
 * <p><b>硬边界</b>：本类**不得**触碰 `ProjectManagerImpl`、`ProjectInitializedEvent`
 * 或 LSP——那些是编辑器全局单例，后台项目不能污染它们。项目路径一律由构造参数显式
 * 传入。
 *
 * <p>线程模型与原来的 Service 一致：tooling 回调来自 server 线程；`isBuildInProgress`
 * 与 `buildOutput` 的写入都在 `performBuildTasks` 的异步链上。
 */
internal class ToolingConnection(
    val projectPath: String,
    private val sink: BuildNotificationSink?,
    private val clientFactory: () -> IToolingApiClient,
    /**
     * 是否把 tooling server 返回的项目代理发布到全局 `Lookup`（`KEY_PROJECT_PROXY`）。
     *
     * <p>只有**编辑器连接**可以发布：`IProjectManager.setupProject()` 的默认参数从那里
     * 取代理，后台连接发布会把它指向后台项目。这也符合本类的硬边界（后台不得污染全局）。
     */
    private val publishProjectProxy: Boolean = false,
) : BuildService, IToolingApiClient, ToolingServerRunner.Observer, AutoCloseable {

  companion object {
    private val log = LoggerFactory.getLogger(ToolingConnection::class.java)
  }

  override val isBuildInProgress: Boolean
    get() = _isBuildInProgress

  @Volatile private var _isBuildInProgress = false

  override val buildOutput = BuildOutputBuffer()

  @Volatile private var _lastBuildOutcome: BuildOutcome? = null

  override val lastBuildOutcome: BuildOutcome?
    get() = _lastBuildOutcome

  @Volatile private var isToolingServerStarted = false

  /**
   * tooling server 返回的项目代理。
   *
   * <p>必须缓存：`Lookup` 会被编辑器 Activity 销毁时的 `unregisterAll()` 清空，而 tooling
   * server 已经启动时不会再触发 [onListenerStarted]——只靠那次回调写 Lookup，重新打开
   * 项目就会拿到 null（表现为 `setupProject` 抛 NPE）。
   */
  @Volatile private var lastProjectProxy: IProject? = null

  private var server: IToolingApiServer? = null
  private var _toolingApiClient: ForwardingToolingApiClient? = null
  private var toolingServerRunner: ToolingServerRunner? = null
  private var outputReaderJob: Job? = null
  private var eventListener: GradleBuildService.EventListener? = null

  private val connectionScope =
      CoroutineScope(Dispatchers.IO + CoroutineName("ToolingConnection[$projectPath]"))

  /** 构建期间注入的 init script 路径；按连接隔离，避免并发连接互相覆盖。 */
  @Volatile private var loggerInitScriptPath: String? = null

  /**
   * 镜像加速用的 init script 路径。
   *
   * <p>与 [loggerInitScriptPath] 分开持有：logwire 注入与镜像加速是两件独立的事，
   * 早先共用一个字段，导致「关掉 logwire → 镜像加速也失效」。
   */
  @Volatile private var mirrorInitScriptPath: String? = null

  /** 构建兼容层的 init script 路径（assets/acs-compat）；null 表示不注入。 */
  @Volatile private var compatInitScriptPath: String? = null

  /** 签名管理器的 init script 路径（assets/acs-signing）；null 表示不注入。 */
  @Volatile private var signingInitScriptPath: String? = null

  override fun recordRejectedBuildAttempt() {
    _lastBuildOutcome = BuildOutcome(false, System.currentTimeMillis())
  }

  override fun isToolingServerStarted(): Boolean = isToolingServerStarted && server != null

  // ---- ToolingServerRunner.Observer ----

  override fun onListenerStarted(
      server: IToolingApiServer,
      projectProxy: IProject,
      errorStream: InputStream,
  ) {
    startServerOutputReader(errorStream)
    this.server = server
    isToolingServerStarted = true

    // P1 把 Observer 从 GradleBuildService 移到这里后，这行注册一度留在了已成死代码的
    // Service.onListenerStarted 里，导致 `IProjectManager.setupProject()` 的默认参数
    // 拿到 null 并抛 NPE（真机表现为「Project setup failed: Unknown error occurred」）。
    lastProjectProxy = projectProxy
    syncProjectProxyToLookup()
  }

  /**
   * 把缓存的代理重新写入 `Lookup`。
   *
   * <p>用于「tooling server 已在运行、但 `Lookup` 被清空」的场景：编辑器 Activity 销毁时
   * `BaseEditorActivity.postDestroy()` 会 `unregisterAll()`，而 server 不会因此重启，
   * 于是重新打开项目时 `onListenerStarted` 不再触发。宿主在重新绑定 Service 时调用本方法。
   */
  fun republishProjectProxy() {
    syncProjectProxyToLookup()
  }

  private fun syncProjectProxyToLookup() {
    if (!publishProjectProxy) {
      return
    }
    val proxy = lastProjectProxy ?: return
    Lookup.getDefault().update(BuildService.KEY_PROJECT_PROXY, proxy)
  }

  override fun onServerExited(exitCode: Int) {
    log.warn("[{}] Tooling API process terminated with exit code: {}", projectPath, exitCode)
    sink?.onServerExited()
  }

  override fun getClient(): IToolingApiClient {
    if (_toolingApiClient == null) {
      _toolingApiClient = ForwardingToolingApiClient(this)
    }
    return _toolingApiClient!!
  }

  // ---- 生命周期 ----

  fun startToolingServer(
      envs: Map<String, String>,
      listener: ToolingServerRunner.OnServerStartListener?,
  ) {
    if (toolingServerRunner?.isStarted != true) {
      toolingServerRunner = ToolingServerRunner(listener, this).also {
        it.startAsync(CrossPlatformBuildEnvironment.apply(projectPath, envs))
      }
      return
    }
    if (listener != null) {
      listener.onServerStarted(toolingServerRunner!!.pid!!)
    } else {
      toolingServerRunner!!.setListener(null)
    }
  }

  fun setEventListener(listener: GradleBuildService.EventListener?) {
    this.eventListener = listener
  }

  fun setServerListener(listener: ToolingServerRunner.OnServerStartListener?) {
    toolingServerRunner?.setListener(listener)
  }

  /** 关闭 tooling 进程与读线程。可重复调用。 */
  override fun close() {
    server?.also { s ->
      try {
        s.shutdown().get(1, TimeUnit.SECONDS)
      } catch (e: Throwable) {
        log.error("[{}] Failed to shutdown Tooling API server", projectPath, e)
      }
    }
    server = null
    toolingServerRunner?.release()
    toolingServerRunner = null
    _toolingApiClient?.client = null
    _toolingApiClient = null
    outputReaderJob?.cancel()
    outputReaderJob = null
    isToolingServerStarted = false
    _isBuildInProgress = false
  }

  // ---- IToolingApiClient ----

  override fun logMessage(params: LogMessageParams) {
    val logger = LoggerFactory.getLogger(params.tag)
    val message =
        if (params.throwable.isNullOrBlank()) params.message
        else "${params.message}\n${params.throwable}"
    when (params.level) {
      'D' -> logger.debug(message)
      'W' -> logger.warn(message)
      'E' -> logger.error(message)
      'I' -> logger.info(message)
      else -> logger.trace(message)
    }
  }

  override fun logOutput(line: String) {
    eventListener?.onOutput(line)
    buildOutput.append(line)
  }

  override fun prepareBuild(buildInfo: BuildInfo) {
    sink?.update(BuildNotificationState.IN_PROGRESS)
    eventListener?.prepareBuild(buildInfo)
  }

  override fun onBuildSuccessful(result: BuildResult) {
    sink?.update(BuildNotificationState.SUCCESS)
    eventListener?.onBuildSuccessful(result.tasks)
  }

  override fun onBuildFailed(result: BuildResult) {
    sink?.update(BuildNotificationState.FAILED)
    eventListener?.onBuildFailed(result.tasks)
  }

  override fun onProgressEvent(event: ProgressEvent) {
    eventListener?.onProgressEvent(event)
  }

  override fun getBuildArguments(): CompletableFuture<List<String>> {
    // 参数必须在这里生成，而不是留在 GradleBuildService：tooling server 的
    // `getBuildArguments` RPC 打到的是**连接自己的** `ForwardingToolingApiClient`
    // （见 getClient），Service 上那份同名方法永远不会被调用。
    //
    // P1 重构时这里只保留了 init script，漏掉了 aapt2 override——真机表现是
    // `AAPT2 aapt2-8.13.0-13719691-linux Daemon startup failed`：AGP 回退去
    // Maven 取 `aapt2:...:linux`（x86-64），arm64 设备上根本执行不了。
    val args = ArrayList<String>()

    // AAPT2：必须用设备上可执行的 arm64 二进制。优先随包带的 37.0.0，这台设备跑不了时
    // Aapt2Selector 会回退到 34.0.4（Environment.AAPT2，由 IDE 解压）。
    val aapt2 = Aapt2Selector.effective()
    if (aapt2.isFile) {
      args.add(
          "-P${com.tom.rv2ide.tooling.api.Aapt2Config.PROPERTY_AAPT2_FROM_MAVEN_OVERRIDE}=" +
              aapt2.absolutePath)
    }

    args.add(
        "-P${com.tom.rv2ide.tooling.api.LogSenderConfig.PROPERTY_LOGSENDER_ENABLED}=" +
            "${com.tom.rv2ide.preferences.internal.DevOpsPreferences.logsenderEnabled}")

    // init script 路径由本连接持有（而不是进程级 System.setProperty），
    // 这样多个连接并发构建时不会互相覆盖。
    //
    // **允许多份**：logwire 注入与镜像加速各一份，用途无关、互不影响
    // （早先共用一个字段，导致关掉 logwire 时镜像加速一起失效）。
    // 顺序无要求——四份脚本改的是不同东西（依赖注入 vs 仓库列表 vs 资源优化任务 vs 签名）。
    val initScripts =
        listOfNotNull(
            loggerInitScriptPath,
            mirrorInitScriptPath,
            compatInitScriptPath,
            signingInitScriptPath,
        )
    for (initScript in initScripts) {
      args.add("--init-script")
      args.add(initScript)
    }

    // 签名管理器：脚本每次都带，但只有这个工程该用签名时才传配置文件路径——工程单独指定的优先，
    // 没单独指定的跟随全局「当前签名」（见 SigningStore.buildArguments）。
    args.addAll(SigningStore.default().buildArguments(java.io.File(projectPath)))

    // 日志详细程度等构建偏好。原先由 Service 传给 launcher，搬家后同样要带过来。
    val prefs = com.tom.rv2ide.preferences.internal.BuildPreferences
    if (prefs.isStacktraceEnabled) args.add("--stacktrace")
    if (prefs.isInfoEnabled) args.add("--info")
    if (prefs.isDebugEnabled) args.add("--debug")
    if (prefs.isScanEnabled) args.add("--scan")
    if (prefs.isWarningModeAllEnabled) {
      args.add("--warning-mode")
      args.add("all")
    }
    if (prefs.isBuildCacheEnabled) args.add("--build-cache")
    if (prefs.isOfflineEnabled) args.add("--offline")
    return CompletableFuture.completedFuture(args)
  }

  fun setLoggerInitScriptPath(path: String?) {
    loggerInitScriptPath = path
  }

  /** 设置镜像加速的 init script 路径；null 表示不注入。 */
  fun setMirrorInitScriptPath(path: String?) {
    mirrorInitScriptPath = path
  }

  /** 设置构建兼容层的 init script 路径；null 表示不注入。 */
  fun setCompatInitScriptPath(path: String?) {
    compatInitScriptPath = path
  }

  /** 设置签名管理器的 init script 路径；null 表示不注入。 */
  fun setSigningInitScriptPath(path: String?) {
    signingInitScriptPath = path
  }

  override fun metadata(): CompletableFuture<ToolingServerMetadata> {
    checkServerStarted()
    return server!!.metadata()
  }

  override fun initializeProject(
      params: InitializeProjectParams
  ): CompletableFuture<InitializeResult> {
    checkServerStarted()
    Objects.requireNonNull(params)
    val project = CrossPlatformProject.resolve(java.io.File(projectPath))
    val effective = params.copy(
        directory = project.gradleRoot.absolutePath,
        gradleDistribution = if (project.kind == CrossPlatformProject.Kind.ANDROID)
            params.gradleDistribution else com.tom.rv2ide.tooling.api.messages.GradleDistributionParams.WRAPPER,
    )
    return performBuildTasks { server!!.initialize(effective) }
  }

  override fun executeTasks(vararg tasks: String): CompletableFuture<TaskExecutionResult> =
    executeTasks(tasks.toList(), emptyList())

  override fun executeTasks(
      tasks: List<String>,
      arguments: List<String>,
  ): CompletableFuture<TaskExecutionResult> {
    checkServerStarted()

    // 全局并发闸门：多个项目同时构建会起多套 JVM + Gradle daemon，
    // 4GB 内存的设备上必然被系统杀掉。拿不到许可时立即失败并如实说明，
    // 而不是排队——排队会让用户以为「点了没反应」。
    val registry = BuildConnectionRegistryHolder.get()
    val acquired = registry == null || registry.tryAcquireBuildPermit()
    if (!acquired) {
      recordRejectedBuildAttempt()
      return CompletableFuture.failedFuture(
          IllegalStateException("另一个项目的构建正在进行，请稍后重试。"))
    }

    val message = TaskExecutionMessage(tasks, arguments)
    val startedAt = System.currentTimeMillis()
    val future = try {
      performBuildTasks { server!!.executeTasks(message) }
    } catch (error: Throwable) {
      registry?.releaseBuildPermit()
      recordRejectedBuildAttempt()
      return CompletableFuture.failedFuture(error)
    }
    return future
        .whenComplete { result, error ->
          val successful = error == null && result != null && result.isSuccessful
          _lastBuildOutcome = BuildOutcome(successful, startedAt)
          // 许可必须无条件释放：构建失败、取消、超时都要还回去，
          // 否则一次失败就永久锁死后续所有构建。
          registry?.releaseBuildPermit()
        }
  }

  override fun cancelCurrentBuild(): CompletableFuture<BuildCancellationRequestResult> {
    checkServerStarted()
    return server!!.cancelCurrentBuild()
  }

  /**
   * 检查 wrapper 是否齐备；缺失时由宿主决定是否安装。
   *
   * <p>P1 只在编辑器连接上使用：wrapper 的检查与安装涉及全局 `ProjectManagerImpl`，
   * 后台连接不应触碰（见类注释的硬边界）。因此这里只做**只读**检查，路径来自
   * 构造参数而不是全局单例。
   */
  override fun checkGradleWrapperAvailability():
      CompletableFuture<com.tom.rv2ide.tooling.api.messages.result.GradleWrapperCheckResult> {
    val root = CrossPlatformProject.resolve(java.io.File(projectPath)).gradleRoot
    val complete =
        root.isDirectory &&
            java.io.File(root, "gradlew").exists() &&
            java.io.File(root, "gradle/wrapper/gradle-wrapper.jar").exists() &&
            java.io.File(root, "gradle/wrapper/gradle-wrapper.properties").exists()
    return CompletableFuture.completedFuture(
        com.tom.rv2ide.tooling.api.messages.result.GradleWrapperCheckResult(complete))
  }

  // ---- 内部 ----

  private fun <T> performBuildTasks(dispatch: () -> CompletableFuture<T>): CompletableFuture<T> {
    // 先占用本连接再发 RPC，不能先发请求、随后才异步检查 busy，也不能吞掉异常。
    onPrepareBuildRequest()
    val future = CompletableFuture.supplyAsync { dispatch() }.thenCompose { it }
    return future.whenComplete { _, error ->
      _isBuildInProgress = false
      if (error != null) {
        logOutput("构建未完成：${error.cause?.message ?: error.message}")
        onBuildFailed(BuildResult(emptyList()))
      }
    }
  }

  @Synchronized
  private fun onPrepareBuildRequest() {
    checkServerStarted()
    if (_isBuildInProgress) {
      throw BuildInProgressException()
    }
    buildOutput.clear()
    _lastBuildOutcome = null
    _isBuildInProgress = true
  }

  private fun checkServerStarted() {
    if (!isToolingServerStarted()) {
      throw com.tom.rv2ide.services.ToolingServerNotStartedException()
    }
  }

  private fun startServerOutputReader(input: InputStream) {
    if (outputReaderJob?.isActive == true) {
      return
    }
    outputReaderJob =
        connectionScope.launch {
          val reader = input.bufferedReader()
          try {
            reader.forEachLine { line ->
              LoggerFactory.getLogger("ToolingApiErrorStream").error(line)
            }
          } catch (e: Throwable) {
            if (e !is CancellationException) {
              log.error("[{}] Failed to read tooling server output", projectPath, e)
            }
          }
        }
  }
}
