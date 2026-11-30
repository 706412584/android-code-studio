/*
 * This file is part of AndroidCodeStudio.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.tom.rv2ide.actions.filetree

import android.content.Context
import android.graphics.Typeface
import android.os.ParcelFileDescriptor
import android.system.ErrnoException
import android.system.Os
import android.system.OsConstants
import android.widget.TextView
import androidx.appcompat.app.AlertDialog
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.lifecycleScope
import com.tom.rv2ide.actions.ActionData
import com.tom.rv2ide.actions.markInvisible
import com.tom.rv2ide.actions.requireFile
import com.tom.rv2ide.activities.editor.EditorHandlerActivity
import com.tom.rv2ide.ai.tool.ProjectAssemblyPreview
import com.tom.rv2ide.ai.tool.ToolContext
import com.tom.rv2ide.preferences.clampDialogScrollHeight
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.services.AssistantOverlayService
import com.tom.rv2ide.ui.BoundedScrollView
import com.tom.rv2ide.utils.DialogUtils
import java.io.File
import java.io.FileInputStream
import java.io.IOException
import java.io.InterruptedIOException
import kotlin.coroutines.resume
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.job
import kotlinx.coroutines.launch
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withContext

class ViewNativeAssemblyAction(context: Context, override val order: Int) :
    BaseFileTreeAction(context, R.string.view_arm64_assembly, R.drawable.ic_code) {

  override val id = "ide.editor.fileTree.viewNativeAssembly"

  override fun prepare(data: ActionData) {
    super.prepare(data)
    val file = data[File::class.java]
    if (file == null || file.isDirectory || !ProjectAssemblyPreview.isSourceName(file.name) ||
        data.getActivity()?.editorViewModel?.projectDir == null) {
      markInvisible()
    }
  }

  override suspend fun execAction(data: ActionData) {
    val activity = data.requireActivity()
    val editor = activity.editorViewModel
    val project = editor.projectDir ?: return
    val source = data.requireFile()
    activity.lifecycleScope.launch {
      val job = coroutineContext.job
      fun canShow() = editor.projectDir == project && !activity.isFinishing &&
          activity.lifecycle.currentState.isAtLeast(Lifecycle.State.STARTED)
      if (!canShow()) return@launch

      val service = ProjectAssemblyPreview(
          File(activity.filesDir, "usr"), activity.cacheDir, ::openAssemblySource,
      )
      val cancel = ToolContext.CancellationSignal { !job.isActive || editor.projectDir != project }
      var progress = progressDialog(activity, R.string.arm64_assembly_compile_message, job)
      try {
        val assembly = withContext(Dispatchers.IO) {
          // 所有退出路径都由同一个作用域关闭预览，不把临时产物跨线程交给界面持有。
          service.compile(project, source, cancel).use { preview ->
            val index = withContext(Dispatchers.Main.immediate) select@{
              progress.dismiss()
              if (!canShow()) return@select null
              val chosen = chooseFunction(activity, preview.functionNames) ?: return@select null
              if (!canShow()) return@select null
              progress = progressDialog(activity, R.string.please_wait, job)
              chosen
            } ?: return@use null
            preview.disassemble(index, cancel)
          }
        }
        progress.dismiss()
        if (assembly != null && canShow()) {
          showText(activity, R.string.view_arm64_assembly, assembly)
        }
      } catch (_: InterruptedIOException) {
        // 取消或切换项目，不弹出旧结果。
      } catch (e: IOException) {
        progress.dismiss()
        if (canShow()) {
          showText(activity, R.string.arm64_assembly_failed, e.message.orEmpty())
        }
      } finally {
        progress.dismiss()
      }
    }
  }

  private fun progressDialog(activity: EditorHandlerActivity, message: Int, job: Job): AlertDialog {
    val dialog = DialogUtils.newProgressDialog(
        activity, activity.getString(R.string.view_arm64_assembly), activity.getString(message), true,
    ) { _, _ -> job.cancel() }.create()
    dialog.setOnCancelListener { job.cancel() }
    return show(activity, dialog)
  }

  private suspend fun chooseFunction(activity: EditorHandlerActivity, names: List<String>): Int? {
    var dialog: AlertDialog? = null
    return try {
      suspendCancellableCoroutine { selection ->
        val picker = DialogUtils.newMaterialDialogBuilder(activity)
            .setTitle(R.string.arm64_assembly_choose_function)
            .setItems(names.toTypedArray()) { _, index ->
              if (selection.isActive) selection.resume(index)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
        dialog = picker
        picker.setOnDismissListener {
          if (selection.isActive) selection.resume(null)
        }
        show(activity, picker)
      }
    } finally {
      dialog?.dismiss()
    }
  }

  private fun showText(activity: EditorHandlerActivity, title: Int, body: String) {
    val padding = (20 * activity.resources.displayMetrics.density).toInt()
    val scroll = BoundedScrollView(activity).apply {
      setPadding(padding, padding, padding, padding)
      addView(TextView(activity).apply {
        text = body
        typeface = Typeface.MONOSPACE
        setTextIsSelectable(true)
      })
    }
    val dialog = DialogUtils.newMaterialDialogBuilder(activity)
        .setTitle(title)
        .setView(scroll)
        .setPositiveButton(android.R.string.ok, null)
        .create()
    clampDialogScrollHeight(dialog, scroll, activity)
    show(activity, dialog)
  }

  private fun show(activity: EditorHandlerActivity, dialog: AlertDialog): AlertDialog =
      AssistantOverlayService.suppressWhileShown(dialog, activity, id).apply { show() }
}

/** 源码路径已经规范化并通过工作区检查；仍须验证实际打开的文件。 */
@Throws(IOException::class)
internal fun openAssemblySource(source: File): FileInputStream {
  var pending: ParcelFileDescriptor? = null
  try {
    val flags = OsConstants.O_RDONLY or OsConstants.O_CLOEXEC or
        OsConstants.O_NOFOLLOW or OsConstants.O_NONBLOCK
    val fd = Os.open(source.path, flags, 0)
    val opened = try {
      ParcelFileDescriptor.dup(fd).also { pending = it }
    } finally {
      Os.close(fd)
    }
    // 核对描述符，而不是再解析源码路径。目录在检查后换成链接时也不能读到区外内容。
    if (!OsConstants.S_ISREG(Os.fstat(opened.fileDescriptor).st_mode) ||
        Os.readlink("/proc/self/fd/${opened.fd}") != source.path) {
      throw IOException("所选源码不是普通文件，或位置已变更。请重新选择。")
    }
    return ParcelFileDescriptor.AutoCloseInputStream(opened).also { pending = null }
  } catch (e: ErrnoException) {
    throw IOException("无法安全打开所选源码：${source.name}", e)
  } finally {
    pending?.close()
  }
}
