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

package com.tom.rv2ide.preferences

import android.content.Context
import android.content.Intent
import android.widget.TextView
import android.widget.Toast
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import com.tom.rv2ide.R as MainR
import com.tom.rv2ide.activities.JdkManagerActivity
import com.tom.rv2ide.activities.SdkManagerActivity
import com.tom.rv2ide.activities.SigningManagerActivity
import com.tom.rv2ide.app.configuration.IJdkDistributionProvider
import com.tom.rv2ide.models.JdkDistribution
import com.tom.rv2ide.preferences.internal.BuildPreferences.CUSTOM_GRADLE_INSTALLATION
import com.tom.rv2ide.preferences.internal.BuildPreferences.ENABLE_BUILD_OUTPUT
import com.tom.rv2ide.preferences.internal.BuildPreferences.DEPENDENCIES_UPDATER
import com.tom.rv2ide.preferences.internal.BuildPreferences.KT_INDEXING_NOTIFICATION
import com.tom.rv2ide.preferences.internal.BuildPreferences.GRADLE_CLEAR_CACHE
import com.tom.rv2ide.preferences.internal.BuildPreferences.GRADLE_COMMANDS
import com.tom.rv2ide.preferences.internal.BuildPreferences.INSTALL_VIA_SHIZUKU
import com.tom.rv2ide.preferences.internal.BuildPreferences.LAUNCH_APP_AFTER_INSTALL
import com.tom.rv2ide.preferences.internal.BuildPreferences.PREF_JAVA_HOME
import com.tom.rv2ide.preferences.internal.BuildPreferences.SLIM_BUILD_ENABLED
import com.tom.rv2ide.preferences.internal.BuildPreferences.SLIM_BUILD_MODE
import com.tom.rv2ide.preferences.internal.BuildPreferences.SLIM_TEMPLATE_EXPORT
import com.tom.rv2ide.preferences.internal.BuildPreferences.gradleInstallationDir
import com.tom.rv2ide.preferences.internal.BuildPreferences.installViaShizuku
import com.tom.rv2ide.preferences.internal.BuildPreferences.isBuildCacheEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isBuildOutputEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isDependenciesUpdaterEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isKtIndexingNotificationEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isDebugEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isInfoEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isOfflineEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isScanEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isStacktraceEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.isWarningModeAllEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.javaHome
import com.tom.rv2ide.preferences.internal.BuildPreferences.launchAppAfterInstall
import com.tom.rv2ide.preferences.internal.BuildPreferences.slimBuildEnabled
import com.tom.rv2ide.preferences.internal.BuildPreferences.slimBuildMode
import com.tom.rv2ide.preferences.internal.BuildPreferences.slimTemplateExport
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.resources.R.drawable
import com.tom.rv2ide.resources.R.string
import com.tom.rv2ide.services.builder.Aapt2Selector
import com.tom.rv2ide.templates.GradleMirror
import com.tom.rv2ide.handlers.system.installer.SdkManagerInstaller
import com.tom.rv2ide.tasks.executeAsync
import com.tom.rv2ide.utils.Environment.GRADLE_USER_HOME
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess
import java.io.File
import java.util.concurrent.atomic.AtomicBoolean
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlin.reflect.KMutableProperty0
import kotlinx.parcelize.Parcelize

@Parcelize
class BuildAndRunPreferences(
    override val key: String = "idepref_build_n_run",
    override val title: Int = string.idepref_build_title,
    override val summary: Int? = string.idepref_buildnrun_summary,
    override val icon: Int? = drawable.ic_gradle,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    addPreference(GradleOptions())
    addPreference(SlimBuildOptions())
    addPreference(RunOptions())
  }
}

/**
 * 「SDK 管理器」入口。
 *
 * <p>此前这里是两个单选对话框（Build-tools 版本 / 平台版本）。改为一处入口进独立界面——
 * 版本项动辄十几个，弹窗既难看又难选，且弹窗表达不了「多个版本共存」。
 *
 * <p>组件清单、已装/可装版本、安装动作都在 [SdkManagerActivity] 里，后端是官方
 * `sdkmanager`（直连 Google 仓库，能装 build-tools 至 37、platforms 至 android-36）。
 */
