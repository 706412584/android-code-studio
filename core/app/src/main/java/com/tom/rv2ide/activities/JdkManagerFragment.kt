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
import android.widget.Toast
import androidx.annotation.StringRes
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.termux.shared.interact.ShareUtils
import com.tom.rv2ide.R
import com.tom.rv2ide.app.configuration.IJdkDistributionProvider
import com.tom.rv2ide.databinding.FragmentJdkManagerBinding
import com.tom.rv2ide.databinding.LayoutBuildEnvironmentVersionBinding
import com.tom.rv2ide.models.JdkDistribution
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.utils.JdkInstaller
import com.tom.rv2ide.utils.JdkMirror
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Java JDK 标签；安装、切换仍是两件独立操作，当前版本不能卸载。 */
class JdkManagerFragment : Fragment() {

  private var _binding: FragmentJdkManagerBinding? = null
  private val binding get() = checkNotNull(_binding)
  private val host get() = requireActivity() as BuildEnvironmentActivity
  private var output: BuildEnvironmentLog? = null
  private val installer = JdkInstaller()
  private var versions: List<String> = emptyList()
  private var installed: List<JdkDistribution> = emptyList()

  override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
    _binding = FragmentJdkManagerBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    output = BuildEnvironmentLog(binding.operationLog, viewLifecycleOwner)
    binding.jdkContainer.addEnvironmentHint(R.string.build_env_jdk_loading)
    viewLifecycleOwner.lifecycleScope.launch {
      versions = withContext(Dispatchers.IO) {
        runCatching { JdkInstaller.discoverAvailable() }.getOrDefault(JdkInstaller.FALLBACK_VERSIONS)
      }
      refresh()
    }
  }

  private suspend fun refresh() {
    installed = withContext(Dispatchers.IO) {
      runCatching {
        IJdkDistributionProvider.getInstance().run {
          loadDistributions()
          installedDistributions
        }
      }.getOrDefault(emptyList())
    }.sortedByDescending { majorVersion(it).toIntOrNull() ?: 0 }
    renderRows()
  }

  private fun renderRows() {
    val container = binding.jdkContainer
    container.removeAllViews()
    val current = installed.firstOrNull { isSelected(it) }
    container.addEnvironmentSection(R.string.build_env_jdk_current)
    if (current == null) {
      container.addEnvironmentHint(R.string.build_env_jdk_none_current)
    } else {
      addInstalledRow(container, current, true)
    }

    val others = installed.filterNot { isSelected(it) }
    container.addEnvironmentSection(R.string.build_env_jdk_other_installed, others.size)
    if (others.isEmpty()) container.addEnvironmentHint(R.string.build_env_jdk_none_other)
    for ((index, dist) in others.withIndex()) {
      if (index > 0) container.addEnvironmentDivider()
      addInstalledRow(container, dist, false)
    }

    val available = versions.filter { version ->
      installed.none { File(it.javaHome).name == installer.jvmDir(version)?.name }
    }.asReversed()
    container.addEnvironmentSection(R.string.build_env_jdk_available, available.size)
    if (available.isEmpty()) container.addEnvironmentHint(R.string.build_env_jdk_none_available)
    for ((index, version) in available.withIndex()) {
      if (index > 0) container.addEnvironmentDivider()
      addAvailableRow(container, version)
    }
    container.addEnvironmentHint(R.string.build_env_jdk_install_hint)
  }

  private fun addInstalledRow(container: LinearLayout, dist: JdkDistribution, current: Boolean) {
    val row = LayoutBuildEnvironmentVersionBinding.inflate(layoutInflater, container, false)
    val version = majorVersion(dist)
    row.versionIcon.isVisible = true
    row.versionIcon.environmentBackground(if (current) R.attr.colorPrimaryContainer else R.attr.colorSurfaceContainerLow)
    row.versionTitle.text = getString(R.string.jdk_title_format, version)
    row.versionMeta.text = getString(R.string.build_env_jdk_version, dist.javaVersion)
    row.versionAction.isVisible = true
    if (current) {
      row.root.environmentBackground(R.attr.colorSurfaceContainerLow, 12f)
      val padding = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm)
      row.root.setPaddingRelative(padding, padding, padding, padding)
      row.environmentBadge(getString(R.string.jdk_current_label), current = true)
      row.versionAction.setText(R.string.build_env_view_path)
      row.versionAction.setOnClickListener { showPath(dist) }
    } else {
      row.versionAction.setText(R.string.jdk_use_action)
      row.versionAction.contentDescription = getString(R.string.build_env_use_item, row.versionTitle.text)
      tintAction(row)
      row.versionAction.setOnClickListener { use(dist) }
      row.versionMore.isVisible = true
      row.versionMore.contentDescription = getString(R.string.build_env_more_actions, row.versionTitle.text)
      row.versionMore.setOnClickListener { anchor ->
        PopupMenu(requireContext(), anchor).apply {
          menu.add(R.string.build_env_view_path).setOnMenuItemClickListener {
            showPath(dist)
            true
          }
          // 自定义目录只能查看和选择；apt 卸载只对它管理的目录开放。
          if (File(dist.javaHome).name == installer.jvmDir(version)?.name) {
            menu.add(R.string.jdk_uninstall_action).setOnMenuItemClickListener {
              confirmUninstall(dist)
              true
            }
          }
        }.show()
      }
    }
    container.addView(row.root)
  }

  private fun addAvailableRow(container: LinearLayout, version: String) {
    val row = LayoutBuildEnvironmentVersionBinding.inflate(layoutInflater, container, false)
    row.versionIcon.isVisible = true
    row.versionIcon.environmentBackground(R.attr.colorSurfaceContainerLow)
    row.versionTitle.text = getString(R.string.jdk_title_format, version)
    row.versionMeta.text = if (JdkMirror.prefersMirror(version) && JdkMirror.isAvailable(version)) {
      getString(R.string.build_env_jdk_mirror)
    } else {
      getString(R.string.jdk_not_installed)
    }
    row.versionAction.isVisible = true
    row.versionAction.setText(R.string.jdk_install_action)
    row.versionAction.contentDescription = getString(R.string.build_env_install_item, row.versionTitle.text)
    tintAction(row)
    row.versionAction.setOnClickListener { confirmInstall(version) }
    container.addView(row.root)
  }

  private fun tintAction(row: LayoutBuildEnvironmentVersionBinding) {
    row.versionAction.backgroundTintList = ColorStateList.valueOf(
        MaterialColors.getColor(row.root, R.attr.colorPrimaryContainer))
    row.versionAction.setTextColor(MaterialColors.getColor(row.root, R.attr.colorOnPrimaryContainer))
  }

  private fun majorVersion(dist: JdkDistribution): String = dist.javaVersion.substringBefore('.')

  // java.home 的 /data/data 与 /data/user/0 前缀可能不同，保持原先的末级目录比较。
  private fun isSelected(dist: JdkDistribution): Boolean =
      File(BuildPreferences.javaHome).name == File(dist.javaHome).name

  private fun use(dist: JdkDistribution) {
    if (!host.canStartOperation()) return
    BuildPreferences.javaHome = dist.javaHome
    Toast.makeText(requireContext(), getString(R.string.jdk_use_ok, majorVersion(dist)), Toast.LENGTH_LONG).show()
    viewLifecycleOwner.lifecycleScope.launch { refresh() }
  }

  private fun showPath(dist: JdkDistribution) {
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(getString(R.string.jdk_title_format, majorVersion(dist)))
        .setMessage(dist.javaHome)
        .setPositiveButton(R.string.file_browser_action_copy_path) { _, _ ->
          ShareUtils.copyTextToClipboard(requireContext(), "jdk-path", dist.javaHome, null)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun confirmInstall(version: String) {
    if (!host.canStartOperation()) return
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(getString(R.string.jdk_install_confirm_title, version))
        .setMessage(if (JdkMirror.prefersMirror(version) && JdkMirror.isAvailable(version))
          R.string.build_env_jdk_mirror_confirm else R.string.jdk_install_confirm_message)
        .setPositiveButton(android.R.string.ok) { _, _ ->
          performOperation(R.string.jdk_installing, R.string.jdk_install_ok, R.string.jdk_install_failed,
              version) { log -> withContext(Dispatchers.IO) { installer.install(version, log::append) } }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun confirmUninstall(dist: JdkDistribution) {
    if (!host.canStartOperation() || !canUninstall(dist)) return
    val version = majorVersion(dist)
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(getString(R.string.jdk_uninstall_confirm_title, version))
        .setMessage(R.string.jdk_uninstall_confirm_message)
        .setPositiveButton(android.R.string.ok) { _, _ ->
          if (canUninstall(dist)) {
            performOperation(R.string.jdk_uninstalling, R.string.jdk_uninstall_ok, R.string.jdk_uninstall_failed,
                version) { log -> withContext(Dispatchers.IO) { installer.uninstall(version, log::append) } }
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun canUninstall(dist: JdkDistribution): Boolean {
    if (!isSelected(dist)) return true
    Toast.makeText(requireContext(), R.string.jdk_cannot_uninstall_current, Toast.LENGTH_LONG).show()
    return false
  }

  private fun performOperation(
      @StringRes running: Int,
      @StringRes success: Int,
      @StringRes failure: Int,
      version: String,
      action: suspend (BuildEnvironmentLog) -> Boolean,
  ) {
    val log = checkNotNull(output)
    viewLifecycleOwner.lifecycleScope.launch {
      host.runOperation {
        log.begin(getString(running, version))
        val ok = try {
          action(log)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          log.append(e.message ?: e.javaClass.simpleName)
          false
        }
        log.end(getString(if (ok) success else failure, version), ok)
        refresh()
      }
    }
  }

  override fun onDestroyView() {
    super.onDestroyView()
    output = null
    _binding = null
  }
}
