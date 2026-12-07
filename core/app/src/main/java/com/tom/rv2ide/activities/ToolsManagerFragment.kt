/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.activities

import android.content.res.ColorStateList
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import androidx.annotation.StringRes
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.databinding.FragmentToolsManagerBinding
import com.tom.rv2ide.databinding.LayoutBuildEnvironmentVersionBinding
import com.tom.rv2ide.utils.FlutterMirror
import com.tom.rv2ide.utils.PythonMirror
import com.tom.rv2ide.utils.RgMirror
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * 工具链标签：镜像直装的独立工具（Python 3.14 / ripgrep / Flutter SDK）。
 *
 * <p><b>与 SDK/JDK 标签的区别</b>：这几样不是「构建 Java/Kotlin 项目」的一环，
 * 而是 AI 助手与脚本生态的运行件——python 供 AI 写脚本跑分析、模板工具链；
 * rg 让 AI 的 grep 工具在大仓库上从秒级降到百毫秒级（装上即生效，无需重启）；
 * Flutter SDK（TermuxVoid 预编译，bionic 原生）让 Flutter 模板的 APK
 * 在手机上本地构建（release AOT 含三 ABI）——云编译不再是唯一出包路径。
 * 都走 Gitee 镜像（自举源没有这些包），不装不影响任何既有功能。
 */
class ToolsManagerFragment : Fragment() {

  private var _binding: FragmentToolsManagerBinding? = null
  private val binding get() = checkNotNull(_binding)
  private val host get() = requireActivity() as BuildEnvironmentActivity
  private var output: BuildEnvironmentLog? = null

