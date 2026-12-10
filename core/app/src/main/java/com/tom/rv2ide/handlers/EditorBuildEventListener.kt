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

/*
 * Modified by Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null
 * ++ ndk checks
 */

package com.tom.rv2ide.handlers

import android.content.Context
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.tooling.api.messages.result.BuildInfo
import com.tom.rv2ide.tooling.events.ProgressEvent
import com.tom.rv2ide.tooling.events.configuration.ProjectConfigurationStartEvent
import com.tom.rv2ide.tooling.events.task.TaskStartEvent
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import java.io.File
import java.lang.ref.WeakReference
import org.slf4j.LoggerFactory

/**
 * Handles events received from [GradleBuildService] updates [EditorHandlerActivity].
 *
 * @author Akash Yadav
 */
class EditorBuildEventListener : GradleBuildService.EventListener {

  private var enabled = true
  private var activityReference: WeakReference<EditorHandlerActivity> = WeakReference(null)
  private var ndkCheckPerformed = false

  companion object {

    private val log = LoggerFactory.getLogger(EditorBuildEventListener::class.java)
  }

  private val _activity: EditorHandlerActivity?
    get() = activityReference.get()

  private val activity: EditorHandlerActivity
    get() = checkNotNull(activityReference.get()) { "Activity reference has been destroyed!" }

  fun setActivity(activity: EditorHandlerActivity) {
    this.activityReference = WeakReference(activity)
    this.enabled = true
    this.ndkCheckPerformed = false // Reset NDK check when activity is set
  }

  fun release() {
    activityReference.clear()
    this.enabled = false
    this.ndkCheckPerformed = false
  }

  override fun prepareBuild(buildInfo: BuildInfo) {
    checkActivity("prepareBuild") ?: return

    val isFirstBuild = GeneralPreferences.isFirstBuild
    activity.setStatus(
        activity.getString(if (isFirstBuild) string.preparing_first else string.preparing)
    )

    if (isFirstBuild) {
      activity.showFirstBuildNotice()
    }

    // Check for NDK requirements before build starts
    checkNdkRequirements()

    activity.editorViewModel.isBuildInProgress = true
    activity.content.bottomSheet.clearBuildOutput()

    if (buildInfo.tasks.isNotEmpty()) {
      activity.content.bottomSheet.appendBuildOut(
          activity.getString(R.string.title_run_tasks) + " : " + buildInfo.tasks
      )
    }
  }

  override fun onBuildSuccessful(tasks: List<String?>) {
    checkActivity("onBuildSuccessful") ?: return

    analyzeCurrentFile()

    GeneralPreferences.isFirstBuild = false
    activity.editorViewModel.isBuildInProgress = false
    recordBuildResult(success = true)

    activity.flashSuccess(R.string.build_status_sucess)
  }

  override fun onProgressEvent(event: ProgressEvent) {
    checkActivity("onProgressEvent") ?: return

    if (event is ProjectConfigurationStartEvent || event is TaskStartEvent) {
      activity.setStatus(event.descriptor.displayName)
    }
  }

  override fun onBuildFailed(tasks: List<String?>) {
    checkActivity("onBuildFailed") ?: return

    analyzeCurrentFile()

    GeneralPreferences.isFirstBuild = false
    activity.editorViewModel.isBuildInProgress = false
    recordBuildResult(success = false)

    activity.flashError(R.string.build_status_failed)
  }

  /** 记录当前项目最近一次构建结果，供主页状态标签/圆点使用；取不到项目目录时忽略。 */
  private fun recordBuildResult(success: Boolean) {
    runCatching {
      val dir = IProjectManager.getInstance().projectDirPath
      if (dir.isNotBlank()) com.tom.rv2ide.utils.ProjectBuildStatusStore.record(File(dir), success)
    }.onFailure { log.warn("Failed to record build result", it) }
  }

  override fun onOutput(line: String?) {
    checkActivity("onOutput") ?: return

    line?.let { activity.appendBuildOutput(it) }
    // TODO This can be handled better when ProgressEvents are received from Tooling API server
    if (line!!.contains("BUILD SUCCESSFUL") || line.contains("BUILD FAILED")) {
      activity.setStatus(line)
    }
  }

  /** Check if the project requires NDK and show dialog if NDK is not installed */
  private fun checkNdkRequirements() {
    if (ndkCheckPerformed) {
      return // Only check once per activity session
    }

    ndkCheckPerformed = true

    try {
      val projectManager = IProjectManager.getInstance()
      val projectRoot = File(projectManager.projectDirPath)

      if (hasNativeFiles(projectRoot) && !isNdkInstalled()) {
        showNdkNotInstalledDialog(activity)
      }
    } catch (e: Exception) {
      log.warn("Failed to check NDK requirements", e)
    }
  }

  /** Check if the project contains native files that require NDK */
  private fun hasNativeFiles(projectRoot: File): Boolean {
    // 旧模板放在 jni/，当前的 C++ 模板放在 cpp/（见 NativeCpp.createProject）。
    val legacy = File(projectRoot, "app/src/main/jni")
    val current = File(projectRoot, "app/src/main/cpp")
    return File(legacy, "Android.mk").exists() ||
        File(legacy, "CMakeLists.txt").exists() ||
        File(current, "Android.mk").exists() ||
        File(current, "CMakeLists.txt").exists()
  }

  /**
   * Check if NDK is installed.
   *
   * <p>不钉版本号、也不执行 clang：只要 `ndk/<version>/ndk-build` 或 `source.properties`
   * 存在就算可用。此前写死 28.2.13676358 会让装了 29 等新版本被判「未安装」；
   * 而宿主 clang 在 Android 上本来就跑不了。判据统一在
   * [com.tom.rv2ide.utils.NdkUtils]。
   */
  private fun isNdkInstalled(): Boolean = com.tom.rv2ide.utils.NdkUtils.isAnyInstalled()

  /** Show dialog when NDK is not installed but required */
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

  private fun analyzeCurrentFile() {
    checkActivity("analyzeCurrentFile") ?: return

    val editorView = _activity?.getCurrentEditor()
    if (editorView != null) {
      val editor = editorView.editor
      editor?.analyze()
    }
  }

  /**
   * 取可用的 Activity；不可用时返回 null 并自禁用。
   *
   * <p><b>为什么要同时判 isDestroyed</b>：WeakReference 仍能取到对象只说明它还没被 GC，
   * 不代表它可用。配置变更、系统后台回收走的是「销毁但不 finish」：此时
   * `isFinishing=false` → `isDestroying=false` → `ProjectHandlerActivity.preDestroy`
   * 里那段 `if (isDestroying)` 整块被跳过，`release()` 不会被调用，本类 `enabled` 仍为 true；
   * 而 Activity 的 `_binding` 已在 `BaseEditorActivity.preDestroy` 里置空。
   * 只判引用非空的旧写法于是放行，下一行 `activity.content` 直接抛
   * `IllegalStateException: Activity has been destroyed`——实测崩溃栈正是
   * `prepareBuild → activity.content → getBinding`。
   *
   * <p>本类方法由 `GradleBuildService.wrap` 经 `runOnUiThread` 投递，与销毁同在主线程，
   * 因此不存在「判完立刻被销毁」的间隙。
   */
  private fun checkActivity(action: String): EditorHandlerActivity? {
    if (!enabled) return null

    val activity = _activity
    if (activity == null || activity.isDestroyed) {
      log.warn("[{}] Activity reference has been destroyed!", action)
      enabled = false
      return null
    }
    return activity
  }
}