// SimpleClickablePreference 是 final（Kotlin 类默认不可继承），故用工厂函数返回实例，
// 而不是继承它——它的 onClick lambda 参数正是为此设计。
private fun SdkManagerEntryPreference(): SimpleClickablePreference =
    SimpleClickablePreference(
        key = "idepref_sdk_manager",
        title = string.idepref_sdk_manager_title,
        summary = string.idepref_sdk_manager_summary,
        icon = drawable.ic_android,
    ) { preference ->
      preference.context.startActivity(
          Intent(preference.context, SdkManagerActivity::class.java)
      )
      true
    }

/**
 * 「签名管理」入口。
 *
 * <p>release 构建要能装上手机，得有人给变体配签名；逐个工程去改 build.gradle 在手机上
 * 既费事又容易弄丢密钥。收进一处：生成 / 导入密钥库，选一个应用（见 [SigningManagerActivity]）。
 */
private fun SigningManagerEntryPreference(): SimpleClickablePreference =
    SimpleClickablePreference(
        key = "idepref_signing_manager",
        title = string.idepref_signing_manager_title,
        summary = string.idepref_signing_manager_summary,
        icon = drawable.ic_signing_key,
    ) { preference ->
      preference.context.startActivity(
          Intent(preference.context, SigningManagerActivity::class.java)
      )
      true
    }

@Parcelize
private class EnableBuildOutput(
    override val key: String = ENABLE_BUILD_OUTPUT,
    override val title: Int = R.string.idepref_enableBuildOutput_title,
    override val summary: Int? = R.string.idepref_enableBuildOutput_summary,
    override val icon: Int? = drawable.ic_text,
) :
    SwitchPreference(
        setValue = ::isBuildOutputEnabled::set,
        getValue = ::isBuildOutputEnabled::get,
    )
    
@Parcelize
private class DependenciesUpdater(
    override val key: String = DEPENDENCIES_UPDATER,
    override val title: Int = R.string.idepref_dependencies_updater_title,
    override val summary: Int? = R.string.idepref_dependencies_updater_summary,
    override val icon: Int? = MainR.drawable.ic_update,
) :
    SwitchPreference(
        setValue = ::isDependenciesUpdaterEnabled::set,
        getValue = ::isDependenciesUpdaterEnabled::get,
    )

@Parcelize
private class KotlinIndexingNotification(
    override val key: String = KT_INDEXING_NOTIFICATION,
    override val title: Int = R.string.idepref_kotlin_indexing_notif_title,
    override val summary: Int? = R.string.idepref_kotlin_indexing_notif_summary,
    override val icon: Int? = MainR.drawable.ic_notification,
) :
    SwitchPreference(
        setValue = ::isKtIndexingNotificationEnabled::set,
        getValue = ::isKtIndexingNotificationEnabled::get,
    )

@Parcelize
private class GradleOptions(
    override val key: String = "idepref_build_gradle",
    override val title: Int = string.gradle,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(EnableBuildOutput())
    addPreference(DependenciesUpdater())
    addPreference(KotlinIndexingNotification())
    addPreference(GradleCommands())
    addPreference(GradleDistrubution())
    addPreference(GradleMirrorPreference())
    addPreference(JdkManagerEntryPreference())
    addPreference(SdkManagerEntryPreference())
    addPreference(SigningManagerEntryPreference())
    addPreference(Aapt2VersionPreference())
    addPreference(GradleClearCache())
  }
}

/**
 * 「内置 aapt2」：构建时用哪一版 aapt2。
 *
 * <p>aapt2 由 IDE 随包提供，不取自 SDK 管理器装的 build-tools，所以入口放在这里而不是 SDK 管理器。
 * 默认「自动」：优先用随包的 37.0.0（AGP 9.x 打 release 包要的参数只有它认），这台设备跑不了时
 * 回退到 34.0.4。36.0.0 不在包里，选中时才从组件 Release 下载（Gitee 优先、GitHub 兜底、
 * sha256 校验），下载并试跑通过才切换；34.0.4 始终是一个可手动选择的回退。
 * 摘要里写出当前实际用的是哪一版、回退的原因是什么。
 */