  override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
    _binding = FragmentToolsManagerBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    output = BuildEnvironmentLog(binding.operationLog, viewLifecycleOwner)
    renderRows()
  }

  private fun renderRows() {
    val container = binding.toolsContainer
    container.removeAllViews()

    addToolRow(
        container,
        title = getString(R.string.tools_python_title),
        meta = getString(R.string.tools_python_meta),
        installed = PythonMirror.isInstalled(),
        unavailable = !PythonMirror.isAvailable(),
    ) { confirmInstall(R.string.tools_python_title, R.string.tools_install_confirm,
        R.string.tools_installing, R.string.tools_install_ok, R.string.tools_install_failed) { log ->
          withContext(Dispatchers.IO) { PythonMirror.install(log::append) }
        } }

    container.addEnvironmentDivider()

    addToolRow(
        container,
        title = getString(R.string.tools_rg_title),
        meta = getString(R.string.tools_rg_meta),
        installed = RgMirror.isInstalled(),
        unavailable = !RgMirror.isAvailable(),
    ) { confirmInstall(R.string.tools_rg_title, R.string.tools_install_confirm,
        R.string.tools_installing, R.string.tools_install_ok, R.string.tools_install_failed) { log ->
      withContext(Dispatchers.IO) { RgMirror.install(log::append) }
    } }

    container.addEnvironmentDivider()

    addToolRow(
        container,
        title = getString(R.string.tools_flutter_title),
        meta = getString(R.string.tools_flutter_meta),
        installed = FlutterMirror.isInstalled(),
        unavailable = !FlutterMirror.isAvailable(),
    ) { confirmInstall(R.string.tools_flutter_title, R.string.tools_flutter_confirm,
        R.string.tools_installing, R.string.tools_install_ok, R.string.tools_install_failed) { log ->
      withContext(Dispatchers.IO) { FlutterMirror.install(log::append) }
    } }

    container.addEnvironmentDivider()

    // 检测当前打开工程（或缓存里最近工程）实际使用的 RN 版本，没有 RN 工程时
    // 展示受支持的默认版本。RN release 构建没有 arm64 hermesc 必挂，这里是
    // 「缺少环境 → 指引下载」闭环的入口之一。
    val rnVersion = currentReactNativeVersion()
    addToolRow(
        container,
        title = getString(R.string.tools_hermes_title),
        meta = getString(R.string.tools_hermes_meta),
        installed = com.tom.rv2ide.utils.HermesMirror.isInstalled(rnVersion),
        unavailable = !com.tom.rv2ide.utils.HermesMirror.isAvailable(),
    ) { confirmInstall(R.string.tools_hermes_title, R.string.tools_hermes_confirm,
        R.string.tools_installing, R.string.tools_install_ok, R.string.tools_install_failed) { log ->
      withContext(Dispatchers.IO) { com.tom.rv2ide.utils.HermesMirror.install(rnVersion, log::append) }
    } }

    container.addEnvironmentHint(R.string.tools_install_hint)
  }

  /**
   * 当前工程使用的 RN 版本（读 node_modules/react-native/package.json）。
   *
   * 没有打开的 RN 工程时回落到 HermesMirror 分发表的默认版本（第一个 key），
   * 让用户在拿到 RN 工程前也能预装工具链。
   */
  private fun currentReactNativeVersion(): String {
    return try {
      val projectDir = com.tom.rv2ide.projects.internal.ProjectManagerImpl
          .getInstance().projectDirPath
      val manifest = projectDir?.let { java.io.File(it, "node_modules/react-native/package.json") }
      if (manifest != null && manifest.isFile) {
        com.google.gson.JsonParser.parseReader(manifest.reader()).asJsonObject
            .get("version")?.takeIf { it.isJsonPrimitive }?.asString
            ?.takeIf { com.tom.rv2ide.utils.HermesMirror.isSupported(it) }
            ?: fallbackReactNativeVersion()
      } else fallbackReactNativeVersion()
    } catch (_: Exception) {
      fallbackReactNativeVersion()
    }
  }

  private fun fallbackReactNativeVersion(): String =
      com.tom.rv2ide.utils.HermesMirror.defaultReactNativeVersion()

  /** 复用版本行布局：图标 + 标题 + 描述 + 右侧动作按钮。 */
  private fun addToolRow(
      container: LinearLayout,
      title: String,
      meta: String,
      installed: Boolean,
      unavailable: Boolean,
      onInstall: () -> Unit,
  ) {
    val row = LayoutBuildEnvironmentVersionBinding.inflate(layoutInflater, container, false)
    row.versionIcon.isVisible = true
    row.versionIcon.environmentBackground(
        if (installed) R.attr.colorPrimaryContainer else R.attr.colorSurfaceContainerLow)
    row.versionTitle.text = title
    row.versionMeta.text =
        when {
          installed -> getString(R.string.tools_installed)
          unavailable -> getString(R.string.tools_unavailable_arch)
          else -> meta
        }
    if (installed) {
      row.root.environmentBackground(R.attr.colorSurfaceContainerLow, 12f)
      val padding = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm)
      row.root.setPaddingRelative(padding, padding, padding, padding)
      row.environmentBadge(getString(R.string.tools_installed_badge), current = true)
      row.versionAction.isVisible = false
    } else {
      row.versionAction.isVisible = true
      row.versionAction.setText(R.string.jdk_install_action)
      row.versionAction.contentDescription =
        getString(R.string.build_env_install_item, title)
      row.versionAction.backgroundTintList = ColorStateList.valueOf(
          MaterialColors.getColor(row.root, R.attr.colorPrimaryContainer))
      row.versionAction.setTextColor(MaterialColors.getColor(row.root, R.attr.colorOnPrimaryContainer))
      row.versionAction.setOnClickListener { onInstall() }
    }
    container.addView(row.root)
  }

  private fun confirmInstall(
      @StringRes titleRes: Int,
      @StringRes confirmMessage: Int,
      @StringRes running: Int,
      @StringRes success: Int,
      @StringRes failure: Int,
      action: suspend (BuildEnvironmentLog) -> Boolean,
  ) {
    if (!host.canStartOperation()) return
    val title = getString(titleRes)
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(title)
        .setMessage(confirmMessage)
        .setPositiveButton(android.R.string.ok) { _, _ ->
          performOperation(title, running, success, failure, action)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun performOperation(
      title: String,
      @StringRes running: Int,
      @StringRes success: Int,
      @StringRes failure: Int,
      action: suspend (BuildEnvironmentLog) -> Boolean,
  ) {
    val log = checkNotNull(output)
    viewLifecycleOwner.lifecycleScope.launch {
      host.runOperation {
        log.begin(getString(running, title))
        val ok = try {
          action(log)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          log.append(e.message ?: e.javaClass.simpleName)
          false
        }
        log.end(getString(if (ok) success else failure, title), ok)
        renderRows()
      }
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    output = null
    _binding = null
  }
}
