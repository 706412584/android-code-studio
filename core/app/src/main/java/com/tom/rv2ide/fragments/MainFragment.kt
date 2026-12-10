/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.fragments

import android.animation.ValueAnimator
import android.content.Intent
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.animation.DecelerateInterpolator
import android.widget.TextView
import androidx.annotation.StringRes
import androidx.appcompat.app.AlertDialog
import androidx.core.view.doOnPreDraw
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.LinearLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.chip.Chip
import com.google.android.material.color.MaterialColors
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.google.android.material.textfield.TextInputEditText
import com.termux.shared.termux.TermuxConstants.TERMUX_APP.TERMUX_ACTIVITY
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.BuildEnvironmentActivity
import com.tom.rv2ide.activities.MainActivity
import com.tom.rv2ide.activities.PreferencesActivity
import com.tom.rv2ide.activities.TerminalActivity
import com.tom.rv2ide.adapters.MainActionsListAdapter
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.app.BaseIDEActivity
import com.tom.rv2ide.common.databinding.LayoutDialogProgressBinding
import com.tom.rv2ide.databinding.BottomsheetGitCloneBinding
import com.tom.rv2ide.databinding.FragmentMainBinding
import com.tom.rv2ide.models.MainScreenAction
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.tasks.runOnUiThread
import com.tom.rv2ide.templates.preferences.WizardPreferences
import com.tom.rv2ide.utils.DialogUtils
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.GeneralFileUtils
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import com.tom.rv2ide.viewmodel.MainViewModel
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.CancellationException
import java.util.zip.ZipEntry
import java.util.zip.ZipOutputStream
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.eclipse.jgit.api.Git
import org.eclipse.jgit.lib.ProgressMonitor
import org.slf4j.LoggerFactory

/*
 * Based on original work from AndroidIDE
 * Modified by Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 */

class MainFragment : BaseFragment() {

  private val viewModel by viewModels<MainViewModel>(ownerProducer = { requireActivity() })
  private var binding: FragmentMainBinding? = null
  private var recentProjectsJob: kotlinx.coroutines.Job? = null

  private fun <T : android.app.Dialog> showWithOverlaySuppression(dialog: T, name: String): T =
      com.tom.rv2ide.services.AssistantOverlayService
          .suppressWhileShown(dialog, viewLifecycleOwner, name)
          .also { it.show() }

  companion object {
    private val log = LoggerFactory.getLogger(MainFragment::class.java)

    /**
     * 常用 git clone 选项。
     *
     * <p>description 是界面文案（走中文字符串资源）；flag 是原样传给 git 的参数，
     * 按用户要求保持英文，且不翻译。
     */
    private val COMMON_GIT_OPTIONS =
        listOf(
            GitOption("--depth 1", string.git_opt_depth1),
            GitOption("--single-branch", string.git_opt_single_branch),
            GitOption("--recursive", string.git_opt_recursive),
            GitOption("--no-tags", string.git_opt_no_tags),
            GitOption("--bare", string.git_opt_bare),
        )
  }

  /** @param flag 原样传给 git 的参数（英文，不翻译）；@param description 界面文案的字符串资源 */
  data class GitOption(val flag: String, @StringRes val description: Int)

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View {
    binding = FragmentMainBinding.inflate(inflater, container, false)
    return binding!!.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)

    val actions =
        MainScreenAction.all().also { actions ->
          val onClick = { action: MainScreenAction, _: View ->
            when (action.id) {
              MainScreenAction.ACTION_CREATE_PROJECT -> showCreateProject()
              MainScreenAction.ACTION_OPEN_PROJECT -> showProjectsBottomSheet()
              MainScreenAction.ACTION_CLONE_REPO -> showGitCloneBottomSheet()
              MainScreenAction.ACTION_OPEN_TERMINAL ->
                  startActivity(Intent(requireActivity(), TerminalActivity::class.java))

              MainScreenAction.ACTION_PREFERENCES -> gotoPreferences()
              MainScreenAction.ACTION_DONATE ->
                  BuildEnvironmentActivity.start(requireContext(), BuildEnvironmentActivity.Page.SDK)
              MainScreenAction.ACTION_DOCS -> BaseApplication.getBaseInstance().openDocs()
              MainScreenAction.ACTION_ASSISTANT -> viewModel.setScreen(MainViewModel.SCREEN_AI)
            }
          }

          actions.forEach { action ->
            action.onClick = onClick

            if (action.id == MainScreenAction.ACTION_OPEN_TERMINAL) {
              action.onLongClick = { _: MainScreenAction, _: View ->
                val intent =
                    Intent(requireActivity(), TerminalActivity::class.java).apply {
                      putExtra(TERMUX_ACTIVITY.EXTRA_FAILSAFE_SESSION, true)
                    }
                startActivity(intent)
                true
              }
            }
          }
        }

    val home = binding!!.homeContent
    // 卡片仪表盘主页：每个入口复用 MainScreenAction 的点击/长按逻辑（终端长按 = 安全模式）。
    // 设置与文档入口在 Activity 顶栏。
    fun bindAction(id: Int, target: View) {
      val action = actions.first { it.id == id }
      target.setOnClickListener { action.onClick?.invoke(action, it) }
      val onLongClick = action.onLongClick
      if (onLongClick != null) target.setOnLongClickListener { onLongClick(action, it) }
    }
    bindAction(MainScreenAction.ACTION_CREATE_PROJECT, home.homeCreateProject)
    bindAction(MainScreenAction.ACTION_OPEN_PROJECT, home.homeOpenProject)
    bindAction(MainScreenAction.ACTION_CLONE_REPO, home.homeCloneProject)
    bindAction(MainScreenAction.ACTION_ASSISTANT, home.homeAi)
    bindAction(MainScreenAction.ACTION_ASSISTANT, home.homeAiLoop)
    bindAction(MainScreenAction.ACTION_OPEN_TERMINAL, home.homeTerminal)
    bindAction(MainScreenAction.ACTION_DONATE, home.homeEnvironment)
    home.homeAllProjects.setOnClickListener { showProjectsBottomSheet() }
    home.homeRecentProjects.adapter = HomeRecentAdapter(
        onProjectClick = ::openProject,
        onProjectOptions = { project -> showProjectOptionsDialog(project, ::refreshRecentProjects) })
    bindContinueCard(null)
    viewModel.currentScreen.observe(viewLifecycleOwner) { screen ->
      if (screen == MainViewModel.SCREEN_MAIN) refreshRecentProjects()
    }

