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
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.actions.build

import android.app.Activity
import android.content.Context
import android.os.Build
import android.text.format.Formatter
import android.view.View
import android.widget.ArrayAdapter
import android.widget.RadioGroup
import androidx.appcompat.app.AlertDialog
import androidx.core.content.ContextCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.MaterialAutoCompleteTextView
import com.tom.rv2ide.R
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.BaseBuildAction
import com.tom.rv2ide.actions.openApplicationModuleChooser
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.projects.IProjectManager
import com.tom.rv2ide.projects.android.AndroidModule
import com.tom.rv2ide.projects.builder.BuildService
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.services.builder.GradleBuildService
import com.tom.rv2ide.services.builder.SlimBuildFiles
import com.tom.rv2ide.services.builder.SlimBuildReport
import com.tom.rv2ide.services.builder.SlimBuildReport.InstallDecision
import com.tom.rv2ide.services.builder.SlimBuildRequest
import com.tom.rv2ide.utils.ApkInstaller
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.InstallationResultHandler
import com.tom.rv2ide.utils.flashError
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import org.slf4j.LoggerFactory

/**
 * 编辑器工具栏的「精简打包」：对所选变体按次启用 R8 与资源裁剪。
 *
 * 设置里的 R8 开关和模式只作用于这里，普通调试构建的参数完全不变——精简构建靠
 * [SlimBuildRequest] 带上的单次 Gradle 参数启用，不往连接级参数里写任何东西。
 *
 * 继承 [BaseBuildAction]：它是一次本地 Gradle 构建，构建进行中要禁用。
 */
class SlimBuildAction(context: Context, override val order: Int) : BaseBuildAction() {

  override val id: String = "ide.editor.build.slimBuild"

  companion object {
    private val log = LoggerFactory.getLogger(SlimBuildAction::class.java)
  }

  init {
    label = context.getString(string.slim_build_action_label)
    icon = ContextCompat.getDrawable(context, drawable.ic_package)
  }

  // 表单与结果都是对话框，必须在 UI 线程弹出
  override var requiresUIThread: Boolean = true

  override suspend fun execAction(data: ActionData): Boolean {
    openApplicationModuleChooser(data) { module -> showForm(data, module) }
    return true
  }