@Parcelize
private class Aapt2VersionPreference(
    override val key: String = BuildPreferences.AAPT2_VERSION,
    override val title: Int = string.idepref_aapt2_title,
    override val icon: Int? = drawable.ic_package,
) : SingleChoicePreference() {

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val current = BuildPreferences.aapt2Version
    val context = preference.context
    val downloaded36 = Aapt2Selector.isDownloadedInstalled(Aapt2Selector.DOWNLOADABLE_VERSION)
    val label36 =
        context.getString(
            if (downloaded36) string.idepref_aapt2_36_downloaded else string.idepref_aapt2_36)
    return arrayOf(
        PreferenceChoices.Entry(
            label =
                "${context.getString(string.idepref_aapt2_auto)} — ${context.getString(string.idepref_aapt2_auto_desc)}",
            _isChecked = current == BuildPreferences.AAPT2_VERSION_AUTO,
            data = BuildPreferences.AAPT2_VERSION_AUTO,
        ),
        PreferenceChoices.Entry(
            label = "$label36 — ${context.getString(string.idepref_aapt2_36_desc)}",
            _isChecked = current == BuildPreferences.AAPT2_VERSION_36,
            data = BuildPreferences.AAPT2_VERSION_36,
        ),
        PreferenceChoices.Entry(
            label =
                "${context.getString(string.idepref_aapt2_force_legacy)} — ${context.getString(string.idepref_aapt2_force_legacy_desc)}",
            _isChecked = current == BuildPreferences.AAPT2_VERSION_LEGACY,
            data = BuildPreferences.AAPT2_VERSION_LEGACY,
        ),
    )
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    super.onChoiceConfirmed(preference, entry, position)
    val selected = entry?.data as? String ?: BuildPreferences.AAPT2_VERSION_AUTO
    if (
        selected == BuildPreferences.AAPT2_VERSION_36 &&
            !Aapt2Selector.isDownloadedInstalled(Aapt2Selector.DOWNLOADABLE_VERSION)
    ) {
      downloadThenSelect(preference)
      return
    }
    applySelection(preference, selected)
  }

  private fun applySelection(preference: Preference, selected: String) {
    BuildPreferences.aapt2Version = selected
    Aapt2Selector.invalidate()
    updatePreference(preference)
  }

  /** 下载 36.0.0；成功且试跑通过才切过去，失败保持原来的选择。 */
  private fun downloadThenSelect(preference: Preference) {
    val context = preference.context
    val binding =
        com.tom.rv2ide.common.databinding.LayoutDialogProgressBinding.inflate(
            android.view.LayoutInflater.from(context))
    val progressBar = binding.progress
    val progressText = binding.message
    progressBar.isIndeterminate = false
    progressBar.max = 100
    progressText.visibility = android.view.View.VISIBLE
    progressText.text = context.getString(string.aapt2_download_message)
    val cancelled = AtomicBoolean(false)

    val dialog =
        com.tom.rv2ide.utils.DialogUtils.newMaterialDialogBuilder(context)
            .setTitle(string.aapt2_download_title)
            .setView(binding.root)
            .setCancelable(false)
            .setNegativeButton(android.R.string.cancel) { d, _ ->
              cancelled.set(true)
              d.dismiss()
            }
            .create()
    dialog.show()

    CoroutineScope(Dispatchers.Main).launch {
      val result =
          withContext(Dispatchers.IO) {
            runCatching {
              Aapt2Selector.download(
                  Aapt2Selector.DOWNLOADABLE_VERSION,
                  progress = { read, total ->
                    if (total > 0) {
                      val percent = (read * 100 / total).toInt()
                      // 回调在 IO 线程：View.post 把进度送回主线程。
                      progressBar.post { progressBar.setProgressCompat(percent, true) }
                    }
                  },
                  cancelled = { cancelled.get() },
              )
            }
          }
      dialog.dismiss()
      result
          .onSuccess {
            applySelection(preference, BuildPreferences.AAPT2_VERSION_36)
            Toast.makeText(
                    context,
                    context.getString(string.aapt2_download_ok, Aapt2Selector.DOWNLOADABLE_VERSION),
                    Toast.LENGTH_SHORT,
                )
                .show()
          }
          .onFailure { error ->
            if (!cancelled.get()) {
              MaterialAlertDialogBuilder(context)
                  .setTitle(string.aapt2_download_failed_title)
                  .setMessage(error.message ?: error.toString())
                  .setPositiveButton(android.R.string.ok, null)
                  .show()
            }
            // 下载失败时偏好没变；刷新摘要回到实际使用的版本。
            updatePreference(preference)
          }
    }
  }

  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).also { preference -> updatePreference(preference) }
  }

  /** 选出实际用的那一版要试跑一次 aapt2，放到后台线程；结果回来前先不写摘要。 */
  private fun updatePreference(preference: Preference) {
    val context = preference.context
    executeAsync(callable = { Aapt2Selector.choose() }) { choice ->
      if (choice != null) {
        val reason = choice.fallbackReason
        preference.summary =
            if (reason != null) {
              context.getString(string.idepref_aapt2_summary_fallback, choice.version, context.getString(reason))
            } else {
              context.getString(string.idepref_aapt2_summary, choice.version)
            }
      }
    }
  }
}

