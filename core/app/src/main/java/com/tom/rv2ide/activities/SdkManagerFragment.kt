/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.activities

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.annotation.StringRes
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.fragment.app.Fragment
import androidx.lifecycle.lifecycleScope
import com.google.android.material.button.MaterialButton
import com.google.android.material.color.MaterialColors
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.databinding.FragmentSdkManagerBinding
import com.tom.rv2ide.databinding.LayoutBuildEnvironmentVersionBinding
import com.tom.rv2ide.databinding.LayoutSdkComponentRowBinding
import com.tom.rv2ide.handlers.system.AcsSdkPackageInstaller
import com.tom.rv2ide.handlers.system.installer.CMakeOptionalInstaller
import com.tom.rv2ide.handlers.system.installer.SdkManagerInstaller
import com.tom.rv2ide.preferences.internal.BuildPreferences
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** Android SDK 标签；安装策略仍由原安装器决定，展开行只负责展示。 */
class SdkManagerFragment : Fragment() {

  private var _binding: FragmentSdkManagerBinding? = null
  private val binding get() = checkNotNull(_binding)
  private val host get() = requireActivity() as BuildEnvironmentActivity
  private var output: BuildEnvironmentLog? = null
  private val installer = SdkManagerInstaller()
  private val rows = LinkedHashMap<String, LayoutSdkComponentRowBinding>()
  private var available: SdkManagerInstaller.AvailableSdk? = null
  private var listLoaded = false
  private val expandedComponents = linkedSetOf("cmake")
  private val expandedVersions = mutableSetOf<String>()