  private fun showForm(data: ActionData, module: AndroidModule) {
    val activity = data.getActivity() ?: return
    val variants = module.variants.map { it.name }
    if (variants.isEmpty()) {
      activity.flashError(string.slim_build_no_variants)
      return
    }

    val enabled = BuildPreferences.slimBuildEnabled
    val dialog =
        MaterialAlertDialogBuilder(activity)
            .setTitle(string.slim_build_title)
            .setView(R.layout.dialog_slim_build)
            .setPositiveButton(
                if (enabled) string.slim_build_start else string.slim_build_enable_and_start,
                null,
            )
            .setNegativeButton(string.slim_build_close, null)
            .create()

    dialog.setOnShowListener {
      val form = dialog.findViewById<View>(R.id.slim_form) ?: return@setOnShowListener
      val variantInput = form.findViewById<MaterialAutoCompleteTextView>(R.id.slim_variant)
      val modeGroup = form.findViewById<RadioGroup>(R.id.slim_mode)

      form.findViewById<View>(R.id.slim_notice).isVisible = !enabled
      modeGroup.check(
          if (BuildPreferences.slimBuildMode == SlimBuildRequest.MODE_OBFUSCATE) {
            R.id.slim_mode_obfuscate
          } else {
            R.id.slim_mode_shrink
          }
      )
      variantInput.setAdapter(
          ArrayAdapter(activity, android.R.layout.simple_list_item_1, variants)
      )
      variantInput.setText(module.getSelectedVariant()?.name ?: variants.first(), false)
      variantInput.setOnItemClickListener { _, _, position, _ ->
        variantInput.setText(variants[position], false)
      }

      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val variantName = variantInput.text?.toString().orEmpty()
        if (variantName !in variants) {
          activity.flashError(string.slim_build_no_variants)
          return@setOnClickListener
        }
        // 开关关着时按钮是「开启 R8 并打包」：点下去就顺手把开关打开，写的是同一个偏好。
        if (!enabled) {
          BuildPreferences.slimBuildEnabled = true
        }
        dialog.dismiss()
        startBuild(
            data,
            module,
            variantName,
            obfuscate = modeGroup.checkedRadioButtonId == R.id.slim_mode_obfuscate,
        )
      }
    }
    dialog.show()
  }

  private fun startBuild(
      data: ActionData,
      module: AndroidModule,
      variantName: String,
      obfuscate: Boolean,
  ) {
    val activity = data.getActivity() ?: return
    val buildService = buildService
    val variant = module.getVariant(variantName)
    val projectRoot = IProjectManager.getInstance().getWorkspace()?.getProjectDir()
    if (buildService == null || variant == null || projectRoot == null) {
      log.error(
          "Cannot start slim build. buildService={}, variant='{}', projectRoot={}",
          buildService,
          variantName,
          projectRoot,
      )
      activity.flashError(string.slim_build_failed)
      return
    }

    val request =
        try {
          val workDir = File(Environment.TMP_DIR, SlimBuildFiles.ASSET_DIR).apply { mkdirs() }
          SlimBuildFiles.fromAssets(
              activity.assets,
              SlimBuildFiles.INIT_SCRIPT,
              File(workDir, SlimBuildFiles.INIT_SCRIPT),
          )
          SlimBuildFiles.fromAssets(
              activity.assets,
              SlimBuildFiles.SHRINK_RULES,
              File(workDir, SlimBuildFiles.SHRINK_RULES),
          )
          SlimBuildRequest.create(
                  module = module.path,
                  variant = variant.name,
                  mode =
                      if (obfuscate) SlimBuildRequest.MODE_OBFUSCATE
                      else SlimBuildRequest.MODE_SHRINK,
                  assembleTask = "${module.path}:${variant.mainArtifact.assembleTaskName}",
                  workDir = workDir,
                  projectCacheDir = File(projectRoot, ".gradle/${SlimBuildFiles.ASSET_DIR}-cache"),
              )
              .also { it.reportFile.delete() }
        } catch (e: Exception) {
          log.error("Failed to prepare slim build request", e)
          activity.flashError(string.slim_build_failed)
          return
        }

    // 与快速运行一致：连接可能是新建的（server 被回收或退出过），要先确保 tooling server
    // 已启动，否则 executeTasks 会同步抛 ToolingServerNotStartedException。
    val gradleService = buildService as? GradleBuildService
    if (gradleService == null) {
      runBuild(data, buildService, request)
      return
    }
    var handled = false
    val proceed = {
      if (!handled) {
        handled = true
        runBuild(data, buildService, request)
      }
    }
    val startedNow = gradleService.ensureToolingServerStarted { proceed() }
    if (!startedNow) {
      // 正在启动：给用户一个明确反馈，避免以为点击没生效而重复点。
      activity.runOnUiThread {
        activity.setStatus(activity.getString(string.msg_initializing_project))
      }
    }
  }

  private fun runBuild(data: ActionData, buildService: BuildService, request: SlimBuildRequest) {
    val activity = data.getActivity() ?: return

    // 挂在编辑器的 lifecycleScope 而不是 actionScope：编辑器每次被暂停（切到别的应用、系统
    // 对话框盖住、熄屏）都会销毁并重新注册全部动作，actionScope 随之被取消。精简构建要跑几分钟，
    // 中途切走是常态——挂在 actionScope 上，构建照常完成，结果对话框却静默丢失。
    // 整条链仍要兜住异常：未捕获异常会直接杀进程。
    activity.lifecycleScope.launch(Dispatchers.IO) {
      try {
        activity.saveAllResult()

        val result = buildService.executeTasks(request.tasks, request.arguments).get()
        if (result?.isSuccessful != true) {
          log.error("Slim build of variant '{}' failed", request.variant)
          return@launch
        }

        val report = SlimBuildReport.parse(request.reportFile, request.requestId)
        request.reportFile.delete()
        withContext(Dispatchers.Main) {
          if (report == null) {
            activity.flashError(string.slim_build_no_report)
          } else {
            showResult(data, report)
          }
        }
      } catch (e: Throwable) {
        // lifecycleScope 被取消（编辑器销毁）时照常向上传播，不要当成构建失败弹提示。
        coroutineContext.ensureActive()
        log.error("Failed to run slim build of variant '{}'", request.variant, e)
        activity.runOnUiThread {
          activity.flashError(e.message ?: activity.getString(string.slim_build_failed))
        }
      }
    }
  }

  private fun showResult(data: ActionData, report: SlimBuildReport) {
    val activity = data.getActivity() ?: return
    if (activity.isFinishing || activity.isDestroyed) {
      return
    }
    val decision = report.installDecision(Build.SUPPORTED_ABIS.toList())
    val message = buildString {
      for (apk in report.apks) {
        append(apk.file.name)
          .append("  ")
          .append(Formatter.formatShortFileSize(activity, apk.sizeBytes))
          .append('\n')
      }
      append('\n')
      append(activity.getString(string.slim_build_result_output, report.apkDir.absolutePath))
          .append('\n')
      report.mappingFile?.let {
        append(activity.getString(string.slim_build_result_mapping, it.absolutePath))
            .append('\n')
      }
      report.notice?.let { append('\n').append(noticeText(activity, it)) }
      if (decision is InstallDecision.Blocked) {
        append('\n').append(activity.getString(blockedText(decision)))
      } else if (decision is InstallDecision.Install) {
        // 实测 MIUI 一系的系统安装器默认勾选「自动清除安装包」，装完会把源文件删掉。
        append('\n').append(activity.getString(string.slim_build_install_hint))
      }
    }

    val builder =
        MaterialAlertDialogBuilder(activity)
            .setTitle(string.slim_build_done_title)
            .setMessage(message)
            .setNegativeButton(string.slim_build_close, null)
    if (decision is InstallDecision.Install) {
      builder.setPositiveButton(string.slim_build_install) { _, _ ->
        install(data, decision.apk.file)
      }
    }
    builder.show()
  }

  /** 报告里的提示码换成 localized 文案；不认识的码原样显示。 */
  private fun noticeText(activity: Activity, notice: String): String =
      if (notice == SlimBuildReport.NOTICE_DONTOBFUSCATE) {
        activity.getString(string.slim_build_notice_dontobfuscate)
      } else {
        notice
      }

  private fun blockedText(reason: InstallDecision.Blocked): Int =
      when (reason) {
        InstallDecision.Blocked.UNSIGNED -> string.slim_build_install_blocked_unsigned
        InstallDecision.Blocked.SPLIT_SET -> string.slim_build_install_blocked_split
        InstallDecision.Blocked.NO_MATCHING_ABI -> string.slim_build_install_blocked_abi
        InstallDecision.Blocked.MULTIPLE_MATCH -> string.slim_build_install_blocked_multiple
      }

  private fun install(data: ActionData, apk: File) {
    val activity = data.getActivity() ?: return
    ApkInstaller.installApk(
        activity,
        InstallationResultHandler.createEditorActivitySender(activity),
        apk,
        activity.installationSessionCallback(),
    )
  }
}