@Parcelize
private class GradleCommands(
    override val key: String = GRADLE_COMMANDS,
    override val title: Int = string.idepref_build_customgradlecommands_title,
    override val summary: Int? = string.idepref_build_customgradlecommands_summary,
    override val icon: Int? = drawable.ic_bash_commands,
) : PropertyBasedMultiChoicePreference() {

  override fun getProperties(): Map<String, KMutableProperty0<Boolean>> {
    return linkedMapOf(
        "--stacktrace" to ::isStacktraceEnabled,
        "--info" to ::isInfoEnabled,
        "--debug" to ::isDebugEnabled,
        "--scan" to ::isScanEnabled,
        "--warning-mode all" to ::isWarningModeAllEnabled,
        "--build-cache" to ::isBuildCacheEnabled,
        "--offline" to ::isOfflineEnabled,
    )
  }
}

@Parcelize
private class GradleDistrubution(
    override val key: String = CUSTOM_GRADLE_INSTALLATION,
    override val title: Int = string.idepref_title_customGradleInstallation,
    override val summary: Int? = string.idepref_msg_customGradleInstallation,
    override val icon: Int? = drawable.ic_gradle,
) : EditTextPreference() {

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    gradleInstallationDir = newValue as String? ?: ""
    return true
  }

  override fun onConfigureTextInput(input: TextInputLayout) {
    input.setStartIconDrawable(drawable.ic_gradle)
    input.setHint(string.msg_gradle_installation_path)
    input.helperText = input.context.getString(string.msg_gradle_installation_input_help)
    input.isCounterEnabled = false
    input.editText!!.setText(gradleInstallationDir)
  }
}

@Parcelize
private class GradleClearCache(
    override val key: String = GRADLE_CLEAR_CACHE,
    override val title: Int = string.idepref_build_clearCache_title,
    override val summary: Int? = string.idepref_build_clearCache_summary,
    override val icon: Int? = drawable.ic_delete,
    override val dialogMessage: Int? = string.msg_clear_cache,
) : DialogPreference() {

  override fun onConfigureDialog(preference: Preference, dialog: MaterialAlertDialogBuilder) {
    super.onConfigureDialog(preference, dialog)
    dialog.setPositiveButton(string.yes) { dlg, _ ->
      dlg.dismiss()
      executeAsync(callable = this::deleteCaches) {
        if (it == true) {
          flashSuccess(string.deleted)
        } else {
          flashError(string.delete_failed)
        }
      }
    }
    dialog.setNegativeButton(string.no) { dlg, _ -> dlg.dismiss() }
  }

  private fun deleteCaches(): Boolean {
    val caches = File(GRADLE_USER_HOME, "caches")
    if (caches.exists()) {
      return caches.deleteRecursively()
    }
    return false
  }
}

