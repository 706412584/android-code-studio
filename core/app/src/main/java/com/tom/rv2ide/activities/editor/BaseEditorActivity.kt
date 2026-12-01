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
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.activities.editor

import android.content.Context
import android.view.ContextThemeWrapper
import android.content.Intent
import android.content.pm.PackageInstaller.SessionCallback
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Bundle
import android.os.Process
import android.text.SpannableStringBuilder
import android.widget.FrameLayout
import android.text.Spanned
import android.text.TextWatcher
import android.text.method.LinkMovementMethod
import android.text.style.ClickableSpan
import android.view.View
import android.view.ViewGroup
import android.view.ViewTreeObserver.OnGlobalLayoutListener
import androidx.activity.OnBackPressedCallback
import androidx.activity.enableEdgeToEdge
import androidx.activity.result.ActivityResult
import androidx.activity.result.ActivityResultLauncher
import androidx.activity.result.contract.ActivityResultContracts.StartActivityForResult
import androidx.activity.viewModels
import androidx.annotation.GravityInt
import androidx.annotation.StringRes
import androidx.appcompat.app.ActionBar
import androidx.appcompat.app.ActionBarDrawerToggle
import androidx.collection.MutableIntIntMap
import androidx.core.graphics.Insets
import androidx.core.view.GravityCompat
import androidx.core.view.ViewCompat
import androidx.core.view.WindowCompat
import androidx.core.view.WindowInsetsCompat
import androidx.core.view.updateLayoutParams
import androidx.core.view.updatePadding
import androidx.core.view.updatePaddingRelative
import androidx.fragment.app.FragmentManager
import androidx.lifecycle.ViewModel
import androidx.lifecycle.ViewModelProvider
import androidx.lifecycle.lifecycleScope
import com.blankj.utilcode.constant.MemoryConstants
import com.blankj.utilcode.util.ConvertUtils.byte2MemorySize
import com.blankj.utilcode.util.FileUtils
import com.blankj.utilcode.util.ThreadUtils
import com.github.mikephil.charting.components.AxisBase
import com.github.mikephil.charting.data.Entry
import com.github.mikephil.charting.data.LineData
import com.github.mikephil.charting.data.LineDataSet
import com.github.mikephil.charting.formatter.IAxisValueFormatter
import com.google.android.material.bottomsheet.BottomSheetBehavior
import com.google.android.material.bottomsheet.BottomSheetBehavior.BottomSheetCallback
import com.google.android.material.chip.Chip
import com.google.android.material.chip.ChipGroup
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.snackbar.Snackbar
import com.google.android.material.tabs.TabLayout
import com.google.android.material.tabs.TabLayout.Tab
import com.tom.rv2ide.R
import com.tom.rv2ide.R.string
import com.tom.rv2ide.actions.ActionItem.Location.EDITOR_FILE_TABS
import com.tom.rv2ide.adapters.DiagnosticsAdapter
import com.tom.rv2ide.adapters.SearchListAdapter
import com.tom.rv2ide.app.EdgeToEdgeIDEActivity
import com.tom.rv2ide.artificial.agent.FloatingAssistantView
import com.tom.rv2ide.artificial.agent.host.ActivityHost
import com.tom.rv2ide.databinding.ActivityEditorBinding
import com.tom.rv2ide.databinding.ContentEditorBinding
import com.tom.rv2ide.databinding.LayoutDiagnosticInfoBinding
import com.tom.rv2ide.events.InstallationResultEvent
import com.tom.rv2ide.fragments.SearchResultFragment
import com.tom.rv2ide.fragments.sidebar.EditorSidebarFragment
import com.tom.rv2ide.fragments.sidebar.FileTreeFragment
import com.tom.rv2ide.handlers.EditorActivityLifecyclerObserver
import com.tom.rv2ide.handlers.LspHandler.registerLanguageServers
import com.tom.rv2ide.interfaces.DiagnosticClickListener
import com.tom.rv2ide.interfaces.IEditorHandler
import com.tom.rv2ide.lookup.Lookup
import com.tom.rv2ide.lsp.api.ILanguageServerRegistry
import com.tom.rv2ide.lsp.models.DiagnosticItem
import com.tom.rv2ide.models.DiagnosticGroup
import com.tom.rv2ide.models.OpenedFile
import com.tom.rv2ide.models.Range
import com.tom.rv2ide.models.SaveResult
import com.tom.rv2ide.models.SearchResult
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projectdata.state.lsp.Index
import com.tom.rv2ide.indexing.views.IndexingBanner
import com.tom.rv2ide.projectdata.state.Initialization
import com.tom.rv2ide.projectdata.logs.LogStream
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.projects.IWorkspace
import com.tom.rv2ide.projects.internal.ProjectManagerImpl
import com.tom.rv2ide.tasks.cancelIfActive
import com.tom.rv2ide.ui.CodeEditorView
import com.tom.rv2ide.ui.ContentTranslatingDrawerLayout
import com.tom.rv2ide.ui.SwipeRevealLayout
import com.tom.rv2ide.uidesigner.UIDesignerActivity
import com.tom.rv2ide.uidesigner.R as DesignerR
import kotlinx.coroutines.CancellationException
import com.tom.rv2ide.utils.ActionMenuUtils.createMenu
import com.tom.rv2ide.utils.ApkInstallationSessionCallback
import com.tom.rv2ide.utils.DialogUtils.newMaterialDialogBuilder
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.InstallationResultHandler.onResult
import com.tom.rv2ide.utils.IntentUtils
import com.tom.rv2ide.utils.MemoryUsageWatcher
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashInfo
import com.tom.rv2ide.utils.flashSuccess
import com.tom.rv2ide.utils.resolveAttr
import com.tom.rv2ide.viewmodel.EditorViewModel
import com.tom.rv2ide.xml.resources.ResourceTableRegistry
import com.tom.rv2ide.xml.versions.ApiVersionsRegistry
import com.tom.rv2ide.xml.widgets.WidgetTableRegistry
import com.tom.rv2ide.setup.Setup
import com.tom.rv2ide.experimental.depsupdater.DependencyUpdaterDialog
import com.tom.rv2ide.preferences.internal.BuildPreferences.isKtIndexingNotificationEnabled
import java.io.File
import java.util.concurrent.ConcurrentHashMap
import kotlin.math.roundToInt
import kotlin.math.roundToLong
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.Job
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import org.greenrobot.eventbus.Subscribe
import org.greenrobot.eventbus.ThreadMode.MAIN
import org.slf4j.Logger
import org.slf4j.LoggerFactory
import io.github.mohammedbaqernull.seasonal.SeasonalEffects

/**
 * Base class for EditorActivity which handles most of the view related things.
 *
 * original @author Akash Yadav
 * @modification Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */
@Suppress("MemberVisibilityCanBePrivate")
abstract class BaseEditorActivity :
    EdgeToEdgeIDEActivity(), TabLayout.OnTabSelectedListener, DiagnosticClickListener {

  protected val mLifecycleObserver = EditorActivityLifecyclerObserver()
  protected var diagnosticInfoBinding: LayoutDiagnosticInfoBinding? = null
  protected var filesTreeFragment: FileTreeFragment? = null
  protected var editorBottomSheet: BottomSheetBehavior<out View?>? = null
  protected val memoryUsageWatcher = MemoryUsageWatcher()
  protected val pidToDatasetIdxMap = MutableIntIntMap(initialCapacity = 3)
  private val bottomSheetHeaderHideReasons = mutableSetOf<String>()
  private val overlayUiReasons = mutableSetOf<String>()
  private var overlayUiToken: String? = null
  private var bottomSheetCardVisibilitySnapshot: Int = View.VISIBLE
  private var bottomSheetHeaderVisibilitySnapshot: Int = View.VISIBLE

  private var autoSaveCoroutineJob: Job? = null
  private val autoSaveMutex = Mutex()
  private val pendingSaveFiles = ConcurrentHashMap<File, Boolean>()
  private val editorTextWatchers = ConcurrentHashMap<CodeEditorView, TextWatcher>()
  private val editorContentHashes = ConcurrentHashMap<CodeEditorView, Int>()
  private var lastAutoSaveCheck = 0L

  /** 项目标签条是否已绑定过监听（避免 onStart 重复添加）。 */
  private var projectTabsBound = false

  /** 正在切换项目标签；期间忽略标签条的选中回调，防止重入。 */
  private var isSwitchingProjectTab = false

  private lateinit var dependencyUpdater: DependencyUpdaterDialog

  var isDestroying = false
    protected set

  /** Editor activity's [CoroutineScope] for executing tasks in the background. */
  protected val editorActivityScope = CoroutineScope(Dispatchers.Default)

  internal var installationCallback: ApkInstallationSessionCallback? = null

  var uiDesignerResultLauncher: ActivityResultLauncher<Intent>? = null
  val editorViewModel by viewModels<EditorViewModel>()

  /**
   * 项目标签数据层。
   *
   * <p>activity-scoped：标签列表与活跃标签必须跨配置变更保留，且不能放进进程级 object
   * （会随 Activity 泄漏）。数据源是 `ProjectManagerImpl.sessionRegistry`，本类不维护副本。
   *
   * <p><b>必须用 factory</b>：`EditorTabsViewModel` 的构造参数有默认值但没有
   * `@JvmOverloads`，Kotlin 不会为它生成无参构造。直接用 `by viewModels<>()` 会在
   * 首次访问时抛 `RuntimeException: Cannot create an instance of class ...`——
   * 这是运行时错误，编译期查不出来。
   */
  val editorTabsViewModel: EditorTabsViewModel by viewModels {
    object : ViewModelProvider.Factory {
      @Suppress("UNCHECKED_CAST")
      override fun <T : ViewModel> create(modelClass: Class<T>): T =
          EditorTabsViewModel(ProjectManagerImpl.getInstance().sessionRegistry) as T
    }
  }

  internal var _binding: ActivityEditorBinding? = null
  val binding: ActivityEditorBinding
    get() = checkNotNull(_binding) { "Activity has been destroyed" }

  // 编辑界面的悬浮 AI 助手（可拖拽 FAB + 贴边面板）已于 2026-10-09 移除：
  // 入口改为侧栏标签页（AssistantSidebarAction / AssistantSidebarFragment），
  // 与 Git 客户端、文件树并列。悬浮形态的问题是它飘在代码上、且与编辑器争空间，
  // 而侧栏本就是 ACS 放「与编辑器并列的工具面板」的地方。
  // 全屏形态仍保留：AssistantFullscreenActivity 是独立窗口，从侧栏可再进全屏。

  /**
   * 编辑器内联 AI 补全的托管。
   *
   * <p>放在 Activity 而不是某个 Fragment 里：补全只取决于「当前打开哪个文件」，
   * 与任何面板是否显示无关。此前它挂在 ChatFragment 上，而那个 Fragment 只能由
   * 旧侧栏 AI 标签页创建，于是移除侧栏会让补全静默失效。
   */
  private var codeCompletion: com.tom.rv2ide.artificial.completion.CodeCompletionController? = null

  val content: ContentEditorBinding
    get() = binding.content

  override val subscribeToEvents: Boolean
    get() = true

  private val onBackPressedCallback: OnBackPressedCallback =
      object : OnBackPressedCallback(true) {
        override fun handleOnBackPressed() {
          // 悬浮助手已移除，返回键不再需要为它让路（原先这里先尝试收起面板）。
          // 侧栏助手由 EditorSidebarFragment 自己处理返回：抽屉开着时先关抽屉。
          if (binding.root.isDrawerOpen(GravityCompat.START)) {
            binding.root.closeDrawer(GravityCompat.START)
          } else if (editorBottomSheet?.state != BottomSheetBehavior.STATE_COLLAPSED) {
            editorBottomSheet?.setState(BottomSheetBehavior.STATE_COLLAPSED)
          } else if (binding.swipeReveal.isOpen) {
            binding.swipeReveal.close()
          } else {
            doConfirmProjectClose()
          }
        }
      }

  private var isReinitializingChart = false

  private val memoryUsageListener =
      MemoryUsageWatcher.MemoryUsageListener { memoryUsage ->
        // Check available memory before updating chart
        val runtime = Runtime.getRuntime()
        val usedMemory = runtime.totalMemory() - runtime.freeMemory()
        val maxMemory = runtime.maxMemory()
        val memoryUsagePercent = (usedMemory.toFloat() / maxMemory.toFloat()) * 100

        // Skip if already reinitializing to prevent loops
        if (isReinitializingChart) {
          return@MemoryUsageListener
        }

        memoryUsage.forEachValue { proc ->
          _binding?.memUsageView?.chart?.apply {
            try {
              val datasetIndex = pidToDatasetIdxMap[proc.pid]
              if (datasetIndex == null) {
                log.debug(
                    "Process ${proc.pid} (${proc.pname}) not found in dataset mapping, reinitializing chart"
                )
                // Reinitialize the chart with current processes
                isReinitializingChart = true
                resetMemUsageChart()
                isReinitializingChart = false
                return@forEachValue
              }

              val dataset =
                  (data.getDataSetByIndex(datasetIndex) as LineDataSet?)
                      ?: run {
                        log.warn(
                            "Dataset not found for process: ${proc.pid} (${proc.pname}) at index $datasetIndex, reinitializing chart"
                        )
                        // Reinitialize the chart with current processes
                        isReinitializingChart = true
                        resetMemUsageChart()
                        isReinitializingChart = false
                        return@forEachValue
                      }

              // Optimize memory usage by reusing entries
              val entries = dataset.entries
              val usageHistory = proc.usageHistory
              for (index in entries.indices) {
                if (index < usageHistory.size) {
                  entries[index].y =
                      byte2MemorySize(usageHistory[index], MemoryConstants.MB).toFloat()
                }
              }

              // Use StringBuilder to reduce string allocations
              val labelBuilder = StringBuilder(proc.pname.length + 20)
              labelBuilder.append(proc.pname)
              labelBuilder.append(" - ")
              labelBuilder.append(String.format("%.2fMB", entries.lastOrNull()?.y ?: 0f))
              dataset.label = labelBuilder.toString()

              dataset.notifyDataSetChanged()
              data.notifyDataChanged()
              notifyDataSetChanged()
              invalidate()
            } catch (e: Exception) {
              log.error("Error updating chart for process: ${proc.pname}", e)
            }
          }
        }
      }

  private var isImeVisible = false
  private var contentCardRealHeight: Int? = null
  private val editorSurfaceContainerBackground by lazy { resolveAttr(R.attr.colorSurfaceDim) }
  private val editorLayoutCorners by lazy {
    resources.getDimensionPixelSize(R.dimen.editor_container_corners).toFloat()
  }

  private var optionsMenuInvalidator: Runnable? = null

  companion object {

    @JvmStatic protected val PROC_IDE = "IDE"

    @JvmStatic protected val PROC_GRADLE_TOOLING = "Gradle Tooling"

    @JvmStatic protected val PROC_GRADLE_DAEMON = "Gradle Daemon"

    @JvmStatic protected val log: Logger = LoggerFactory.getLogger(BaseEditorActivity::class.java)

    private const val OPTIONS_MENU_INVALIDATION_DELAY = 150L
    private const val AUTO_SAVE_DELAY_MS = 2000L // 2 seconds

    const val EDITOR_CONTAINER_SCALE_FACTOR = 0.87f
    const val KEY_BOTTOM_SHEET_SHOWN = "editor_bottomSheetShown"
    const val KEY_STRING_EXT_HELPER = "editor_stringExtHelper"
  const val KEY_PROJECT_PATH = "saved_projectPath"

  /**
   * 启动/切换到某个项目时由 `MainActivity` 传入的项目根目录。
   *
   * <p>与 [KEY_PROJECT_PATH] 的区别：[KEY_PROJECT_PATH] 是**状态恢复**用的
   * （`onSaveInstanceState`），本常量是**显式导航**用的。多标签页下后者优先——
   * 用户点标签时意图明确，不应被旧状态覆盖。
   */
  const val EXTRA_PROJECT_PATH = "extra_projectPath"

  const val KEY_AUTO_SAVE_ENABLED = "auto_save_enabled"
    private const val BOTTOM_SHEET_HIDE_REASON_EDITOR_SEARCH = "editor_search_overlay"
  }

  protected abstract fun provideCurrentEditor(): CodeEditorView?

  protected abstract fun provideEditorAt(index: Int): CodeEditorView?

  protected abstract fun doOpenFile(file: File, selection: Range?)

  protected abstract fun doDismissSearchProgress()

  protected abstract fun getOpenedFiles(): List<OpenedFile>

  internal abstract fun doConfirmProjectClose()

  /**
   * Save a file. Subclasses can override this method to implement custom saving logic. Default
   * implementation attempts to save using the editor's save functionality.
   */
  protected abstract fun doSaveFile(editor: CodeEditorView): Boolean

  /** Check if auto-save is enabled in preferences */
  protected open fun isAutoSaveEnabled(): Boolean {
    return app.prefManager.getBoolean(KEY_AUTO_SAVE_ENABLED, true)
  }

  /** Check if string extractor helper is enabled */
  private fun isStringExtHelperEnabled(): Boolean {
    return app.prefManager.getBoolean(KEY_STRING_EXT_HELPER)
  }

  /** Auto-save TextWatcher implementation */
  private fun checkForContentChanges() {
    if (!isAutoSaveEnabled() || isDestroying) {
      return
    }

    try {
      val openedFiles = getOpenedFiles()
      val editors = mutableListOf<CodeEditorView>()

      for (i in openedFiles.indices) {
        val editor = provideEditorAt(i) ?: continue
        val file = editor.file ?: continue

        editors.add(editor)

        if (file.exists() && file.canWrite()) {
          val currentContent = editor.editor?.text?.toString() ?: ""
          val currentHash = currentContent.hashCode()
          val lastHash = editorContentHashes[editor] ?: 0

          if (currentHash != lastHash && currentContent.isNotEmpty()) {
            editorContentHashes[editor] = currentHash
            pendingSaveFiles[file] = true
            log.debug("Content changed, marked for auto-save: ${file.absolutePath}")
          }
        }
      }
    } catch (e: Exception) {
      // log.error("Error checking content changes", e)
    }
  }

  /** Start auto-save mechanism */
  private fun startAutoSave() {
    if (autoSaveCoroutineJob?.isActive == true) {
      return
    }

    autoSaveCoroutineJob =
        editorActivityScope.launch {
          while (!isDestroying) {
            try {
              delay(AUTO_SAVE_DELAY_MS)

              if (isAutoSaveEnabled() && !isDestroying) {
                withContext(Dispatchers.Main) { checkForContentChanges() }

                delay(100)

                if (pendingSaveFiles.isNotEmpty()) {
                  performAutoSave()
                }
              }
            } catch (e: Exception) {
              if (!isDestroying) {
                log.error("Error in auto-save coroutine", e)
              }
              break
            }
          }
        }

    log.debug("Auto-save mechanism started")
  }

  /** Stop auto-save mechanism */
  private fun stopAutoSave() {
    autoSaveCoroutineJob?.cancel()
    autoSaveCoroutineJob = null
    log.debug("Auto-save mechanism stopped")
  }

  /** Perform auto-save for all pending files */
  private suspend fun performAutoSave() {
    if (pendingSaveFiles.isEmpty() || isDestroying) {
      return
    }

    autoSaveMutex.withLock {
      val filesToSave = pendingSaveFiles.keys.toList()
      pendingSaveFiles.clear()

      for (file in filesToSave) {
        try {
          val editor = withContext(Dispatchers.Main) { findEditorForFile(file) }

          if (editor != null && !isDestroying) {
            // 磁盘上有比编辑器更新的内容（AI 工具等外部写入）且用户还有未保存改动时
            // 自动保存必须让路：否则会把编辑器 buffer（旧内容）整段写回，静默覆盖
            // 外部改动。用户下一次编辑或手动保存即解除（见 CodeEditorView 的该标志）。
            if (editor.hasExternalDiskChange) {
              log.debug("Skipping auto-save for externally-changed file: ${file.absolutePath}")
              continue
            }
            val currentContent =
                withContext(Dispatchers.Main) { editor.editor?.text?.toString() ?: "" }

            if (currentContent.isNotEmpty()) {
              val fileContent =
                  withContext(Dispatchers.IO) {
                    try {
                      if (file.exists()) file.readText() else ""
                    } catch (e: Exception) {
                      ""
                    }
                  }

              if (currentContent != fileContent) {
                val saveSuccess =
                    withContext(Dispatchers.IO) {
                      try {
                        file.writeText(currentContent)
                        true
                      } catch (e: Exception) {
                        log.error("Failed to auto-save file: ${file.absolutePath}", e)
                        false
                      }
                    }

                if (saveSuccess) {
                  withContext(Dispatchers.Main) { showAutoSaveIndicator(file.name) }
                }
              }
            }
          }
        } catch (e: Exception) {
          log.error("Error processing auto-save for file: ${file.absolutePath}", e)
        }
      }
    }
  }

  /** Fallback method to save file directly when SaveFileAction fails */
  private fun fallbackSaveFile(editor: CodeEditorView, content: String) {
    try {
      val file = editor.file
      if (file != null && file.exists() && file.canWrite()) {
        file.writeText(content)
        log.debug("Fallback save successful for: ${file.absolutePath}")
        showAutoSaveIndicator(file.name)
      }
    } catch (e: Exception) {
      log.error("Fallback save failed for: ${editor.file?.absolutePath}", e)
    }
  }

  /** Save all pending files immediately using SaveFileAction */
  protected fun saveAllPendingFiles() {
    if (pendingSaveFiles.isEmpty()) {
      return
    }

    editorActivityScope.launch { performAutoSave() }
  }

  /** Find the editor instance for a given file */
  private fun findEditorForFile(file: File): CodeEditorView? {
    val openedFiles = getOpenedFiles()
    for (i in openedFiles.indices) {
      val editor = provideEditorAt(i)
      if (editor?.file?.absolutePath == file.absolutePath) {
        return editor
      }
    }
    return null
  }

  /** Show a subtle indicator that a file was auto-saved */
  private fun showAutoSaveIndicator(fileName: String) {
    // Update status to show auto-save happened
    val statusText = "Auto-saved: $fileName"
    doSetStatus(statusText, android.view.Gravity.CENTER)

    // Clear the status after a short delay
    ThreadUtils.runOnUiThreadDelayed(
        {
          if (!isDestroying) {
            doSetStatus("", android.view.Gravity.START)
          }
        },
        1500,
    )
  }

  /** Initialize auto-save for an editor (alternative to TextWatcher) */
  protected fun initializeAutoSaveForEditor(editor: CodeEditorView) {
    if (!isAutoSaveEnabled()) {
      return
    }

    // Initialize content hash for change detection
    try {
      val currentContent = editor.editor?.text?.toString() ?: ""
      editorContentHashes[editor] = currentContent.hashCode()
      log.debug("Initialized auto-save for file: ${editor.file?.absolutePath}")
    } catch (e: Exception) {
      log.error("Failed to initialize auto-save for editor", e)
    }
  }

  protected fun cleanupAutoSaveForEditor(editor: CodeEditorView) {
    editorContentHashes.remove(editor)

    // Remove from pending saves if present
    val file = editor.file
    if (file != null) {
      pendingSaveFiles.remove(file)
    }

    log.debug("Cleaned up auto-save for file: ${editor.file?.absolutePath}")
  }

  /** Called when manual save is triggered to sync with auto-save state */
  open fun onManualSave() {
    pendingSaveFiles.clear()

    try {
      val openedFiles = getOpenedFiles()
      for (i in openedFiles.indices) {
        val editor = provideEditorAt(i)
        if (editor != null) {
          val currentContent = editor.editor?.text?.toString() ?: ""
          editorContentHashes[editor] = currentContent.hashCode()
          // 手动保存 = 用户明确选择「以编辑器内容为准」，外部冲突随之解除。
          editor.clearExternalConflict()
        }
      }
      log.debug("Manual save completed, auto-save state synchronized")
    } catch (e: Exception) {
      log.error("Error updating content hash after manual save", e)
    }
  }

  /** Called when a new editor is created or file is opened */
  protected fun onEditorCreated(editor: CodeEditorView) {
    initializeAutoSaveForEditor(editor)
  }

  /** Called when an editor is closed or destroyed */
  protected fun onEditorDestroyed(editor: CodeEditorView) {
    cleanupAutoSaveForEditor(editor)
  }

  protected fun onFileLoaded(editor: CodeEditorView, file: File) {
      if (file.name == "build.gradle.kts" || file.name == "build.gradle") {
          log.debug("Build file detected: ${file.name}, setting up dependency updater")
          setupDependencyUpdater()
      }
  }
  
  protected open fun preDestroy() {
    _binding = null

    optionsMenuInvalidator?.also { ThreadUtils.getMainHandler().removeCallbacks(it) }

    optionsMenuInvalidator = null

    installationCallback?.destroy()
    installationCallback = null
    SeasonalEffects.setSnowflakeCount(20)

    if (isDestroying) {
      saveAllPendingFiles()
      stopAutoSave()

      // Clear content hashes and pending files
      editorContentHashes.clear()
      editorTextWatchers.clear()
      pendingSaveFiles.clear()

      try {
        val openedFiles = getOpenedFiles()
        for (i in openedFiles.indices) {
          provideEditorAt(i)?.editor?.release()
        }
      } catch (e: Exception) {
        log.warn("Failed to release editors: ${e.message}")
      }
      
      try {
        memoryUsageWatcher.stopWatching(true)
        memoryUsageWatcher.listener = null
      } catch (e: Exception) {
        log.warn("Failed to stop memory monitoring: ${e.message}")
      }
      editorActivityScope.cancelIfActive("Activity is being destroyed")
    }

    // 侧栏助手是 Fragment，随侧栏视图销毁自行 dispose（见 AssistantSidebarFragment.onDestroyView），
    // 此处不再需要为悬浮助手做清理。

    // 补全：编辑器视图即将销毁，彻底释放，避免监听器泄漏。
    codeCompletion?.dispose()
    codeCompletion = null
  }

  protected open fun postDestroy() {
    if (isDestroying) {
      Lookup.getDefault().unregisterAll()
      ApiVersionsRegistry.getInstance().clear()
      ResourceTableRegistry.getInstance().clear()
      WidgetTableRegistry.getInstance().clear()
    }
  }

  override fun bindLayout(): View {
    this._binding = ActivityEditorBinding.inflate(layoutInflater)
    this.diagnosticInfoBinding = this.content.diagnosticInfo
    return this.binding.root
  }

  override fun onApplyWindowInsets(insets: WindowInsetsCompat) {
    super.onApplyWindowInsets(insets)
    val height = contentCardRealHeight ?: return
    val imeInsets = insets.getInsets(WindowInsetsCompat.Type.ime())

    _binding?.content?.bottomSheet?.setImeVisible(imeInsets.bottom > 0)

    val isImeVisible = imeInsets.bottom > 0
    if (this.isImeVisible != isImeVisible) {
      this.isImeVisible = isImeVisible
      onSoftInputChanged()
    }
  }

override fun onApplySystemBarInsets(insets: Insets) {
    super.onApplySystemBarInsets(insets)
    this._binding?.apply {
      drawerSidebar.getFragment<EditorSidebarFragment>().onApplyWindowInsets(insets)

      content.apply {
        // editorAppBarLayout.updatePadding(top = insets.top)  // THIS IS THE PROBLEM!
        editorToolbar.updatePaddingRelative(
            start = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm) + insets.left,
            end = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm) + insets.right,
        )
      }
    }
}

  @Subscribe(threadMode = MAIN)
  open fun onInstallationResult(event: InstallationResultEvent) {
    val intent = event.intent
    if (isDestroying) {
      return
    }

    val packageName = onResult(this, intent) ?: return

    if (BuildPreferences.launchAppAfterInstall) {
      IntentUtils.launchApp(this, packageName)
      return
    }

    Snackbar.make(content.realContainer, string.msg_action_open_application, Snackbar.LENGTH_LONG)
        .setAction(string.yes) { IntentUtils.launchApp(this, packageName) }
        .show()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    enableEdgeToEdge()
    WindowCompat.setDecorFitsSystemWindows(window, false)

    this.optionsMenuInvalidator = Runnable { super.invalidateOptionsMenu() }

    registerLanguageServers(this)

    // 项目来源优先级：显式导航（EXTRA_PROJECT_PATH）> 状态恢复（KEY_PROJECT_PATH）。
    // 多标签页下，用户点标签的意图必须压过被系统回收前的旧状态。
    val intentProjectPath = intent?.getStringExtra(EXTRA_PROJECT_PATH)
    val savedProjectPath = savedInstanceState?.getString(KEY_PROJECT_PATH)
    when {
      intentProjectPath != null -> openProjectSession(intentProjectPath)
      savedProjectPath != null -> openProjectSession(savedProjectPath)
      else -> {}
    }

    // 捕获本编辑器所属项目：onPause 里会话会先关闭，之后写 openedFiles 缓存时
    // 全局单例已经没有项目了（见 EditorViewModel.projectDir 的说明）。
    // 仅在尚为空时写入：配置变更重建 Activity 时保留首次捕获的路径。
    if (editorViewModel.projectDir == null) {
      editorViewModel.projectDir = IProjectManager.getInstance().projectDirOrNull
    }

    editorTabsViewModel.refresh()
    observeProjectTabs()

    onBackPressedDispatcher.addCallback(this, onBackPressedCallback)
    lifecycle.addObserver(mLifecycleObserver)

    setSupportActionBar(content.editorToolbar)
    supportActionBar?.setDisplayShowTitleEnabled(false)

    setupDrawers()
    content.tabs.addOnTabSelectedListener(this)

    setupViews()

    setupContainers()
    setupDiagnosticInfo()

    ViewCompat.setOnApplyWindowInsetsListener(binding.root) { view, windowInsets ->
        val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

        binding.content.editorToolbar.updatePaddingRelative(
            start = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm) + systemBars.left,
            end = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm) + systemBars.right,
        )
        windowInsets
    }
    
    
    uiDesignerResultLauncher =
        registerForActivityResult(StartActivityForResult(), this::handleUiDesignerResult)

    setupMemUsageChart()
    watchMemory()

    // Start auto-save mechanism
    startAutoSave()
    
    SeasonalEffects.setSnowflakeCount(0)
    // Initialize lsp setup
    //
    // 无项目时跳过：此时 `projectDir` 的 getter 会抛 IllegalStateException
    // （"Path has not been set."），直接把 Activity 启动搞崩——实测 force-stop 后直接
    // 深链 EditorActivityKt（无项目）必崩在 onCreate。编辑器页本身仍要能打开（空状态），
    // 所以这里只是跳过 LSP 扫描，不拦截启动。
    val projectDirOrNull = runCatching { ProjectManagerImpl.getInstance().projectDir }.getOrNull()
    if (projectDirOrNull != null) {
      val setup = Setup(this)
      setup.scanProjectForLanguageServers(projectDirOrNull) { isSuccessfullyInstalled ->
        if (isSuccessfullyInstalled) {
          flashSuccess("Installation succeeded")
          if (!editorViewModel.isInitializing) {
            flashInfo("Reinitializing project...")
            (this as? ProjectHandlerActivity)?.initializeProject()
          }
        }
      }
    }

    if (BuildPreferences.isKtIndexingNotificationEnabled) {
      // Use IndexingBanner to show progress
      val indexingBanner = IndexingBanner(this)
      
      lifecycleScope.launch {
        LogStream.outputFlow.collect { logMessage ->
          if (Index.isIndexing() && !Initialization.isProjectInitializing.value) {
            indexingBanner.updateMessage(logMessage)
          }
        }
      }
      
      lifecycleScope.launch {
        combine(
          Initialization.isProjectInitializing,
          Index.isProjectIndexing
        ) { isInitializing, isIndexing ->
          !isInitializing && isIndexing
        }.collect { shouldShowIndexing ->
          if (shouldShowIndexing) {
            indexingBanner.show()
          } else {
            indexingBanner.hide()
          }
        }
      }
    }
    
    
  }

  private fun setupDependencyUpdater() {
      if (BuildPreferences.isDependenciesUpdaterEnabled) {
        // 无项目时 projectDir 会抛异常（同 onCreate 的说明）。
        val projectDir =
            runCatching { ProjectManagerImpl.getInstance().projectDir }.getOrNull() ?: return
        
        val buildFile = findModuleBuildFile(projectDir)
        val tomlFile = findLibsVersionsToml(projectDir)
        
        if (buildFile == null) {
            log.debug("No module-level build file found for dependency updater")
            return
        }
        
        log.debug("Setting up dependency updater with build file: ${buildFile.absolutePath}")
        
        dependencyUpdater = DependencyUpdaterDialog(
            context = this,
            lifecycleOwner = this,
            buildGradleFile = buildFile,
            libsVersionsTomlFile = tomlFile,
            onDependenciesUpdated = {
                val currentFile = provideCurrentEditor()?.file
                if (currentFile != null && currentFile.absolutePath == buildFile.absolutePath) {
                    provideCurrentEditor()?.editor?.text?.let { text ->
                        val updatedContent = buildFile.readText()
                        text.delete(0, 0, text.lineCount - 1, text.getColumnCount(text.lineCount - 1))
                        text.insert(0, 0, updatedContent)
                    }
                }
            }
        )
        
        log.debug("Calling checkForUpdates()")
        dependencyUpdater.checkForUpdates()
      }
  }
  
  private fun findModuleBuildFile(projectDir: File): File? {
      val possibleNames = listOf("build.gradle.kts", "build.gradle")
      
      projectDir.listFiles()?.forEach { file ->
          if (file.isDirectory && !file.name.startsWith(".")) {
              for (name in possibleNames) {
                  val buildFile = File(file, name)
                  if (buildFile.exists() && buildFile.isFile) {
                      try {
                          val content = buildFile.readText()
                          if (content.contains("android {") && 
                              (content.contains("namespace") || content.contains("applicationId"))) {
                              log.debug("Found module build file: ${buildFile.absolutePath}")
                              return buildFile
                          }
                      } catch (e: Exception) {
                          log.warn("Failed to read build file: ${buildFile.absolutePath}", e)
                      }
                  }
              }
          }
      }
      
      for (name in possibleNames) {
          val buildFile = File(projectDir, name)
          if (buildFile.exists() && buildFile.isFile) {
              log.debug("Found root build file: ${buildFile.absolutePath}")
              return buildFile
          }
      }
      
      log.warn("No module-level build file found in project directory")
      return null
  }
  
  private fun findLibsVersionsToml(projectDir: File): File? {
      val tomlFile = File(projectDir, "gradle/libs.versions.toml")
      if (tomlFile.exists() && tomlFile.isFile) {
          log.debug("Found toml file: ${tomlFile.absolutePath}")
          return tomlFile
      }
      log.debug("No libs.versions.toml file found")
      return null
  }
    
  private fun onSwipeRevealDragProgress(progress: Float) {
    _binding?.apply {
      contentCard.progress = progress
      val insetsTop = systemBarInsets?.top ?: 0
      // content.editorAppBarLayout.updatePadding(top = (insetsTop * (1f - progress)).roundToInt())
      memUsageView.chart.updateLayoutParams<ViewGroup.MarginLayoutParams> {
        topMargin = (insetsTop * progress).roundToInt()
      }
    }
  }

  private fun setupMemUsageChart() {
    binding.memUsageView.chart.apply {
      val colorAccent = resolveAttr(R.attr.colorAccent)

      isDragEnabled = false
      description.isEnabled = false
      xAxis.axisLineColor = colorAccent
      axisRight.axisLineColor = colorAccent

      setPinchZoom(false)
      setBackgroundColor(editorSurfaceContainerBackground)
      setDrawGridBackground(true)
      setScaleEnabled(true)

      axisLeft.isEnabled = false
      axisRight.valueFormatter =
          object : IAxisValueFormatter {
            override fun getFormattedValue(value: Float, axis: AxisBase?): String {
              return "%dMB".format(value.roundToLong())
            }
          }

      // Register chart for memory cleanup
      (application as? com.tom.rv2ide.app.IDEApplication)
          ?.getChartCleanupTask()
          ?.registerChart(this)
    }
  }

  private fun watchMemory() {
    try {
      memoryUsageWatcher.listener = memoryUsageListener
      memoryUsageWatcher.watchProcess(Process.myPid(), PROC_IDE)
    } catch (e: Exception) {
      log.warn("Failed to start memory monitoring: ${e.message}")
    }

    // Watch for gradle tooling processes
    watchGradleProcesses()

    resetMemUsageChart()
  }

  private fun watchGradleProcesses() {
    log.info("Gradle process monitoring disabled")
  }

  protected fun resetMemUsageChart() {
    try {
      val processes = memoryUsageWatcher.getMemoryUsages()

      // Clear existing dataset mapping
      pidToDatasetIdxMap.clear()

      val datasets =
          Array(processes.size) { index ->
            LineDataSet(
                List(MemoryUsageWatcher.MAX_USAGE_ENTRIES) { Entry(it.toFloat(), 0f) },
                processes[index].pname,
            )
          }

      val bgColor = editorSurfaceContainerBackground
      val textColor = resolveAttr(R.attr.colorOnSurface)

      for ((index, proc) in processes.withIndex()) {
        val dataset = datasets[index]
        dataset.color = getMemUsageLineColorFor(proc)
        dataset.setDrawIcons(false)
        dataset.setDrawCircles(false)
        dataset.setDrawCircleHole(false)
        dataset.setDrawValues(false)
        dataset.formLineWidth = 1f
        dataset.formSize = 15f
        dataset.isHighlightEnabled = false

        // Map process ID to dataset index
        pidToDatasetIdxMap[proc.pid] = index
        log.debug("Mapped process ${proc.pid} (${proc.pname}) to dataset index $index")
      }

      binding.memUsageView.chart.setBackgroundColor(bgColor)

      binding.memUsageView.chart.apply {
        data = LineData(*datasets)
        axisRight.textColor = textColor
        axisLeft.textColor = textColor
        legend.textColor = textColor

        data.setValueTextColor(textColor)
        setBackgroundColor(bgColor)
        setGridBackgroundColor(bgColor)
        notifyDataSetChanged()
        invalidate()
      }

      log.info("Memory usage chart initialized with ${processes.size} processes")
    } catch (e: Exception) {
      log.warn("Failed to reset memory usage chart: ${e.message}")
    }
  }

  private fun getMemUsageLineColorFor(proc: MemoryUsageWatcher.ProcessMemoryInfo): Int {
    return when (proc.pname) {
      PROC_IDE -> Color.BLUE
      PROC_GRADLE_TOOLING -> Color.RED
      PROC_GRADLE_DAEMON -> Color.GREEN
      "Gradle" -> Color.YELLOW // Handle Gradle processes
      "GradleDaemon" -> Color.GREEN // Handle Gradle daemon processes
      "GradleJava" -> Color.MAGENTA // Handle Gradle Java processes
      "Java" -> Color.CYAN // Handle Java processes
      else -> Color.GRAY // Default color for unknown processes
    }
  }

  override fun onPause() {
    super.onPause()

    // Save all pending files before pausing
    saveAllPendingFiles()

    try {
      memoryUsageWatcher.listener = null
      memoryUsageWatcher.stopWatching(false)
    } catch (e: Exception) {
      log.warn("Failed to pause memory monitoring: ${e.message}")
    }

    this.isDestroying = isFinishing
    getFileTreeFragment()?.saveTreeState()

    // 只停轮询与监听，不 cleanup：Activity 可能只是暂时不可见（切后台、
    // 弹出别的界面），补全监听挂在编辑器上，回来时仍然有效。
    codeCompletion?.stop()
  }

  /**
   * 收到新的导航意图（多标签页切项目）。
   *
   * <p>`MainActivity.openProject` 用 `SINGLE_TOP` 启动编辑器，已存在时走这里。必须先
   * `setIntent` 再读 extra，否则后续 `onSaveInstanceState` 会拿着旧 intent。
   */
  override fun onNewIntent(intent: Intent) {
    super.onNewIntent(intent)
    setIntent(intent)

    val path = intent.getStringExtra(EXTRA_PROJECT_PATH) ?: return
    // 外部可能直接改了会话表（MainActivity 在启动前调用了 switchTo/openSession），
    // 所以先同步标签列表。
    editorTabsViewModel.refresh()
    switchProjectTab(path)
  }

  override fun onResume() {
    super.onResume()
    if (_binding != null) {
      setOverlayUiReason("drawer-restored",
          binding.editorDrawerLayout.isDrawerVisible(binding.startNav))
      val state = editorBottomSheet?.state
      setOverlayUiReason("output-sheet", state != null &&
          state != BottomSheetBehavior.STATE_COLLAPSED && state != BottomSheetBehavior.STATE_HIDDEN)
    }
    syncOverlayUiSuppression()
    invalidateOptionsMenu()

    // 抽屉与底栏按各自可见性让位，回前台保留助手原先窗口形态。
    com.tom.rv2ide.services.AssistantOverlayService.restoreIfEnabled(this)

    try {
      memoryUsageWatcher.listener = memoryUsageListener
      memoryUsageWatcher.startWatching()
    } catch (e: Exception) {
      log.warn("Failed to resume memory monitoring: ${e.message}")
    }

    // Watch for gradle processes
    watchGradleProcesses()

    // Restart auto-save if it was stopped
    if (autoSaveCoroutineJob?.isActive != true) {
      startAutoSave()
    }

    try {
      getFileTreeFragment()?.listProjectFiles()
    } catch (th: Throwable) {
      log.error("Failed to update files list", th)
      flashError(string.msg_failed_list_files)
    }

    // 代码补全：补全挂载在编辑器视图上，重新可见时恢复轮询与偏好监听。
    //
    // 需要 IEditorHandler 才能取到「当前编辑器」。本项目里 BaseEditorActivity 的唯一
    // 子类链就是 EditorHandlerActivity，但这里仍然做类型检查而不是强制转换——子类层级
    // 变动时应当降级为「没有补全」，而不是在 onResume 抛 ClassCastException 让界面崩掉。
    val completionHost = this as? com.tom.rv2ide.interfaces.IEditorHandler
    if (completionHost != null) {
      (codeCompletion
              ?: com.tom.rv2ide.artificial.completion.CodeCompletionController(
                      this,
                      object : com.tom.rv2ide.artificial.completion.CodeCompletionController.Host {
                        override fun currentCodeEditor() = completionHost.getCurrentEditor()
                      },
                      lifecycleScope,
                  )
                  .also { codeCompletion = it })
          .start()
    }
  }

  override fun onStop() {
    super.onStop()

    saveAllPendingFiles()

    checkIsDestroying()
    com.tom.rv2ide.services.AssistantOverlayService.releaseUiSuppression(overlayUiToken)
    overlayUiToken = null
  }

  override fun onDestroy() {
    checkIsDestroying()
    preDestroy()
    super.onDestroy()
    postDestroy()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    // Save all pending files before saving instance state
    saveAllPendingFiles()

    // 存**本 Activity 所属项目**而不是全局活跃项目：多标签页下 Activity 存活期间
    // 全局活跃指针可能已被别的入口改过，存全局值会在恢复时打开错误的项目。
    (editorViewModel.projectDir ?: IProjectManager.getInstance().projectDirOrNull)
        ?.absolutePath
        ?.let { outState.putString(KEY_PROJECT_PATH, it) }
    super.onSaveInstanceState(outState)
  }

  override fun invalidateOptionsMenu() {
    val mainHandler = ThreadUtils.getMainHandler()
    optionsMenuInvalidator?.also {
      mainHandler.removeCallbacks(it)
      mainHandler.postDelayed(it, OPTIONS_MENU_INVALIDATION_DELAY)
    }
  }

  override fun onTabSelected(tab: Tab) {
      val position = tab.position
      editorViewModel.displayedFileIndex = position
  
      val editorView = provideEditorAt(position)!!
      editorView.onEditorSelected()
  
      // 编辑器异步读盘尚未完成时 file 仍为空，标签身份以已打开文件列表为准。
      val file = editorViewModel.getOpenedFiles().getOrNull(position) ?: editorView.file
      editorViewModel.setCurrentFile(position, file)
      refreshSymbolInput(editorView)
      invalidateOptionsMenu()
  
      initializeAutoSaveForEditor(editorView)
  }

  override fun onTabUnselected(tab: Tab) {}

  override fun onTabReselected(tab: Tab) {
    createMenu(this, tab.view, EDITOR_FILE_TABS, true).show()
  }

  override fun onGroupClick(group: DiagnosticGroup?) {
    if (group?.file?.exists() == true && FileUtils.isUtf8(group.file)) {
      doOpenFile(group.file, null)
      hideBottomSheet()
    }
  }

  override fun onDiagnosticClick(file: File, diagnostic: DiagnosticItem) {
    doOpenFile(file, diagnostic.range)
    hideBottomSheet()
  }

  open fun handleSearchResults(map: Map<File, List<SearchResult>>?) {
    val results = map ?: emptyMap()
    setSearchResultAdapter(
        SearchListAdapter(
            results,
            { file ->
              doOpenFile(file, null)
              hideBottomSheet()
            },
        ) { match ->
          doOpenFile(match.file, match)
          hideBottomSheet()
        }
    )

    showSearchResults()
    doDismissSearchProgress()
  }

  open fun setSearchResultAdapter(adapter: SearchListAdapter) {
    content.bottomSheet.setSearchResultAdapter(adapter)
  }

  open fun setDiagnosticsAdapter(adapter: DiagnosticsAdapter) {
    content.bottomSheet.setDiagnosticsAdapter(adapter)
  }

  open fun hideBottomSheet() {
    if (editorBottomSheet?.state != BottomSheetBehavior.STATE_COLLAPSED) {
      editorBottomSheet?.state = BottomSheetBehavior.STATE_COLLAPSED
      content.bottomSheet.binding.headerContainer.visibility = View.VISIBLE
    }
  }

  open fun showSearchResults() {
    if (editorBottomSheet?.state != BottomSheetBehavior.STATE_EXPANDED) {
      editorBottomSheet?.state = BottomSheetBehavior.STATE_EXPANDED
    }
  
    val index =
        content.bottomSheet.pagerAdapter.findIndexOfFragmentByClass(
            SearchResultFragment::class.java
        )
  
    if (index >= 0 && index < content.bottomSheet.binding.tabs.tabCount) {
      content.bottomSheet.binding.tabs.getTabAt(index)?.select()
      content.bottomSheet.binding.headerContainer.visibility = View.GONE
    }
  }

  open fun handleDiagnosticsResultVisibility(errorVisible: Boolean) {
    content.bottomSheet.handleDiagnosticsResultVisibility(errorVisible)
  }

  open fun handleSearchResultVisibility(errorVisible: Boolean) {
    content.bottomSheet.handleSearchResultVisibility(errorVisible)
  }

  open fun showFirstBuildNotice() {
    newMaterialDialogBuilder(this)
        .setPositiveButton(android.R.string.ok, null)
        .setTitle(string.title_first_build)
        .setMessage(string.msg_first_build)
        .setCancelable(false)
        .create()
        .show()
  }

  open fun getFileTreeFragment(): FileTreeFragment? {
    // 侧栏页面由 EditorSidebarFragment 用**它的 childFragmentManager** 添加，tag 是
    // 动作 id（`ide.editor.sidebar.fileTree`），不是 FileTreeFragment.TAG
    // （那个常量对应旧布局里的静态 fragment）。
    //
    // 这里必须递归查找所有 childFragmentManager：直接查 Activity 的 manager 永远返回
    // null，导致切换项目后文件树不刷新（切项目不重建 Activity，onResume 也不会再触发）。
    findFileTreeFragment(supportFragmentManager)?.let {
      filesTreeFragment = it
      return it
    }
    return filesTreeFragment
  }

  private fun findFileTreeFragment(manager: FragmentManager): FileTreeFragment? {
    manager.fragments.forEach { fragment ->
      if (fragment is FileTreeFragment) {
        return fragment
      }
      if (fragment.isAdded) {
        findFileTreeFragment(fragment.childFragmentManager)?.let {
          return it
        }
      }
    }
    return null
  }

  /** 递归查找侧栏里的助手页（与 [getFileTreeFragment] 同样的 childFragmentManager 原因）。 */
  private fun findAssistantSidebarFragment(
      manager: FragmentManager
  ): com.tom.rv2ide.fragments.sidebar.AssistantSidebarFragment? {
    manager.fragments.forEach { fragment ->
      if (fragment is com.tom.rv2ide.fragments.sidebar.AssistantSidebarFragment) {
        return fragment
      }
      if (fragment.isAdded) {
        findAssistantSidebarFragment(fragment.childFragmentManager)?.let {
          return it
        }
      }
    }
    return null
  }

  private fun hasNativeFiles(projectRoot: File): Boolean {
    // 旧模板放在 jni/，当前的 C++ 模板放在 cpp/；工程根与 app 模块两种布局都查。
    val roots =
        listOf(
            File(projectRoot, "app/src/main/jni"),
            File(projectRoot, "app/src/main/cpp"),
            File(projectRoot, "src/main/jni"),
            File(projectRoot, "src/main/cpp"),
        )
    return roots.any { File(it, "Android.mk").exists() || File(it, "CMakeLists.txt").exists() }
  }

  /** 不钉 NDK 版本：`ndk/<version>/ndk-build` 存在即可用（此前写死 28.2.13676358）。 */
  private fun isNdkInstalled(): Boolean {
    val versions = File(Environment.ANDROID_HOME, "ndk").listFiles() ?: return false
    return versions.any { it.isDirectory && File(it, "ndk-build").isFile }
  }

  private fun showNdkNotInstalledDialog(context: Context, onDismiss: () -> Unit = {}) {
    MaterialAlertDialogBuilder(context)
        .setTitle("NDK Not Found")
        .setMessage(
            "No usable NDK was found.\n\n" +
                "Native code features will be disabled for this project.\n\n" +
                "To enable native development, install an NDK from " +
                "Settings → SDK manager (or run 'idesetup -y -c -wn' in a terminal)."
        )
        .setPositiveButton("OK") { dialog, _ ->
          dialog.dismiss()
          onDismiss()
        }
        .setCancelable(false)
        .show()
  }

  fun doSetStatus(text: CharSequence, @GravityInt gravity: Int) {
    editorViewModel.statusText = text
    editorViewModel.statusGravity = gravity
  }

  fun refreshSymbolInput() {
    provideCurrentEditor()?.also { refreshSymbolInput(it) }
  }

  fun refreshSymbolInput(editor: CodeEditorView) {
    content.bottomSheet.refreshSymbolInput(editor)
  }

  private fun setOverlayUiReason(reason: String, visible: Boolean) {
    val changed = if (visible) overlayUiReasons.add(reason) else overlayUiReasons.remove(reason)
    if (changed) syncOverlayUiSuppression()
  }

  private fun syncOverlayUiSuppression() {
    val shouldSuppress =
        (overlayUiReasons.isNotEmpty() || bottomSheetHeaderHideReasons.isNotEmpty()) &&
            lifecycle.currentState.isAtLeast(androidx.lifecycle.Lifecycle.State.STARTED)
    if (shouldSuppress && overlayUiToken == null) {
      overlayUiToken =
          com.tom.rv2ide.services.AssistantOverlayService.acquireUiSuppression("editor-ui")
    } else if (!shouldSuppress) {
      com.tom.rv2ide.services.AssistantOverlayService.releaseUiSuppression(overlayUiToken)
      overlayUiToken = null
    }
  }

  protected fun requestBottomSheetHeaderHide(reason: String) {
    runOnUiThread {
      if (_binding == null) {
        return@runOnUiThread
      }
      val wasAdded = bottomSheetHeaderHideReasons.add(reason)
      syncOverlayUiSuppression()
      if (!wasAdded || bottomSheetHeaderHideReasons.size > 1) {
        return@runOnUiThread
      }
      val bottomSheetBinding = content.bottomSheet.binding
      bottomSheetCardVisibilitySnapshot = bottomSheetBinding.cardView.visibility
      bottomSheetHeaderVisibilitySnapshot = bottomSheetBinding.headerContainer.visibility
      bottomSheetBinding.cardView.visibility = View.INVISIBLE
      bottomSheetBinding.headerContainer.visibility = View.INVISIBLE
    }
  }

  protected fun releaseBottomSheetHeaderHide(reason: String) {
    runOnUiThread {
      if (_binding == null) {
        return@runOnUiThread
      }
      val wasRemoved = bottomSheetHeaderHideReasons.remove(reason)
      syncOverlayUiSuppression()
      if (!wasRemoved || bottomSheetHeaderHideReasons.isNotEmpty()) {
        return@runOnUiThread
      }
      val bottomSheetBinding = content.bottomSheet.binding
      bottomSheetBinding.cardView.visibility = bottomSheetCardVisibilitySnapshot
      bottomSheetBinding.headerContainer.visibility = bottomSheetHeaderVisibilitySnapshot
    }
  }

  fun onEditorSearchVisibilityChanged(isVisible: Boolean) {
    if (isVisible) {
      requestBottomSheetHeaderHide(BOTTOM_SHEET_HIDE_REASON_EDITOR_SEARCH)
    } else {
      releaseBottomSheetHeaderHide(BOTTOM_SHEET_HIDE_REASON_EDITOR_SEARCH)
    }
  }

  private fun checkIsDestroying() {
    if (!isDestroying && isFinishing) {
      isDestroying = true
    }
  }

  /**
   * 在编辑器里打开（或切到）布局并启动设计器。缓冲尚未读完时不传内容，由设计器读磁盘；
   * 写回时的指纹校验发生在设计器返回之后，那时缓冲已就绪。
   */
  fun openUiDesigner(file: File) {
    val editorHandler = this as? IEditorHandler ?: return
    val editor = editorHandler.openFile(file)?.editor ?: return
    val xml = editor.text.toString().takeIf { editor.file != null }
    if (xml != null && xml.length > UIDesignerActivity.MAX_XML_LENGTH) {
      flashError(getString(DesignerR.string.designer_xml_too_large))
      return
    }
    val intent = Intent(this, UIDesignerActivity::class.java)
        .putExtra(UIDesignerActivity.EXTRA_FILE, file.absolutePath)
    xml?.let { intent.putExtra(UIDesignerActivity.EXTRA_XML, it) }
    uiDesignerResultLauncher?.launch(intent)
  }

  private fun handleUiDesignerResult(result: ActivityResult) {
    if (result.resultCode != RESULT_OK) return
    val data = result.data ?: return
    val file = data.getStringExtra(UIDesignerActivity.EXTRA_FILE)?.let(::File) ?: return
    val next = data.getStringExtra(UIDesignerActivity.RESULT_NEXT_FILE)?.let(::File)
    val xml = data.getStringExtra(UIDesignerActivity.RESULT_GENERATED_XML)
    val editorHandler = this as? IEditorHandler ?: return
    lifecycleScope.launch {
      // 写回失败时不切换，免得用户以为改动已保存。
      val saved = xml == null || saveUiDesignerResult(editorHandler, file, xml, data)
      if (saved && next != null) openUiDesigner(next)
    }
  }

  private suspend fun saveUiDesignerResult(editorHandler: IEditorHandler, file: File, xml: String, data: Intent): Boolean {
    val original = data.getStringExtra(UIDesignerActivity.RESULT_SOURCE_FINGERPRINT) ?: return false
    val originalDisk = data.getStringExtra(UIDesignerActivity.RESULT_DISK_FINGERPRINT) ?: return false
    return autoSaveMutex.withLock {
      try {
        val disk = withContext(Dispatchers.IO) { UIDesignerActivity.sourceFingerprint(file.readText()) }
        val index = editorHandler.findIndexOfEditorByFile(file)
        val view = if (index >= 0) editorHandler.getEditorAtIndex(index) else null
        val text = view?.editor?.text
        // 原编辑器的自动保存可以将磁盘同步到打开设计器时的缓冲，除此之外不能覆盖外部改动。
        if (text == null || view.hasExternalDiskChange ||
            UIDesignerActivity.sourceFingerprint(text.toString()) != original ||
            (disk != originalDisk && disk != original)) {
          flashError(getString(DesignerR.string.designer_source_changed))
          return@withLock false
        }
        val endLine = text.lineCount - 1
        text.replace(0, 0, endLine, text.getColumnCount(endLine), xml)
        val saved = SaveResult()
        editorHandler.saveResult(index, saved)
        if (saved.xmlSaved) {
          pendingSaveFiles.remove(file)
          editorContentHashes[view] = xml.hashCode()
        } else {
          flashError(getString(DesignerR.string.designer_save_failed))
        }
        saved.xmlSaved
      } catch (error: CancellationException) {
        throw error
      } catch (error: Exception) {
        log.warn("无法保存设计器结果：{}", file, error)
        flashError(getString(DesignerR.string.designer_save_failed))
        false
      }
    }
  }

  private fun setupDrawers() {
    val toggle =
        ActionBarDrawerToggle(
            this,
            binding.editorDrawerLayout,
            content.editorToolbar,
            string.app_name,
            string.app_name,
        )

    binding.editorDrawerLayout.addDrawerListener(toggle)
    binding.editorDrawerLayout.addDrawerListener(
        object : androidx.drawerlayout.widget.DrawerLayout.SimpleDrawerListener() {
          override fun onDrawerSlide(drawerView: View, slideOffset: Float) {
            setOverlayUiReason("drawer-restored", false)
            setOverlayUiReason("drawer:${drawerView.id}", slideOffset > 0f)
          }
          override fun onDrawerOpened(drawerView: View) {
            setOverlayUiReason("drawer:${drawerView.id}", true)
          }
          override fun onDrawerClosed(drawerView: View) {
            setOverlayUiReason("drawer-restored", false)
            setOverlayUiReason("drawer:${drawerView.id}", false)
          }
        })
    toggle.syncState()
    binding.apply {
      editorDrawerLayout.apply {
        childId = contentCard.id
        translationBehaviorStart = ContentTranslatingDrawerLayout.TranslationBehavior.FULL
        translationBehaviorEnd = ContentTranslatingDrawerLayout.TranslationBehavior.FULL
        setScrimColor(Color.TRANSPARENT)
      }
    }
  }

  private fun onBuildStatusChanged() {
    log.debug(
        "onBuildStatusChanged: isInitializing: ${editorViewModel.isInitializing}, " +
            "isBuildInProgress: ${editorViewModel.isBuildInProgress}"
    )
    Initialization.setInitializing(editorViewModel.isInitializing)
    val visible = editorViewModel.isBuildInProgress || editorViewModel.isInitializing
    content.progressIndicator.visibility = if (visible) View.VISIBLE else View.GONE
    invalidateOptionsMenu()
  }

  /**
   * 打开（或切到）给定项目，供 `onCreate` 与 `onNewIntent` 共用。
   *
   * <p>用 `switchTo` 优先：项目已在会话表里时**只切活跃指针**，不触发 `openSession`
   * 的 LRU 淘汰分支（上限已满时它可能关掉别的项目）。项目不在表里（例如进程被回收后
   * 从 `savedInstanceState` 恢复）才新建。
   */
  protected fun openProjectSession(path: String) {
    val manager = ProjectManagerImpl.getInstance()
    if (!manager.isSessionOpen(path)) {
      manager.openSession(path)
    } else {
      manager.switchTo(path)
    }
  }

  /**
   * 编辑器当前显示的是否就是这个项目。
   *
   * <p>路径比较必须归一化：标签 id 来自会话注册表（canonical path），而
   * `editorViewModel.projectDir` 可能来自 `projectDirOrNull` 或用户选择的原始路径，
   * 两者在含符号链接/尾分隔符时会不同——直接字符串比较会误判成「没在这个项目上」，
   * 触发一次不必要的关文件/重开。
   */
  private fun isDisplayingProject(path: String): Boolean {
    val displayed = editorViewModel.projectDir ?: return false
    if (displayed.absolutePath == path) {
      return true
    }
    return runCatching { displayed.canonicalPath == java.io.File(path).canonicalPath }
        .getOrDefault(false)
  }

  /**
   * 切换项目标签后的重建入口。
   *
   * <p>S2 阶段允许重建视图（undo 栈与滚动位置会丢），因此这里走的是与「冷启动打开项目」
   * 相同的路径：清空文件标签 → 重新初始化项目 → `onStart` 从 `.acside` 缓存恢复文件。
   * S3 才改成保留每个标签的视图实例。
   */
  private fun switchProjectTab(targetPath: String, saveCurrent: Boolean = true) {
    val manager = ProjectManagerImpl.getInstance()
    if (isDisplayingProject(targetPath)) {
      // 编辑器已经在这个项目上——但不能直接 return。
      //
      // `showOpenProjectPicker` 新建标签时先 `openSession(path)`，那一步会把注册表的
      // 活跃指针指向新项目；若随后的切换因故没走完，注册表与编辑器就脱节了：
      // 标签高亮在新项目、内容还是旧项目，而用户再点旧标签时这里会因「路径相同」
      // 直接返回，表现为「怎么点都切不动」（真机实测）。
      // 因此这里必须把活跃指针对齐回编辑器实际所在的项目。
      manager.switchTo(targetPath)
      editorTabsViewModel.refresh()
      return
    }

    val handler = this as? EditorHandlerActivity
    if (handler == null) {
      manager.switchTo(targetPath)
      return
    }

    // 先落盘当前项目的打开文件，否则切走就丢了。
    if (saveCurrent) {
      handler.saveOpenedFiles()
    }

    // 关文件可能弹「未保存」确认框；用户取消时回调**不会执行**，此时既不能切走会话，
    // 也不能把 isSwitchingProjectTab 留在 true（否则之后所有标签操作都被静默忽略）。
    // 因此标志只在回调内部置位/复位。
    handler.doCloseAll {
      isSwitchingProjectTab = true
      try {
        applyProjectSwitch(targetPath)
      } finally {
        isSwitchingProjectTab = false
      }
    }
  }

  /**
   * 把编辑器的项目上下文切到 [targetPath]（会话指针、文件视图、构建变体、LSP）。
   *
   * <p>调用方负责：文件视图已清空、`isSwitchingProjectTab` 已置位。
   */
  private fun applyProjectSwitch(targetPath: String) {
    val manager = ProjectManagerImpl.getInstance()
    val handler = this as? EditorHandlerActivity ?: return

    try {
      // 目标项目可能还没打开（从「＋」新建标签）：这里才建立会话。
      // 放在切换内部而不是调用方，是为了让「注册表指针变更」与「编辑器真正切过去」
      // 成为同一个原子动作——两者脱节过一次（真机：高亮在新标签、内容在旧标签）。
      val session =
          manager.switchTo(targetPath)
              ?: manager.openSession(targetPath)
      log.info(
          "[ProjectTab] switch: target={} active={} sessions={}",
          targetPath,
          manager.activeSession()?.id,
          manager.allSessions().map { it.id })

      editorViewModel.projectDir = File(targetPath)
      editorTabsViewModel.refresh()

      editorViewModel.isInitializing = false
      editorViewModel.isBuildInProgress = false
      // 新项目的文件列表要重新参与 onPause 的缓存写入。
      handler.onProjectSwitched()

      val workspace = session.workspace
      val alreadySynced = session.projectInitialized && workspace != null

      if (alreadySynced) {
        // 该项目此前已同步过：复用它的 workspace，不做第二次 Gradle 同步。
        (this as? ProjectHandlerActivity)
            ?.updateBuildVariants(workspace.getAndroidVariantSelections())

        // UI 侧收尾**必须同步完成**：恢复文件、刷新文件树、让助手跟随。
        // 它们都是纯内存操作，很快。
        finishProjectSwitch(targetPath, handler)

        // 语言服务器的重新路由**绝不能**出现在切换的关键路径上。
        //
        // `setActiveWorkspace` 会遍历所有 server 调 `setupWorkspace`，其中
        // KotlinLanguageServer 要重启语言服务器进程（shutdown → sleep 500ms →
        // 重新 initialize）、重建 classpath 与 build watcher；JavaLanguageServer
        // 要销毁/重建编译器与 SourceFileManager 缓存。这些操作可能耗时数十秒，
        // 在特定项目上甚至会卡死。
        //
        // 曾经把它串在切换链上（哪怕在 IO 线程），结果是：标签高亮变了、
        // 编辑器内容没变、进度条永远转——因为收尾逻辑在它之后。真机实测
        // （PJA110）就是这样卡死的。改为纯后台 fire-and-forget：
        // 切换立即完成，LSP 稍后自己跟上；失败也只记日志，不影响界面。
        routeLanguageServersInBackground(targetPath, workspace)
      } else {
        // 未同步：走完整的 Gradle 同步（它自带进度与回调）。
        (this as? ProjectHandlerActivity)?.initializeProject()
      }
    } catch (err: Throwable) {
      log.error("Failed to switch project tab to {}", targetPath, err)
      flashError(getString(string.msg_project_tab_switch_failed))
    }
  }

  /**
   * 后台把活跃 workspace 推给语言服务器。
   *
   * <p>不参与切换的状态机：不设置任何 UI 标志、不等待、失败只记日志。
   * 见 [applyProjectSwitch] 里对「为什么不能串在关键路径上」的说明。
   */
  private fun routeLanguageServersInBackground(targetPath: String, workspace: IWorkspace) {
    lifecycleScope.launch(Dispatchers.IO) {
      try {
        ILanguageServerRegistry.getDefault().setActiveWorkspace(workspace)
        log.info("[ProjectTab] language servers routed to {}", targetPath)
      } catch (err: Throwable) {
        log.warn("[ProjectTab] failed to route language servers to {}", targetPath, err)
      }
    }
  }

  /** 切标签的收尾：恢复打开的文件、刷新文件树。必须在主线程调用。 */
  private fun finishProjectSwitch(targetPath: String, handler: EditorHandlerActivity) {
    // 助手面板也要跟着换工作区：它只在 onViewCreated 里 setWorkspace 一次，
    // 切标签不重建 Fragment，不刷新的话面板仍认为自己在旧项目——
    // 新建会话会绑错项目、工具调用打到旧目录。
    try {
      findAssistantSidebarFragment(supportFragmentManager)
          ?.onWorkspaceChanged(File(targetPath))
    } catch (err: Throwable) {
      log.warn("Failed to refresh assistant workspace for {}", targetPath, err)
    }

    try {
      // 切换不重建 Activity，onStart 不会再触发，这里显式恢复新项目的文件。
      handler.restoreOpenedFilesForCurrentProject()

      // 文件树也按全局 projectDir 渲染，不刷新会继续显示上一个项目的结构。
      try {
        val tree = getFileTreeFragment()
        log.info(
            "[ProjectTab] refresh file tree: fragment={} binding={} projectDir={}",
            tree != null,
            tree?.view != null,
            IProjectManager.getInstance().projectDirOrNull?.absolutePath)
        tree?.listProjectFiles()
      } catch (err: Throwable) {
        log.warn("Failed to refresh file tree after project switch", err)
      }
    } catch (err: Throwable) {
      log.error("Failed to finish project switch to {}", targetPath, err)
    }
  }

  /** 标签数据持续更新；是否显示由编辑器「更多」里的入口控制。 */
  private fun observeProjectTabs() {
    if (projectTabsBound) {
      return
    }
    projectTabsBound = true

    lifecycleScope.launch {
      editorTabsViewModel.tabs.collect { tabs ->
        val container = _binding?.content ?: return@collect
        renderProjectTabs(container.projectTabs, tabs)
      }
    }

    lifecycleScope.launch {
      editorTabsViewModel.activeId.collect { activeId ->
        val group = _binding?.content?.projectTabs ?: return@collect
        selectProjectChip(group, activeId)
      }
    }
  }

  protected fun toggleProjectTabs() {
    val scroll = _binding?.content?.projectTabsScroll ?: return
    scroll.visibility = if (scroll.visibility == View.VISIBLE) View.GONE else View.VISIBLE
    invalidateOptionsMenu()
  }

  private fun renderProjectTabs(group: ChipGroup, tabs: List<ProjectTab>) {
    group.removeAllViews()

    tabs.forEach { tab ->
      val chip =
          Chip(ContextThemeWrapper(this, R.style.acs_ui_project_chip_theme)).apply {
            text = tab.displayName
            isCheckable = true
            isCheckedIconVisible = false
            // 显式打开关闭图标：只设置监听器在不同 Material 版本上不一定显示图标。
            isCloseIconVisible = true
            tag = tab.id
            setOnClickListener {
              // 不能判 `!isChecked`：ChipGroup 的 singleSelection 在**分发点击之前**
              // 就把这个 chip 置为 checked，所以点到未选中的标签时 isChecked 已经是
              // true，判断会让这次点击什么都不做——用户必须点第二次（第二次它已
              // checked，反而跳过）。实测就是「要双击才切换」。
              //
              // 判据用「编辑器**实际显示**的项目」而不是注册表指针：
              // 两者在异常路径上可能脱节（`applyProjectSwitch` 先改指针、后改编辑器，
              // 中间抛异常时指针领先）。按指针判断会让用户点高亮标签毫无反应。
              if (!isSwitchingProjectTab && !isDisplayingProject(tab.id)) {
                switchProjectTab(tab.id)
              }
            }
            setOnCloseIconClickListener { closeProjectTab(tab.id) }
          }
      group.addView(chip)
    }

    // 「打开另一个项目」：编辑器里原本没有这个入口，多标签页就无法从 UI 触发。
    group.addView(
        Chip(ContextThemeWrapper(this, R.style.acs_ui_project_chip_theme)).apply {
          text = "+"
          isCheckable = false
          isCloseIconVisible = false
          contentDescription = getString(string.msg_project_tab_open_another)
          setOnClickListener { showOpenProjectPicker() }
        })

    selectProjectChip(group, editorTabsViewModel.activeId.value)
  }

  /**
   * 选择并打开另一个项目。
   *
   * <p>列表来自 `WizardPreferences` 的最近项目 + `Environment.PROJECTS_DIR` 下的目录；
   * 选中后走 `MainActivity` 相同的入口语义（已开则切换、未开则新建会话），但不经过
   * MainActivity——它在本任务的返回栈里，无法可靠地拉回前台。
   */
  private fun showOpenProjectPicker() {
    val recent =
        com.tom.rv2ide.templates.preferences.WizardPreferences.getRecentProjects(this)
    val discovered =
        com.tom.rv2ide.utils.GeneralFileUtils.listDirsInDirectory(
                com.tom.rv2ide.utils.Environment.PROJECTS_DIR)
            .map { it.absolutePath }
            .filter { path ->
              java.io.File(path, "build.gradle").exists() ||
                  java.io.File(path, "build.gradle.kts").exists() ||
                  java.io.File(path, "settings.gradle").exists() ||
                  java.io.File(path, "settings.gradle.kts").exists()
            }

    val candidates = (recent + discovered).distinct()
    if (candidates.isEmpty()) {
      flashInfo(getString(string.msg_project_tab_no_projects))
      return
    }

    val labels =
        candidates
            .map { path ->
              val name = java.io.File(path).name
              if (editorTabsViewModel.tabs.value.any { it.id == path }) "$name (已打开)" else name
            }
            .toTypedArray()

    MaterialAlertDialogBuilder(this)
        .setTitle(string.msg_project_tab_open_another)
        .setItems(labels) { _, which ->
          openOrSwitchToProject(candidates[which])
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /**
   * 打开（或切到）一个项目。
   *
   * <p><b>为什么不在调用前 openSession</b>：`openSession(path)` 会**立刻**把注册表的
   * 活跃指针指向新项目。若随后的切换因任何原因没走完（用户取消未保存确认、切换异常），
   * 注册表与编辑器就脱节：标签高亮在新项目、编辑器内容还是旧项目，再点旧标签时
   * `switchProjectTab` 又会因路径相同直接返回——表现为「怎么点都切不动」。
   *
   * <p>所以新建会话的责任交给 [applyProjectSwitch]：它先确认切换确实要发生，再
   * 建立会话。注册表指针只在切换真正提交时才变。
   */
  private fun openOrSwitchToProject(path: String) {
    switchProjectTab(path)
  }

  private fun selectProjectChip(group: ChipGroup, activeId: String?) {
    for (i in 0 until group.childCount) {
      val chip = group.getChildAt(i) as? Chip ?: continue
      val isActive = chip.tag == activeId
      // setChecked 会触发 Checkable 的监听；这里没有挂 OnCheckedChangeListener，
      // 点击只走 OnClickListener，因此不会重入切换。
      chip.isChecked = isActive
    }
  }

  /**
   * 关闭一个项目标签。
   *
   * <p>关闭活跃标签时注册表会把活跃指针切到最近使用的剩余项目，编辑器必须跟着切过去；
   * 关闭最后一个标签则等同于关闭项目（保留原有的确认与退出流程）。
   */
  private fun closeProjectTab(targetPath: String) {
    if (isSwitchingProjectTab) {
      return
    }

    val manager = ProjectManagerImpl.getInstance()
    val isActive = editorTabsViewModel.activeId.value == targetPath

    // 关闭非活跃标签：不碰编辑器状态，只关会话并刷新标签条。
    if (!isActive) {
      manager.closeSession(targetPath)
      editorTabsViewModel.refresh()
      return
    }

    // 关闭最后一个标签：交回原有的「关闭项目」流程（确认 → 保存 → finish），
    // 会话由 preDestroy/onPause 关闭。这里先关会话会让确认弹窗变成空壳。
    if (manager.allSessions().size <= 1) {
      (this as? ProjectHandlerActivity)?.doConfirmProjectClose()
      return
    }

    // 关闭活跃标签且还有其它项目：先关文件视图（可能弹未保存确认），成功后再关会话。
    // 用户取消时什么都不做——标签还在，会话也还在，状态一致。
    (this as? EditorHandlerActivity)?.doCloseAll {
      (this as? EditorHandlerActivity)?.saveOpenedFiles()
      manager.closeSession(targetPath)

      val next = manager.activeSession()
      if (next == null) {
        editorTabsViewModel.refresh()
        return@doCloseAll
      }
      // 文件已经关过，切标签时不必再关一次；也不该再走 doCloseAll（此时没有打开的文件，
      // 但会多一次空回调）。直接在这里完成切换。
      applyProjectSwitch(next.projectDir.absolutePath)
    }
  }

  private fun setupViews() {
    editorViewModel._isBuildInProgress.observe(this) { onBuildStatusChanged() }
    editorViewModel._isInitializing.observe(this) { onBuildStatusChanged() }
    editorViewModel._statusText.observe(this) { content.bottomSheet.setStatus(it.first, it.second) }

    editorViewModel.observeFiles(this) { files ->
      content.apply {
        if (files.isNullOrEmpty()) {
          tabs.visibility = View.GONE
          viewContainer.displayedChild = 1
        } else {
          tabs.visibility = View.VISIBLE
          viewContainer.displayedChild = 0

          // Add auto-save initialization to all open editors
          files.forEachIndexed { index, _ ->
            val editor = provideEditorAt(index)
            if (editor != null) {
              initializeAutoSaveForEditor(editor)
            }
          }
        }
      }

      invalidateOptionsMenu()
    }

    setupNoEditorView()
    setupBottomSheet()
    ViewCompat.setOnApplyWindowInsetsListener(content.bottomSheet) { v, windowInsets ->
      val systemBars = windowInsets.getInsets(WindowInsetsCompat.Type.systemBars())

      v.updatePadding(bottom = systemBars.bottom)

      windowInsets
    }
    if (
        !app.prefManager.getBoolean(KEY_BOTTOM_SHEET_SHOWN) &&
            editorBottomSheet?.state != BottomSheetBehavior.STATE_EXPANDED
    ) {
      editorBottomSheet?.state = BottomSheetBehavior.STATE_EXPANDED
      ThreadUtils.runOnUiThreadDelayed(
          {
            editorBottomSheet?.state = BottomSheetBehavior.STATE_COLLAPSED
            app.prefManager.putBoolean(KEY_BOTTOM_SHEET_SHOWN, true)
          },
          1500,
      )
    }

    binding.contentCard.progress = 0f
    binding.swipeReveal.dragListener =
        object : SwipeRevealLayout.OnDragListener {
          override fun onDragStateChanged(swipeRevealLayout: SwipeRevealLayout, state: Int) {}

          override fun onDragProgress(swipeRevealLayout: SwipeRevealLayout, progress: Float) {
            onSwipeRevealDragProgress(progress)
          }
        }
  }

  private fun setupNoEditorView() {
    content.noEditorSummary.movementMethod = LinkMovementMethod()
    val filesSpan: ClickableSpan =
        object : ClickableSpan() {
          override fun onClick(widget: View) {
            binding.root.openDrawer(GravityCompat.START)
          }
        }
    val bottomSheetSpan: ClickableSpan =
        object : ClickableSpan() {
          override fun onClick(widget: View) {
            editorBottomSheet?.state = BottomSheetBehavior.STATE_EXPANDED
          }
        }
    val sb = SpannableStringBuilder()
    appendClickableSpan(sb, string.msg_drawer_for_files, filesSpan)
    appendClickableSpan(sb, string.msg_swipe_for_output, bottomSheetSpan)
    content.noEditorSummary.text = sb
  }

  private fun appendClickableSpan(
      sb: SpannableStringBuilder,
      @StringRes textRes: Int,
      span: ClickableSpan,
  ) {
    val str = getString(textRes)
    val split = str.split("@@", limit = 3)
    if (split.size != 3) {
      // Not a valid format
      sb.append(str)
      sb.append('\n')
      return
    }
    sb.append(split[0])
    sb.append(split[1], span, Spanned.SPAN_EXCLUSIVE_EXCLUSIVE)
    sb.append(split[2])
    sb.append('\n')
  }

  private fun setupBottomSheet() {
    editorBottomSheet = BottomSheetBehavior.from<View>(content.bottomSheet)
    editorBottomSheet?.addBottomSheetCallback(
        object : BottomSheetCallback() {
          override fun onStateChanged(bottomSheet: View, newState: Int) {
            setOverlayUiReason(
                "output-sheet",
                newState != BottomSheetBehavior.STATE_COLLAPSED &&
                    newState != BottomSheetBehavior.STATE_HIDDEN)
            if (newState == BottomSheetBehavior.STATE_EXPANDED) {
              val editor = provideCurrentEditor()
              editor?.editor?.ensureWindowsDismissed()
            }
          }

          override fun onSlide(bottomSheet: View, slideOffset: Float) {
            content.apply {
              val editorScale = 1 - slideOffset * (1 - EDITOR_CONTAINER_SCALE_FACTOR)
              this.bottomSheet.onSlide(slideOffset)
              this.viewContainer.scaleX = editorScale
              this.viewContainer.scaleY = editorScale
            }
          }
        }
    )

    val observer: OnGlobalLayoutListener =
        object : OnGlobalLayoutListener {
          override fun onGlobalLayout() {
            contentCardRealHeight = binding.contentCard.height
            content.also {
              it.realContainer.pivotX = it.realContainer.width.toFloat() / 2f
              it.realContainer.pivotY =
                  (it.realContainer.height.toFloat() / 2f) +
                      (systemBarInsets?.run { bottom - top } ?: 0)
              it.viewContainer.viewTreeObserver.removeOnGlobalLayoutListener(this)
            }
          }
        }

    content.apply {
      viewContainer.viewTreeObserver.addOnGlobalLayoutListener(observer)
      bottomSheet.setOffsetAnchor(editorAppBarLayout)
    }
  }

  private fun setupDiagnosticInfo() {
    val gd = GradientDrawable()
    gd.shape = GradientDrawable.RECTANGLE
    gd.setColor(-0xdededf)
    gd.setStroke(1, -0x1)
    gd.cornerRadius = 8f
    diagnosticInfoBinding?.root?.background = gd
    diagnosticInfoBinding?.root?.visibility = View.GONE
  }

  private fun setupContainers() {
    handleDiagnosticsResultVisibility(true)
    handleSearchResultVisibility(true)
  }

  private fun onSoftInputChanged() {
    if (!isDestroying) {
      invalidateOptionsMenu()
      content.bottomSheet.onSoftInputChanged()
    }
  }

  private fun showNeedHelpDialog() {
    val builder = newMaterialDialogBuilder(this)
    builder.setTitle(string.need_help)
    builder.setMessage(string.msg_need_help)
    builder.setPositiveButton(android.R.string.ok, null)
    builder.create().show()
  }

  open fun installationSessionCallback(): SessionCallback {
    return ApkInstallationSessionCallback(this).also { installationCallback = it }
  }
}