    val configuration = resources.configuration
    val contentWidth = minOf((configuration.screenWidthDp - 32).toFloat(),
        resources.getDimension(R.dimen.acs_ui_content_max_width) / resources.displayMetrics.density)
    val useColumns = contentWidth / configuration.fontScale >= 280
    if (!useColumns) {
      home.projectActions.orientation = android.widget.LinearLayout.VERTICAL
      val gap = resources.getDimensionPixelSize(R.dimen.acs_ui_space_md)
      listOf(home.homeCreateProject, home.homeOpenProject, home.homeCloneProject)
          .forEachIndexed { index, button ->
            button.layoutParams =
                (button.layoutParams as android.widget.LinearLayout.LayoutParams).apply {
                  width = ViewGroup.LayoutParams.MATCH_PARENT
                  weight = 0f
                  marginStart = 0
                  marginEnd = 0
                  topMargin = if (index == 0) 0 else gap
                }
          }
    }

    if (savedInstanceState == null && ValueAnimator.areAnimatorsEnabled()) {
      homeSections.forEach { section ->
        section.alpha = 0f
        section.translationY = 16f * resources.displayMetrics.density
      }
      home.root.doOnPreDraw {
        homeSections.forEachIndexed { index, section ->
          section.animate()
              .alpha(1f)
              .translationY(0f)
              .setStartDelay(index * 60L)
              .setDuration(420L)
              .setInterpolator(DecelerateInterpolator())
              .start()
        }
      }
    }
  }

  override fun onResume() {
    super.onResume()
    refreshRecentProjects()
  }

  private fun recentProjects(paths: List<String>): List<File> =
      paths.map(::File).filter { isValidAndroidProject(it) }.distinctBy {
        runCatching { it.canonicalPath }.getOrDefault(it.absolutePath)
      }

  private fun refreshRecentProjects() {
    val home = binding?.homeContent ?: return
    val context = requireContext()
    recentProjectsJob?.cancel()
    recentProjectsJob = viewLifecycleOwner.lifecycleScope.launch {
      val (projects, statuses) = withContext(Dispatchers.IO) {
        val list = recentProjects(WizardPreferences.getRecentProjects(context)).take(2)
        list to list.map { com.tom.rv2ide.utils.ProjectBuildStatusStore.get(it) }
      }
      bindContinueCard(projects.firstOrNull())
      bindContinueStatus(if (projects.isEmpty()) null else statuses.firstOrNull())
      (home.homeRecentProjects.adapter as HomeRecentAdapter).submit(projects, statuses)
      home.homeRecentProjects.visibility = if (projects.isEmpty()) View.GONE else View.VISIBLE
      home.homeRecentEmpty.visibility = if (projects.isEmpty()) View.VISIBLE else View.GONE
    }
    refreshEnvironmentCard()
  }

  /** 主卡「继续上次」后的构建状态标签：成功绿、失败橙；没有构建记录时隐藏。 */
  private fun bindContinueStatus(status: com.tom.rv2ide.utils.ProjectBuildStatusStore.Status?) {
    val home = binding?.homeContent ?: return
    if (status == null) {
      home.homeContinueStatus.visibility = View.GONE
      return
    }
    val success = status.result == com.tom.rv2ide.utils.ProjectBuildStatusStore.Result.SUCCESS
    val color = MaterialColors.getColor(
        home.root, if (success) R.attr.acsHomeStatusOkColor else R.attr.acsHomeStatusWarnColor)
    home.homeContinueStatus.backgroundTintList = android.content.res.ColorStateList.valueOf(
        androidx.core.graphics.ColorUtils.setAlphaComponent(color, 0x1F))
    home.homeContinueStatusDot.backgroundTintList = android.content.res.ColorStateList.valueOf(color)
    home.homeContinueStatusText.setTextColor(color)
    home.homeContinueStatusText.setText(
        if (success) R.string.acs_ui_home_status_success else R.string.acs_ui_home_status_failed)
    home.homeContinueStatus.visibility = View.VISIBLE
  }

  /** 构建环境卡片的数据：占用大小 + 三个组件是否已安装。 */
  private data class EnvironmentSummary(
      val sizeBytes: Long,
      val gradleReady: Boolean,
      val lspReady: Boolean,
      val codeGraphReady: Boolean,
  )

  /** 目录占用统计较慢（SDK 有数万个文件），结果缓存 60 秒，避免每次回到主页都重扫。 */
  private object EnvironmentCache {
    @Volatile var summary: EnvironmentSummary? = null
    @Volatile var timeMillis: Long = 0L
    const val TTL_MS = 60_000L
  }

  private var environmentJob: kotlinx.coroutines.Job? = null

  private fun refreshEnvironmentCard() {
    val home = binding?.homeContent ?: return
    EnvironmentCache.summary?.let(::bindEnvironmentCard)
    environmentJob?.cancel()
    environmentJob = viewLifecycleOwner.lifecycleScope.launch {
      val fresh = System.currentTimeMillis() - EnvironmentCache.timeMillis < EnvironmentCache.TTL_MS
      val summary = EnvironmentCache.summary.takeIf { fresh }
          ?: withContext(Dispatchers.IO) { loadEnvironmentSummary() }.also {
            EnvironmentCache.summary = it
            EnvironmentCache.timeMillis = System.currentTimeMillis()
          }
      if (binding?.homeContent === home) bindEnvironmentCard(summary)
    }
  }

  private fun loadEnvironmentSummary(): EnvironmentSummary {
    val codeGraph = com.tom.rv2ide.artificial.agent.codegraph.CodeGraphInstaller
    // SDK + Termux 前缀（JDK/Gradle 运行时等）+ 语言服务器 + CodeGraph；按规范路径去掉互相包含的目录，避免重复统计
    val roots = listOfNotNull(
            Environment.ANDROID_HOME, Environment.PREFIX, Environment.SERVERS_DIR,
            runCatching { codeGraph.installDir() }.getOrNull())
        .map { runCatching { it.canonicalFile }.getOrDefault(it) }
        .distinct()
    val dirs = roots.filter { dir ->
      roots.none { other -> other != dir && dir.path.startsWith(other.path + File.separator) }
    }
    val gradleDists = File(Environment.GRADLE_USER_HOME, "wrapper/dists")
    val lspLib = File(Environment.SERVERS_KOTLIN_DIR, "lib")
    return EnvironmentSummary(
        sizeBytes = dirs.sumOf(::directorySize),
        gradleReady = gradleDists.listFiles()?.any { it.isDirectory } == true,
        lspReady = lspLib.listFiles()?.any { it.name.endsWith(".jar") } == true,
        codeGraphReady = runCatching { codeGraph.isInstalled() }.getOrDefault(false),
    )
  }

  /** 统计目录下普通文件总大小；不跟随符号链接（Termux 前缀里有大量链接，跟随会重复计数甚至成环）。 */
  private fun directorySize(dir: File): Long {
    if (!dir.exists()) return 0L
    var total = 0L
    runCatching {
      java.nio.file.Files.walkFileTree(
          dir.toPath(),
          object : java.nio.file.SimpleFileVisitor<java.nio.file.Path>() {
            override fun visitFile(
                file: java.nio.file.Path,
                attrs: java.nio.file.attribute.BasicFileAttributes,
            ): java.nio.file.FileVisitResult {
              if (attrs.isRegularFile) total += attrs.size()
              return java.nio.file.FileVisitResult.CONTINUE
            }

            override fun visitFileFailed(
                file: java.nio.file.Path,
                exc: java.io.IOException,
            ): java.nio.file.FileVisitResult = java.nio.file.FileVisitResult.CONTINUE
          })
    }
    return total
  }

  private fun bindEnvironmentCard(summary: EnvironmentSummary) {
    val home = binding?.homeContent ?: return
    val gib = summary.sizeBytes / (1024.0 * 1024.0 * 1024.0)
    val (value, unit) =
        if (gib >= 1.0) String.format(Locale.US, "%.1f", gib) to "GB"
        else String.format(Locale.US, "%.0f", summary.sizeBytes / (1024.0 * 1024.0)) to "MB"
    home.homeEnvSize.text = value
    home.homeEnvSizeUnit.text = unit
    home.homeEnvironment.contentDescription = getString(R.string.acs_ui_home_env_desc, "$value $unit")
    val ok = MaterialColors.getColor(home.root, R.attr.acsHomeStatusOkColor)
    val idle = MaterialColors.getColor(home.root, com.google.android.material.R.attr.colorOutline)
    fun dot(view: View, ready: Boolean) {
      view.backgroundTintList = android.content.res.ColorStateList.valueOf(if (ready) ok else idle)
    }
    dot(home.homeEnvGradleDot, summary.gradleReady)
    dot(home.homeEnvLspDot, summary.lspReady)
    dot(home.homeEnvCodegraphDot, summary.codeGraphReady)
  }

  /**
   * 主卡：有最近项目时显示「继续上次」并打开它；没有时退化为「新建项目」入口。
   *
   * <p>构建状态标签由 [bindContinueStatus] 单独绑定（数据来自 ProjectBuildStatusStore）。
   */
  private fun bindContinueCard(project: File?) {
    val home = binding?.homeContent ?: return
    if (project == null) {
      home.homeContinueLabel.setText(R.string.acs_ui_home_new)
      home.homeContinueName.setText(R.string.acs_ui_home_continue_empty)
      home.homeContinueMeta.setText(R.string.acs_ui_home_continue_empty_hint)
      home.homeContinueIcon.setImageResource(R.drawable.ic_add)
      home.homeContinueAction.contentDescription = getString(R.string.acs_ui_home_continue_empty)
      val create = View.OnClickListener { showCreateProject() }
      home.homeContinue.setOnClickListener(create)
      home.homeContinueAction.setOnClickListener(create)
    } else {
      home.homeContinueLabel.setText(R.string.acs_ui_home_continue)
      home.homeContinueName.text = project.name
      home.homeContinueMeta.text = relativeTime(project.lastModified())
      home.homeContinueIcon.setImageResource(R.drawable.ic_run)
      home.homeContinueAction.contentDescription =
          getString(R.string.acs_ui_home_continue_run, project.name)
      val open = View.OnClickListener { openProject(project) }
      home.homeContinue.setOnClickListener(open)
      home.homeContinueAction.setOnClickListener(open)
      home.homeContinue.setOnLongClickListener {
        showProjectOptionsDialog(project, ::refreshRecentProjects)
        true
      }
    }
  }

  private val homeSections: List<View>
    get() = binding?.homeContent?.run {
      listOf(homeContinue, projectActions, homeTools, homeEnvironment, homeAiLoop, homeRecent)
    }.orEmpty()

  override fun onDestroyView() {
    homeSections.forEach { it.animate().cancel() }
    recentProjectsJob?.cancel()
    recentProjectsJob = null
    environmentJob?.cancel()
    environmentJob = null
    super.onDestroyView()
    binding = null
  }

  private fun showProjectsBottomSheet() {
    val bottomSheet = BottomSheetDialog(requireContext())
    val sheetView = layoutInflater.inflate(R.layout.bottomsheet_project_list, null)

    val recyclerView = sheetView.findViewById<RecyclerView>(R.id.projectsRecyclerView)
    val emptyText = sheetView.findViewById<TextView>(R.id.emptyText)
    val btnBrowse =
        sheetView.findViewById<com.google.android.material.button.MaterialButton>(R.id.btnBrowse)
    val searchEditText = sheetView.findViewById<TextInputEditText>(R.id.searchEditText)

    recyclerView.layoutManager = LinearLayoutManager(requireContext())

    fun readProjects(recentPaths: List<String>): List<File> {
      val recent = recentProjects(recentPaths)
      val local = GeneralFileUtils.listDirsInDirectory(Environment.PROJECTS_DIR)
          .filter { isValidAndroidProject(it) }
      return (recent + local).distinctBy {
        runCatching { it.canonicalPath }.getOrDefault(it.absolutePath)
      }.sortedWith(
          compareBy<File> { project ->
            recentPaths.indexOf(project.absolutePath).takeIf { it >= 0 } ?: Int.MAX_VALUE
          }.thenByDescending { it.lastModified() })
    }

    val recentPaths = WizardPreferences.getRecentProjects(requireContext())
    lateinit var adapter: ProjectsListAdapter
    adapter = ProjectsListAdapter(readProjects(recentPaths), recentPaths.take(3).toSet(),
        onProjectClick = { selectedDir ->
          bottomSheet.dismiss()
          openProject(selectedDir)
        },
        onProjectOptions = { project ->
          showProjectOptionsDialog(project) {
            val updatedPaths = WizardPreferences.getRecentProjects(requireContext())
            adapter.updateProjects(
                readProjects(updatedPaths), updatedPaths.take(3).toSet())
            refreshRecentProjects()
          }
        })
    recyclerView.adapter = adapter
    fun updateEmptyState() {
      val empty = adapter.itemCount == 0
      recyclerView.visibility = if (empty) View.GONE else View.VISIBLE
      emptyText.visibility = if (empty) View.VISIBLE else View.GONE
      emptyText.setText(if (searchEditText.text.isNullOrBlank()) string.no_projects_found
          else string.no_projects_match_search)
    }
    adapter.registerAdapterDataObserver(object : RecyclerView.AdapterDataObserver() {
      override fun onChanged() = updateEmptyState()
    })
    updateEmptyState()
    searchEditText.addTextChangedListener(object : android.text.TextWatcher {
      override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}
      override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {
        adapter.filter(s?.toString().orEmpty())
      }
      override fun afterTextChanged(s: android.text.Editable?) {}
    })

    btnBrowse.setOnClickListener {
      bottomSheet.dismiss()
      pickDirectory(this::openProject)
    }

    bottomSheet.setContentView(sheetView)
    bottomSheet.behavior.maxHeight = (resources.displayMetrics.heightPixels * 0.85f).toInt()
    bottomSheet.behavior.skipCollapsed = true
    bottomSheet.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    showWithOverlaySuppression(bottomSheet, "main-project-list")
    bottomSheet.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
  }

  private fun showProjectOptionsDialog(project: File, onActionComplete: () -> Unit) {
    val options =
        arrayOf(
            getString(string.project_options_backup),
            getString(string.project_options_delete),
            getString(string.rename),
            getString(R.string.acs_ui_project_details),
        )

    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    builder.setTitle(project.name)
    builder.setItems(options) { dialog, which ->
      when (which) {
        0 -> {
          backupProject(project, onActionComplete)
        }
        1 -> {
          showDeleteProjectConfirmation(project, onActionComplete)
        }
        2 -> {
          showRenameDialog(project, onActionComplete)
        }
        3 -> showProjectDetails(project)
      }
      dialog.dismiss()
    }
    showWithOverlaySuppression(builder.create(), "main-project-options")
  }

  private fun showProjectDetails(project: File) {
    val dialog = DialogUtils.newMaterialDialogBuilder(requireContext())
        .setTitle(project.name)
        .setMessage(project.absolutePath)
        .setPositiveButton(R.string.file_browser_action_copy_path) { _, _ ->
          com.termux.shared.interact.ShareUtils.copyTextToClipboard(
              requireContext(), "project-path", project.absolutePath, null)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .create()
    showWithOverlaySuppression(dialog, "project-details")
  }

  private fun showRenameDialog(project: File, onComplete: () -> Unit) {
    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    builder.setTitle(getString(string.rename_project))

    val inputLayout =
        com.tom.rv2ide.preferences.dialogEditTextField(
            requireContext(), getString(string.new_project_name), project.name)
    val input = requireNotNull(inputLayout.editText).apply { selectAll() }
    val fields = com.tom.rv2ide.preferences.dialogFieldColumn(requireContext(), inputLayout)
    builder.setView(fields)

    builder.setPositiveButton(getString(string.rename)) { dialog, _ ->
      val newName = input.text?.toString()?.trim()

      when {
        newName.isNullOrBlank() -> {
          flashError(string.error)
        }
        newName == project.name -> {
          dialog.dismiss()
        }
        !newName.matches(Regex("^[a-zA-Z][a-zA-Z0-9_]*$")) -> {
          com.google.android.material.dialog
              .MaterialAlertDialogBuilder(requireContext())
              .setTitle(getString(string.invalid_name))
              .setMessage(getString(string.invalid_project_name_message))
              .setPositiveButton(getString(android.R.string.ok), null)
              .create()
              .also { showWithOverlaySuppression(it, "main-project-name-error") }
        }
        else -> {
          val newProjectDir = File(project.parentFile, newName)
          if (newProjectDir.exists()) {
            com.google.android.material.dialog
                .MaterialAlertDialogBuilder(requireContext())
                .setTitle(getString(string.name_already_exists))
                .setMessage(getString(string.project_name_exists_message, newName))
                .setPositiveButton(getString(android.R.string.ok), null)
                .create()
                .also { showWithOverlaySuppression(it, "main-project-name-exists") }
          } else {
            renameProject(project, newProjectDir, onComplete)
            dialog.dismiss()
          }
        }
      }
    }

    builder.setNegativeButton(getString(string.cancel)) { dialog, _ -> dialog.dismiss() }

    val alertDialog = builder.create()
    com.tom.rv2ide.preferences.clampDialogScrollHeight(alertDialog, fields, requireContext())
    showWithOverlaySuppression(alertDialog, "main-project-rename")

    input.requestFocus()
    val imm =
        requireContext().getSystemService(android.content.Context.INPUT_METHOD_SERVICE)
            as android.view.inputmethod.InputMethodManager
    input.postDelayed(
        { imm.showSoftInput(input, android.view.inputmethod.InputMethodManager.SHOW_IMPLICIT) },
        100,
    )
  }

  private fun renameProject(oldProject: File, newProject: File, onComplete: () -> Unit) {
    val coroutineScope = (activity as? BaseIDEActivity?)?.activityScope ?: viewLifecycleScope

    coroutineScope.launch(Dispatchers.IO) {
      try {
        val renamed = oldProject.renameTo(newProject)

        withContext(Dispatchers.Main) {
          if (renamed) {
            val recentProjects =
                WizardPreferences.getRecentProjects(requireContext()).toMutableList()
            val oldIndex = recentProjects.indexOf(oldProject.absolutePath)

            if (oldIndex >= 0) {
              recentProjects.removeAt(oldIndex)
              recentProjects.add(oldIndex, newProject.absolutePath)

              requireContext()
                  .getSharedPreferences("atc_wizard_prefs", android.content.Context.MODE_PRIVATE)
                  .edit()
                  .putString("recent_projects", recentProjects.joinToString(","))
                  .apply()
            } else {
              WizardPreferences.addRecentProject(requireContext(), newProject.absolutePath)
            }

            flashSuccess(string.project_renamed_success)
            onComplete()
          } else {
            flashError(string.project_rename_failed)
          }
        }
      } catch (e: Exception) {
        log.error("Error renaming project: ${oldProject.absolutePath}", e)
        withContext(Dispatchers.Main) { flashError(string.project_rename_failed) }
      }
    }
  }

  private fun showDeleteProjectConfirmation(project: File, onDeleted: () -> Unit) {
    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    builder.setTitle(getString(string.delete_project_title))
    builder.setMessage(getString(string.delete_project_message, project.name))
    builder.setPositiveButton(getString(string.delete)) { dialog, _ ->
      deleteProject(project, onDeleted)
      dialog.dismiss()
    }
    builder.setNegativeButton(getString(string.cancel)) { dialog, _ -> dialog.dismiss() }
    showWithOverlaySuppression(builder.create(), "main-project-delete-confirm")
  }

  fun backupProject(project: File, onComplete: () -> Unit = {}) {
    val coroutineScope = (activity as? BaseIDEActivity?)?.activityScope ?: viewLifecycleScope

    val backupDir = File(Environment.PROJECTS_DIR, "backed_up_projects")
    if (!backupDir.exists()) {
      backupDir.mkdirs()
    }

    val timestamp =
        java.text
            .SimpleDateFormat("yyyyMMdd_HHmmss", java.util.Locale.getDefault())
            .format(java.util.Date())
    val backupFileName = "${project.name}_backup_$timestamp.zip"
    val backupFile = File(backupDir, backupFileName)

    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    val binding = LayoutDialogProgressBinding.inflate(layoutInflater)

    binding.message.visibility = View.VISIBLE
    binding.message.text = getString(string.backup_progress_label)
    binding.progress.isIndeterminate = true

    builder.setTitle(getString(string.backup_in_progress_title))
    builder.setMessage(getString(string.backup_in_progress_message, project.name))
    builder.setView(binding.root)
    builder.setCancelable(false)

    val dialog = showWithOverlaySuppression(builder.create(), "main-project-backup")

    coroutineScope.launch(Dispatchers.IO) {
      try {
        java.util.zip.ZipOutputStream(java.io.FileOutputStream(backupFile)).use { zipOut ->
          project.walkTopDown().forEach { file ->
            if (file.isFile) {
              val relativePath = file.relativeTo(project).path
              if (
                  !relativePath.startsWith("build/") &&
                      !relativePath.contains("/build/") &&
                      !relativePath.startsWith(".androidide/") &&
                      !relativePath.startsWith(".gradle/") &&
                      !relativePath.contains("/.gradle/") &&
                      !relativePath.startsWith(".idea/") &&
                      !relativePath.contains("/.idea/")
              ) {

                val zipEntry = java.util.zip.ZipEntry(relativePath)
                zipOut.putNextEntry(zipEntry)
                file.inputStream().use { input -> input.copyTo(zipOut) }
                zipOut.closeEntry()
              }
            }
          }
        }

        withContext(Dispatchers.Main) {
          dialog.dismiss()

          val successBuilder = DialogUtils.newMaterialDialogBuilder(requireContext())
          successBuilder.setTitle(getString(string.backup_completed_title))
          successBuilder.setMessage(
              getString(string.backup_completed_message, backupFile.absolutePath)
          )
          successBuilder.setPositiveButton(android.R.string.ok) { d, _ ->
            d.dismiss()
            onComplete()
          }
          showWithOverlaySuppression(
              successBuilder.create(), "main-project-backup-result")
        }
      } catch (e: Exception) {
        log.error("Error backing up project: ${project.absolutePath}", e)
        withContext(Dispatchers.Main) {
          dialog.dismiss()

          val errorBuilder = DialogUtils.newMaterialDialogBuilder(requireContext())
          errorBuilder.setTitle(getString(string.backup_failed_title))
          errorBuilder.setMessage(getString(string.backup_failed_message, e.localizedMessage))
          errorBuilder.setPositiveButton(android.R.string.ok, null)
          showWithOverlaySuppression(errorBuilder.create(), "main-project-backup-error")
        }
      }
    }
  }

  private fun isValidAndroidProject(dir: File): Boolean {
    if (!dir.isDirectory) return false

    val gradleWrapper = File(dir, "gradle/wrapper/gradle-wrapper.properties")
    if (!gradleWrapper.exists()) return false

    val buildGradle = File(dir, "build.gradle")
    val buildGradleKts = File(dir, "build.gradle.kts")

    return buildGradle.exists() || buildGradleKts.exists()
  }

  private fun deleteProject(project: File, onDeleted: () -> Unit) {
    val coroutineScope = (activity as? BaseIDEActivity?)?.activityScope ?: viewLifecycleScope

    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    val binding = LayoutDialogProgressBinding.inflate(layoutInflater)

    binding.message.visibility = View.VISIBLE
    binding.message.text = getString(string.delete_progress_label)
    binding.progress.isIndeterminate = true

    builder.setTitle(getString(string.delete_in_progress_title))
    builder.setMessage(getString(string.delete_in_progress_message, project.name))
    builder.setView(binding.root)
    builder.setCancelable(false)

    val dialog = showWithOverlaySuppression(builder.create(), "main-project-delete")

    coroutineScope.launch(Dispatchers.IO) {
      try {
        val deleted = project.deleteRecursively()
        withContext(Dispatchers.Main) {
          dialog.dismiss()
          if (deleted) {
            flashSuccess(string.project_deleted_success)
            onDeleted()
          } else {
            flashError(string.project_delete_failed)
          }
        }
      } catch (e: Exception) {
        log.error("Error deleting project: ${project.absolutePath}", e)
        withContext(Dispatchers.Main) {
          dialog.dismiss()
          flashError(string.project_delete_failed)
        }
      }
    }
  }

  private fun showCreateProject() {
    val activityViewModel = viewModel
    com.tom.rv2ide.templates
        .AtcInterface()
        .create(
            requireContext(),
            object : com.tom.rv2ide.templates.AtcInterface.TemplateCreationListener {
              override fun onTemplateSelected(templateName: String) {
                /* no-op */
              }

              override fun onCreationCancelled() {
                /* stay on main */
              }

              override fun onTemplateCreated(success: Boolean, message: String) {
                // 失败必须显式告知：此前这里是空实现，TemplateListFragment 那份又把
                // message 丢掉，于是创建失败时用户只看到「点一下、回到首页、什么都没发生」。
                if (!success && isAdded) showCreateFailure(message)
              }

              override fun onTemplateCreated(
                  success: Boolean,
                  message: String,
                  projectDir: java.io.File?,
              ) {
                if (success && projectDir != null) {
                  activityViewModel.requestOpenProject(projectDir)
                } else if (!success && isAdded) {
                  showCreateFailure(message)
                }
              }
            },
        )
  }

  /**
   * 告知模板创建失败。
   *
   * <p><b>为什么用弹窗而不是 Flashbar</b>：失败后宿主会 `setScreen(SCREEN_MAIN)`，
   * 用 `TransitionManager` 重建整个视图树，挂在上面的浮条会被一并回收
   * （实测日志 `Toast already killed`，提示一闪即没）。对话框是独立窗口，
   * 不受宿主视图重建影响；错误信息（如 FileNotFoundException 的路径）较长，
   * 弹窗也比浮条好读。
   */
  private fun showCreateFailure(message: String) {
    com.tom.rv2ide.templates.TemplateCreateFailure.show(context, message)
  }

  fun openProject(root: File) {
    WizardPreferences.addRecentProject(requireContext(), root.absolutePath)

    (requireActivity() as MainActivity).openProject(root)
  }

  private fun showGitCloneBottomSheet() {
    val bottomSheet = BottomSheetDialog(requireContext())
    val sheetBinding = BottomsheetGitCloneBinding.inflate(layoutInflater)

    COMMON_GIT_OPTIONS.forEach { option ->
      val chip = Chip(requireContext())
      chip.text = getString(option.description)
      chip.isCheckable = true
      chip.isCheckedIconVisible = true
      chip.tag = option.flag
      sheetBinding.chipGroup.addView(chip)
    }

    sheetBinding.btnClone.setOnClickListener {
      val url = sheetBinding.etRepoUrl.text?.toString()
      val branch = sheetBinding.etBranch.text?.toString()?.takeIf { it.isNotBlank() }
      val customOptions = sheetBinding.etCustomOptions.text?.toString()

      val selectedOptions = mutableListOf<String>()
      for (i in 0 until sheetBinding.chipGroup.childCount) {
        val chip = sheetBinding.chipGroup.getChildAt(i) as? Chip
        if (chip?.isChecked == true) {
          selectedOptions.add(chip.tag as String)
        }
      }

      if (!customOptions.isNullOrBlank()) {
        selectedOptions.addAll(customOptions.split(" ").filter { it.isNotBlank() })
      }

      bottomSheet.dismiss()
      doClone(url, branch, selectedOptions)
    }

    sheetBinding.btnCancel.setOnClickListener { bottomSheet.dismiss() }

    bottomSheet.setContentView(sheetBinding.root)
    showWithOverlaySuppression(bottomSheet, "main-git-clone")
  }

  private fun doClone(repo: String?, branch: String? = null, options: List<String> = emptyList()) {
    if (repo.isNullOrBlank()) {
      log.warn("Unable to clone repo. Invalid repo URL : {}'", repo)
      flashError(string.git_clone_invalid_url)
      return
    }

    var url = repo.trim()
    if (!url.endsWith(".git")) {
      url += ".git"
    }

    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    val binding = LayoutDialogProgressBinding.inflate(layoutInflater)

    binding.message.visibility = View.VISIBLE

    builder.setTitle(string.git_clone_in_progress)
    builder.setMessage(url)
    builder.setView(binding.root)
    builder.setCancelable(false)

    val repoName = url.substringAfterLast('/').substringBeforeLast(".git")
    val targetDir = File(Environment.PROJECTS_DIR, repoName)

    val progress = GitCloneProgressMonitor(binding.progress, binding.message)
    val coroutineScope = (activity as? BaseIDEActivity?)?.activityScope ?: viewLifecycleScope

    var getDialog: Function0<AlertDialog?>? = null

    val cloneJob =
        coroutineScope.launch(Dispatchers.IO) {
          val git =
              try {
                val cloneCommand =
                    Git.cloneRepository()
                        .setURI(url)
                        .setDirectory(targetDir)
                        .setProgressMonitor(progress)

                branch?.let { cloneCommand.setBranch(it) }

                options.forEach { option ->
                  when (option) {
                    "--depth 1" -> cloneCommand.setDepth(1)
                    "--single-branch" -> cloneCommand.setCloneAllBranches(false)
                    "--recursive" -> cloneCommand.setCloneSubmodules(true)
                    "--no-tags" -> cloneCommand.setNoTags()
                    "--bare" -> cloneCommand.setBare(true)
                  }
                }

                cloneCommand.call()
              } catch (err: Throwable) {
                if (!progress.isCancelled) {
                  err.printStackTrace()
                  withContext(Dispatchers.Main) {
                    getDialog?.invoke()?.also { if (it.isShowing) it.dismiss() }
                    showCloneError(err)
                  }
                }
                null
              }

          try {
            git?.close()
          } finally {
            val success = git != null
            withContext(Dispatchers.Main) {
              getDialog?.invoke()?.also { dialog ->
                if (dialog.isShowing) dialog.dismiss()
                if (success) flashSuccess(string.git_clone_success)
              }
            }
          }
        }

    builder.setPositiveButton(android.R.string.cancel) { iface, _ ->
      iface.dismiss()
      progress.cancel()
      cloneJob.cancel(CancellationException("Cancelled by user"))
    }

    val dialog = showWithOverlaySuppression(builder.create(), "main-git-clone-progress")
    getDialog = { dialog }
  }

  private fun showCloneError(error: Throwable?) {
    if (error == null) {
      flashError(string.git_clone_failed)
      return
    }

    val builder = DialogUtils.newMaterialDialogBuilder(requireContext())
    builder.setTitle(string.git_clone_failed)
    builder.setMessage(error.localizedMessage)
    builder.setPositiveButton(android.R.string.ok, null)
    showWithOverlaySuppression(builder.create(), "main-git-clone-error")
  }

  private fun gotoPreferences() {
    startActivity(Intent(requireActivity(), PreferencesActivity::class.java))
  }

  class GitCloneProgressMonitor(val progress: LinearProgressIndicator, val message: TextView) :
      ProgressMonitor {

    private var cancelled = false

    fun cancel() {
      cancelled = true
    }

    override fun start(totalTasks: Int) {
      runOnUiThread { progress.max = totalTasks }
    }

    override fun beginTask(title: String?, totalWork: Int) {
      runOnUiThread { message.text = title }
    }

    override fun update(completed: Int) {
      runOnUiThread { progress.progress = completed }
    }

    override fun showDuration(enabled: Boolean) {}

    override fun endTask() {}

    override fun isCancelled(): Boolean {
      return cancelled || Thread.currentThread().isInterrupted
    }
  }

  /** 相对时间（「10 分钟前」/「10 minutes ago」），跟随系统语言。 */
  private fun relativeTime(millis: Long): CharSequence =
      android.text.format.DateUtils.getRelativeTimeSpanString(
          millis,
          System.currentTimeMillis(),
          android.text.format.DateUtils.MINUTE_IN_MILLIS,
          android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE)

  /**
   * 主页「最近项目」精简列表：首字母 + 名称 + 相对时间；点击打开，长按弹出项目选项。
   *
   * <p>独立于 [ProjectsListAdapter]（底部弹窗的完整列表仍用它，不受主页改版影响）。
   */
  private class HomeRecentAdapter(
      private val onProjectClick: (File) -> Unit,
      private val onProjectOptions: (File) -> Unit,
  ) : RecyclerView.Adapter<HomeRecentAdapter.VH>() {

    private var projects: List<File> = emptyList()
    private var statuses: List<com.tom.rv2ide.utils.ProjectBuildStatusStore.Status?> = emptyList()

    class VH(view: View) : RecyclerView.ViewHolder(view) {
      val initial: TextView = view.findViewById(R.id.home_recent_initial)
      val name: TextView = view.findViewById(R.id.home_recent_name)
      val status: View = view.findViewById(R.id.home_recent_status)
      val time: TextView = view.findViewById(R.id.home_recent_time)
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): VH =
        VH(LayoutInflater.from(parent.context).inflate(R.layout.item_home_recent, parent, false))

    override fun getItemCount() = projects.size

    override fun onBindViewHolder(holder: VH, position: Int) {
      val project = projects[position]
      val context = holder.itemView.context
      holder.initial.text = project.name.firstOrNull()?.uppercaseChar()?.toString().orEmpty()
      holder.name.text = project.name
      // 最近一次构建结果：成功绿、失败橙；没有记录时不显示
      val status = statuses.getOrNull(position)
      if (status == null) {
        holder.status.visibility = View.GONE
      } else {
        val success = status.result == com.tom.rv2ide.utils.ProjectBuildStatusStore.Result.SUCCESS
        holder.status.backgroundTintList = android.content.res.ColorStateList.valueOf(
            MaterialColors.getColor(
                holder.status,
                if (success) R.attr.acsHomeStatusOkColor else R.attr.acsHomeStatusWarnColor))
        holder.status.visibility = View.VISIBLE
      }
      holder.time.text = android.text.format.DateUtils.getRelativeTimeSpanString(
          project.lastModified(),
          System.currentTimeMillis(),
          android.text.format.DateUtils.MINUTE_IN_MILLIS,
          android.text.format.DateUtils.FORMAT_ABBREV_RELATIVE)
      holder.itemView.contentDescription = context.getString(
          R.string.acs_ui_project_description, project.name, project.absolutePath)
      holder.itemView.setOnClickListener { onProjectClick(project) }
      holder.itemView.setOnLongClickListener {
        onProjectOptions(project)
        true
      }
    }

    @android.annotation.SuppressLint("NotifyDataSetChanged")
    fun submit(
        newProjects: List<File>,
        newStatuses: List<com.tom.rv2ide.utils.ProjectBuildStatusStore.Status?> = emptyList(),
    ) {
      projects = newProjects
      statuses = newStatuses
      notifyDataSetChanged()
    }
  }

  private class ProjectsListAdapter(
      private var projects: List<File>,
      private var recentPaths: Set<String>,
      private val onProjectClick: (File) -> Unit,
      private val onProjectOptions: (File) -> Unit,
      private val showGroups: Boolean = true,
  ) : RecyclerView.Adapter<ProjectsListAdapter.ProjectViewHolder>() {

    private var query = ""
    private var filteredProjects: List<File> = projects
    private var recentCount = projects.count { it.absolutePath in recentPaths }

    class ProjectViewHolder(view: View) : RecyclerView.ViewHolder(view) {
      val projectName: TextView = view.findViewById(R.id.projectName)
      val projectPath: TextView = view.findViewById(R.id.projectPath)
      val open: View = view.findViewById(R.id.project_open)
      val more: View = view.findViewById(R.id.project_more)
      val group: View = view.findViewById(R.id.project_group)
      val groupTitle: TextView = view.findViewById(R.id.project_group_title)
      val groupCount: TextView = view.findViewById(R.id.project_group_count)

      init {
        val icon = view.findViewById<View>(R.id.project_icon)
        icon.background = android.graphics.drawable.GradientDrawable().apply {
          setColor(MaterialColors.getColor(icon, R.attr.colorSurfaceContainerLow))
          cornerRadius = 10f * view.resources.displayMetrics.density
        }
      }
    }

    override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): ProjectViewHolder {
      val view = LayoutInflater.from(parent.context).inflate(R.layout.item_project, parent, false)
      return ProjectViewHolder(view)
    }

    override fun onBindViewHolder(holder: ProjectViewHolder, position: Int) {
      val project = filteredProjects[position]
      val context = holder.itemView.context
      holder.projectName.text = project.name
      holder.projectPath.text = project.absolutePath
      holder.open.contentDescription = context.getString(
          R.string.acs_ui_project_description, project.name, project.absolutePath)
      holder.more.contentDescription = context.getString(R.string.build_env_more_actions, project.name)
      val recent = project.absolutePath in recentPaths
      val showGroup = showGroups && (position == 0 || position == recentCount)
      holder.group.visibility = if (showGroup) View.VISIBLE else View.GONE
      if (showGroup) {
        holder.groupTitle.setText(if (recent) R.string.project_ui_recent else R.string.project_ui_other)
        val count = if (recent) recentCount else filteredProjects.size - recentCount
        holder.groupCount.text = context.resources.getQuantityString(R.plurals.project_ui_count, count, count)
      }
      holder.open.setOnClickListener { onProjectClick(project) }
      holder.more.setOnClickListener { onProjectOptions(project) }
      holder.open.setOnLongClickListener {
        onProjectOptions(project)
        true
      }
    }

    override fun getItemCount() = filteredProjects.size

    fun filter(query: String) {
      this.query = query
      filteredProjects = if (query.isBlank()) projects else projects.filter { project ->
        project.name.contains(query, ignoreCase = true) ||
            project.absolutePath.contains(query, ignoreCase = true)
      }
      recentCount = filteredProjects.count { it.absolutePath in recentPaths }
      notifyDataSetChanged()
    }

    fun updateProjects(newProjects: List<File>, recentPaths: Set<String>) {
      projects = newProjects
      this.recentPaths = recentPaths
      filter(query)
    }
  }
}