@Parcelize
private class RunOptions(
    override val key: String = "ide.build.runOptions",
    override val title: Int = R.string.title_run_options,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(InstallViaShizuku())
    addPreference(LaunchAppAfterInstall())
  }
}

@Parcelize
private class InstallViaShizuku(
    override val key: String = INSTALL_VIA_SHIZUKU,
    override val title: Int = R.string.idepref_installViaShizuku_title,
    override val summary: Int? = R.string.idepref_installViaShizuku_summary,
    override val icon: Int? = drawable.ic_apk_install,
) : SwitchPreference(setValue = ::installViaShizuku::set, getValue = ::installViaShizuku::get)

@Parcelize
private class LaunchAppAfterInstall(
    override val key: String = LAUNCH_APP_AFTER_INSTALL,
    override val title: Int = R.string.idepref_launchAppAfterInstall_title,
    override val summary: Int? = R.string.idepref_launchAppAfterInstall_summary,
    override val icon: Int? = drawable.ic_open_external,
) :
    SwitchPreference(
        setValue = ::launchAppAfterInstall::set,
        getValue = ::launchAppAfterInstall::get,
    )

/**
 * 「JDK 管理器」入口。
 *
 * <p>此前这里是单选弹窗，且 `isEnabled = installedDistributions.size > 1`——只有一个 JDK 时
 * 整行灰掉，用户看不出为什么不能点。现在改为独立页面（见 [JdkManagerActivity]）：
 * 既能看/切，也能装/卸（走 Termux 的 apt），并明确标出哪个在用。
 */
private fun JdkManagerEntryPreference(): SimpleClickablePreference =
    SimpleClickablePreference(
        key = "idepref_jdk_manager",
        title = string.idepref_jdk_manager_title,
        summary = string.idepref_jdk_manager_summary,
        icon = drawable.ic_language_java,
    ) { preference ->
      preference.context.startActivity(
          Intent(preference.context, JdkManagerActivity::class.java)
      )
      true
    }

/**
 * 「下载镜像源」：新建项目时 Gradle 发行包与 Maven 依赖的下载来源。
 *
 * <p><b>为什么需要这个开关</b>：国内实测 `services.gradle.org`（307 → GitHub，不可达）
 * 与 `dl.google.com` 都会让首次构建卡住。默认「自动」会逐个探测候选并选第一个可达的
 * （见 `GradleMirror.pickReachable`），因此**一般不需要手动选**；这个入口是给
 * 「自动选错了」或「有自建镜像」的用户用的。
 *
 * <p>只影响**新建项目**——改的是模板生成的工程内容，已存在的工程不动
 * （那些工程的 `settings.gradle` 是用户自己的，不该被 App 悄悄改）。
 */
@Parcelize
private class GradleMirrorPreference(
    override val key: String = "idepref_gradle_mirror",
    override val title: Int = string.idepref_gradle_mirror_title,
    override val icon: Int? = drawable.ic_download,
) : SingleChoicePreference() {

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val current = BuildPreferences.gradleMirrorId
    // 第一项是「自动」：空串存偏好，表示「不显式指定、由预检挑」。
    val auto =
        PreferenceChoices.Entry(
            label =
                buildString {
                  append(preference.context.getString(string.idepref_gradle_mirror_auto))
                  append(" — ")
                  append(preference.context.getString(string.idepref_gradle_mirror_auto_desc))
                },
            _isChecked = current.isBlank(),
            data = "",
        )
    val mirrors =
        GradleMirror.ALL.map { mirror ->
          PreferenceChoices.Entry(mirror.label, _isChecked = current == mirror.id, data = mirror.id)
        }
    return (listOf(auto) + mirrors).toTypedArray()
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    super.onChoiceConfirmed(preference, entry, position)
    BuildPreferences.gradleMirrorId = (entry?.data as? String).orEmpty()
    updatePreference(preference)
  }

  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).also { preference -> updatePreference(preference) }
  }

  private fun updatePreference(preference: Preference) {
    val id = BuildPreferences.gradleMirrorId
    val label =
        GradleMirror.byId(id)?.label
            // 空串 = 自动；未知 id（比如镜像被移除）也按自动显示，不吓唬用户。
            ?: preference.context.getString(string.idepref_gradle_mirror_auto)
    preference.summary = preference.context.getString(string.idepref_gradle_mirror_summary, label)
  }
}

