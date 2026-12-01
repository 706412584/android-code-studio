/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */
package com.tom.rv2ide.services.builder

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Intent
import android.os.IBinder
import androidx.core.app.NotificationManagerCompat
import com.blankj.utilcode.util.ResourceUtils
import com.blankj.utilcode.util.ZipUtils
import com.termux.shared.termux.shell.command.environment.TermuxShellEnvironment
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.R.*
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.managers.ToolsManager
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.preferences.internal.DevOpsPreferences
import com.tom.rv2ide.projects.builder.BuildOutcome
import com.tom.rv2ide.projects.builder.BuildOutputBuffer
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.projects.internal.ProjectManagerImpl
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.services.builder.ToolingServerRunner.OnServerStartListener
import com.tom.rv2ide.services.cleanupOnTaskRemoved
import com.tom.rv2ide.tasks.runOnUiThread
import com.tom.rv2ide.tooling.api.Aapt2Config
import com.tom.rv2ide.tooling.api.IToolingApiClient
import com.tom.rv2ide.tooling.api.messages.InitializeProjectParams
import com.tom.rv2ide.tooling.api.messages.LogMessageParams
import com.tom.rv2ide.tooling.api.messages.result.BuildCancellationRequestResult
import com.tom.rv2ide.tooling.api.messages.result.BuildInfo
import com.tom.rv2ide.tooling.api.messages.result.BuildResult
import com.tom.rv2ide.tooling.api.messages.result.GradleWrapperCheckResult
import com.tom.rv2ide.tooling.api.messages.result.InitializeResult
import com.tom.rv2ide.tooling.api.messages.result.TaskExecutionResult
import com.tom.rv2ide.tooling.api.models.ToolingServerMetadata
import com.tom.rv2ide.tooling.events.ProgressEvent
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.io.IOException
import java.util.concurrent.CompletableFuture
import org.slf4j.LoggerFactory

/**
 * A foreground service that handles interaction with the Gradle Tooling API.
 *
 * <p><b>职责边界（P1 起）</b>：本类是**宿主壳**——负责前台通知、Lookup 注册、以及
 * 把编辑器项目的路径交给 [ToolingConnection]。真正的 tooling 进程管理、构建状态与
 * 输出缓冲都在连接里，这样同一个连接类可以被注册表复用于后台项目（见
 * `multiproject-build-plan.md`）。
 *
 * <p>Service 在同进程内恒为单例，因此「每项目一个 Service」不可行；可行的是
 * 「每项目一个连接」，本类只承载编辑器那一个。
 *
 * @author Akash Yadav
 */
