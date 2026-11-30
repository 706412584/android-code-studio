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
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.services

import android.annotation.SuppressLint
import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.content.res.Configuration
import android.graphics.PixelFormat
import android.os.Build
import android.os.IBinder
import android.os.Looper
import android.provider.Settings
import android.view.ActionMode
import android.view.Gravity
import android.view.KeyEvent
import android.view.Menu
import android.view.MenuItem
import android.view.MotionEvent
import android.view.View
import android.view.ViewConfiguration
import android.view.WindowManager
import android.view.inputmethod.InputMethodManager
import android.widget.FrameLayout
import androidx.core.app.NotificationManagerCompat
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.LifecycleCoroutineScope
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.LifecycleRegistry
import androidx.lifecycle.coroutineScope
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.agent.AssistantOrchestratorProvider
import com.tom.rv2ide.artificial.agent.FloatingAssistantView
import com.tom.rv2ide.artificial.agent.host.OverlayHost
import com.tom.rv2ide.artificial.agent.host.deliverAttachmentResult
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.resources.R as ResourcesR
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicInteger

/**
 * 应用外系统悬浮助手的前台服务。
 *
 * <p><b>与「窗口内悬浮」（[FloatingAssistantView] 挂在 Activity 的 container 上）的区别</b>：
 * 本服务通过 `WindowManager` 把一个 `TYPE_APPLICATION_OVERLAY` 窗口挂到**系统窗口层**，
 * 因此退出 ACS、切到其它应用后它仍在屏幕上。代价是窗口没有 Activity 的 token：
 * 弹窗、输入法、跳转 Activity、附件选择都不能沿用 Activity 里的那套做法，必须逐项适配
 * （见 [OverlayHost] 及其弹窗 / 附件实现）。
 *
 * <p><b>生命周期</b>：`startForeground` 在 `onStartCommand` 里**最先**调用——
 * targetSdk=28 上虽然前台服务限制较宽，但一旦系统在 5 秒内看不到 `startForeground`，
 * 仍可能因 ANR/杀进程把悬浮窗连同服务一起收走。`START_STICKY` 让系统在资源紧张时
 * 重启服务；重启后 [onStartCommand] 收到的是 null intent，此时按「重新显示」处理。
 *
 * <p><b>视图摘除必须自己做</b>：`FloatingAssistantView.dispose()` 只取消进行中的运行
 * （见其实现），**不会**把视图从 WindowManager 摘下来。若在 [onDestroy] 里只调
 * `dispose()`，窗口会泄漏并继续显示在一个已死的服务上——点击它时回调无处可去，
 * 表现为「悬浮窗还在但点了没反应」。因此这里显式 `removeView`。
 */