  private val components = listOf(
      Component("platforms", R.string.build_env_sdk_platforms, R.drawable.ic_module,
          { SdkManagerInstaller.installedPlatforms().map { it.removePrefix("android-") } }, { it.platforms }),
      Component("build-tools", R.string.build_env_sdk_build_tools, R.drawable.ic_settings,
          { SdkManagerInstaller.installedBuildTools() }, { it.buildTools }),
      Component("platform-tools", R.string.build_env_sdk_platform_tools, R.drawable.ic_terminal,
          { if (SdkManagerInstaller.isPlatformToolsInstalled()) listOf("latest") else emptyList() },
          { it.platformTools }),
      Component("ndk", R.string.sdk_component_ndk_title, R.drawable.ic_extensions,
          { SdkManagerInstaller.installedNdk() }, { it.ndk }),
      Component("cmake", R.string.sdk_component_cmake_title, R.drawable.ic_code,
          { SdkManagerInstaller.installedCmake() }, { it.cmake }),
  )

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    if (savedInstanceState != null) {
      expandedComponents.clear()
      expandedComponents.addAll(savedInstanceState.getStringArrayList(STATE_COMPONENTS).orEmpty())
      expandedVersions.addAll(savedInstanceState.getStringArrayList(STATE_VERSIONS).orEmpty())
    }
  }

  override fun onCreateView(inflater: LayoutInflater, container: ViewGroup?, state: Bundle?): View {
    _binding = FragmentSdkManagerBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    output = BuildEnvironmentLog(binding.operationLog, viewLifecycleOwner)
    binding.fixPermsButton.setOnClickListener { fixPermissions() }
    buildRows()
    refreshStatusAndRows()
    if (SdkManagerInstaller.unavailableReason() == null) {
      loadAvailable()
    } else {
      listLoaded = true
      refreshRows()
    }
  }

  private fun buildRows() {
    val container = binding.componentContainer
    container.removeAllViews()
    rows.clear()
    for ((index, component) in components.withIndex()) {
      when (index) {
        0 -> container.addEnvironmentSection(R.string.build_env_platform_tools_group)
        3 -> container.addEnvironmentSection(R.string.build_env_native_tools_group)
        else -> container.addEnvironmentDivider()
      }
      val row = LayoutSdkComponentRowBinding.inflate(layoutInflater, container, false)
      row.componentTitle.setText(component.titleRes)
      row.componentIcon.setImageResource(component.iconRes)
      row.componentIcon.environmentBackground(R.attr.colorSurfaceContainerLow)
      row.componentHeader.setOnClickListener {
        if (!expandedComponents.remove(component.id)) expandedComponents.add(component.id)
        bindRow(row, component)
      }
      container.addView(row.root)
      rows[component.id] = row
    }
  }

  private fun refreshRows() {
    for (component in components) rows[component.id]?.let { bindRow(it, component) }
  }

  private fun bindRow(row: LayoutSdkComponentRowBinding, component: Component) {
    val installed = component.installed()
    row.componentSummary.text = when {
      installed.isEmpty() -> getString(R.string.idepref_sdk_not_installed)
      component.id == "platform-tools" -> getString(R.string.jdk_installed_label)
      else -> installed.asReversed().joinToString(getString(R.string.build_env_version_separator)) {
        displayVersion(component, it)
      }
    }
    row.componentInstalled.text =
        if (installed.isEmpty()) "" else getString(R.string.acs_ui_sdk_installed, installed.size)
    val expanded = component.id in expandedComponents
    row.componentDetails.isVisible = expanded
    row.componentChevron.setImageResource(
        if (expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
    ViewCompat.setStateDescription(row.componentHeader, getString(
        if (expanded) R.string.build_env_expanded else R.string.build_env_collapsed))
    if (!expanded) return

    val container = row.versionContainer
    container.removeAllViews()
    for (version in installed.asReversed()) addVersion(container, component, version, true)
    if (component.id == "build-tools" && installed.isNotEmpty()) {
      val selected = BuildPreferences.defaultBuildToolsVersion
      addAction(container, getString(
          if (selected.isBlank()) R.string.sdk_default_version_auto else R.string.sdk_default_version,
          selected)) { chooseDefaultVersion(installed) }
    }

    val optional = CMakeOptionalInstaller.VERSION
    val showOptional = isOptionalCMake(component, optional) && optional !in installed
    if (showOptional) addVersion(container, component, optional, false)
    val availableNow = available
    if (availableNow == null) {
      container.addEnvironmentHint(if (listLoaded) R.string.sdk_list_failed else R.string.sdk_loading_available)
      return
    }

    val all = component.availableOf(availableNow).filterNot {
      it in installed || isOptionalCMake(component, it)
    }
    val latestInstalled = installed.lastOrNull { component.id != "cmake" || it != optional }
    // 平台是不同项目的并列编译目标；其他组件保留原来的「高于已装版本」筛选。
    val toInstall = when {
      component.id == "platforms" -> all.filter {
        (it.substringBefore('.').toIntOrNull() ?: 0) >= MIN_USEFUL_PLATFORM_API
      }
      latestInstalled == null -> all
      else -> all.filter { sdkVersionGreaterThan(it, latestInstalled) }
    }.asReversed()
    if (toInstall.isEmpty()) {
      if (!showOptional && installed.isEmpty()) container.addEnvironmentHint(R.string.sdk_all_installed)
      return
    }
    val showAll = component.id in expandedVersions
    val visibleCount = VISIBLE_VERSIONS - if (showOptional) 1 else 0
    for (version in if (showAll) toInstall else toInstall.take(visibleCount)) {
      addVersion(container, component, version, false)
    }
    if (toInstall.size > visibleCount) {
      addAction(container, if (showAll) getString(R.string.sdk_show_less)
          else getString(R.string.sdk_show_more, toInstall.size - visibleCount)) {
        if (!expandedVersions.remove(component.id)) expandedVersions.add(component.id)
        bindRow(row, component)
      }
    }
  }

  private fun addVersion(
      container: android.widget.LinearLayout,
      component: Component,
      version: String,
      installed: Boolean,
  ) {
    if (container.childCount > 0) container.addEnvironmentDivider()
    val row = LayoutBuildEnvironmentVersionBinding.inflate(layoutInflater, container, false)
    row.versionTitle.text = displayVersion(component, version)
    val optional = isOptionalCMake(component, version)
    row.versionMeta.setText(when {
      optional && installed -> R.string.build_env_optional_installed
      optional -> R.string.build_env_optional_hint
      installed -> R.string.jdk_installed_label
      else -> R.string.jdk_not_installed
    })
    if (optional) row.environmentBadge(getString(R.string.build_env_optional))
    val label = "${getString(component.titleRes)} ${displayVersion(component, version)}"
    if (installed) {
      row.versionMore.isVisible = true
      row.versionMore.contentDescription = getString(R.string.build_env_more_actions, label)
      row.versionMore.setOnClickListener { anchor ->
        PopupMenu(requireContext(), anchor).apply {
          menu.add(R.string.jdk_uninstall_action).setOnMenuItemClickListener {
            confirmUninstall(component, version)
            true
          }
        }.show()
      }
    } else {
      row.versionAction.isVisible = true
      row.versionAction.setText(R.string.jdk_install_action)
      row.versionAction.contentDescription = getString(R.string.build_env_install_item, label)
      row.versionAction.backgroundTintList = android.content.res.ColorStateList.valueOf(
          MaterialColors.getColor(row.root, R.attr.colorPrimaryContainer))
      row.versionAction.setTextColor(MaterialColors.getColor(row.root, R.attr.colorOnPrimaryContainer))
      row.versionAction.setOnClickListener { confirmInstall(component, version) }
    }
    container.addView(row.root)
  }

  private fun addAction(container: android.widget.LinearLayout, label: String, onClick: () -> Unit) {
    container.addView(MaterialButton(requireContext()).apply {
      backgroundTintList = android.content.res.ColorStateList.valueOf(android.graphics.Color.TRANSPARENT)
      elevation = 0f
      stateListAnimator = null
      text = label
      isAllCaps = false
      gravity = android.view.Gravity.START or android.view.Gravity.CENTER_VERTICAL
      setTextAppearance(R.style.acs_ui_text_caption)
      setTextColor(MaterialColors.getColor(this, R.attr.colorPrimary))
      minHeight = resources.getDimensionPixelSize(R.dimen.acs_ui_touch_target)
      setPaddingRelative(0, 0, 0, 0)
      setOnClickListener { onClick() }
    }, android.widget.LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT,
        ViewGroup.LayoutParams.WRAP_CONTENT))
  }

  private fun displayVersion(component: Component, version: String): String = when (component.id) {
    "platforms" -> getString(R.string.build_env_api_level, version)
    "platform-tools" -> getString(component.titleRes)
    else -> version
  }

  private fun isOptionalCMake(component: Component, version: String): Boolean =
      component.id == "cmake" && version == CMakeOptionalInstaller.VERSION && CMakeOptionalInstaller.isSupported()

  private fun packageId(component: Component, version: String): String = when (component.id) {
    "platforms" -> "platforms;android-$version"
    "platform-tools" -> "platform-tools"
    else -> "${component.id};$version"
  }

  private fun chooseDefaultVersion(installed: List<String>) {
    if (!host.canStartOperation()) return
    val items = (listOf(getString(R.string.sdk_default_version_auto)) + installed).toTypedArray()
    val current = installed.indexOf(BuildPreferences.defaultBuildToolsVersion)
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.sdk_default_version_title)
        .setSingleChoiceItems(items, if (current >= 0) current + 1 else 0) { dialog, which ->
          BuildPreferences.defaultBuildToolsVersion = if (which == 0) "" else installed[which - 1]
          dialog.dismiss()
          refreshRows()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun confirmInstall(component: Component, version: String) {
    if (!host.canStartOperation()) return
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(getString(R.string.sdk_install_confirm_title, packageId(component, version)))
        .setMessage(if (isOptionalCMake(component, version))
          getString(R.string.cfg_cmake_optional_install, version)
          else getString(R.string.sdk_install_confirm_message))
        .setPositiveButton(android.R.string.ok) { _, _ -> startInstall(component, version) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun confirmUninstall(component: Component, version: String) {
    if (!host.canStartOperation()) return
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(getString(R.string.sdk_uninstall_confirm_title, packageId(component, version)))
        .setMessage(R.string.sdk_uninstall_confirm_message)
        .setPositiveButton(android.R.string.ok) { _, _ -> startUninstall(component, version) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun loadAvailable() {
    viewLifecycleOwner.lifecycleScope.launch {
      available = withContext(Dispatchers.IO) { runCatching { installer.listAvailable() }.getOrNull() }
      listLoaded = true
      refreshStatusAndRows()
    }
  }

  private fun startInstall(component: Component, version: String) {
    val context = requireContext()
    val fullId = packageId(component, version)
    performOperation(R.string.sdk_installing, R.string.sdk_install_ok, R.string.sdk_install_failed, fullId) { log ->
      if (isOptionalCMake(component, version)) {
        CMakeOptionalInstaller.install(context, log::append)
      } else {
        val ok = withContext(Dispatchers.IO) { installer.install(fullId, log::append) }
        if (!ok && component.id in ACS_FALLBACK_COMPONENTS) {
          log.append("[sdkmanager 失败，改用 Gitee 镜像]")
          withContext(Dispatchers.IO) {
            AcsSdkPackageInstaller.install(context, component.id, version, log::append)
          }
        } else ok
      }
    }
  }

  private fun startUninstall(component: Component, version: String) {
    performOperation(R.string.sdk_uninstalling, R.string.sdk_uninstall_ok, R.string.sdk_uninstall_failed,
        packageId(component, version)) { log ->
      if (component.id == "cmake" && CMakeOptionalInstaller.isManaged(version)) {
        CMakeOptionalInstaller.uninstall().also {
          if (!it) log.append(getString(R.string.cfg_cmake_remove_failed, version))
        }
      } else {
        withContext(Dispatchers.IO) { installer.uninstall(packageId(component, version), log::append) }
      }
    }
  }

  private fun performOperation(
      @StringRes running: Int,
      @StringRes success: Int,
      @StringRes failure: Int,
      packageId: String = "",
      action: suspend (BuildEnvironmentLog) -> Boolean,
  ) {
    val log = checkNotNull(output)
    viewLifecycleOwner.lifecycleScope.launch {
      host.runOperation {
        log.begin(getString(running, packageId))
        val ok = try {
          action(log)
        } catch (e: kotlinx.coroutines.CancellationException) {
          throw e
        } catch (e: Exception) {
          log.append(e.message ?: e.javaClass.simpleName)
          false
        }
        log.end(getString(if (ok) success else failure, packageId), ok)
        refreshStatusAndRows()
      }
    }
  }

  private fun fixPermissions() {
    if (!host.canStartOperation()) return
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(R.string.sdk_fix_perms_confirm_title)
        .setMessage(R.string.sdk_fix_perms_confirm_message)
        .setPositiveButton(android.R.string.ok) { _, _ ->
          performOperation(R.string.sdk_fix_perms_running, R.string.sdk_fix_perms_ok,
              R.string.sdk_fix_perms_failed) { log ->
            withContext(Dispatchers.IO) { installer.fixPermissions(log::append) }
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun refreshStatusAndRows() {
    val reason = SdkManagerInstaller.unavailableReason()
    val blocked = SdkManagerInstaller.writeBlockedReason()
    val message = reason ?: blocked ?: if (listLoaded && available == null) getString(R.string.sdk_list_failed) else null
    binding.statusText.isVisible = message != null
    binding.statusText.text = message
    binding.fixPermsButton.isVisible = reason == null && blocked != null
    refreshRows()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putStringArrayList(STATE_COMPONENTS, ArrayList(expandedComponents))
    outState.putStringArrayList(STATE_VERSIONS, ArrayList(expandedVersions))
  }

  override fun onDestroyView() {
    super.onDestroyView()
    rows.clear()
    output = null
    _binding = null
  }

  private data class Component(
      val id: String,
      @StringRes val titleRes: Int,
      val iconRes: Int,
      val installed: () -> List<String>,
      val availableOf: (SdkManagerInstaller.AvailableSdk) -> List<String>,
  )

  private companion object {
    const val STATE_COMPONENTS = "expanded_components"
    const val STATE_VERSIONS = "expanded_versions"
    const val VISIBLE_VERSIONS = 4
    const val MIN_USEFUL_PLATFORM_API = 21
    val ACS_FALLBACK_COMPONENTS = setOf("ndk", "cmake")

    fun sdkVersionGreaterThan(a: String, b: String): Boolean {
      val pa = a.split('.', '-').map { it.toIntOrNull() ?: 0 }
      val pb = b.split('.', '-').map { it.toIntOrNull() ?: 0 }
      for (i in 0 until maxOf(pa.size, pb.size)) {
        val result = pa.getOrElse(i) { 0 }.compareTo(pb.getOrElse(i) { 0 })
        if (result != 0) return result > 0
      }
      return false
    }
  }
}