class GradleBuildService :
    Service(), BuildService, IToolingApiClient, ToolingServerRunner.Observer {

  private var mBinder: GradleServiceBinder? = null

  /**
   * 编辑器项目对应的连接。
   *
   * <p>惰性创建：`onCreate` 时项目可能尚未打开（`ProjectManagerImpl.projectDirPath`
   * 为空）。连接按首次使用时的路径创建；路径变化时重建（用户切换项目）。
   */
  private var connection: ToolingConnection? = null
  private var connectionProjectPath: String = ""

  private var notificationManager: NotificationManager? = null

  /** 前台通知的接收方；把连接的状态变化映射成通知文案。 */
  private val notificationSink =
      object : BuildNotificationSink {
        override fun update(state: BuildNotificationState) {
          val message =
              when (state) {
                BuildNotificationState.IDLE -> getString(R.string.build_status_idle)
                BuildNotificationState.IN_PROGRESS -> getString(R.string.build_status_in_progress)
                BuildNotificationState.SUCCESS -> getString(R.string.build_status_sucess)
                BuildNotificationState.FAILED -> getString(R.string.build_status_failed)
              }
          updateNotification(message, state == BuildNotificationState.IN_PROGRESS)
        }

        override fun onServerExited() {
          stopForeground(STOP_FOREGROUND_REMOVE)
        }
      }

  companion object {
    private val log = LoggerFactory.getLogger(GradleBuildService::class.java)
    private val NOTIFICATION_ID = R.string.app_name
    private const val COMPAT_INIT_SCRIPT = "acs-compat/acs-compat.init.gradle"
    private const val SIGNING_INIT_SCRIPT = "acs-signing/acs-signing.init.gradle"
  }

  // ---- BuildService 委托 ----

  override val isBuildInProgress: Boolean
    get() = connection?.isBuildInProgress == true

  override val buildOutput: BuildOutputBuffer
    get() = requireConnection().buildOutput

  override val lastBuildOutcome: BuildOutcome?
    get() = connection?.lastBuildOutcome

  override fun recordRejectedBuildAttempt() {
    connection?.recordRejectedBuildAttempt()
  }

  override fun isToolingServerStarted(): Boolean = connection?.isToolingServerStarted() == true

  // ---- IToolingApiClient 委托 ----

  override fun logMessage(params: LogMessageParams) {
    connection?.logMessage(params)
  }

  override fun logOutput(line: String) {
    connection?.logOutput(line)
  }

  override fun prepareBuild(buildInfo: BuildInfo) {
    connection?.prepareBuild(buildInfo)
  }

  override fun onBuildSuccessful(result: BuildResult) {
    connection?.onBuildSuccessful(result)
  }

  override fun onBuildFailed(result: BuildResult) {
    connection?.onBuildFailed(result)
  }

  override fun onProgressEvent(event: ProgressEvent) {
    connection?.onProgressEvent(event)
  }

  override fun getBuildArguments(): CompletableFuture<List<String>> {
    // 原实现的两项参数（AAPT2 override、logsender 开关）保持不变；
    // init script 由连接持有路径，避免并发连接互相覆盖进程级属性。
    val extraArgs = ArrayList<String>()
    extraArgs.add("-Pandroid.aapt2FromMavenOverride=" + Aapt2Selector.effective().absolutePath)
    extraArgs.add("${com.tom.rv2ide.tooling.api.LogSenderConfig.PROPERTY_LOGSENDER_ENABLED}=" +
        "${DevOpsPreferences.logsenderEnabled}")

    // logwire 与镜像加速两份 init script 一起设置（见 syncInitScripts）。
    connection?.let { syncInitScripts(it) }

    if (BuildPreferences.isStacktraceEnabled) extraArgs.add("--stacktrace")
    if (BuildPreferences.isInfoEnabled) extraArgs.add("--info")
    if (BuildPreferences.isDebugEnabled) extraArgs.add("--debug")
    if (BuildPreferences.isScanEnabled) extraArgs.add("--scan")
    if (BuildPreferences.isWarningModeAllEnabled) {
      extraArgs.add("--warning-mode")
      extraArgs.add("all")
    }
    if (BuildPreferences.isBuildCacheEnabled) extraArgs.add("--build-cache")
    if (BuildPreferences.isOfflineEnabled) extraArgs.add("--offline")
    return CompletableFuture.completedFuture(extraArgs)
  }

  override fun checkGradleWrapperAvailability(): CompletableFuture<GradleWrapperCheckResult> {
    return if (isGradleWrapperAvailable)
        CompletableFuture.completedFuture(GradleWrapperCheckResult(true))
    else installWrapper()
  }

  override fun metadata(): CompletableFuture<ToolingServerMetadata> = requireConnection().metadata()

  override fun initializeProject(
      params: InitializeProjectParams
  ): CompletableFuture<InitializeResult> {
    val conn = requireConnection()
    // initializeProject 会跑一次同步构建，同样需要 init script。
    syncInitScripts(conn)
    return conn.initializeProject(params)
  }

  override fun executeTasks(vararg tasks: String): CompletableFuture<TaskExecutionResult> =
    executeTasks(tasks.toList(), emptyList())

  override fun executeTasks(
      tasks: List<String>,
      arguments: List<String>,
  ): CompletableFuture<TaskExecutionResult> {
    val conn = requireConnection()
    // init script 路径原先只在 `getBuildArguments()` 里设置——而那个方法在 Service 上
    // 永远不会被调用（RPC 打到连接自己的 client），于是编辑器内构建从未带上
    // `--init-script`，logwire_read 静默失效。这里在每次构建前同步一次，
    // 顺带覆盖「构建前才打开 logsender」的情况。
    syncInitScripts(conn)
    return conn.executeTasks(tasks, arguments)
  }

  /**
   * 每次构建前同步四份 init script：logwire 注入 + Maven 镜像加速 + 构建兼容层 + 签名管理器。
   *
   * <p>四者用途无关、互不影响，因此**在同一个入口设置但各自独立**——
   * 早先共用一个路径字段，导致「关掉 logwire → 镜像加速也失效」。
   *
   * <p>不缓存路径：logwire 脚本里嵌入了 logger-runtime.aar 的绝对路径，且
   * `createLoggerInitScript()` 顺带负责在 AAR 缺失时重新解压；缓存路径会让
   * 「AAR 被清理后脚本仍指向不存在的文件」静默失效。脚本本身只有几百字节，
   * 重复写入的代价可以忽略。
   */
  private fun syncInitScripts(conn: ToolingConnection) {
    // ---- logwire（依赖 logwire 开关）----
    if (!DevOpsPreferences.logsenderEnabled) {
      conn.setLoggerInitScriptPath(null)
    } else {
      try {
        conn.setLoggerInitScriptPath(createLoggerInitScript().absolutePath)
      } catch (e: Exception) {
        log.warn("Failed to create logger init script", e)
        conn.setLoggerInitScriptPath(null)
      }
    }

    // ---- Maven 镜像加速（与 logwire 无关）----
    conn.setMirrorInitScriptPath(createMirrorInitScript()?.absolutePath)

    // ---- 构建兼容层与签名管理器（脚本始终注入；是否真的带签名由连接按「当前签名」决定）----
    conn.setCompatInitScriptPath(releaseInitScript(COMPAT_INIT_SCRIPT)?.absolutePath)
    conn.setSigningInitScriptPath(releaseInitScript(SIGNING_INIT_SCRIPT)?.absolutePath)
  }

  /**
   * 把一份随 APK 发布的静态 init script 释放到 [Environment.TMP_DIR]（文件名沿用资产文件名）。
   *
   * <p>返回 null 表示读取失败——调用方据此不注入，构建退回到没有这份脚本的行为。
   * 内容没变时不重写文件，免得每次构建都动它的修改时间。
   */
  private fun releaseInitScript(assetPath: String): File? {
    return try {
      val content = assets.open(assetPath).use { it.readBytes() }
      val file = File(Environment.TMP_DIR, assetPath.substringAfterLast('/'))
      if (!file.exists() || !file.readBytes().contentEquals(content)) {
        file.writeBytes(content)
      }
      file
    } catch (e: Exception) {
      log.warn("Failed to write init script {}", assetPath, e)
      null
    }
  }

  /**
   * 生成 Maven 镜像加速的 init script。
   *
   * <p>返回 null 表示没有可用镜像（如候选表为空）——调用方据此不注入，
   * 而不是注入一个空脚本（那会让 Gradle 多解析一个无意义的文件）。
   */
  private fun createMirrorInitScript(): File? {
    val content = com.tom.rv2ide.templates.GradleMirror.buildMavenInitScript()
    if (content.isBlank()) return null
    return try {
      val file = File(Environment.TMP_DIR, "acs-mirror-init.gradle")
      file.writeText(content)
      file
    } catch (e: Exception) {
      log.warn("Failed to write mirror init script", e)
      null
    }
  }

  override fun cancelCurrentBuild(): CompletableFuture<BuildCancellationRequestResult> =
      requireConnection().cancelCurrentBuild()

  // ---- ToolingServerRunner.Observer 委托 ----
  //
  // 注意：Service 本身已不再直接充当 Observer（ToolingConnection 才是），这里保留实现
  // 只是接口要求。项目代理的发布在 ToolingConnection.onListenerStarted 里完成——
  // 之前留在这里的注册代码是死代码，导致 setupProject 拿到 null 并抛 NPE。

  override fun onListenerStarted(
      server: com.tom.rv2ide.tooling.api.IToolingApiServer,
      projectProxy: com.tom.rv2ide.tooling.api.IProject,
      errorStream: java.io.InputStream,
  ) {
    connection?.onListenerStarted(server, projectProxy, errorStream)
  }

  override fun onServerExited(exitCode: Int) {
    connection?.onServerExited(exitCode)
  }

  override fun getClient(): IToolingApiClient {
    // 必须返回**本 Service**（而不是连接的 client）：ToolingServerRunner 用它做
    // LSP 回调入口，回调会经过本类的委托再落到连接。
    return this
  }

  // ---- 生命周期 ----

  override fun onCreate() {
    notificationManager = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
    showNotification(getString(R.string.build_status_idle), false)
    Lookup.getDefault().update(BuildService.KEY_BUILD_SERVICE, this)
  }

  override fun onStartCommand(intent: Intent, flags: Int, startId: Int): Int {
    // No point in restarting the service if it really gets killed.
    return START_NOT_STICKY
  }

  override fun onDestroy() {
    mBinder?.release()
    mBinder = null

    log.info("Service is being destroyed. Dismissing the shown notification...")
    notificationManager!!.cancel(NOTIFICATION_ID)

    val lookup = Lookup.getDefault()
    lookup.unregister(BuildService.KEY_BUILD_SERVICE)
    lookup.unregister(BuildService.KEY_PROJECT_PROXY)

    if (connectionProjectPath.isNotEmpty()) {
      BuildConnectionRegistryHolder.get()?.remove(connectionProjectPath)
    }
    connection?.close()
    connection = null
  }

  /**
   * 用户从最近任务划掉 ACS：摘掉构建的前台通知并清空本应用所有通知。
   *
   * <p>本服务是 `BIND_AUTO_CREATE` 的绑定服务，正常路径下 Activity 销毁即解绑；
   * 但后台构建的连接由应用级对象持有，进程可能带着通知继续存活——所以划掉任务时
   * 主动收尾一次，避免通知栏留下一条不会自己消失的构建通知。
   */
  override fun onTaskRemoved(rootIntent: Intent?) {
    cleanupOnTaskRemoved()
    super.onTaskRemoved(rootIntent)
  }

  override fun onBind(intent: Intent): IBinder? {
    if (mBinder == null) {
      mBinder = GradleServiceBinder(this)
    }
    return mBinder
  }

  // ---- 后台连接 ----

  /**
   * 为一个后台项目新建独立连接（不触碰编辑器项目）。
   *
   * <p>连接不写 Lookup、不设事件监听器——那些是编辑器单槽位，后台连接写进去会
   * 让 UI 构建面板显示错误项目的进度。
   */
  internal fun createBackgroundConnection(projectPath: String): ToolingConnection? {
    val path = projectPath.trim()
    if (path.isEmpty()) {
      return null
    }
    val registry = BuildConnectionRegistryHolder.get() ?: return null
    (registry.find(path) as? ToolingConnection)?.let {
      return it
    }
    val conn =
        ToolingConnection(
            path,
            // 后台连接不显示前台通知：多个项目同时构建时通知会互相覆盖。
            sink = null,
            clientFactory = { this },
        )
    // 后台连接同样要带两份 init script（logwire + 镜像加速）。
    syncInitScripts(conn)
    registry.register(path, conn, BuildConnectionRegistry.Owner.BACKGROUND)
    return conn
  }

  // ---- 连接管理 ----

  /**
   * 取当前编辑器项目的连接；项目路径变化时重建。
   *
   * <p>路径来自 `ProjectManagerImpl`（编辑器单例）——**只有这里**可以读它。
   * 后台连接由注册表创建并显式传入路径，不经过本方法。
   */
  private fun requireConnection(): ToolingConnection {
    val projectDir = currentProjectPath()
    val existing = connection
    if (existing != null && existing.projectPath == projectDir) {
      return existing
    }

    val registry = BuildConnectionRegistryHolder.get()

    // 切回一个此前打开过的项目时，注册表里可能还留着它的连接（server 已 initialize）。
    // 必须复用它：新建连接对应的 tooling server 从未做过 Gradle 同步，下一次
    // executeTasks 会返回 PROJECT_NOT_INITIALIZED —— 真机表现是「切回标签后点构建，
    // 状态变成『初始化项目』且构建不执行」。
    if (projectDir.isNotEmpty()) {
      val reused = registry?.find(projectDir) as? ToolingConnection
      if (reused != null && reused.isToolingServerStarted()) {
        // 切走的那个连接不关闭，降级为后台：它仍持有存活的 tooling 进程，
        // 切回来时还能复用。关闭它意味着每次切标签都要重跑一次完整 Gradle 同步。
        existing?.let { previous ->
          if (previous !== reused) {
            registry.demoteToBackground(previous.projectPath)
          }
        }
        reused.setEventListener(pendingEventListener)
        syncInitScripts(reused)
        reused.republishProjectProxy()
        connection = reused
        connectionProjectPath = projectDir
        registry.promoteToEditor(projectDir)
        // 后台连接按 TTL/数量回收：每多留一个就多一个 tooling JVM，手机上不能无限留。
        registry.evictIdle(
            isBusy = { it.isBuildInProgress },
            close = { (it as? ToolingConnection)?.close() },
        )
        return reused
      }
    }

    // 没有可复用的连接。切走的旧连接**不关闭**：它仍持有存活的 tooling 进程，
    // 关闭意味着切回来时新连接的 server 从未 initialize，构建会返回
    // PROJECT_NOT_INITIALIZED（真机实测）。降级为后台，由注册表按 TTL/数量回收。
    existing?.let { previous ->
      if (registry != null && previous.isToolingServerStarted()) {
        registry.demoteToBackground(previous.projectPath)
      } else {
        previous.close()
        registry?.remove(previous.projectPath)
      }
    }
    val fresh =
        ToolingConnection(
            projectDir,
            notificationSink,
            { this },
            // 编辑器连接负责发布项目代理：IProjectManager.setupProject() 的默认参数依赖它。
            publishProjectProxy = true,
        )
    // 连接新建时补上此前登记的监听器（见 setEventListener）。
    fresh.setEventListener(pendingEventListener)
    // 首次连接就要带上 init script：initializeProject 本身也会跑一次同步构建，
    // 只靠 executeTasks 前同步会漏掉那一次。
    syncInitScripts(fresh)
    connection = fresh
    connectionProjectPath = projectDir
    // 登记进注册表：工具层按会话 cwd 查找连接时能命中编辑器项目。
    // 只有编辑器连接写注册表；后台连接（P3）由注册表自己创建并登记。
    if (projectDir.isNotEmpty()) {
      BuildConnectionRegistryHolder.get()
          ?.register(projectDir, fresh, BuildConnectionRegistry.Owner.EDITOR)
    }
    // 降级下来的旧连接按 TTL/数量回收：每多留一个就多一个 tooling JVM。
    registry?.evictIdle(
        isBusy = { it.isBuildInProgress },
        close = { (it as? ToolingConnection)?.close() },
    )
    return fresh
  }

  private fun currentProjectPath(): String {
    return try {
      ProjectManagerImpl.getInstance().projectDirPath ?: ""
    } catch (e: Exception) {
      log.warn("Unable to resolve project directory", e)
      ""
    }
  }

  // ---- 通知 ----

  private fun showNotification(
      message: String,
      @Suppress("SameParameterValue") isProgress: Boolean,
  ) {
    log.info("Showing notification to user...")
    createNotificationChannels()
    startForeground(NOTIFICATION_ID, buildNotification(message, isProgress))
  }

  private fun createNotificationChannels() {
    val buildNotificationChannel =
        NotificationChannel(
            BaseApplication.NOTIFICATION_GRADLE_BUILD_SERVICE,
            getString(string.title_gradle_service_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
    NotificationManagerCompat.from(this).createNotificationChannel(buildNotificationChannel)
  }

  private fun buildNotification(message: String, isProgress: Boolean): Notification {
    val ticker = getString(R.string.title_gradle_service_notification_ticker)
    val title = getString(R.string.title_gradle_service_notification)
    val launch = packageManager.getLaunchIntentForPackage(BuildConfig.APPLICATION_ID)
    val intent = PendingIntent.getActivity(this, 0, launch, PendingIntent.FLAG_UPDATE_CURRENT)
    val builder =
        Notification.Builder(this, BaseApplication.NOTIFICATION_GRADLE_BUILD_SERVICE)
            .setSmallIcon(R.drawable.ic_launcher_notification)
            .setTicker(ticker)
            .setWhen(System.currentTimeMillis())
            .setContentTitle(title)
            .setContentText(message)
            .setContentIntent(intent)

    if (isProgress) {
      builder.setProgress(100, 0, true)
    }
    return builder.build()
  }

  private fun updateNotification(message: String, isProgress: Boolean) {
    runOnUiThread { doUpdateNotification(message, isProgress) }
  }

  private fun doUpdateNotification(message: String, isProgress: Boolean) {
    (getSystemService(NOTIFICATION_SERVICE) as NotificationManager).notify(
        NOTIFICATION_ID,
        buildNotification(message, isProgress),
    )
  }

  // ---- wrapper ----

  /** Creates a Gradle init script that injects the logger plugin into user projects. */
  private fun createLoggerInitScript(): File {
    val initScript = File(Environment.TMP_DIR, "ide-logger-init.gradle")
    initScript.writeText(
        """
          allprojects {
              afterEvaluate {
                  if (plugins.hasPlugin('com.android.application') ||
                      plugins.hasPlugin('com.android.library')) {

                      android {
                          compileOptions {
                              coreLibraryDesugaringEnabled = true
                          }
                      }

                      dependencies {
                          implementation files('${getLoggerRuntimeAar().absolutePath}')
                          // 本地 AAR 不带传递依赖；纯 Java 项目需补运行库，Kotlin 项目由插件管理版本。
                          if (!project.plugins.hasPlugin('org.jetbrains.kotlin.android') &&
                              !project.plugins.hasPlugin('org.jetbrains.kotlin.multiplatform') &&
                              !project.plugins.hasPlugin('com.android.built-in-kotlin')) {
                              runtimeOnly 'org.jetbrains.kotlin:kotlin-stdlib:2.1.0'
                          }
                          coreLibraryDesugaring 'com.android.tools:desugar_jdk_libs:2.0.4'
                      }
                  }
              }
          }
      """
            .trimIndent()
    )
    return initScript
  }

  private fun getLoggerPluginDir(): File {
    val dir = File(Environment.HOME, "plugins/logger")
    if (!dir.exists()) {
      dir.mkdirs()
    }
    return dir
  }

  private fun getLoggerRuntimeAar(): File {
    val aar = File(getLoggerPluginDir(), "logger-runtime.aar")
    if (!aar.exists()) {
      if (
          !ResourceUtils.copyFileFromAssets(
              ToolsManager.getCommonAsset("logger-runtime.aar"),
              aar.absolutePath,
          )
      ) {
        log.error("Failed to extract logger-runtime.aar from assets")
      }
    }
    return aar
  }

  private val isGradleWrapperAvailable: Boolean
    get() {
      val projectManager = ProjectManagerImpl.getInstance()
      val projectDir = projectManager.projectDirPath
      if (projectDir.isNullOrEmpty()) {
        return false
      }
      val projectRoot = projectManager.projectDir ?: return false
      if (!projectRoot.exists()) {
        return false
      }
      val gradlew = File(projectRoot, "gradlew")
      val gradleWrapperJar = File(projectRoot, "gradle/wrapper/gradle-wrapper.jar")
      val gradleWrapperProps = File(projectRoot, "gradle/wrapper/gradle-wrapper.properties")
      return gradlew.exists() && gradleWrapperJar.exists() && gradleWrapperProps.exists()
    }

  private fun installWrapper(): CompletableFuture<GradleWrapperCheckResult> {
    eventListenerForWrapper()?.also { eventListener ->
      eventListener.onOutput("-------------------- NOTE --------------------")
      eventListener.onOutput(getString(R.string.msg_installing_gradlew))
      eventListener.onOutput("----------------------------------------------")
    }
    return CompletableFuture.supplyAsync { doInstallWrapper() }
  }

  private fun eventListenerForWrapper(): EventListener? = wrapperListener

  /** 供 installWrapper 输出提示；由 setEventListener 同步。 */
  @Volatile private var wrapperListener: EventListener? = null

  private fun doInstallWrapper(): GradleWrapperCheckResult {
    val extracted = File(Environment.TMP_DIR, "gradle-wrapper.zip")
    if (
        !ResourceUtils.copyFileFromAssets(
            ToolsManager.getCommonAsset("gradle-wrapper.zip"),
            extracted.absolutePath,
        )
    ) {
      log.error("Unable to extract gradle-plugin.zip from IDE resources.")
      return GradleWrapperCheckResult(false)
    }
    try {
      val projectDir = ProjectManagerImpl.getInstance().projectDir
      val files = ZipUtils.unzipFile(extracted, projectDir)
      if (files != null && files.isNotEmpty()) {
        return GradleWrapperCheckResult(true)
      }
    } catch (e: IOException) {
      log.error("An error occurred while extracting Gradle wrapper", e)
    }
    return GradleWrapperCheckResult(false)
  }

  // ---- 编辑器侧入口（供 ProjectHandlerActivity 使用） ----

  internal fun setServerListener(listener: OnServerStartListener?) {
    requireConnection().setServerListener(listener)
  }

  internal fun startToolingServer(listener: OnServerStartListener?) {
    startToolingServerFor(requireConnection(), listener)
  }

  /**
   * 确保**当前项目**的 tooling server 已启动。
   *
   * <p>多标签页切换项目后，`requireConnection()` 会为新路径新建连接，而新连接的 server
   * 尚未启动。调用方若直接 `initializeProject()` 会抛
   * `ToolingServerNotStartedException`（真机上是崩溃）。本方法先解析当前项目的连接，
   * 未启动时拉起并在启动完成后回调。
   *
   * @param onStarted server 已可用时调用；**可能同步调用**，调用方需处理重入。
   * @return true 表示 server 已就绪（[onStarted] 已同步执行）；false 表示正在启动，
   *   启动完成后会回调。
   */
  internal fun ensureToolingServerStarted(onStarted: (() -> Unit)?): Boolean {
    val conn = requireConnection()
    if (conn.isToolingServerStarted()) {
      conn.republishProjectProxy()
      onStarted?.invoke()
      return true
    }

    startToolingServerFor(conn) { onStarted?.invoke() }
    return false
  }

  private fun startToolingServerFor(conn: ToolingConnection, listener: OnServerStartListener?) {
    val envs = TermuxShellEnvironment().getEnvironment(this, false)
    val aapt2 = Aapt2Selector.effective()
    if (aapt2.isFile) {
      envs[Aapt2Config.ENV_AAPT2_OVERRIDE] = aapt2.absolutePath
    } else {
      log.warn(
          "AAPT2 not yet extracted at {}; skipping the override fallback. " +
              "The RPC path still supplies it when it succeeds.",
          aapt2,
      )
    }
    conn.startToolingServer(envs, listener)

    // server 已在运行（`startToolingServer` 不会重复触发 onListenerStarted）时，
    // 把缓存的代理补回 Lookup——它可能已被上一个编辑器 Activity 的 unregisterAll() 清掉。
    conn.republishProjectProxy()
  }

  fun setEventListener(eventListener: EventListener?): GradleBuildService {
    wrapperListener = eventListener
    // 连接可能尚未创建（首次构建前）。此时只记下来，在 requireConnection()
    // 新建连接时补上——否则第一次构建的进度不会流向构建面板。
    pendingEventListener = wrap(eventListener)
    connection?.setEventListener(pendingEventListener)
    return this
  }

  /** 尚未有连接时暂存的事件监听器（已包装）。 */
  @Volatile private var pendingEventListener: EventListener? = null

  private fun wrap(listener: EventListener?): EventListener? {
    return if (listener == null) {
      null
    } else
        object : EventListener {
          override fun prepareBuild(buildInfo: BuildInfo) {
            runOnUiThread { listener.prepareBuild(buildInfo) }
          }

          override fun onBuildSuccessful(tasks: List<String?>) {
            runOnUiThread { listener.onBuildSuccessful(tasks) }
          }

          override fun onProgressEvent(event: ProgressEvent) {
            runOnUiThread { listener.onProgressEvent(event) }
          }

          override fun onBuildFailed(tasks: List<String?>) {
            runOnUiThread { listener.onBuildFailed(tasks) }
          }

          override fun onOutput(line: String?) {
            runOnUiThread { listener.onOutput(line) }
          }
        }
  }

  /** Handles events received from a Gradle build. */
  interface EventListener {

    fun prepareBuild(buildInfo: BuildInfo)

    fun onBuildSuccessful(tasks: List<String?>)

    fun onProgressEvent(event: ProgressEvent)

    fun onBuildFailed(tasks: List<String?>)

    fun onOutput(line: String?)
  }
}