class AssistantOverlayService :
    Service(),
    LifecycleOwner,
    androidx.savedstate.SavedStateRegistryOwner,
    androidx.activity.OnBackPressedDispatcherOwner {

  private val savedStateRegistryController =
      androidx.savedstate.SavedStateRegistryController.create(this)

  override val savedStateRegistry: androidx.savedstate.SavedStateRegistry
    get() = savedStateRegistryController.savedStateRegistry

  /**
   * Compose 的 [androidx.activity.compose.BackHandler]（会话抽屉的多选返回，见
   * ChatDrawerContent）通过 LocalOnBackPressedDispatcherOwner 取 dispatcher——
   * Activity 宿主自动有它，Service 宿主没有，不提供就崩：
   * IllegalStateException "No OnBackPressedDispatcherOwner was provided via
   * LocalOnBackPressedDispatcherOwner"（实测第三层：前两层 Lifecycle/SavedState
   * 修掉后暴露）。悬浮窗没有 Activity 语义，dispatcher 的 fallback Runnable
   * 永远不该触发（BackHandler enabled 才会吃返回键）；真没人处理时交回系统默认。
   */
  private val backPressedDispatcher = androidx.activity.OnBackPressedDispatcher { }

  override val onBackPressedDispatcher: androidx.activity.OnBackPressedDispatcher
    get() = backPressedDispatcher

  private lateinit var windowManager: WindowManager

  /** 悬浮窗根容器；null 表示当前未显示。 */
  private var rootView: OverlayActionModeLayout? = null

  /** 助手视图；null 表示未创建。 */
  private var assistant: FloatingAssistantView? = null

  /** 窗口参数；保留引用以便输入法出现/消失时切换高度与焦点 flag。 */
  private var layoutParams: WindowManager.LayoutParams? = null

  /** 让位只改变提交给系统的窗口参数，不触碰助手视图或真实布局状态。 */
  private var uiSuppressed = false

  private fun updateOverlayLayout(container: View) {
    val params = layoutParams ?: return
    if (uiSuppressed) {
      val suppressed = WindowManager.LayoutParams().apply {
        copyFrom(params)
        alpha = 0f
        flags = flags or
            WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
            WindowManager.LayoutParams.FLAG_NOT_TOUCHABLE
      }
      windowManager.updateViewLayout(container, suppressed)
    } else {
      windowManager.updateViewLayout(container, params)
    }
  }

  private fun suppressForUi() {
    if (uiSuppressed || rootView == null) return
    uiSuppressed = true
    val root = checkNotNull(rootView)
    root.finishSelectionMode()
    root.visibility = View.INVISIBLE
    try {
      updateOverlayLayout(root)
    } catch (_: IllegalArgumentException) {
      // 窗口已被系统移除，等待服务收尾。
    }
  }

  private fun restoreAfterUiSuppression() {
    if (!uiSuppressed || !isOverlayEnabled(this)) return
    val root = rootView ?: return
    val params = layoutParams ?: return
    if (overlayExpanded) {
      params.width = WindowManager.LayoutParams.MATCH_PARENT
      params.height = expandedHeightPx()
      val position = clampExpandedOffset(expandedOffsetX, expandedOffsetY)
      expandedOffsetX = position[0]
      expandedOffsetY = position[1]
      params.gravity = Gravity.TOP or Gravity.START
      params.x = expandedOffsetX
      params.y = expandedOffsetY
    } else if (params.gravity == (Gravity.START or Gravity.TOP)) {
      val position = clampToScreen(root, collapsedX, collapsedY)
      collapsedX = position[0]
      collapsedY = position[1]
      params.x = collapsedX
      params.y = collapsedY
    }
    uiSuppressed = false
    root.visibility = View.VISIBLE
    try {
      updateOverlayLayout(root)
      normalizeOverlayGravity(root)
    } catch (_: IllegalArgumentException) {
      uiSuppressed = true
      root.visibility = View.INVISIBLE
      // 窗口已被系统移除，等待服务收尾。
    }
  }

  /**
   * 拖动句柄（收起态的 FAB）。
   *
   * <p>保留引用只为在摘窗时把触摸监听清掉（[detachOverlay]）：视图从 WindowManager 移除后，
   * 监听闭包仍被 View 持有，不主动置 null 会把它连同 Service 引用一起留住，直到 GC 才发现
   * 无法回收。规模很小，但清掉是零成本的正确做法。
   */
  private var dragHandle: View? = null

  /**
   * 收起态窗口落点（屏幕绝对坐标）。
   *
   * <p>展开态窗口是 `match_parent`、必须归零铺满，收起时再回到这里——否则用户把 FAB 拖到
   * 屏幕中部后打开面板，偏移会让全屏面板整体位移、右边/下边被推出屏幕（见
   * [installOverlaySizeHandling]）。
   */
  private var collapsedX = 0
  private var collapsedY = 0

  /** 当前窗口是否处于展开（面板全屏）态。用于避免尺寸监听重复应用坐标。 */
  private var overlayExpanded = false

  /**
   * 展开态窗口相对默认位置（贴顶居中）的偏移，由用户拖动面板顶部产生。
   *
   * <p><b>为什么不复用 [collapsedX]/[collapsedY]</b>：两者语义不同。收起态的落点是
   * **用户摆放 FAB 的绝对位置**，展开态是**贴顶的整块面板**——把收起态的坐标套到展开态，
   * 面板会整体位移、右/下被推出屏幕（这是早先不铺满时踩过的 bug）。展开态用独立的
   * 偏移量（从默认 0,0 起算），收起/展开来回切换时两套坐标互不干扰。
   *
   * <p>不持久化：展开态位置是「临时看看」，重开面板回到贴顶是合理默认；而 FAB 落点
   * 是长期摆放，必须记住（见 [PREF_OVERLAY_X]）。
   */
  private var expandedOffsetX = 0
  private var expandedOffsetY = 0

  /**
   * 本服务作为 [LifecycleOwner] 的 registry。
   *
   * <p>`FloatingAssistantView` 需要 [LifecycleCoroutineScope] 驱动异步加载（会话回放、
   * 模型目录等）。这里让 Service 实现 [LifecycleOwner] 并持有标准 [LifecycleRegistry]，
   * 再经 ktx 的 `lifecycleScope` 扩展取作用域（见 [serviceScope]）。用标准 registry 而不是
   * 自写实现：`LifecycleCoroutineScopeImpl` 依赖注册观察者来在销毁时取消作用域，
   * 自写 Lifecycle 若忽略 `addObserver` 会导致作用域永不取消、协程泄漏。
   */
  private val lifecycleRegistry = LifecycleRegistry(this)

  override val lifecycle: Lifecycle
    get() = lifecycleRegistry

  /**
   * 宿主生命周期作用域。
   *
   * <p>用 [androidx.lifecycle.coroutineScope] 扩展（`Lifecycle.coroutineScope`，定义在
   * `lifecycle-common` 且为 public）：它内部创建并注册一个随 [lifecycleRegistry] 销毁而
   * 取消的作用域。刻意不用 `lifecycle-runtime-ktx` 的 `lifecycleScope`——那需要该依赖
   * 显式可见（本模块未声明，只有传递依赖，不稳妥）。
   */
  private val serviceScope: LifecycleCoroutineScope
    get() = lifecycleRegistry.coroutineScope

  override fun onCreate() {
    super.onCreate()
    // SavedStateRegistryController 必须在 ON_CREATE 事件之前完成 attach + restore，
    // 否则 registry 在观察者收到 ON_CREATE 时还不可用（其文档的强约束）；
    // performRestore 不能省——Recreator 观察者在 ON_CREATE 里
    // consumeRestoredStateForKey，注册表尚未进入「已恢复」态就直接抛
    // IllegalStateException（实测：修 ViewTreeLifecycleOwner 后暴露的第二层崩溃，
    // Service 没有 savedInstanceState 可恢复，传 null 即「无恢复状态」）。
    savedStateRegistryController.performAttach()
    savedStateRegistryController.performRestore(null)
    windowManager = getSystemService(WINDOW_SERVICE) as WindowManager
    // 先置 STARTED，保证取到的作用域从创建起就是活跃的。
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_CREATE)
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_START)
    createNotificationChannel()
    // 登记实例：附件选择要临时收起/展开面板（见 collapseForAttachmentRequest）。
    instance = java.lang.ref.WeakReference(this)
  }

  override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
    // 先起前台，再谈窗口。顺序反了会有被杀的风险（见类注释）。
    startForeground(NOTIFICATION_ID, buildNotification())

    // 蹦床 Activity 回传的附件结果：分发给登记过的回调，**不**走窗口/权限分支。
    if (intent?.action == ACTION_ATTACHMENT_RESULT) {
      handleAttachmentResult(intent)
      // 若窗口已不在（用户在选文件期间关掉了悬浮），处理完结果就收摊，
      // 不要留下一个没有窗口的前台服务空转。
      if (rootView == null) {
        stopSelf()
        return START_NOT_STICKY
      }
      return START_STICKY
    }

    when (intent?.action) {
      ACTION_HIDE -> {
        detachOverlay()
        stopSelf()
        return START_NOT_STICKY
      }
      // 重启后 intent 为 null：按「重新显示」处理。
      else -> {
        if (!Settings.canDrawOverlays(this)) {
          // 没有悬浮权限就没有任何可做的：不起窗口、不常驻。
          // 权限申请由入口处（设置/悬浮开关）负责，这里只做最后一道防线，
          // 否则会留下一个永远显示不出窗口的前台服务。
          stopSelf()
          return START_NOT_STICKY
        }
        attachOverlay()
      }
    }
    return START_STICKY
  }

  /**
   * 屏幕旋转 / 分辨率变化：按新配置重算窗口尺寸与落点。
   *
   * <p><b>为什么必须显式处理</b>：展开态窗口高度是**按屏幕高度算出的像素值**
   * （[expandedHeightPx]，见 [installOverlaySizeHandling]），不是 MATCH_PARENT；
   * 旋转后系统不会替我们重算它，窗口仍保持竖屏的 0.72 屏高。实测（黑鲨，
   * 1080×2340 → 2340×1080）：窗口高 1685px 落在 1080px 高的屏幕上，面板内贴底的
   * 底部面板（附件菜单等）被排到屏幕外，只剩标题行可见，且列表滚不动。
   *
   * <p>收起态只有 FAB、尺寸是 WRAP_CONTENT，但落点是绝对坐标，同样要按新屏幕
   * 钳制，否则 FAB 会停在不可见区域。
   *
   * <p>让位期间（[uiSuppressed]）窗口不可见，恢复路径 [restoreAfterUiSuppression]
   * 会按当时的配置重算，这里直接跳过。
   */
  override fun onConfigurationChanged(newConfig: Configuration) {
    super.onConfigurationChanged(newConfig)
    val container = rootView ?: return
    val params = layoutParams ?: return
    if (uiSuppressed) {
      return
    }
    if (overlayExpanded) {
      params.width = WindowManager.LayoutParams.MATCH_PARENT
      params.height = expandedHeightPx()
      val clamped = clampExpandedOffset(expandedOffsetX, expandedOffsetY)
      expandedOffsetX = clamped[0]
      expandedOffsetY = clamped[1]
      params.gravity = Gravity.TOP or Gravity.START
      params.x = expandedOffsetX
      params.y = expandedOffsetY
    } else {
      // BOTTOM|END 由系统按新屏幕自动重新锚定，无需换算；
      // 只有已经转成绝对坐标（START|TOP）的落点需要重新钳制。
      if (params.gravity != (Gravity.START or Gravity.TOP)) {
        return
      }
      val clamped = clampToScreen(container, collapsedX, collapsedY)
      collapsedX = clamped[0]
      collapsedY = clamped[1]
      params.x = collapsedX
      params.y = collapsedY
    }
    try {
      updateOverlayLayout(container)
    } catch (_: IllegalArgumentException) {
      // 窗口已被系统移除（服务正在收尾）。忽略。
    }
  }

  /**
   * 窗口参数。
   *
   * <p><b>为什么是 `TYPE_APPLICATION_OVERLAY`</b>：Android 8.0 (API 26) 起
   * `TYPE_PHONE` / `TYPE_SYSTEM_ALERT` 等旧类型对普通应用一律被系统拒绝（抛
   * `BadTokenException`），`TYPE_APPLICATION_OVERLAY` 是 O+ 上唯一可用的应用悬浮窗类型。
   * 本仓库 minSdk=26，因此无需按版本分支。
   *
   * <p><b>为什么尺寸是 WRAP_CONTENT 而不是 MATCH_PARENT（评审严重项）</b>：全屏窗口
   * **会吞掉落在其范围内、但没有子 View 承接的触摸**——Android 的输入分发把事件投给该
   * 坐标最顶层的窗口，窗口内的 View 树不消费时事件被丢弃，**不会**下传给底下的窗口。
   * 若窗口铺满全屏，收起态（只剩 FAB）时用户点其它应用的任何位置都会被本窗口吃掉，
   * 等于毁掉「应用外悬浮」。把窗口收缩到内容大小后，透明区域落在**窗口之外**，配合
   * `FLAG_NOT_TOUCH_MODAL`，这些区域的触摸就透传给底层应用。
   *
   * <p>收缩后窗口尺寸随内容变化：面板收起时布局里只有 FAB（`assistantOverlay` 为 GONE），
   * 窗口自动缩到 FAB 大小；面板展开时 `assistantOverlay` 是 `match_parent`，窗口随之
   * 长到全屏——展开态本就是「用户正在用面板」，此时占据全屏是可接受的。
   *
   * <p><b>FLAG_NOT_TOUCH_MODAL</b>：允许窗口**之外**的触摸下传。与 WRAP_CONTENT 配合
   * 才生效（全屏窗口没有「之外」）。它不影响 `FLAG_NOT_FOCUSABLE`，也不影响输入法。
   *
   * <p><b>FLAG_NOT_FOCUSABLE 的取舍</b>：悬浮窗默认不能获取焦点，否则会抢走其它应用的
   * 输入。但助手的输入框需要打字——[installImeHandling] 在输入框获得焦点时**临时**
   * 清掉这个 flag、并切到 `SOFT_INPUT_ADJUST_PAN`，失焦后恢复。
   */
  private fun buildLayoutParams(): WindowManager.LayoutParams =
      WindowManager.LayoutParams(
          WindowManager.LayoutParams.WRAP_CONTENT,
          WindowManager.LayoutParams.WRAP_CONTENT,
          WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
          // 初始不可聚焦；输入时由 installImeHandling 临时清掉。
          // NOT_TOUCH_MODAL 让窗口之外的触摸透传（配合 WRAP_CONTENT 才有意义）。
          WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE or
              WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL,
          PixelFormat.TRANSLUCENT,
      ).apply {
        // 收起态窗口很小，BOTTOM|END 让 FAB 默认落在右下角（与全屏形态下的默认落点一致），
        // 而不是贴在左上角。展开态窗口长到全屏，该 gravity 退化为无效果。
        gravity = Gravity.BOTTOM or Gravity.END
        // 布局时避开刘海/挖孔，避免 FAB 落到被遮挡的区域。
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.P) {
          layoutInDisplayCutoutMode =
              WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_SHORT_EDGES
        }
      }

  /**
   * 挂载悬浮窗。
   *
   * <p>用 [FrameLayout] 作根：面板卡片与 FAB 都用 gravity/margin 定位，与 Activity 宿主
   * 的容器类型一致（见 `layout_ai_assistant.xml` 的契约）。容器不设固定尺寸——窗口按内容
   * 测量（见 [buildLayoutParams]），收起时缩到 FAB、展开时长到全屏。
   */
  private fun attachOverlay() {
    if (rootView != null) {
      if (isUiSuppressed()) suppressForUi() else restoreAfterUiSuppression()
      return
    }
    val container = OverlayActionModeLayout(this)
    val params = buildLayoutParams()
    try {
      windowManager.addView(container, params)
    } catch (e: WindowManager.BadTokenException) {
      // 权限在检查与 addView 之间被撤销，或窗口类型被系统拒绝。
      // 不崩：收起服务，由入口处重新引导授权。
      stopSelf()
      return
    }
    rootView = container
    layoutParams = params

    // Compose 的 ComposeView 附加到窗口时会**沿视图树向上**找 ViewTreeLifecycleOwner
    // 来创建 Recomposer（见 WindowRecomposerFactory.LifecycleAware）。悬浮窗挂在
    // WindowManager 下，没有 Activity/Fragment 提供这个 owner——不在这里手动挂上，
    // 点开面板就崩：IllegalStateException "ViewTreeLifecycleOwner not found from
    // android.widget.FrameLayout"（实测）。本服务自己就是 LifecycleOwner（见
    // lifecycleRegistry），把它与 SavedStateRegistry 一起挂到容器视图上，
    // ComposeView 便能解析到；Compose 状态随本服务生命周期销毁，与窗口同寿。
    // （经 Java 工具转发的原因见 OverlayViewTreeOwners 的类注释。）
    com.tom.rv2ide.artificial.agent.compose.OverlayViewTreeOwners.install(
        container, this, this, this)

    // 顶栏拖动 → 移动本窗口。用增量回调（见 dragExpandedWindowBy）：视图层不需要知道
// 窗口对象，服务侧累加偏移即可。
    val host =
        OverlayHost(this, serviceScope, container) { dx, dy ->
          rootView?.let { dragExpandedWindowBy(it, dx, dy) }
        }
    // 注入进程级共享 orchestrator（AssistantOrchestratorProvider）：应用外悬浮跑在 Service 里、
    // **没有 Activity**，取不到 MainViewModel；若在这里自建实例，会话列表、正在跑的任务、
    // 上下文用量、工作区会与应用内的悬浮助手/内联页/真全屏各说各话——这正是「三者割裂」的
    // 根因之一。provider 用 application context 构造，与进程同寿，不依赖任何 Activity。
    val view =
        FloatingAssistantView(
            host,
            FloatingAssistantView.Mode.SIDEBAR,
            AssistantOrchestratorProvider.get(),
        )
    view.attach()
    view.setWorkspace(currentWorkspace())
    // 打开面板与发消息时都重求工作区：项目初始化是异步的（见 workspaceProvider 注释）。
    view.workspaceProvider = { currentWorkspace() }
    assistant = view
    isShowing = true

    // 输入框获得/失去焦点时切换窗口的焦点 flag，使输入法能正常弹出。
    installImeHandling()
    // 收起态下拖动 FAB 移动整个窗口；未拖动的抬手打开面板。见 [installDrag]。
    installDrag()
    // 展开/收起时在「归零铺满」与「回到拖动落点」之间切换窗口坐标。见该方法。
    installOverlaySizeHandling()
    if (isUiSuppressed()) {
      suppressForUi()
    }
  }

  /**
   * 面板展开/收起时切换窗口坐标。
   *
   * <p><b>为什么必须做</b>：窗口尺寸随内容变化（收起态缩到 FAB、展开态长到全屏，见
   * [buildLayoutParams]）。收起态需要 `params.x/y` = 用户拖动的落点；展开态是全屏，
   * 必须归零，否则偏移会把整块面板推出屏幕。用一个尺寸监听在两种状态间切换，
   * 比在每个打开/关闭调用点手动改坐标更稳——面板的收起/展开有多条路径（FAB、最小化、
   * 关闭、返回键），漏掉任何一条都会留下错位的窗口。
   */
  private fun installOverlaySizeHandling() {
    val container = rootView ?: return
    // 用**面板是否可见**判定展开态，而不是比较容器宽度：overlay 窗口可能被系统栏 insets
    // 收窄，`container.width >= 屏幕宽` 会判 false，导致展开后不归零、面板被偏移推出屏幕。
    // 面板可见性就是「展开」的定义，不受任何测量差异影响。
    val panel = container.findViewById<View>(R.id.assistantOverlay) ?: return
    container.addOnLayoutChangeListener { _, _, _, _, _, _, _, _, _ ->
      val lp = layoutParams ?: return@addOnLayoutChangeListener
      val expanded = panel.isVisible
      if (expanded == overlayExpanded) {
        return@addOnLayoutChangeListener
      }
      overlayExpanded = expanded
      if (expanded) {
        // 展开：窗口长到**屏幕高度的一个比例**，不是铺满整屏。
        //
        // 不能只让卡片 match_parent：窗口是 WRAP_CONTENT（见 [buildLayoutParams]，
        // 为避免全屏吞触摸），窗口按内容测量，卡片在 wrap 窗口里的 match_parent
        // 会退化成 wrap —— 面板永远只有内容大小，标题栏那个「全屏」键点了毫无反应。
        // 实测：收起态窗口 220×220（FAB），点开后只有 994×968 挤在右下角。
        //
        // 因此展开态必须把窗口尺寸也一起改掉，卡片才真正有铺满的空间。
        //
        // **高度按比例封顶而不是 MATCH_PARENT**：铺满整屏时面板从状态栏一直压到
        // 屏幕最底、完全盖住底下的应用，用户反馈「悬浮窗 UI 太长、没有限制整体高度」。
        // 限到 [EXPAND_HEIGHT_FRACTION] 后，顶部仍对齐屏幕顶（窗口不挪位，标题栏的
        // statusBarsPadding 继续正确避让状态栏），下方留出可见的应用内容。
        lp.width = WindowManager.LayoutParams.MATCH_PARENT
        lp.height = expandedHeightPx()
        lp.gravity = Gravity.TOP or Gravity.START
        // 回到上次拖动到的位置（默认 0,0 = 贴顶）。钳制一次：屏幕旋转/分辨率变化后
        // 旧偏移可能把面板推出可视区。
        val clamped = clampExpandedOffset(expandedOffsetX, expandedOffsetY)
        expandedOffsetX = clamped[0]
        expandedOffsetY = clamped[1]
        lp.x = expandedOffsetX
        lp.y = expandedOffsetY
        // **展开态必须清掉 FLAG_NOT_FOCUSABLE**，否则面板里的控件收不到点击。
        //
        // 带这个 flag 的窗口只接受「真实触摸序列」，`input tap` / UIAutomator 注入的
        // 事件会被直接丢弃——实测（黑鲨）展开后点收起键、输入框、思考强度全部无反应，
        // 且没有任何日志或崩溃。真机上用户用手指是能点的，所以这个 bug 只在自动化里暴露；
        // 但它同样影响「用无障碍服务操作手机」的真实场景，属于真缺陷。
        //
        // 收起态（只剩 FAB）仍保留该 flag：那时窗口很小、不该抢别人的输入焦点。
        lp.flags = lp.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
      } else {
        container.finishSelectionMode()
        // 收起：窗口缩回 FAB 大小，并回到用户拖动的落点。
        // 用 WRAP_CONTENT 让窗口自然贴合 FAB，而不是写死 56dp——不同主题/字号下
        // FAB 尺寸可能不同，写死会露出透明边或裁掉圆角。
        lp.width = WindowManager.LayoutParams.WRAP_CONTENT
        lp.height = WindowManager.LayoutParams.WRAP_CONTENT
        lp.gravity = Gravity.START or Gravity.TOP
        lp.x = collapsedX
        lp.y = collapsedY
        // 收起态恢复 NOT_FOCUSABLE：窗口此刻只有 FAB 大小，不该抢其它应用的输入焦点
        // （见展开分支的说明）。
        lp.flags = lp.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
      }
      try {
        updateOverlayLayout(container)
      } catch (e: IllegalArgumentException) {
        // 视图已被移除。忽略。
      }
    }
  }

  /**
   * 收起态拖动：按住 FAB 移动整个系统窗口，落点持久化。
   *
   * <p><b>为什么挂在 FAB 上而不是整个容器</b>：容器在展开态是 `match_parent` 全屏，挂它会
   * 让面板内的一切触摸（滚动消息、点输入框）都被当成拖动。FAB 只在收起态可见，正是「可以
   * 挪动悬浮入口」的唯一时机，因此把它当作拖动手柄。
   *
   * <p><b>为什么不抢焦点</b>：拖动只调 `WindowManager.updateViewLayout` 改窗口坐标，
   * **完全不动 `layoutParams.flags`**。窗口仍带 `FLAG_NOT_FOCUSABLE`（见
   * [buildLayoutParams]），因此拖动不会把输入焦点从底层应用抢过来；输入框需要焦点时仍由
   * [installImeHandling] 临时清 flag 处理。两条路径互不干扰。
   *
   * <p><b>拖动与点击的区分</b>：与 [FloatingAssistantView.setUpDragging] 同一约定——按下先
   * 不判定，位移超过 touchSlop 才进入拖动；否则抬手仍算点击、打开面板。若用 ACTION_DOWN
   * 直接启动拖动，轻点就变成「拖动 0 像素」，面板再也打不开。
   *
   * <p><b>坐标系</b>：默认 gravity 是 `BOTTOM or END`，`params.x/y` 是**从右下角**量的偏移，
   * 与拖动需要的「从左上角量的绝对坐标」相反。因此先把窗口就地换算成 `START or TOP`
   * （用 [View.getLocationOnScreen] 取当前位置，视觉上不动），后续拖动数学才一致。
   *
   * <p><b>与视图自带监听的关系</b>：[FloatingAssistantView.attach] 也会给 FAB 装一个
   * `OnTouchListener`（在宿主父容器内拖动 FAB + 抬手打开面板）。本方法在其后调用、
   * **覆盖**它，这是刻意的：应用外悬浮的窗口尺寸是 WRAP_CONTENT、恰好等于 FAB，
   * 视图那套「在父容器内挪 FAB」在这里拖不动任何东西（父容器就是窗口本身）；真正要动的是
   * **窗口**，只有宿主（本服务）能做。覆盖后仍需保留「点击打开面板」——由本监听的
   * ACTION_UP 分支补上（[openPanel]），因此行为与改动前一致。
   */
  private fun installDrag() {
    val container = rootView ?: return

    val fab = container.findViewById<View>(R.id.assistantFab) ?: return
    dragHandle = fab
    val touchSlop = ViewConfiguration.get(this).scaledTouchSlop
    var downRawX = 0f
    var downRawY = 0f
    var startX = 0
    var startY = 0
    var dragging = false

    restoreOverlayPosition(container)
    normalizeOverlayGravity(container)

    fab.setOnTouchListener { v, event ->
      when (event.actionMasked) {
        MotionEvent.ACTION_DOWN -> {
          val lp = layoutParams ?: return@setOnTouchListener false
          downRawX = event.rawX
          downRawY = event.rawY
          startX = lp.x
          startY = lp.y
          dragging = false
          true
        }
        MotionEvent.ACTION_MOVE -> {
          val dx = (event.rawX - downRawX).toInt()
          val dy = (event.rawY - downRawY).toInt()
          if (!dragging && (kotlin.math.abs(dx) > touchSlop || kotlin.math.abs(dy) > touchSlop)) {
            dragging = true
          }
          if (dragging) {
            moveOverlayTo(container, startX + dx, startY + dy)
          }
          true
        }
        MotionEvent.ACTION_UP, MotionEvent.ACTION_CANCEL -> {
          if (dragging) {
            // 拖动结束不回弹，记住落点——用户摆哪儿就是哪儿。
            persistOverlayPosition()
          } else {
            // 未进入拖动 = 点击：打开面板（行为与改动前一致）。
            // 先 performClick 让无障碍服务收到一次标准点击事件。
            v.performClick()
            openPanel()
          }
          dragging = false
          true
        }
        else -> false
      }
    }
  }

  /**
   * 把展开态偏移钳制到「面板仍**完整可见**」的范围。
   *
   * <p>水平方向固定为 0：面板宽是 `MATCH_PARENT`，任何横向偏移都会在左侧露出空隙。
   * 垂直方向限制在 `0..(可用高度 − 面板高度)`——再往下会把输入栏顶出屏幕，
   * 用户既看不到也无法收回。
   *
   * @return `[x, y]`，其中 x 恒为 0
   */
  private fun clampExpandedOffset(x: Int, y: Int): IntArray {
    val metrics = resources.displayMetrics
    val margin = dp(OVERLAY_EDGE_MARGIN_DP)
    val maxY = (metrics.heightPixels - expandedHeightPx() - margin).coerceAtLeast(0)
    return intArrayOf(0, y.coerceIn(0, maxY))
  }

  /**
   * 展开态：按增量移动面板窗口（由顶栏空白区的拖动回调驱动）。
   *
   * <p>增量累加比绝对坐标更简单：Compose 的 `detectDragGestures` 逐帧给的本来就是增量，
   * 两端都不必追踪按下时的手势起点。累加后过 [clampExpandedOffset]，保证面板不会被
   * 拖出可视区。
   */
  private fun dragExpandedWindowBy(container: View, dx: Int, dy: Int) {
    val lp = layoutParams ?: return
    val clamped = clampExpandedOffset(expandedOffsetX + dx, expandedOffsetY + dy)
    expandedOffsetX = clamped[0]
    expandedOffsetY = clamped[1]
    lp.gravity = Gravity.TOP or Gravity.START
    lp.x = expandedOffsetX
    lp.y = expandedOffsetY
    try {
      updateOverlayLayout(container)
    } catch (e: IllegalArgumentException) {
      // 服务正在收尾、视图已移除。忽略。
    }
  }

  /**
   * 把窗口移到屏幕坐标 (x, y)，越界则钳制到合法范围。
   *
   * <p>窗口是 WRAP_CONTENT、收起态尺寸就是 FAB（见 [buildLayoutParams]），因此用
   * `container.width/height` 即可算出右/下边界。四周留 [OVERLAY_EDGE_MARGIN_DP] 边距：
   * 贴边后圆角与屏幕边缘相切、很难再按住拖回来。
   *
   * <p>坐标写进 `params.x/y` 后**必须** `updateViewLayout` 才生效；窗口在更新前被系统移除
   * （权限撤销等）会抛 [IllegalArgumentException]，忽略即可——服务正在收尾，拖动已无意义。
   */
  private fun moveOverlayTo(container: View, x: Int, y: Int) {
    val lp = layoutParams ?: return
    val clamped = clampToScreen(container, x, y)
    // 钳制后的落点同时记进 collapsedX/Y：这是收起态的目标位置，展开后再收起要回到这里。
    collapsedX = clamped[0]
    collapsedY = clamped[1]
    lp.gravity = Gravity.START or Gravity.TOP
    lp.x = collapsedX
    lp.y = collapsedY
    try {
      updateOverlayLayout(container)
    } catch (e: IllegalArgumentException) {
      // 视图已被移除（服务正在收尾）。忽略。
    }
  }

  /**
   * 把屏幕坐标 (x, y) 钳制到窗口可见范围内，返回 `[x, y]`。
   *
   * <p>四周留 [OVERLAY_EDGE_MARGIN_DP]：贴边后圆角与屏幕边缘相切、很难再按住拖回来。
   *
   * <p>容器尚未布局（`width/height == 0`）时按 FAB 的已知尺寸 56dp 兜底——恢复保存的落点
   * 发生在 `post` 里、通常已布局，但屏幕旋转/首次挂载的时序不保证；不兜底会算出
   * `maxX = 屏幕宽 - margin`，把窗口错误地钳到最右。
   *
   * <p>恢复路径也要过这里（评审 M4）：保存的坐标可能来自更宽的屏幕（横竖屏切换、
   * 分辨率变化），不钳制会把 FAB 恢复到屏幕外，用户既看不见也点不到。
   */
  private fun clampToScreen(container: View, x: Int, y: Int): IntArray {
    val margin = dp(OVERLAY_EDGE_MARGIN_DP)
    val metrics = resources.displayMetrics
    val w = if (container.width > 0) container.width else dp(56)
    val h = if (container.height > 0) container.height else dp(56)
    val maxX = (metrics.widthPixels - w - margin).coerceAtLeast(margin)
    val maxY = (metrics.heightPixels - h - margin).coerceAtLeast(margin)
    return intArrayOf(x.coerceIn(margin, maxX), y.coerceIn(margin, maxY))
  }

  /**
   * 把默认的 `BOTTOM or END` gravity 就地换算为 `START or TOP`，使 [moveOverlayTo] 的拖动
   * 数学成立。用 [View.getLocationOnScreen] 取窗口当前屏幕坐标，视觉位置不变。
   *
   * <p>在 `post` 里做：必须等窗口完成首次布局，`getLocationOnScreen` 才返回真实值。
   */
  private fun normalizeOverlayGravity(container: View) {
    container.post {
      val lp = layoutParams ?: return@post
      if (lp.gravity == (Gravity.START or Gravity.TOP)) {
        return@post
      }
      val location = IntArray(2)
      container.getLocationOnScreen(location)
      lp.gravity = Gravity.START or Gravity.TOP
      lp.x = location[0]
      lp.y = location[1]
      // 没有已保存落点时，默认位置就是「当前 FAB 所在处」，记下来供展开后收起回到这里。
      collapsedX = location[0]
      collapsedY = location[1]
      try {
        updateOverlayLayout(container)
      } catch (e: IllegalArgumentException) {
        // 视图已被移除。忽略。
      }
    }
  }

  /**
   * 恢复上次拖动的落点（重启保持）。
   *
   * <p>用独立的键 `ai_assistant_overlay_x/y`，**不与**窗口内 FAB 的
   * `ai_assistant_fab_x/y` 共用：两者的坐标系不同（本服务是屏幕绝对坐标，窗口内 FAB 是
   * 相对父容器的偏移），共用会把一个位置写坏另一个。偏好文件仍走默认 SharedPreferences。
   */
  private fun restoreOverlayPosition(container: View) {
    val prefs =
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
    if (!prefs.contains(PREF_OVERLAY_X) || !prefs.contains(PREF_OVERLAY_Y)) {
      return
    }
    val x = prefs.getInt(PREF_OVERLAY_X, 0)
    val y = prefs.getInt(PREF_OVERLAY_Y, 0)
    container.post {
      val lp = layoutParams ?: return@post
      // 必须钳制（评审 M4）：保存的坐标可能来自更宽的屏幕（横竖屏切换、分辨率变化），
      // 直接套用会把 FAB 恢复到屏幕外，用户既看不见也点不到。
      val clamped = clampToScreen(container, x, y)
      lp.gravity = Gravity.START or Gravity.TOP
      lp.x = clamped[0]
      lp.y = clamped[1]
      collapsedX = clamped[0]
      collapsedY = clamped[1]
      try {
        updateOverlayLayout(container)
      } catch (e: IllegalArgumentException) {
        // 视图已被移除。忽略。
      }
    }
  }

  /** 保存当前落点（屏幕绝对坐标）。 */
  private fun persistOverlayPosition() {
    val lp = layoutParams ?: return
    androidx.preference.PreferenceManager.getDefaultSharedPreferences(this)
        .edit()
        .putInt(PREF_OVERLAY_X, lp.x)
        .putInt(PREF_OVERLAY_Y, lp.y)
        .apply()
  }

  /** 打开助手面板（点击 FAB 时）。已展开则不重复打开，避免重置当前会话回放。 */
  private fun openPanel() {
    val view = assistant ?: return
    if (!view.isOpen) {
      view.open()
    }
  }

  /** dp → px。 */
  private fun dp(value: Int): Int = (value * resources.displayMetrics.density).toInt()

  /**
   * 展开态窗口高度：屏幕可用高度的 [EXPAND_HEIGHT_FRACTION]。
   *
   * <p><b>不要再减状态栏高度</b>：`displayMetrics.heightPixels` 返回的已经是**应用可用
   * 高度**——它已扣掉状态栏，窗口的 `y=0` 也被系统自动让到状态栏下方。早先这里多减了
   * 一次状态栏，实机（pja110，1080p，屏幕 2772）测出面板只有 1795px = 64.8%，
   * 与 0.72 的意图不符。改为直接用 heightPixels 即可得到准确的 72%。
   *
   * <p>下限 [MIN_EXPAND_HEIGHT_DP] 兜底：极小屏/分屏下按比例算出的高度可能装不下
   * 输入栏，那会让面板完全不可用。
   */
  private fun expandedHeightPx(): Int {
    val available = resources.displayMetrics.heightPixels
    return (available * EXPAND_HEIGHT_FRACTION).toInt().coerceAtLeast(dp(MIN_EXPAND_HEIGHT_DP))
  }

  /**
   * 输入法适配。
   *
   * <p><b>为什么必须做</b>：overlay 窗口默认带 `FLAG_NOT_FOCUSABLE`（否则会抢走其它应用的
   * 输入焦点，这是系统对悬浮窗的默认约束）。但助手的输入框需要打字——带这个 flag 时点击
   * 输入框不会唤起输入法。做法是：输入框获得焦点时**临时**清掉该 flag，失焦后恢复。
   *
   * <p><b>为什么用 `ADJUST_PAN` 而不是 `ADJUST_RESIZE`</b>：窗口尺寸是 WRAP_CONTENT
   * （见 [buildLayoutParams]，为避免全屏吞触摸）。`ADJUST_RESIZE` 的语义是「缩小窗口
   * 高度给输入法让位」，但它对 wrap_content 窗口不可靠——窗口高度由内容决定、没有可压缩
   * 的余量，系统可能什么也不做，输入框被输入法盖住。`ADJUST_PAN` 改为「平移整个窗口让
   * 焦点控件可见」，对 wrap_content 窗口有效。代价是窗口整体上移、FAB 可能被推到屏幕外，
   * 但输入态下面板本就在最前、FAB 不可见，可接受。
   *
   * <p>输入框 id 从 layout 资源取；拿不到时跳过（不影响其它功能）。
   */
  private fun installImeHandling() {
    val container = rootView ?: return
    // XML 输入框退役（Compose 输入栏接管）：应用外悬浮的窗口沿用 FLAG_NOT_FOCUSABLE
    // 兜底——ComposeView 的 TextField 拿不到焦点监听，输入法适配走 Android 的
    // 默认行为（用户点输入框时系统自行决定是否唤起 IME；悬浮窗场景键盘可用性
    // 本就受限）。找不到旧 id 时跳过，与本方法原契约一致。
    // XML 输入框已随输入区退役（悬浮窗布局是独立的 layout_ai_assistant_fab/overlay，
    // 但同一 id 链已不存在）。Compose 的 TextField 拿不到 View 级焦点监听，
    // 悬浮窗场景下输入法适配交由系统默认行为；此方法退化为无操作，
    // 保留签名以收拢全部调用点。
    return
    @Suppress("UNREACHABLE_CODE")
    val input = container.findViewById<View>(android.view.View.NO_ID) ?: return
    input.setOnFocusChangeListener { _, hasFocus ->
      val params = layoutParams ?: return@setOnFocusChangeListener
      if (hasFocus) {
        params.flags = params.flags and WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE.inv()
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_PAN
      } else {
        params.flags = params.flags or WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
        params.softInputMode = WindowManager.LayoutParams.SOFT_INPUT_ADJUST_NOTHING
      }
      try {
        windowManager.updateViewLayout(container, params)
      } catch (e: IllegalArgumentException) {
        // 视图已被移除（服务正在收尾）。忽略。
      }
      if (hasFocus) {
        // 有时清 flag 后需要主动请求一次输入法才会弹出。
        input.post {
          val imm = getSystemService(Context.INPUT_METHOD_SERVICE) as? InputMethodManager
          imm?.showSoftInput(input, InputMethodManager.SHOW_IMPLICIT)
        }
      }
    }
  }

  /** 系统悬浮窗没有 DecorView，需自行承载 TextView/Compose 请求的选择操作栏。 */
  @SuppressLint("RestrictedApi")
  private class OverlayActionModeLayout(context: Context) : FrameLayout(context) {
    private var selectionMode: ActionMode? = null

    override fun startActionModeForChild(child: View, callback: ActionMode.Callback): ActionMode? =
        startActionModeForChild(child, callback, ActionMode.TYPE_PRIMARY)

    override fun startActionModeForChild(
        child: View,
        callback: ActionMode.Callback,
        type: Int,
    ): ActionMode? {
      finishSelectionMode()
      val bar = androidx.appcompat.widget.ActionBarContextView(child.context)
      val forwarding = object : ActionMode.Callback {
        override fun onCreateActionMode(mode: ActionMode, menu: Menu): Boolean =
            callback.onCreateActionMode(mode, menu)

        override fun onPrepareActionMode(mode: ActionMode, menu: Menu): Boolean =
            callback.onPrepareActionMode(mode, menu)

        override fun onActionItemClicked(mode: ActionMode, item: MenuItem): Boolean =
            callback.onActionItemClicked(mode, item)

        override fun onDestroyActionMode(mode: ActionMode) {
          try {
            callback.onDestroyActionMode(mode)
          } finally {
            if (selectionMode === mode) selectionMode = null
            bar.killMode()
            removeView(bar)
          }
        }
      }
      val bridge = androidx.appcompat.view.SupportActionModeWrapper.CallbackWrapper(
          child.context, forwarding)
      val supportMode = androidx.appcompat.view.StandaloneActionMode(
          child.context, bar, bridge, true)
      val mode = bridge.getActionModeWrapper(supportMode)
      if (!bridge.onCreateActionMode(supportMode, supportMode.menu)) {
        bar.killMode()
        return null
      }
      selectionMode = mode
      supportMode.invalidate()
      bar.initForMode(supportMode)
      bar.setBackgroundColor(com.google.android.material.color.MaterialColors.getColor(
          child, com.google.android.material.R.attr.colorSurface))
      addView(bar, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT, Gravity.TOP))
      return mode
    }

    fun finishSelectionMode() {
      selectionMode?.finish()
    }

    override fun dispatchKeyEvent(event: KeyEvent): Boolean {
      if (event.keyCode == KeyEvent.KEYCODE_BACK && selectionMode != null) {
        if (event.action == KeyEvent.ACTION_UP) finishSelectionMode()
        return true
      }
      return super.dispatchKeyEvent(event)
    }

    override fun onDetachedFromWindow() {
      finishSelectionMode()
      super.onDetachedFromWindow()
    }
  }

  /** 摘除悬浮窗。必须在 [onDestroy] 里调用，见类注释。 */
  private fun detachOverlay() {
    uiSuppressed = false
    assistant?.dispose()
    assistant = null
    // 清掉拖动监听，断开「View → 监听闭包 → Service」的引用链（见 dragHandle）。
    dragHandle?.setOnTouchListener(null)
    dragHandle = null
    layoutParams = null
    rootView?.let { view ->
      try {
        windowManager.removeView(view)
      } catch (e: IllegalArgumentException) {
        // 视图已被系统移除（例如权限被撤销时系统清理了窗口）。忽略。
      }
    }
    rootView = null
    isShowing = false
  }

  override fun onDestroy() {
    detachOverlay()
    // 置为 DESTROYED：lifecycleScope 随之取消全部子协程，避免摘窗后仍有协程写控件。
    lifecycleRegistry.handleLifecycleEvent(Lifecycle.Event.ON_DESTROY)
    pendingAttachments.clear()
    // 注销实例：必须做，否则静态弱引用会指向一个已死服务（弱引用本身不阻止回收，
    // 但会让 isAlive 判断出错，且每次重建都要覆盖一次，容易忘记）。
    instance = null
    super.onDestroy()
  }

  /**
   * 用户从最近任务划掉 ACS：视为完全退出——摘掉悬浮窗并清空本应用所有通知。
   *
   * <p>不做的话 `START_STICKY` + `stopWithTask=false` 会让悬浮窗与 ongoing 通知
   * 在任务消失后继续留着。持久化开关不动：下次进 APP 仍按用户意愿恢复悬浮窗。
   */
  override fun onTaskRemoved(rootIntent: Intent?) {
    // 立即摘窗而不是等 stopSelf 触发的 onDestroy：系统窗口不会随任务消失，
    // 等回收的间隙里它会悬在屏幕上。
    detachOverlay()
    cleanupOnTaskRemoved()
    super.onTaskRemoved(rootIntent)
  }

  /**
   * 当前工作区。
   *
   * <p>悬浮形态下没有 Activity 提供项目上下文，只能从「最近打开的项目」推得——与
   * 主屏助手（`MainFragment.currentWorkspace()`）同源，保证两种形态看到的是同一个项目。
   */
  private fun currentWorkspace(): File? {
    val path = GeneralPreferences.lastOpenedProject
    if (path.isEmpty() || path == GeneralPreferences.NO_OPENED_PROJECT) {
      return null
    }
    val dir = File(path)
    return if (dir.exists() && dir.isDirectory) dir else null
  }

  override fun onBind(intent: Intent?): IBinder? = null

  // ---- 附件结果回传 ----

  /**
   * 处理蹦床 Activity 回传的附件结果。
   *
   * <p>按请求编号取出登记的回调并分发。`deliverAttachmentResult` 负责解析
   * `clipData`/`data` 并按契约回调（每个 URI 一次，取消/失败一次 null）。
   */
  private fun handleAttachmentResult(intent: Intent) {
    val requestCode = intent.getIntExtra(EXTRA_ATTACHMENT_REQUEST_CODE, -1)
    val callback = pendingAttachments.remove(requestCode) ?: return
    val resultCode = intent.getIntExtra(EXTRA_ATTACHMENT_RESULT_CODE, android.app.Activity.RESULT_CANCELED)
    @Suppress("DEPRECATION")
    val data = intent.getParcelableExtra<Intent>(EXTRA_ATTACHMENT_DATA)
    // 选完（或取消）把面板展开回去——选择器启动时我们主动收起了它
    // （见 collapseForAttachmentRequest）。取消也展开：用户的意图是「继续对话」。
    openPanel()
    deliverAttachmentResult(resultCode, data, callback)
  }

  // ---- 通知 ----

  private fun createNotificationChannel() {
    val channel =
        NotificationChannel(
            CHANNEL_ID,
            getString(ResourcesR.string.title_assistant_overlay_notification_channel),
            NotificationManager.IMPORTANCE_LOW,
        )
    NotificationManagerCompat.from(this).createNotificationChannel(channel)
  }

  /**
   * 常驻通知。
   *
   * <p>点它回到应用：悬浮窗本身没有任务栈入口，用户想回到完整界面时只能靠这个通知，
   * 否则「悬浮窗开着但找不到主界面」。
   */
  private fun buildNotification(): Notification {
    val launch = packageManager.getLaunchIntentForPackage(packageName)
    val contentIntent =
        launch?.let {
          PendingIntent.getActivity(
              this,
              0,
              it,
              PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
          )
        }
    return Notification.Builder(this, CHANNEL_ID)
        .setSmallIcon(ResourcesR.drawable.ic_launcher_notification)
        .setContentTitle(getString(R.string.app_name))
        .setContentText(getString(ResourcesR.string.title_assistant_overlay_notification))
        // 展开后给出**怎么关掉**，而不是只描述状态：用户从最近任务划掉 ACS 后仍看到
        // 这条常驻通知，只有「正在悬浮」这句话会让他不知道该怎么停掉它。
        .setStyle(
            Notification.BigTextStyle()
                .bigText(
                    getString(ResourcesR.string.title_assistant_overlay_notification) +
                        "\n" +
                        getString(ResourcesR.string.msg_assistant_overlay_running)))
        .setContentIntent(contentIntent)
        .setOngoing(true)
        .build()
  }

  companion object {

    /**
     * 通知渠道 id。与 Gradle 构建服务分开：两者的重要级别与用户预期不同，
     * 共用渠道会让「关掉构建通知」把悬浮通知也一起关掉。
     */
    private const val CHANNEL_ID = "assistant_overlay"

    /** 通知 id。与 Gradle 服务的通知 id 错开，避免互相覆盖。 */
    private const val NOTIFICATION_ID = 17572

    /**
     * 悬浮窗拖动落点（屏幕绝对坐标，像素）。
     *
     * <p>键名与窗口内 FAB 的 `ai_assistant_fab_x/y` 区分开：坐标系不同（见
     * [restoreOverlayPosition]），共用会互相写坏。
     */
    private const val PREF_OVERLAY_X = "ai_assistant_overlay_x"
    private const val PREF_OVERLAY_Y = "ai_assistant_overlay_y"

    /**
     * 用户是否开启了「应用外悬浮」（**持久化**开关）。
     *
     * <p>与运行时状态 [isShowing] 的区别：[isShowing] 反映「服务此刻在不在跑」（会被系统
     * 杀进程、被临时隐藏等改变），本键反映「用户想不想要它」（只由用户主动开关写）。
     * 进 APP / 返回主界面时按本键恢复——见 [restoreIfEnabled]。
     *
     * <p>临时隐藏（跳主 app 设置，见 [hideTemporarily]）**不写**本键，否则返回时
     * 「自动恢复」会因为开关已被洗掉而失效。
     */
    private const val PREF_OVERLAY_ENABLED = "ai_assistant_overlay_enabled"

    /** 拖动时窗口四周保留的最小边距（dp）。 */
    private const val OVERLAY_EDGE_MARGIN_DP = 8

    /**
     * 展开态窗口占屏幕可用高度的比例。
     *
     * <p><b>为什么不是 1.0（铺满）</b>：铺满时面板从状态栏压到屏幕最底，完全盖住底下的
     * 应用，"悬浮"退化成"全屏应用"，用户反馈「悬浮窗 UI 太长、没有限制整体高度」。
     * 0.72 让消息区有足够高度阅读，同时底部始终露出一截应用内容，
     * 用户能看见自己刚才在操作什么。
     *
     * <p><b>不取更小值的理由</b>：输入栏 + 顶栏 + 状态条约占 200dp，再压缩会让消息区
     * 只剩两三行，读长回复需要频繁滚动。
     */
    private const val EXPAND_HEIGHT_FRACTION = 0.72f

    /**
     * 展开态窗口的最小高度（dp）。
     *
     * <p>分屏 / 横屏 / 极小屏下 `heightPixels × 0.72` 可能小于输入栏 + 顶栏的固有高度，
     * 面板会被压到无法使用（消息区 0 高、输入框被裁）。给一个下限保证基本可用。
     */
    private const val MIN_EXPAND_HEIGHT_DP = 320

    const val ACTION_SHOW = "com.tom.rv2ide.action.SHOW_ASSISTANT_OVERLAY"
    const val ACTION_HIDE = "com.tom.rv2ide.action.HIDE_ASSISTANT_OVERLAY"

    /**
     * 当前存活的服务实例（弱引用）。
     *
     * <p><b>为什么需要</b>：附件选择要把面板临时收起、结果回来后再展开，而入口
     * [com.tom.rv2ide.artificial.agent.host.OverlayAttachments] 只有一个抽象
     * `Service` 引用，拿不到具体的本类实例。用弱引用而不是强引用：服务随时可能被系统
     * 停掉，强引用会让它无法回收。
     *
     * <p>只在主线程读写（Service 生命周期方法 + 悬浮窗点击回调都在主线程）。
     */
    @Volatile private var instance: java.lang.ref.WeakReference<AssistantOverlayService>? = null

    /**
     * 附件选择开始：收起面板，让系统文件选择器不被悬浮窗盖住。
     *
     * <p>展开态的面板是整个系统悬浮窗（`TYPE_APPLICATION_OVERLAY`），层级高于普通
     * Activity——文件选择器会被完全遮住，用户看不到也点不到。收起后只剩 FAB。
     *
     * <p>实现归一到 [collapsePanel]（通用收起；进 APP 时也用它）。
     */
    @JvmStatic
    fun collapseForAttachmentRequest() = collapsePanel()

    /**
     * 当前展开面板在屏幕上的矩形（供宿主建同尺寸的弹窗窗口）。
     *
     * <p>返回 null 时调用方退到整屏。
     */
    @JvmStatic
    fun panelBoundsOnScreen(): android.graphics.Rect? =
        instance?.get()?.let { svc ->
          val view = svc.rootView ?: return@let null
          val loc = IntArray(2)
          view.getLocationOnScreen(loc)
          val w = view.width
          val h = view.height
          if (w <= 0 || h <= 0) null
          else android.graphics.Rect(loc[0], loc[1], loc[0] + w, loc[1] + h)
        }

    /**
     * 附件选择**启动失败**：把面板展开回去（成功路径由 [handleAttachmentResult] 负责）。
     *
     * <p>两个入口都要恢复：蹦床拉不起来时走这里；用户选完/cancel 时走结果回传那条。
     * 漏掉任一都会让面板停在收起态，用户以为助手坏了。
     */
    @JvmStatic
    fun expandAfterAttachmentRequest() {
      instance?.get()?.let { svc -> svc.assistant?.let { if (!it.isOpen) it.open() } }
    }

    /**
     * 悬浮窗当前是否显示。
     *
     * <p>供设置入口显示「悬浮到系统」/「关闭悬浮」。`Settings.canDrawOverlays` 只反映
     * **权限**，不反映**服务是否在跑**——两者必须分开判断，否则「有权限但没开」会被
     * 误显示成「已开启」。
     *
     * <p>`@Volatile`：写在主线程（`onStartCommand`/`onDestroy`），读在设置页（主线程），
     * 本无并发；标注只是防御将来有人在别的线程读取。
     */
    @Volatile var isShowing: Boolean = false
      private set

    private val uiSuppressionOwners = mutableSetOf<String>()
    private var nextUiSuppressionId = 0L

    private val uiHandler = android.os.Handler(Looper.getMainLooper())
    private var uiRestorePending = false
    private val restoreUi = Runnable {
      if (uiSuppressionOwners.isEmpty()) instance?.get()?.restoreAfterUiSuppression()
      uiRestorePending = false
    }

    /** 租约在主线程成对使用；嵌套弹层只在最后一层关闭后恢复。 */
    @JvmStatic
    @androidx.annotation.MainThread
    fun acquireUiSuppression(owner: String): String {
      check(Looper.myLooper() == Looper.getMainLooper())
      uiHandler.removeCallbacks(restoreUi)
      uiRestorePending = false
      val token = "$owner#${++nextUiSuppressionId}"
      uiSuppressionOwners += token
      instance?.get()?.suppressForUi()
      return token
    }

    @JvmStatic
    @androidx.annotation.MainThread
    fun releaseUiSuppression(token: String?) {
      check(Looper.myLooper() == Looper.getMainLooper())
      if (token == null || !uiSuppressionOwners.remove(token)) return
      if (uiSuppressionOwners.isEmpty()) {
        // 等本轮页面交接结束，避免设置 → 管理器、旋转重建期间闪回浮球。
        uiRestorePending = true
        uiHandler.post(restoreUi)
      }
    }

    @JvmStatic
    fun isUiSuppressed(): Boolean = uiSuppressionOwners.isNotEmpty() || uiRestorePending

    /** 页面可见时让位，切后台及销毁时自动归还，不接管弹窗的业务回调。 */
    fun suppressWhileStarted(owner: androidx.lifecycle.LifecycleOwner, name: String) {
      owner.lifecycle.addObserver(object : androidx.lifecycle.DefaultLifecycleObserver {
        private var token: String? = null
        override fun onStart(owner: androidx.lifecycle.LifecycleOwner) {
          if (token == null) token = acquireUiSuppression(name)
        }
        override fun onStop(owner: androidx.lifecycle.LifecycleOwner) {
          releaseUiSuppression(token)
          token = null
        }
        override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
          releaseUiSuppression(token)
          token = null
          owner.lifecycle.removeObserver(this)
        }
      })
    }

    /** 监听窗口挂载，保留调用者已有的 onShow/onDismiss。 */
    fun <T : android.app.Dialog> suppressWhileShown(
        dialog: T,
        owner: androidx.lifecycle.LifecycleOwner,
        name: String,
    ): T {
      val decor = checkNotNull(dialog.window).decorView
      var token: String? = null
      fun acquire() {
        if (decor.isAttachedToWindow &&
            owner.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED) && token == null) {
          token = acquireUiSuppression(name)
        }
      }
      fun release() {
        releaseUiSuppression(token)
        token = null
      }
      val observer = object : androidx.lifecycle.DefaultLifecycleObserver,
          View.OnAttachStateChangeListener {
        override fun onStart(owner: androidx.lifecycle.LifecycleOwner) = acquire()
        override fun onStop(owner: androidx.lifecycle.LifecycleOwner) = release()
        override fun onDestroy(owner: androidx.lifecycle.LifecycleOwner) {
          release()
          decor.removeOnAttachStateChangeListener(this)
          owner.lifecycle.removeObserver(this)
        }
        override fun onViewAttachedToWindow(view: View) = acquire()
        override fun onViewDetachedFromWindow(view: View) {
          release()
          decor.removeOnAttachStateChangeListener(this)
          owner.lifecycle.removeObserver(this)
        }
      }
      decor.addOnAttachStateChangeListener(observer)
      owner.lifecycle.addObserver(observer)
      acquire()
      return dialog
    }

    /** 蹦床 Activity 回传附件结果的 action 与 extra 键。 */
    const val ACTION_ATTACHMENT_RESULT = "com.tom.rv2ide.action.ASSISTANT_ATTACHMENT_RESULT"
    const val EXTRA_ATTACHMENT_REQUEST_CODE = "com.tom.rv2ide.extra.ATTACHMENT_REQUEST_CODE"
    const val EXTRA_ATTACHMENT_RESULT_CODE = "com.tom.rv2ide.extra.ATTACHMENT_RESULT_CODE"
    const val EXTRA_ATTACHMENT_DATA = "com.tom.rv2ide.extra.ATTACHMENT_DATA"

    /**
     * 待回传的附件回调，按请求编号索引。
     *
     * <p>用 [ConcurrentHashMap] 而非普通 Map：登记发生在主线程（用户点按钮），回传经
     * `onStartCommand` 也在主线程，但用并发容器可避免将来有人在别的线程发起时的隐患，
     * 且成本可忽略。同一时刻通常只有一条待回传记录。
     */
    private val pendingAttachments = ConcurrentHashMap<Int, (android.net.Uri?) -> Unit>()

    private val requestCounter = AtomicInteger(1)

    /** 登记一个附件回调，返回请求编号（随蹦床 Intent 传递，结果按它路由）。 */
    fun registerAttachmentRequest(onResult: (android.net.Uri?) -> Unit): Int {
      val code = requestCounter.getAndIncrement()
      pendingAttachments[code] = onResult
      return code
    }

    /** 撤销登记（拉起蹦床失败时调用），避免回调槽泄漏。 */
    fun cancelAttachmentRequest(requestCode: Int) {
      pendingAttachments.remove(requestCode)
    }

    /**
     * 拉起悬浮服务。
     *
     * <p>调用方应先确认已获得 `SYSTEM_ALERT_WINDOW` 权限（见
     * `PermissionUtils.checkDisplayOverOtherAppsPermission`）；本服务在
     * [onStartCommand] 里也会再查一次作为兜底。
     */
    fun show(context: Context) {
      // 用户主动开启：记住开关（进 APP / 返回主界面时据此恢复）。
      setOverlayEnabled(context, true)
      val intent = Intent(context, AssistantOverlayService::class.java).setAction(ACTION_SHOW)
      ContextCompat.startForegroundService(context, intent)
    }

    /** 关闭悬浮服务（摘窗 + 停前台）。用户主动关闭：洗掉开关，不再自动恢复。 */
    fun hide(context: Context) {
      setOverlayEnabled(context, false)
      hideTemporarily(context)
    }

    /**
     * 临时关闭悬浮服务（摘窗 + 停前台），**不动**持久化开关。
     *
     * <p>用于「跳主 app 设置」这类临时让位场景：设置页需要完全无遮挡，但用户的
     * 「我想要悬浮窗」意图没变——返回主界面时 [restoreIfEnabled] 会按开关重新拉起。
     * 与 [hide]（用户主动关、洗开关）区分开，否则返回时无法自动恢复。
     */
    @JvmStatic
    fun hideTemporarily(context: Context) {
      val intent = Intent(context, AssistantOverlayService::class.java).setAction(ACTION_HIDE)
      // 用 startService 而不是 startForegroundService：这是一个「停止」动作，
      // 走 startForegroundService 会要求调用方在 5 秒内 startForeground，
      // 而本分支恰恰不打算继续常驻。
      context.startService(intent)
    }

    /** 用户是否开启了「应用外悬浮」（持久化开关；见 [PREF_OVERLAY_ENABLED]）。 */
    @JvmStatic
    fun isOverlayEnabled(context: Context): Boolean =
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            .getBoolean(PREF_OVERLAY_ENABLED, false)

    private fun setOverlayEnabled(context: Context, enabled: Boolean) {
      androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
          .edit()
          .putBoolean(PREF_OVERLAY_ENABLED, enabled)
          .apply()
    }

    /**
     * 若用户开着悬浮窗，则确保它在跑（进 APP / 返回主界面时调用）。
     *
     * <p>三个条件缺一不可：开关关着不动；已在跑不重复拉起（[attachOverlay] 本身幂等，
     * 但重复 `startForegroundService` 会多发一次 `onStartCommand`）；没权限不动
     * （权限申请由设置入口负责，这里静默跳过，不打扰）。
     *
     * <p>拉起后是**收起态**（[attachOverlay] 不自动展开面板），符合「进 APP 只显示小球、
     * 不遮挡界面」的预期。
     */
    @JvmStatic
    fun restoreIfEnabled(context: Context) {
      if (!isOverlayEnabled(context) || isShowing) {
        return
      }
      if (!com.termux.shared.android.PermissionUtils.checkDisplayOverOtherAppsPermission(context)) {
        return
      }
      // 后台启动防御：本方法也会在「离开设置页」（PreferencesActivity.onStop）等可能
      // 已退到后台的时机被调用，Android 12+ 禁止后台 startForegroundService。失败则
      // 静默放弃——下次进主界面 onResume 会再恢复，开关状态不丢。
      try {
        show(context)
      } catch (e: Exception) {
        // 后台启动受限，忽略。
      }
    }

    /**
     * 把展开的面板收起成悬浮小球（从外面进 APP 时调用）。
     *
     * <p>系统悬浮窗挂在系统窗口层，ACS 回到前台时若面板仍展开，会盖住应用自己的界面。
     * 收起后只剩小球，用户想看再点开。已收起 / 服务未跑时为空操作。
     */
    @JvmStatic
    fun collapsePanel() {
      instance?.get()?.assistant?.let { if (it.isOpen) it.close() }
    }
  }
}