/**
 * 「精简打包」设置。
 *
 * <p>这里的开关和模式**只被工具栏的「精简打包」读取**。普通调试构建走的是另一条参数
 * 通道，从不读取它们，所以默认选「仅压缩」也不会改变普通构建。
 */
@Parcelize
private class SlimBuildOptions(
    override val key: String = "idepref_slim_build",
    override val title: Int = string.idepref_slim_title,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(SlimBuildSwitch())
    addPreference(SlimBuildModePreference())
    addPreference(SlimTemplateExport())
  }
}

@Parcelize
private class SlimBuildSwitch(
    override val key: String = SLIM_BUILD_ENABLED,
    override val title: Int = string.idepref_slim_enabled_title,
    override val summary: Int? = string.idepref_slim_enabled_summary,
    override val icon: Int? = drawable.ic_package,
) : SwitchPreference(setValue = ::slimBuildEnabled::set, getValue = ::slimBuildEnabled::get)

@Parcelize
private class SlimTemplateExport(
    override val key: String = SLIM_TEMPLATE_EXPORT,
    override val title: Int = string.idepref_slim_template_export_title,
    override val summary: Int? = string.idepref_slim_template_export_summary,
    override val icon: Int? = drawable.ic_package,
) : SwitchPreference(setValue = ::slimTemplateExport::set, getValue = ::slimTemplateExport::get)

@Parcelize
private class SlimBuildModePreference(
    override val key: String = SLIM_BUILD_MODE,
    override val title: Int = string.idepref_slim_mode_title,
    override val icon: Int? = drawable.ic_run_tasks,
) : SingleChoicePreference() {

  override fun getEntries(preference: Preference): Array<PreferenceChoices.Entry> {
    val current = BuildPreferences.slimBuildMode
    val context = preference.context
    return arrayOf(
        modeEntry(context, BuildPreferences.SLIM_MODE_SHRINK, current),
        modeEntry(context, BuildPreferences.SLIM_MODE_OBFUSCATE, current),
    )
  }

  override fun onChoiceConfirmed(
      preference: Preference,
      entry: PreferenceChoices.Entry?,
      position: Int,
  ) {
    super.onChoiceConfirmed(preference, entry, position)
    BuildPreferences.slimBuildMode = (entry?.data as? String) ?: BuildPreferences.SLIM_MODE_SHRINK
    updatePreference(preference)
  }

  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).also { preference -> updatePreference(preference) }
  }

  /** 列表里每一项带上说明，摘要里只留名称。 */
  private fun modeEntry(context: Context, mode: String, current: String): PreferenceChoices.Entry {
    val obfuscate = mode == BuildPreferences.SLIM_MODE_OBFUSCATE
    val description =
        context.getString(
            if (obfuscate) string.idepref_slim_mode_obfuscate_desc
            else string.idepref_slim_mode_shrink_desc
        )
    return PreferenceChoices.Entry(
        label = "${modeName(context, obfuscate)} — $description",
        _isChecked = current == mode,
        data = mode,
    )
  }

  private fun modeName(context: Context, obfuscate: Boolean): String =
      context.getString(
          if (obfuscate) string.idepref_slim_mode_obfuscate else string.idepref_slim_mode_shrink
      )

  private fun updatePreference(preference: Preference) {
    val obfuscate = BuildPreferences.slimBuildMode == BuildPreferences.SLIM_MODE_OBFUSCATE
    preference.summary =
        preference.context.getString(string.idepref_slim_mode_summary, modeName(preference.context, obfuscate))
  }
}
