/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of GNU GPL v3.
 */
package com.tom.rv2ide.services.builder

import android.app.Activity
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.utils.HermesMirror
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.cancel
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 「缺少构建环境 → 弹窗直接安装」的桥接层。
 *
 * <p>预检（[CrossPlatformBuildEnvironment.check]）发现缺 hermesc / Flutter SDK 时，
 * 原先只弹 toast 让用户自己去「构建环境 → 工具链」。真机实测两跳路径太深：
 * toast 转瞬即逝、工具链页还要重新找那一行。这里把安装动作搬到弹窗里——
 * 用户点「安装」就地下载/校验/落盘，装完直接回调重试构建。
 *
 * <p>文案与安装逻辑全部复用 [HermesMirror] / [FlutterMirror]，不另写一套。
 */
object MissingToolDialog {

  /** 预检失败里「可由本弹窗直接安装」的部分；其余（缺 node_modules、wrapper 等）返回 null。 */
  fun fromCheckFailure(error: Throwable): Installable? {
    return when (error) {
      is MissingHermesException -> Installable(
          title = "Hermes 工具链 (RN ${error.rnVersion})",
          message = "React Native ${error.rnVersion} 的 JS 构建需要 arm64 hermesc"
              + "（npm 包只带 x86-64 版本）。需要联网下载约 2.3MB。",
          install = { onLine -> HermesMirror.install(error.rnVersion, onLine) },
          installableNow = { HermesMirror.isSupported(error.rnVersion) && HermesMirror.isAvailable() },
          notInstallableHint = "RN ${error.rnVersion} 暂无设备端 arm64 hermesc 分发（受支持版本："
              + HermesMirror.defaultReactNativeVersion() + "）；请把 RN 固定在受支持版本。",
      )
      else -> null
    }
  }

  /** 一个可直接执行的安装项。 */
  data class Installable(
      val title: String,
      val message: String,
      val install: suspend (onOutput: (String) -> Unit) -> Boolean,
      val installableNow: () -> Boolean,
      val notInstallableHint: String,
  )

  /** 同一时间只允许一个安装弹窗（多点构建会并发走到这里）。 */
  private val showing = AtomicBoolean(false)

  /**
   * 弹窗 + 安装 + 重试。
   *
   * @param onRetry 安装成功后回调（在主线程）；调用方在这里重新发起构建。
   * @return true 表示已接手处理（弹窗已显示或安装中），调用方应中止本次构建；
   *   false 表示不适用（非可安装错误 / 已有一个弹窗在跑 / 安装不可用），此时
   *   退回 toast 文案的行为。
   */
  fun showOrFallback(activity: Activity, error: Throwable, onRetry: () -> Unit): Boolean {
    val installable = fromCheckFailure(error) ?: return false
    if (!showing.compareAndSet(false, true)) {
      // 已有一个安装弹窗在跑：不再叠一个，也不静默吞掉。
      activity.runOnUiThread { com.tom.rv2ide.utils.flashError(installable.title + " 安装进行中…") }
      return true
    }
    if (!activity.isFinishing && !activity.isDestroyed) {
      activity.runOnUiThread {
        try {
          showInternal(activity, installable, onRetry)
        } finally {
          // 弹窗生命周期结束（取消/关闭）才放行；安装成功路径在 showInternal 内串行完成。
        }
      }
      return true
    }
    showing.set(false)
    return false
  }

  private fun showInternal(activity: Activity, item: Installable, onRetry: () -> Unit) {
    if (!item.installableNow()) {
      MaterialAlertDialogBuilder(activity)
          .setTitle(item.title)
          .setMessage(item.notInstallableHint)
          .setPositiveButton(android.R.string.ok, null)
          .show()
      showing.set(false)
      return
    }
    MaterialAlertDialogBuilder(activity)
        .setTitle(item.title)
        .setMessage(item.message)
        .setPositiveButton(R.string.missing_tool_install) { dialog, _ ->
          dialog.dismiss()
          performInstall(activity, item, onRetry)
        }
        .setNegativeButton(android.R.string.cancel) { _, _ -> showing.set(false) }
        .setOnCancelListener { showing.set(false) }
        .show()
  }

  private fun performInstall(activity: Activity, item: Installable, onRetry: () -> Unit) {
    val lines = StringBuilder()
    // 进度弹窗：滚动日志视图，与构建环境页的操作日志同观感。
    val view = android.widget.ScrollView(activity)
    val textView = android.widget.TextView(activity).apply {
      setPadding(48, 32, 48, 32)
      text = "开始安装…\n"
      setTextAppearance(android.R.style.TextAppearance_DeviceDefault_Small)
    }
    view.addView(textView)
    val progress = MaterialAlertDialogBuilder(activity)
        .setTitle(activity.getString(R.string.missing_tool_installing, item.title))
        .setView(view)
        .setCancelable(false)
        .show()

    // 独立 scope（不用 lifecycleScope：参数是 android.app.Activity，minSdk 26 上它
    // 不是 LifecycleOwner 的编译可见实现）。安装结束后整块结束，无泄漏面。
    val scope = kotlinx.coroutines.CoroutineScope(
        kotlinx.coroutines.Dispatchers.IO + kotlinx.coroutines.SupervisorJob())
    scope.launch {
      val ok = try {
        item.install { line ->
          synchronized(lines) { lines.append(line).append('\n') }
          activity.runOnUiThread { textView.text = lines.toString() }
        }
      } catch (e: Exception) {
        false
      }
      withContext(Dispatchers.Main) {
        progress.dismiss()
        showing.set(false)
        if (ok) {
          onRetry()
        } else {
          MaterialAlertDialogBuilder(activity)
              .setTitle(item.title)
              .setMessage(activity.getString(R.string.missing_tool_install_failed, item.title))
              .setPositiveButton(android.R.string.ok, null)
              .show()
        }
      }
      scope.cancel()
    }
  }
}
