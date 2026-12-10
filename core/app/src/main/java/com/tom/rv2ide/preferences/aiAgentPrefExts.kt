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

package com.tom.rv2ide.preferences

import android.content.ComponentName
import android.content.Context
import android.content.Intent
import android.os.Handler
import android.os.Looper
import android.text.InputType
import android.view.View
import android.widget.LinearLayout
import android.widget.Toast
import androidx.core.view.isVisible
import androidx.preference.Preference
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.FolderPickerActivity
import com.tom.rv2ide.activities.SshKeyPickerActivity
import com.tom.rv2ide.ssh.KeystoreCipher
import com.tom.rv2ide.ssh.SharedPrefsSshHostKeyStore
import com.tom.rv2ide.ssh.SharedPrefsSshLoginKeyStore
import com.tom.rv2ide.ssh.SharedPrefsSshProfileStore
import com.tom.rv2ide.ssh.SshAuthRef
import com.tom.rv2ide.ssh.SshComponents
import com.tom.rv2ide.ssh.SshLoginKey
import com.tom.rv2ide.ssh.SshPrivateKeyStore
import com.tom.rv2ide.ssh.SshProfile
import java.util.UUID
import com.tom.rv2ide.ai.agent.ProjectRulesLoader
import com.tom.rv2ide.artificial.agent.AgentImageToolSettings
import com.tom.rv2ide.artificial.agent.AgentToolSettings
import com.tom.rv2ide.artificial.agent.AssistantUiStyleStore
import com.tom.rv2ide.artificial.agent.ModelCatalogFetcher
import com.tom.rv2ide.artificial.agent.ProviderConfigStore
import com.tom.rv2ide.artificial.agent.compose.AssistantComposeRender
import com.tom.rv2ide.artificial.agent.compose.AssistantThinkingCollapsePref
import com.tom.rv2ide.artificial.agent.compose.AssistantToolStatusBarPref
import com.tom.rv2ide.artificial.agent.compose.theme.AppThemePreset
import com.tom.rv2ide.artificial.agent.compose.theme.AssistantThemePrefs
import com.tom.rv2ide.ai.tool.RootShellBackend
import com.tom.rv2ide.artificial.agent.ShizukuShellBackend
import com.tom.rv2ide.artificial.agent.codegraph.CodeGraphInstaller
import com.tom.rv2ide.artificial.agent.codegraph.CodeGraphManager
import com.tom.rv2ide.preferences.internal.prefManager
import com.tom.rv2ide.services.AssistantOverlayService
import com.tom.rv2ide.resources.R.string
import kotlin.math.roundToInt
import com.tom.androidcodestudio.project.manager.ProjectManager
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.parcelize.IgnoredOnParcel
import kotlinx.parcelize.Parcelize

/** * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null */
@Parcelize
class AIAgentPreferencesScreen(
    override val key: String = "idepref_ai_agent",
    override val title: Int = string.ai_agent_title,
    override val summary: Int? = string.ai_agent_description,
    override val icon: Int? = R.drawable.ic_ai_agent,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    // 四个二级页，而不是把 27 个条目平铺在一页里。
    //
    // 原先只有一个分组（AgentToolingGroup）装了 15 项，加上密钥区的 7 项，
    // 一页要滚动很久才能看完，且「密钥」与「技能」这类毫不相干的配置挨在一起。
    // 拆页粒度参照参考项目：顶层 4 个入口、每页 ≤8 项、每个分组 ≤6 项。
    //
    // 守卫：`children` 的默认值是 `mutableListOf()`，而 `addPreference` 的实现是
    // `(children as MutableList).add(...)`——`@Parcelize` 往返时子类会带着**已填充**的
    // children 重新构造，init 再跑一遍就会把这四项重复追加。只有 children 为空
    // （真正的新建）时才填充。
    if (children.isEmpty()) {
      addPreference(AIAgentEnabled())
      addPreference(CurrentAssistantModelPreference())
      addPreference(ProvidersPage())
      addPreference(ToolsPage())
      addPreference(CapabilitiesPage())
      addPreference(AdvancedPage())
      addPreference(AssistantAppearancePreference())
      // 迁移导出放最底部：一次性动作，不与日常配置混排。
      addPreference(LegacyExportPreference())
    }
  }
}

/**
 * 「导出迁移数据」：把 AI 会话/服务商/凭据与设置偏好打包到共享存储约定目录，
 * 新版 AndroidIDE-ACS（dev.acs.ide）首启时自动读取。见 [com.tom.rv2ide.app.LegacyExport]。
 */
@Parcelize
private class LegacyExportPreference(
    override val key: String = "idepref_legacy_export",
    override val title: Int = R.string.settings_legacy_export_title,
    override val summary: Int? = R.string.settings_legacy_export_summary,
) : SimplePreference() {

  override fun onCreateView(context: Context): Preference = super.onCreateView(context).apply {
    isPersistent = false
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    com.tom.rv2ide.app.LegacyExport.export(preference.context)
    return true
  }
}

@Parcelize
private class CurrentAssistantModelPreference(
    override val key: String = "idepref_assistant_current_model",
    override val title: Int = R.string.settings_assistant_current_model,
    override val summary: Int? = null,
) : SimplePreference() {
  override fun onCreateView(context: Context): Preference = super.onCreateView(context).apply {
    summary = com.tom.rv2ide.artificial.agent.AssistantModelPicker.summaryLabel(context)
    isPersistent = false
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    com.tom.rv2ide.artificial.agent.AssistantModelPicker.show(preference.context, onChanged = {
      preference.summary = com.tom.rv2ide.artificial.agent.AssistantModelPicker.summaryLabel(preference.context)
    })
    return true
  }
}

@Parcelize
private class AssistantAppearancePreference(
    override val key: String = "idepref_assistant_appearance_preview",
    override val title: Int = R.string.settings_assistant_message_preview,
) : SimplePreference() {
  override fun onCreateView(context: Context): Preference = super.onCreateView(context).apply {
    layoutResource = R.layout.layout_assistant_settings_preview
    isSelectable = false
    isPersistent = false
  }
}

/*
 * 二级页统一用 [IPreferenceScreen] 而不是 [IPreferenceGroup]。
 *
 * Screen 的 children 会被 `IDEPreferencesFragment` 展开成一个**可点击入口**，
 * 点进去用同一个 Fragment 渲染它的 children——因此二级页不需要新的 Activity 或 Fragment。
 * Group 则渲染成 `PreferenceCategory`（不可点，只作分组标题），语义不对。
 *
 * 四个页面各自直接实现接口，没有抽公共基类：`@Parcelize` 不支持抽象类
 * （编译期报 "'Parcelable' should not be an 'abstract' class"），
 * 而基类里本来也只有三个属性，抽出来省不下什么。
 */

/**
 * 服务商与密钥。
 *
 * <p><b>从「一排固定密钥框」改为「服务商管理」</b>：旧实现为 6 个服务商各写死一个
 * 偏好键，其余 7 个 OpenAI 兼容服务商共用一个键——配了 GLM 的密钥切到 Kimi 时会
 * 拿着 GLM 的密钥去请求，而且两个服务商无法同时配置。
 *
 * <p>现在密钥随服务商记录走（{@code providers.json}），每份互不干扰；
 * 增删改都在 [ProviderManagementPreference] 里完成。
 */
@Parcelize
private class ProvidersPage(
    override val key: String = "idepref_ai_agent_providers",
    override val title: Int = R.string.ai_agent_page_providers_title,
    override val summary: Int? = R.string.ai_agent_page_providers_summary,
    override val icon: Int? = R.drawable.ic_remote,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    addPreference(ProviderManagementPreference())
  }
}

/**
 * 工具与权限：助手被允许做到什么程度，以及命令怎么执行。
 *
 * <p>这些配置存在独立的 "ai_agent_tools" SharedPreferences 里（由 AgentToolSettings 读取），
 * 而不是主 prefManager——工具层刻意不依赖 Android，配置通过窄接口注入，
 * 这里只是把同一份存储暴露到设置界面。
 */
@Parcelize
private class ToolsPage(
    override val key: String = "idepref_ai_agent_tools",
    override val title: Int = R.string.ai_agent_page_tools_title,
    override val summary: Int? = R.string.ai_agent_page_tools_summary,
    override val icon: Int? = R.drawable.ic_cfg_main,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    addPreference(ToolsNotice())
    addPreference(ToolsActionOptions())
    addPreference(ToolsDeviceOptions())
    addPreference(ToolsCodingOptions())
    addPreference(ToolsMoreOptions())
  }
}

@Parcelize
private class ToolsNotice(
    override val key: String = "idepref_tools_notice",
    override val title: Int = R.string.settings_tools_notice,
    override val summary: Int? = R.string.settings_tools_notice_summary,
) : SimplePreference()

@Parcelize
private class ToolsActionOptions(
    override val key: String = "idepref_tools_action",
    override val title: Int = R.string.settings_tools_action,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
  init {
    addPreference(ChatModePreference())
    addPreference(WorkStylePreference())
    addPreference(PermissionModePreference())
    addPreference(AuthorizedToolsPreference())
  }
}

@Parcelize
private class ToolsDeviceOptions(
    override val key: String = "idepref_tools_device",
    override val title: Int = R.string.settings_tools_device,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
  init {
    addPreference(ShellBackendPreference())
    addPreference(SshConnectionPreference())
    addPreference(AccessibilityPreference())
  }
}

@Parcelize
private class ToolsCodingOptions(
    override val key: String = "idepref_tools_coding",
    override val title: Int = R.string.settings_tools_coding,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
  init {
    addPreference(CodeCompletionSwitch())
    addPreference(BackgroundBuildSwitch())
  }
}

@Parcelize
private class ToolsMoreOptions(
    override val key: String = "idepref_tools_more",
    override val title: Int = R.string.settings_tools_more,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
  init {
    addPreference(RefusalRecoverySwitch())
    addPreference(RefusalRecoveryAttemptsPreference())
    addPreference(SubAgentSlotPreference())
    addPreference(MidRunCompactSwitch())
    addPreference(UsageStatsPreference())
    addPreference(WebSearchEndpointPreference())
  }
}

/** 能力：自定义 Agent、技能、长期记忆、MCP 服务。都是「扩展助手能做什么」的配置。 */
@Parcelize
private class CapabilitiesPage(
    override val key: String = "idepref_ai_agent_capabilities",
    override val title: Int = R.string.ai_agent_page_capabilities_title,
    override val summary: Int? = R.string.ai_agent_page_capabilities_summary,
    override val icon: Int? = R.drawable.ic_extensions,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    addPreference(AssistantOverlayPreference())
    addPreference(AgentsPreference())
    addPreference(ImageGenerationPreference())
    addPreference(VideoGenerationPreference())
    addPreference(ProjectRulesPreference())
    addPreference(SkillsPreference())
    addPreference(MemoriesPreference())
    addPreference(McpServersPreference())
    addPreference(CodeGraphPreference())
  }
}

/**
 * 手动为**已有项目**建立 CodeGraph 索引。
 *
 * <p><b>为什么需要这个入口</b>：索引原先只在「项目第一次被助手操作」时惰性建立
 * （[CodeGraphManager.ensureIndex]），用户装完 CodeGraph 后没有任何办法把已有项目一次
 * 建好——只能逐个打开项目、问助手一句话，把副作用当入口用。这里给出显式入口：
 * 勾选若干已记录的项目，或直接指定一个文件夹。
 *
 * <p><b>为什么用「已记录项目列表」而不是扫描磁盘</b>：项目可能在任意路径（外部项目、
 * 用户自选目录），扫盘既慢又不全。ACS 自己维护的项目清单才是「用户关心哪些项目」的
 * 权威来源；清单之外的情况用「选择文件夹…」兜底。
 *
 * <p><b>为什么不是设置条目</b>：它和安装是同一件事的上下游（先有程序才能建索引），
 * 因此作为安装弹窗里的一个按钮出现（见 [CodeGraphPreference]），不单列条目——
 * 用户不必在设置里找两个地方。
 */
private object CodeGraphIndexActions {

  /** 读项目清单（走 DataStore，须在 IO 线程），再回主线程弹选择框。 */
  fun start(context: Context, preference: Preference) {
    if (!CodeGraphInstaller.isInstalled()) {
      Toast.makeText(context, R.string.ai_agent_codegraph_index_needs_install, Toast.LENGTH_SHORT)
          .show()
      return
    }
    CoroutineScope(Dispatchers.IO).launch {
      val projects =
          try {
            ProjectManager.getInstance(context).getTrackedProjects()
          } catch (e: Exception) {
            emptyList()
          }
      withContext(Dispatchers.Main) { showPicker(context, preference, projects) }
    }
  }

  /** 勾选式项目选择框；无已记录项目时只提供「选择文件夹…」。 */
  private fun showPicker(
      context: Context,
      preference: Preference,
      projects: List<com.tom.androidcodestudio.project.manager.ProjectInfo>,
  ) {
    val manager = CodeGraphManager(context)

    if (projects.isEmpty()) {
      MaterialAlertDialogBuilder(context)
          .setTitle(R.string.ai_agent_codegraph_index_title)
          .setMessage(R.string.ai_agent_codegraph_index_no_projects)
          .setPositiveButton(R.string.ai_agent_codegraph_index_pick_folder) { _, _ ->
            pickFolder(context, preference)
          }
          .setNegativeButton(android.R.string.cancel, null)
          .show()
      return
    }

    // 已建索引的项目在标签里标出来，用户一眼知道哪些还需要建。
    val labels =
        projects
            .map { info ->
              val indexed = File(info.projectDir, CodeGraphInstaller.INDEX_DIR_NAME).isDirectory
              if (indexed) "${info.projectName}（${context.getString(R.string.ai_agent_codegraph_index_already)}）"
              else info.projectName
            }
            .toTypedArray()
    val checked = BooleanArray(projects.size)

    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_codegraph_index_choose_project)
        .setMultiChoiceItems(labels, checked) { _, which, isChecked -> checked[which] = isChecked }
        .setPositiveButton(R.string.ai_agent_codegraph_index_start) { _, _ ->
          val selected = projects.filterIndexed { i, _ -> checked[i] }
          if (selected.isNotEmpty()) {
            indexAll(context, preference, manager, selected.map { File(it.projectDir) })
          }
        }
        .setNeutralButton(R.string.ai_agent_codegraph_index_pick_folder) { _, _ ->
          pickFolder(context, preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /**
   * 拉起文件夹选择器。
   *
   * <p>结果经 [FolderPickerActivity.onFolderPicked] 的静态回调返回——[Preference] 拿不到
   * Activity 的 result API，这是仓库里既有的做法。回调拿到的 `content://` tree URI 需要
   * 转成真实路径（CodeGraph 以 `File` 作 cwd 调 `init`）。
   */
  private fun pickFolder(context: Context, preference: Preference) {
    FolderPickerActivity.onFolderPicked = { uriString ->
      val dir = treeUriToFile(context, uriString)
      if (dir == null || !dir.isDirectory) {
        Toast.makeText(
                context, R.string.ai_agent_codegraph_index_pick_folder, Toast.LENGTH_SHORT)
            .show()
      } else {
        indexAll(context, preference, CodeGraphManager(context), listOf(dir))
      }
      FolderPickerActivity.onFolderPicked = null
    }
    context.startActivity(Intent(context, FolderPickerActivity::class.java))
  }

  /**
   * 逐个建索引（没有的 init、有的 sync）。
   *
   * <p>串行而不是并发：`init` 会跑 Node 进程并写磁盘，并发多个进程既抢 IO 又让进度
   * 无法读。串行下每完成一个就更新一次摘要，用户能看到推进。
   */
  private fun indexAll(
      context: Context,
      preference: Preference,
      manager: CodeGraphManager,
      dirs: List<File>,
  ) {
    CoroutineScope(Dispatchers.IO).launch {
      var ok = 0
      dirs.forEach { dir ->
        withContext(Dispatchers.Main) {
          preference.summary = context.getString(R.string.ai_agent_codegraph_indexing, dir.name)
        }
        val result =
            try {
              manager.syncIndex(dir)
            } catch (e: Exception) {
              null
            }
        val succeeded = result?.ok == true
        if (succeeded) {
          ok++
        } else {
          val reason = result?.combined()?.take(200) ?: "?"
          withContext(Dispatchers.Main) {
            Toast.makeText(
                    context,
                    context.getString(
                        R.string.ai_agent_codegraph_index_failed, dir.name, reason),
                    Toast.LENGTH_LONG,
                )
                .show()
          }
        }
      }
      withContext(Dispatchers.Main) {
        // 完成后刷新 CodeGraph 条目的摘要（「已索引 N 个项目」就在这上面）。
        // 本入口从该条目的对话框触发，preference 就是它——直接刷新即可，
        // 不刷新的话用户看到的还是建索引前的旧数字。
        CodeGraphPreference().refreshSummary(preference)
        Toast.makeText(
                context,
                if (ok == dirs.size) context.getString(R.string.ai_agent_codegraph_index_done_all)
                else context.getString(R.string.ai_agent_codegraph_index_ok, "$ok/${dirs.size}"),
                Toast.LENGTH_SHORT,
            )
            .show()
      }
    }
  }
}


/**
 * 应用外系统悬浮入口。
 *
 * <p><b>为什么需要它</b>：`AssistantOverlayService` 能挂出系统级悬浮窗，但没有入口就
 * 等于不存在。本项负责「申请悬浮权限 + 拉起/关闭服务」这条闭环。
 *
 * <p><b>为什么不是 [SwitchPreference]</b>：Switch 的语义是一份**持久布尔**，而「悬浮窗
 * 是否显示」是**运行时状态**（服务在不在跑），由系统、用户、进程死亡共同决定，无法用
 * 一个存进 SharedPreferences 的开关表达。用普通条目 + 动态 summary 反映真实状态。
 *
 * <p><b>权限闭环（选「再点一次」）</b>：Android 的 `SYSTEM_ALERT_WINDOW` 是特殊权限，
 * 只能跳系统页让用户手动开启，没有「授权回调」。因此：点击时若 `canDrawOverlays` 为
 * false，则跳 `ACTION_MANAGE_OVERLAY_PERMISSION`；用户回来后**再点一次**即生效。
 * 为让用户知道「该再点一次」，summary 每次渲染都重读权限与服务状态——回来后能看到
 * 「已授予权限，点击开启」而不是停在旧文案。刻意不挂 `onResume`：那要改偏好框架，
 * 侵入大于收益。
 *
 * <p><b>summary 的时序</b>：必须在 [onCreateView]（`super` 之后）里写，不能在
 * [onCreatePreference] 里写——基类会用静态 `summary` 资源覆盖前者（与
 * [CodeGraphPreference] 同一个坑）。
 */
@Parcelize
private class AssistantOverlayPreference(
    override val key: String = "assistant_overlay",
    override val title: Int = R.string.ai_agent_overlay_title,
    override val summary: Int? = R.string.ai_agent_overlay_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply { key = "assistant_overlay" }

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // super 之后：此时静态 summary 已写完，动态状态才不会被盖掉。
    pref.summary = describe(context)
    return pref
  }

  /** 状态 → 一行摘要（区分「无权限 / 有权限未开 / 已开」三种情况）。 */
  private fun describe(context: Context): String =
      when {
        !canDrawOverlays(context) -> context.getString(R.string.ai_agent_overlay_need_permission)
        AssistantOverlayService.isOverlayEnabled(context) -> context.getString(R.string.ai_agent_overlay_on)
        else -> context.getString(R.string.ai_agent_overlay_off)
      }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context

    // 无权限：跳系统授权页。requestDisplayOverOtherAppsPermission 内部会按上下文
    // 决定是否加 FLAG_ACTIVITY_NEW_TASK（Activity 上下文不加，Service 上下文加），
    // 这里传 Activity 或 Activity 派生的 Context 都安全。
    if (!canDrawOverlays(context)) {
      val activity = context as? android.app.Activity
      val error =
          if (activity != null) {
            com.termux.shared.android.PermissionUtils.requestDisplayOverOtherAppsPermission(activity)
          } else {
            com.termux.shared.android.PermissionUtils.requestDisplayOverOtherAppsPermission(context)
          }
      if (error != null) {
        // 拉不起系统页（极少数 ROM 没有该 Activity）：给出可操作的提示而不是静默。
        Toast.makeText(context, R.string.ai_agent_overlay_no_settings, Toast.LENGTH_LONG).show()
      }
      return true
    }

    // 设置页会临时隐藏窗口，开关始终以持久化意图为准。
    if (AssistantOverlayService.isOverlayEnabled(context)) {
      AssistantOverlayService.hide(context)
    } else {
      AssistantOverlayService.show(context)
    }
    preference.summary = describe(context)
    return true
  }

  private fun canDrawOverlays(context: Context): Boolean =
      com.termux.shared.android.PermissionUtils.checkDisplayOverOtherAppsPermission(context)
}

/**
 * 电池优化白名单入口（设置 → AI 助手 → 高级）。
 *
 * <p><b>为什么需要它</b>：应用内已有前台服务 + wakelock 保活（见
 * [com.tom.rv2ide.services.AgentRunService]），但 wakelock **不豁免 Doze 的网络限制**
 * ——长时间息屏后系统会把网络访问推迟到 maintenance window，LLM 请求会挂起或超时。
 * 加入电池优化白名单是让息屏长任务真正可用的必要一步。
 *
 * <p>三态摘要与 [AssistantOverlayPreference] 同一模式：已加白 / 未加白（点击去授权）/
 * 设备无该设置页。判态与发起都复用 termux 的 [PermissionUtils]，不自己拼 Intent。
 */
@Parcelize
private class IgnoreBatteryOptimizationPreference(
    override val key: String = "ai_agent_ignore_battery_optimization",
    override val title: Int = R.string.ai_agent_battery_title,
    override val summary: Int? = R.string.ai_agent_battery_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply {
        key = "ai_agent_ignore_battery_optimization"
      }

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // super 之后：此时静态 summary 已写完，动态状态才不会被盖掉
    // （与 AssistantOverlayPreference 同一个坑）。
    pref.summary = describe(context)
    return pref
  }

  /** 状态 → 一行摘要。 */
  private fun describe(context: Context): String =
      if (com.termux.shared.android.PermissionUtils.checkIfBatteryOptimizationsDisabled(
          context)) {
        context.getString(R.string.ai_agent_battery_disabled)
      } else {
        context.getString(R.string.ai_agent_battery_off)
      }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    // 已加白：无需再跳系统页（该 Intent 在部分 ROM 上对已加白应用是空操作，
    // 跳过去反而让用户困惑）。给一次提示性反馈即可。
    if (com.termux.shared.android.PermissionUtils.checkIfBatteryOptimizationsDisabled(
        context)) {
      Toast.makeText(context, R.string.ai_agent_battery_disabled, Toast.LENGTH_SHORT).show()
      return true
    }
    val error =
        com.termux.shared.android.PermissionUtils.requestDisableBatteryOptimizations(context)
    if (error != null) {
      // 拉不起系统页（极少数 ROM 没有该 Activity）：给出可操作的提示而不是静默。
      Toast.makeText(context, R.string.ai_agent_battery_no_settings, Toast.LENGTH_LONG).show()
    }
    return true
  }
}

/**
 * 无障碍服务入口（设置 → AI 助手 → 工具）。
 *
 * <p><b>为什么需要它</b>：AI 的 `phone_a11y` / `phone_a11y_write` 工具走无障碍通道，
 * **不需要 Shizuku/adb 权限**——这是没装 Shizuku 的用户操作屏幕的唯一途径。
 * 但 Android 禁止应用自行开启无障碍，必须用户手动勾选，所以这里提供入口与状态展示。
 *
 * <p>三态摘要：已开启且已连接 / 已开启未连接（系统稍后可能重绑）/ 未开启。
 * 与 [AssistantOverlayPreference] 同一模式（`onCreateView` 里写动态 summary，
 * 避免被基类的静态资源覆盖）。
 */
@Parcelize
private class AccessibilityPreference(
    override val key: String = "ai_agent_accessibility",
    override val title: Int = R.string.ai_agent_a11y_title,
    override val summary: Int? = R.string.ai_agent_a11y_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply { key = "ai_agent_accessibility" }

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // super 之后：此时静态 summary 已写完，动态状态才不会被盖掉。
    pref.summary = describe(context)
    return pref
  }

  /** 状态 → 一行摘要。 */
  private fun describe(context: Context): String =
      if (com.tom.rv2ide.artificial.agent.a11y.AcsAccessibilityService.isConnected()) {
        context.getString(R.string.ai_agent_a11y_on)
      } else if (isServiceEnabled(context)) {
        // 系统认为开着但服务还没绑上：MIUI 等 ROM 重绑有延迟，别显示成「未开启」
        // 让用户以为没生效而去重复勾选。
        context.getString(R.string.ai_agent_a11y_on_not_connected)
      } else {
        context.getString(R.string.ai_agent_a11y_off)
      }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val intent = android.content.Intent(android.provider.Settings.ACTION_ACCESSIBILITY_SETTINGS)
    // 非 Activity 上下文要加 NEW_TASK；设置页通常是 Activity，加了也无害。
    intent.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK)
    return try {
      context.startActivity(intent)
      true
    } catch (e: Exception) {
      // 极少数 ROM 没有该 Activity：给出可操作提示而不是静默。
      Toast.makeText(context, R.string.ai_agent_a11y_no_settings, Toast.LENGTH_LONG).show()
      true
    }
  }

  /**
   * 系统设置里本应用的无障碍服务是否处于「已启用」。
   *
   * <p>与 `AcsAccessibilityService.isConnected()` 的区别：那个看**服务实例**是否活着，
   * 这个看**系统开关**是否打开。两者可能短暂不一致（刚勾选时服务还没绑上、
   * 或服务被 ROM 杀掉但开关仍开着），分开判断才能给出准确的三态摘要。
   *
   * <p><b>比对必须用 `flattenToShortString()`</b>：系统写入该设置时用的是
   * `AccessibilityManagerService.persistComponentNamesToSettingLocked`，它调
   * `flattenToShortString()`（类名以包名为前缀时缩写为 `.类名`）。若用
   * `flattenToString()` 精确比对，本服务存的是
   * `com.tom.rv2ide/.artificial.agent.a11y.AcsAccessibilityService`，
   * 而期望值是 `com.tom.rv2ide/com.tom.rv2ide.artificial...`——永不相等，
   * 「已开启·未连接」这个中间态会永远显示成「未开启」。
   *
   * <p>用 `unflattenFromString` 解析后按 ComponentName 比较，两种写法都能命中。
   */
  private fun isServiceEnabled(context: Context): Boolean {
    val expected =
        ComponentName(
            context,
            com.tom.rv2ide.artificial.agent.a11y.AcsAccessibilityService::class.java)
    val enabled =
        android.provider.Settings.Secure.getString(
            context.contentResolver,
            android.provider.Settings.Secure.ENABLED_ACCESSIBILITY_SERVICES,
        ) ?: return false
    return enabled.split(':').any { entry ->
      val parsed = ComponentName.unflattenFromString(entry) ?: return@any false
      parsed == expected
    }
  }
}

/**
 * 助手聊天字号。
 *
 * <p>滑块而非列表选择：字号是连续量，用户想「再小一点点」时不该被迫接受整档跳变。
 * 与编辑器的字号设置（[TextSize]）用同一套交互，用户不必学两种。
 *
 * <p>范围 10–20sp、默认 13sp，取自 [AssistantUiStyleStore] 的常量——**不在这里另写一份**，
 * 否则两处漂移时会出现「滑到 10 却存了 9」这类不一致。
 */
@Parcelize
private class AssistantTextSizePreference(
    override val key: String = "assistant_ui_text_size_pref",
    override val title: Int = R.string.ai_agent_ui_text_size_title,
    override val summary: Int? = null,
) : DialogPreference() {

  override fun onCreateView(context: Context): Preference = super.onCreateView(context).apply {
    summary = "${AssistantUiStyleStore(context).textSize.roundToInt()} sp"
  }

  override fun onConfigureDialog(preference: Preference, dialog: MaterialAlertDialogBuilder) {
    val context = preference.context
    val store = AssistantUiStyleStore(context)
    val slider =
        com.google.android.material.slider.Slider(context).apply {
          valueFrom = AssistantUiStyleStore.MIN_TEXT_SIZE
          valueTo = AssistantUiStyleStore.MAX_TEXT_SIZE
          stepSize = 1f
          // 四舍五入到整数刻度：Slider 要求 value 是 valueFrom 的整数倍偏移，
          // 存量值若是 13.5 这类非整数（旧版本或手工改过偏好），直接赋给 value 会抛
          // IllegalStateException 崩溃（与卡片大小同一类问题，见那边的详细注释）。
          value =
              store.textSize
                  .roundToInt()
                  .coerceIn(
                      AssistantUiStyleStore.MIN_TEXT_SIZE.toInt(),
                      AssistantUiStyleStore.MAX_TEXT_SIZE.toInt(),
                  )
                  .toFloat()
          setLabelFormatter { "${it.toInt()}sp" }
        }
    val container =
        android.widget.FrameLayout(context).apply {
          val pad = (16 * context.resources.displayMetrics.density).toInt()
          setPadding(pad, pad, pad, pad)
          addView(slider)
        }
    dialog.setView(container)
    dialog.setPositiveButton(android.R.string.ok) { iface, _ ->
      store.textSize = slider.value
      preference.summary = "${store.textSize.roundToInt()} sp"
      iface.dismiss()
    }
    dialog.setNegativeButton(android.R.string.cancel, null)
    dialog.setNeutralButton(string.reset) { iface, _ ->
      store.textSize = AssistantUiStyleStore.DEFAULT_TEXT_SIZE
      preference.summary = "${store.textSize.roundToInt()} sp"
      iface.dismiss()
    }
  }
}

/** 助手卡片大小（消息卡片与工具卡片的内边距、圆角）。 */
@Parcelize
private class AssistantCardScalePreference(
    override val key: String = "assistant_ui_card_scale_pref",
    override val title: Int = R.string.ai_agent_ui_card_scale_title,
    override val summary: Int? = null,
) : DialogPreference() {

  override fun onCreateView(context: Context): Preference = super.onCreateView(context).apply {
    summary = String.format(java.util.Locale.getDefault(), "%.1f×", AssistantUiStyleStore(context).cardScale)
  }

  /**
   * 刻度用**整数**，显示与写回时换算成缩放倍率。
   *
   * <p><b>为什么不用 0.8..1.3 的浮点范围</b>：`1.3f - 0.8f` 在 float32 下是
   * `0.49999994`，Slider 的刻度校验（`value == valueFrom + n * stepSize`）会因
   * 累积误差拒绝合法值，直接抛 `IllegalStateException` 崩溃——
   * 实测栈：`Value(1.05) must be equal to valueFrom(0.8) plus a multiple of stepSize(0.1)`。
   * 存量值（旧版 0.05 步长时代留下的 1.05 等）更是必然踩中。
   *
   * <p>整数刻度（0..5，步长 1）不存在浮点误差，换算在两端各做一次：
   * 读时 `(scale - MIN) / STEP`，写时 `MIN + index * STEP`。
   */
  override fun onConfigureDialog(preference: Preference, dialog: MaterialAlertDialogBuilder) {
    val context = preference.context
    val store = AssistantUiStyleStore(context)
    val minScale = AssistantUiStyleStore.MIN_CARD_SCALE
    val maxScale = AssistantUiStyleStore.MAX_CARD_SCALE
    // 刻度数 = 5（0..5 共 6 档，对应 0.8/0.9/1.0/1.1/1.2/1.3）。
    val steps = 5
    val slider =
        com.google.android.material.slider.Slider(context).apply {
          valueFrom = 0f
          valueTo = steps.toFloat()
          stepSize = 1f
          // 存量值可能落在刻度之间（如 1.05）或范围外：先钳制再四舍五入到最近刻度。
          value = (((store.cardScale - minScale) / (maxScale - minScale) * steps) + 0.5f)
              .toInt()
              .coerceIn(0, steps)
              .toFloat()
          setLabelFormatter {
            val scale = minScale + it / steps * (maxScale - minScale)
            String.format(java.util.Locale.US, "%.1f×", scale)
          }
        }
    val container =
        android.widget.FrameLayout(context).apply {
          val pad = (16 * context.resources.displayMetrics.density).toInt()
          setPadding(pad, pad, pad, pad)
          addView(slider)
        }
    dialog.setView(container)
    dialog.setPositiveButton(android.R.string.ok) { iface, _ ->
      store.cardScale = minScale + slider.value / steps * (maxScale - minScale)
      preference.summary = String.format(java.util.Locale.getDefault(), "%.1f×", store.cardScale)
      iface.dismiss()
    }
    dialog.setNegativeButton(android.R.string.cancel, null)
    dialog.setNeutralButton(string.reset) { iface, _ ->
      store.cardScale = AssistantUiStyleStore.DEFAULT_CARD_SCALE
      preference.summary = String.format(java.util.Locale.getDefault(), "%.1f×", store.cardScale)
      iface.dismiss()
    }
  }
}

/**
 * 助手正文颜色。
 *
 * <p><b>预设色板而不是自由取色</b>：助手正文铺在面板底色上，对比度靠色板保证；
 * 自由取色很容易调出「浅灰底 + 浅灰字」这种不可读的组合，而用户未必意识到是自己调的。
 * 另：仓库里已有的 ColorPickerDialog 属于 assetstudio 模块（绑了它的依赖），
 * 搬进设置页会把整套资源工作室依赖拖进来。
 *
 * <p>只作用于**助手正文**（Role.ASSISTANT）：用户气泡与过程信息保持主题色——
 * 它们各自有底色，覆盖前景色会破坏主题对比度。
 */
@Parcelize
private class AssistantTextColorPreference(
    override val key: String = "assistant_ui_text_color_pref",
    override val title: Int = R.string.ai_agent_ui_text_color_title,
    override val summary: Int? = R.string.ai_agent_ui_text_color_summary,
) : BasePreference() {

  /** 预设色板：色值 | 显示名资源。0 = 跟随主题（哨兵值，见 AssistantUiStyleStore）。 */
  private val presets =
      arrayOf(
          "0|${R.string.ai_agent_ui_color_follow_theme}",
          "${0xFF1F1F1F.toInt()}|${R.string.ai_agent_ui_color_dark_gray}",
          "${0xFFE6E1E5.toInt()}|${R.string.ai_agent_ui_color_light_gray}",
          "${0xFF2E7D32.toInt()}|${R.string.ai_agent_ui_color_eye_care}",
          "${0xFF1565C0.toInt()}|${R.string.ai_agent_ui_color_calm_blue}",
          "${0xFF6A1B9A.toInt()}|${R.string.ai_agent_ui_color_elegant_purple}",
      )

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "assistant_ui_text_color_pref"
      title = context.getString(R.string.ai_agent_ui_text_color_title)
      summary = describeColor(context, AssistantUiStyleStore(context).textColor)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val store = AssistantUiStyleStore(context)
    val values = presets.map { it.substringBefore('|').toInt() }.toTypedArray()
    // 预设名走字符串资源（中英各一份）——硬编码中文在英文 locale 下会显得突兀。
    val shown = presets.map { context.getString(it.substringAfter('|').toInt()) }.toTypedArray()
    val checked = values.indexOf(store.textColor).coerceAtLeast(0)

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_ui_text_color_title)
        .setSingleChoiceItems(shown, checked) { dialog, which ->
          store.textColor = values[which]
          preference.summary = shown[which]
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }

  /** 当前值 → 可读摘要；不在色板里（手工改过偏好文件）时显示原始色值。 */
  private fun describeColor(context: Context, color: Int): String {
    presets.forEach { entry ->
      if (entry.substringBefore('|').toInt() == color) {
        return context.getString(entry.substringAfter('|').toInt())
      }
    }
    return String.format("#%08X", color)
  }
}


/**
 * 助手消息配色方案。
 *
 * <p>移植自 Aharou 的主题预设（默认蓝/咖啡/石墨/森林，见 [AppThemePreset]）：
 * 单选对话框列出全部方案，选中即写偏好——Compose 面板自己订阅同一份偏好
 * （见 `AIEditorTheme.rememberThemePreset`），改动即时生效，无需重启面板。
 *
 * <p>摘要显示当前方案名，与 [AssistantTextColorPreference] 的「点开才知道选了啥」不同——
 * 配色方案是外观总纲，用户应能在列表页直接看到当前值。
 */
@Parcelize
private class AssistantThemePresetPreference(
    override val key: String = "assistant_theme_preset_pref",
    override val title: Int = R.string.ai_agent_ui_theme_preset_title,
    override val summary: Int? = null,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "assistant_theme_preset_pref"
      title = context.getString(R.string.ai_agent_ui_theme_preset_title)
      summary = currentName(context)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val all = AppThemePreset.ALL_PRESETS
    val shown = all.map {
      if (it.id == AppThemePreset.DEFAULT.id) context.getString(R.string.settings_assistant_follow_theme)
      else it.displayName
    }.toTypedArray()
    val current = AppThemePreset.findById(AssistantThemePrefs.presetId(context))
    val checked = all.indexOfFirst { it.id == current.id }

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_ui_theme_preset_title)
        .setSingleChoiceItems(shown, checked) { dialog, which ->
          val preset = all[which]
          AssistantThemePrefs.setPresetId(context, preset.id)
          preference.summary = shown[which]
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }

  private fun currentName(context: Context): String {
    val preset = AppThemePreset.findById(AssistantThemePrefs.presetId(context))
    return if (preset.id == AppThemePreset.DEFAULT.id) context.getString(R.string.settings_assistant_follow_theme)
        else preset.displayName
  }
}

/** 高级：外观定制、提示词模板与自动切换服务商。改动频率低，但出问题时要能找到。 */
@Parcelize
private class AdvancedPage(
    override val key: String = "idepref_ai_agent_advanced",
    override val title: Int = R.string.settings_assistant_appearance_advanced,
    override val summary: Int? = R.string.ai_agent_page_advanced_summary,
    override val icon: Int? = R.drawable.ic_palette,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceScreen() {

  init {
    // 外观定制放最前：它们是用户最常想改的（字号/颜色），而提示词模板属于「出问题才找」。
    // 头像设置已移除（2026-10-09）：Compose 渲染路径下消息不带头像位
    // （Aharou 的渲染层没有头像概念），留着开关改了也看不到效果。
    // 配色方案放第一：它是外观总纲（整套换色），比单项的字号/正文颜色更上游。
    addPreference(AssistantAppearancePreference())
    addPreference(AssistantThemePresetPreference())
    addPreference(AssistantTextSizePreference())
    addPreference(AssistantCardScalePreference())
    addPreference(AssistantAdvancedOptions())
  }
}

@Parcelize
private class AssistantAdvancedOptions(
    override val key: String = "idepref_assistant_more",
    override val title: Int = R.string.settings_assistant_more,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
  init {
    addPreference(AssistantTextColorPreference())
    // 渲染路径紧随外观：两者都是「助手长什么样」的范畴，且它决定外观定制的**作用对象**
    // （Compose 面板 vs XML 列表），放一起用户才好理解它们的从属关系。
    addPreference(ComposeRenderSwitch())
    addPreference(ToolStatusBarSwitch())
    addPreference(ThinkingCollapseSwitch())
    addPreference(PromptTemplatePreference())
    addPreference(AutoSwitchProviderSwitch())
    // 保活的系统侧配合放最后：它是「息屏长任务」这一能力的权限补充，
    // 与前两项（提示词/服务商自动切换）无关，用户按需来找。
    addPreference(IgnoreBatteryOptimizationPreference())
  }
}

/** 读写 "ai_agent_tools" 存储的助手。 */
private fun agentPrefs(context: Context) =
    context.applicationContext.getSharedPreferences("ai_agent_tools", Context.MODE_PRIVATE)

/**
 * `content://` tree URI → 真实目录。
 *
 * <p>外部存储的文档 id 形如 `primary:MyFolder`，冒号后才是相对路径（与
 * `AssistantInputFeatures.localPathOf` 同一约定）。非主存储卷（SD 卡等）拿不到路径，
 * 返回 null——这类卷 CodeGraph 本来也难以作为 cwd 使用。
 */
private fun treeUriToFile(context: Context, uriString: String): File? {
  return try {
    val uri = android.net.Uri.parse(uriString)
    val id = android.provider.DocumentsContract.getTreeDocumentId(uri)
    val relative = id.substringAfter(':', missingDelimiterValue = "")
    if (relative.isEmpty()) {
      null
    } else {
      File(android.os.Environment.getExternalStorageDirectory(), relative)
    }
  } catch (e: Exception) {
    null
  }
}

/**
 * 图片生成配置：能力页选定的服务商 + 模型 + 保存位置。
 *
 * <p>单弹窗承载全部配置：服务商列表（当前项加 ✓）之后追加一行「保存位置」，
 * 点服务商进第二步选模型（从该服务商的 {@code /models} 目录拉取并只留含 image
 * 关键词的），点保存位置行打开目录选择器。选定的只是 id，
 * 连接信息每次运行时由 [com.tom.rv2ide.artificial.agent.AgentImageToolSettings] 现读——
 * 改密钥立即生效，不必同步。
 *
 * <p><b>summary 必须传 null</b>：基类 [BasePreference.onCreateView] 会用静态 summary
 * 资源覆盖 {@code onCreatePreference} 里设置的值——重进设置页就会显示回「未启用」，
 * 而实际配置好好地存在偏好里（实测踩过）。
 */
/**
 * 媒体生成配置的共用流程（服务商单选 + 模型拉取过滤 + 保存位置行 + 清除）。
 *
 * <p>图片/视频两套配置除「存储键、模型过滤词、字符串资源」外完全同构，抽基类
 * 消掉第二份拷贝。子类只提供投影（哪个 provider/model/outputDir、怎么写回）。
 *
 * <p>不能加 @Parcelize：抽象类无法 Parcelable 化，子类各自声明即可。
 */
private abstract class MediaGenerationPreference(
    private val modelKeyword: String,
) : BasePreference() {

  /** 当前选定的服务商 id / 模型名 / 保存目录；未配置时前三者可为空串。 */
  protected abstract fun providerId(settings: AgentImageToolSettings): String

  protected abstract fun model(settings: AgentImageToolSettings): String

  protected abstract fun outputDir(settings: AgentImageToolSettings): String

  protected abstract fun setProviderModel(
      settings: AgentImageToolSettings,
      providerId: String,
      model: String,
  )

  protected abstract fun setOutputDir(settings: AgentImageToolSettings, path: String)

  protected abstract fun clear(settings: AgentImageToolSettings)

  protected abstract fun strings(): MediaGenStrings

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val records = ProviderConfigStore(context).load().filter { it.isUsable() }
    val settings = AgentImageToolSettings(context)
    val s = strings()

    val rows = mutableListOf<String>()
    records.forEach { record ->
      val mark = if (record.getId() == providerId(settings)) "✓ " else ""
      rows.add("$mark${record.getLabel()}")
    }
    // 保存位置作为列表末行：点它打开目录选择器，不必为它单开一个设置条目。
    rows.add(context.getString(s.outputDirRow, outputDirLabel(context)))

    if (records.isEmpty()) {
      // 没有服务商时列表只剩保存位置行，仍可用；提示放在标题下不阻断。
      Toast.makeText(context, s.noProviders, Toast.LENGTH_SHORT).show()
    }

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(s.pickProvider)
        .setItems(rows.toTypedArray()) { dialog, which ->
          if (which < records.size) {
            dialog.dismiss()
            pickModel(context, preference, records[which], settings)
          } else {
            // 保存位置行。对话框保持打开，选择器回来后行文案自动刷新。
            FolderPickerActivity.onFolderPicked = { uriString ->
              val dir = treeUriToFile(context, uriString)
              if (dir != null && dir.isDirectory) {
                setOutputDir(settings, dir.absolutePath)
              }
              FolderPickerActivity.onFolderPicked = null
            }
            context.startActivity(Intent(context, FolderPickerActivity::class.java))
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        // 清除入口：显式出口，避免只能改不能撤。清空后要重走一遍选择流程，故确认一次。
        .setNeutralButton(s.clear) { _, _ ->
          com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
              .setMessage(s.clearConfirm)
              .setPositiveButton(s.clear) { _, _ ->
                clear(settings)
                preference.summary = currentSummary(context)
              }
              .setNegativeButton(android.R.string.cancel, null)
              .show()
        }
        .show()
    return true
  }

  /** 第二步：拉该服务商的模型目录，单选写入。拉取在 IO 线程，UI 全程有提示。 */
  private fun pickModel(
      context: Context,
      preference: Preference,
      record: com.tom.rv2ide.artificial.agent.ProviderConfig,
      settings: AgentImageToolSettings,
  ) {
    val s = strings()
    Toast.makeText(context, R.string.ai_agent_image_gen_fetching, Toast.LENGTH_SHORT).show()
    CoroutineScope(Dispatchers.IO).launch {
      val result = ModelCatalogFetcher.fetchDetailed(record)
      // 模型过滤：agnes 的目录里文本/图片/视频混在一起，全列出来会把该能力
      // 不可用的模型也塞给用户。
      //
      // **优先按网关声明的模态筛**（`type` / `capabilities.output_modalities`），
      // 声明不可用时才退回名字关键词。只按名字会漏掉真模型：实测 loomy2api 的
      // `doubao-seedream-5-lite` 是生图模型但名字不含 "image"。
      val declared = result.entries.filter { it.declaresOutputModality(modelKeyword) }
      val models =
          if (declared.isNotEmpty()) declared.map { it.id }
          else result.models.filter { it.contains(modelKeyword, ignoreCase = true) }
      withContext(Dispatchers.Main) {
        if (models.isEmpty()) {
          // 网络拉不到与目录里没有匹配模型是两种问题，文案必须分开——
          // 否则用户会照着「没有模型」去改模型名，而真正的原因是网络。
          val message =
              if (result.error.isNotEmpty())
                context.getString(R.string.ai_agent_image_gen_fetch_failed, result.error)
              else context.getString(s.noModels)
          Toast.makeText(context, message, Toast.LENGTH_LONG).show()
          return@withContext
        }
        val checked = models.indexOf(model(settings))
        // 单选先记在局部，点「确定」才落库。此前是点一下就写入并关闭：
        // 模型清单往往二三十条，滑动手感不稳时会误选，而误选会直接改变生图用的模型，
        // 用户要再走一遍「选服务商 → 等网络 → 选模型」才能改回来。
        var selected = if (checked >= 0) checked else -1
        var confirmButton: android.widget.Button? = null
        val dialog =
            com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
                .setTitle(context.getString(s.pickModel, record.getLabel()))
                .setSingleChoiceItems(models.toTypedArray(), checked) { _, which ->
                  selected = which
                  confirmButton?.isEnabled = true
                }
                .setPositiveButton(android.R.string.ok) { _, _ ->
                  val index = selected
                  if (index in models.indices) {
                    setProviderModel(settings, record.getId(), models[index])
                    preference.summary = currentSummary(context)
                  }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .create()
        dialog.setOnShowListener {
          // 当前没有已选模型时先禁用「确定」：否则用户不选就点确定，弹窗无声关闭、
          // 什么都没写入，看起来像「点了没反应」。选中一项后自动启用。
          confirmButton =
              dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).apply {
                isEnabled = selected in models.indices
              }
        }
        dialog.show()
      }
    }
  }

  /** 条目副标题：未配置给引导语；已配置显示「服务商 · 模型」。 */
  protected fun currentSummary(context: Context): String {
    val settings = AgentImageToolSettings(context)
    val provider = providerId(settings)
    val model = model(settings)
    if (provider.isEmpty() || model.isEmpty()) {
      return context.getString(strings().summaryOff)
    }
    val record = ProviderConfigStore(context).find(provider)
    val label = record?.getLabel() ?: provider
    return "$label · $model"
  }

  /** 保存位置行的文案：默认路径给说明，指定过给短路径。 */
  private fun outputDirLabel(context: Context): String {
    val dir = outputDir(AgentImageToolSettings(context))
    return if (dir.isEmpty()) {
      context.getString(strings().outputDirDefault)
    } else {
      dir.substringAfterLast('/')
    }
  }

  /** 该能力用到的全部字符串资源 id（图片/视频各一份）。 */
  protected class MediaGenStrings(
      val summaryOff: Int,
      val pickProvider: Int,
      val pickModel: Int,
      val noProviders: Int,
      val noModels: Int,
      val clear: Int,
      val clearConfirm: Int,
      val outputDirRow: Int,
      val outputDirDefault: Int,
  )
}

@Parcelize
private class ImageGenerationPreference(
    override val key: String = "image_generation_pref",
    override val title: Int = R.string.ai_agent_image_gen_title,
    // null 很重要：非 null 会被基类覆盖动态 summary，见类注释。
    override val summary: Int? = null,
) : MediaGenerationPreference(modelKeyword = "image") {

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "image_generation_pref"
      title = context.getString(R.string.ai_agent_image_gen_title)
      summary = currentSummary(context)
    }
  }

  override fun providerId(settings: AgentImageToolSettings) = settings.providerId()

  override fun model(settings: AgentImageToolSettings) = settings.model()

  override fun outputDir(settings: AgentImageToolSettings) = settings.outputDir()

  override fun setProviderModel(settings: AgentImageToolSettings, providerId: String, model: String) =
      settings.set(providerId, model)

  override fun setOutputDir(settings: AgentImageToolSettings, path: String) =
      settings.setOutputDir(path)

  override fun clear(settings: AgentImageToolSettings) = settings.clear()

  override fun strings() =
      MediaGenStrings(
          summaryOff = R.string.ai_agent_image_gen_summary,
          pickProvider = R.string.ai_agent_image_gen_pick_provider,
          pickModel = R.string.ai_agent_image_gen_pick_model,
          noProviders = R.string.ai_agent_image_gen_no_providers,
          noModels = R.string.ai_agent_image_gen_no_models,
          clear = R.string.ai_agent_image_gen_clear,
          clearConfirm = R.string.ai_agent_image_gen_clear_confirm,
          outputDirRow = R.string.ai_agent_image_gen_output_dir_row,
          outputDirDefault = R.string.ai_agent_image_gen_output_dir_default,
      )
}

@Parcelize
private class VideoGenerationPreference(
    override val key: String = "video_generation_pref",
    override val title: Int = R.string.ai_agent_video_gen_title,
    override val summary: Int? = null,
) : MediaGenerationPreference(modelKeyword = "video") {

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "video_generation_pref"
      title = context.getString(R.string.ai_agent_video_gen_title)
      summary = currentSummary(context)
    }
  }

  override fun providerId(settings: AgentImageToolSettings) = settings.videoProviderId()

  override fun model(settings: AgentImageToolSettings) = settings.videoModel()

  override fun outputDir(settings: AgentImageToolSettings) = settings.videoOutputDir()

  override fun setProviderModel(settings: AgentImageToolSettings, providerId: String, model: String) =
      settings.setVideo(providerId, model)

  override fun setOutputDir(settings: AgentImageToolSettings, path: String) =
      settings.setVideoOutputDir(path)

  override fun clear(settings: AgentImageToolSettings) = settings.clearVideo()

  override fun strings() =
      MediaGenStrings(
          summaryOff = R.string.ai_agent_video_gen_summary,
          pickProvider = R.string.ai_agent_video_gen_pick_provider,
          pickModel = R.string.ai_agent_video_gen_pick_model,
          noProviders = R.string.ai_agent_video_gen_no_providers,
          noModels = R.string.ai_agent_video_gen_no_models,
          clear = R.string.ai_agent_video_gen_clear,
          clearConfirm = R.string.ai_agent_video_gen_clear_confirm,
          outputDirRow = R.string.ai_agent_video_gen_output_dir_row,
          outputDirDefault = R.string.ai_agent_video_gen_output_dir_default,
      )
}

@Parcelize
private class PermissionModePreference(
    override val key: String = "permission_mode",
    override val title: Int = R.string.ai_agent_permission_title,
    override val summary: Int? = null,
) : BasePreference() {

  private val labels =
      arrayOf(
          "auto|自动放行（不询问）",
          "confirm|危险工具需确认",
          "readonly|只读（禁止写入与命令）",
      )

  override fun onCreatePreference(context: Context): Preference {
    val current = agentPrefs(context).getString("permission_mode", "confirm")
    return androidx.preference.Preference(context).apply {
      key = "permission_mode"
      title = context.getString(R.string.ai_agent_permission_title)
      summary = labels.firstOrNull { it.substringBefore('|') == current }?.substringAfter('|')
          ?: "危险工具需确认"
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val values = labels.map { it.substringBefore('|') }.toTypedArray()
    val shown = labels.map { it.substringAfter('|') }.toTypedArray()
    val current = agentPrefs(context).getString("permission_mode", "confirm")
    val checked = values.indexOf(current).coerceAtLeast(0)

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_permission_title)
        .setSingleChoiceItems(shown, checked) { dialog, which ->
          agentPrefs(context).edit().putString("permission_mode", values[which]).apply()
          preference.summary = shown[which]
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }
}

/**
 * 对话模式选择。
 *
 * <p>模式决定提示词里给出多少行动授权：对话（不调用工具）、计划（只读调查 + 出方案）、
 * 执行（默认，可读写）、受控执行（危险操作先确认）。用户对「AI 能做什么」的期待在不同
 * 场景差别很大，一个「是否允许写文件」的开关表达不了。
 */
@Parcelize
private class ChatModePreference(
    override val key: String = "chat_mode",
    override val title: Int = R.string.ai_agent_chat_mode_title,
    override val summary: Int? = null,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference {
    val current = com.tom.rv2ide.artificial.agent.PrefsChatModeStore(context).get()
    return androidx.preference.Preference(context).apply {
      key = "chat_mode"
      title = context.getString(R.string.ai_agent_chat_mode_title)
      summary = "${current.label} — ${current.description}"
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val store = com.tom.rv2ide.artificial.agent.PrefsChatModeStore(context)
    val modes = com.tom.rv2ide.ai.agent.prompt.ChatMode.all()
    val shown = modes.map { "${it.label} — ${it.description}" }.toTypedArray()
    val checked = modes.indexOf(store.get()).coerceAtLeast(0)

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_chat_mode_title)
        .setSingleChoiceItems(shown, checked) { dialog, which ->
          val selected = modes[which]
          store.set(selected)
          preference.summary = "${selected.label} — ${selected.description}"
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }
}

@Parcelize
private class WorkStylePreference(
    override val key: String = "work_style",
    override val title: Int = com.tom.rv2ide.R.string.acs_work_style,
    override val summary: Int? = null,
) : BasePreference() {
  override fun onCreatePreference(context: Context): Preference = Preference(context).apply {
    key = "work_style"
    title = context.getString(com.tom.rv2ide.R.string.acs_work_style)
    val current = com.tom.rv2ide.artificial.agent.PrefsChatModeStore(context).getWorkStyle()
    summary = context.resources.getStringArray(com.tom.rv2ide.R.array.acs_style_labels)[current.ordinal]
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val store = com.tom.rv2ide.artificial.agent.PrefsChatModeStore(context)
    val styles = com.tom.rv2ide.ai.agent.prompt.WorkStyle.values()
    val labels = context.resources.getStringArray(com.tom.rv2ide.R.array.acs_style_labels)
    val descriptions = context.resources.getStringArray(com.tom.rv2ide.R.array.acs_style_descriptions)
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(com.tom.rv2ide.R.string.acs_work_style)
        .setSingleChoiceItems(labels.indices.map { "${labels[it]} — ${descriptions[it]}" }.toTypedArray(),
            store.getWorkStyle().ordinal) { dialog, which ->
          store.setWorkStyle(styles[which])
          preference.summary = labels[which]
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }
}

/**
 * 系统提示词模板编辑。
 *
 * <p><b>为什么需要这个入口</b>：提示词直接决定模型的行为风格。此前它硬编码在
 * {@code AgentPromptBuilder} 里，改一个措辞要重新编译整个应用。现在文本是数据，
 * 用户可在这里改并立刻生效。
 *
 * <p>编辑界面同时给出**可用占位符清单**：写错占位符名不会报错，只会静默变成空串，
 * 表现为「模型行为莫名其妙」——这是最难排查的一类问题，因此必须在编辑处就可见。
 *
 * <p><b>summary 的时序</b>：必须在 [onCreateView]（`super` 之后）里写，不能在
 * [onCreatePreference] 里写——基类 {@code BasePreference.onCreateView} 拿到返回值**之后**
 * 才用静态 {@code summary} 资源覆盖（`this.summary?.let { pref.summary = ... }`）。
 * 此前在 onCreatePreference 里算好的「已自定义 N 个」会被无条件盖成静态文案，
 * 于是无论改了多少模板，条目都显示「Using default templates」——看起来就像保存没生效。
 * 与 [CodeGraphPreference]、[AssistantOverlayPreference] 同一个坑。
 */
@Parcelize
private class PromptTemplatePreference(
    override val key: String = "prompt_template",
    override val title: Int = R.string.ai_agent_prompt_template_title,
    override val summary: Int? = R.string.ai_agent_prompt_template_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply { key = "prompt_template" }

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // super 之后：静态 summary 已写完，这里写动态值才不会被盖掉。
    pref.summary = describe(context)
    return pref
  }

  private fun store(context: Context) =
      com.tom.rv2ide.artificial.agent.PrefsPromptTemplateStore(context)

  /** 方案显示名：默认方案取资源文案，命名方案取用户输入（缺失时退回 ID）。 */
  private fun profileLabel(
      context: Context,
      store: com.tom.rv2ide.artificial.agent.PrefsPromptTemplateStore,
      profileId: String,
  ): String =
      if (profileId.isEmpty()) context.getString(R.string.ai_agent_prompt_profile_default)
      else store.profileName(profileId)?.takeIf { it.isNotBlank() } ?: profileId

  /** 当前方案 + 已自定义数量 → 一行摘要。 */
  private fun describe(context: Context): String {
    val templateStore = store(context)
    val active = profileLabel(context, templateStore, templateStore.activeProfileId())
    val customized = templateStore.readAll().size
    return if (customized == 0)
        context.getString(R.string.ai_agent_prompt_profile_summary_default, active)
    else context.getString(R.string.ai_agent_prompt_profile_summary, active, customized)
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    showDialog(preference.context, preference)
    return true
  }

  /**
   * 单弹窗（两页）：列表页切换/管理方案，点击模板进入编辑页。
   *
   * <p>不再用「系统列表 → 系统列表 → 系统表单」三层 AlertDialog：层级深、按钮堆叠、
   * 模板只显示原始 ID。这里用同一张卡片承载方案 Chip、状态与行内编辑，切换方案时
   * 列表即时刷新，下一条消息生效。
   */
  private fun showDialog(context: Context, preference: Preference) {
    val templateStore = store(context)
    val binding =
        com.tom.rv2ide.databinding.DialogPromptTemplatesBinding.inflate(
            android.view.LayoutInflater.from(context))

    var editingTemplate: String? = null
    var baselineText = ""

    fun updateEditorHints(text: String) {
      val unknown = com.tom.rv2ide.ai.agent.prompt.PromptRenderer.unknownPlaceholders(text)
      binding.promptEditUnknown.isVisible = unknown.isNotEmpty()
      if (unknown.isNotEmpty()) {
        binding.promptEditUnknown.text =
            context.getString(R.string.ai_agent_prompt_template_unknown) +
                " " +
                unknown.joinToString("  ") { "{{$it}}" }
      }
      binding.promptEditPlaceholders.text =
          context.getString(R.string.ai_agent_prompt_template_placeholders_hint) +
              "\n" +
              com.tom.rv2ide.ai.agent.prompt.PromptPlaceholders.all()
                  .joinToString("  ") { "{{$it}}" }
    }

    lateinit var openEditor: (String) -> Unit
    lateinit var showList: () -> Unit

    fun renderTemplates() {
      binding.promptTemplateList.removeAllViews()
      val customized = templateStore.readAll().keys
      val inflater = android.view.LayoutInflater.from(context)
      editableTemplateIds().forEachIndexed { index, id ->
        val row =
            inflater.inflate(R.layout.item_prompt_template_row, binding.promptTemplateList, false)
        row.findViewById<View>(R.id.prompt_row_divider).isVisible = index > 0
        row.findViewById<android.widget.TextView>(R.id.prompt_row_name).text =
            templateLabel(context, id)
        row.findViewById<android.widget.TextView>(R.id.prompt_row_id).text = id
        val status = row.findViewById<android.widget.TextView>(R.id.prompt_row_status)
        val custom = customized.contains(id)
        status.text =
            context.getString(
                if (custom) R.string.ai_agent_prompt_status_custom
                else R.string.ai_agent_prompt_status_default)
        status.setTextColor(
            com.google.android.material.color.MaterialColors.getColor(
                status,
                if (custom) R.attr.colorPrimary
                else com.google.android.material.R.attr.colorOnSurfaceVariant))
        row.findViewById<View>(R.id.prompt_row_root).setOnClickListener { openEditor(id) }
        binding.promptTemplateList.addView(row)
      }
    }

    fun renderProfiles() {
      binding.promptProfiles.removeAllViews()
      val activeId = templateStore.activeProfileId()
      val ids =
          mutableListOf(
              com.tom.rv2ide.artificial.agent.PrefsPromptTemplateStore.DEFAULT_PROFILE_ID)
      ids += templateStore.profileIds()
      val inflater = android.view.LayoutInflater.from(context)
      ids.forEach { id ->
        val chip =
            inflater.inflate(R.layout.item_prompt_profile_chip, binding.promptProfiles, false)
                as com.google.android.material.chip.Chip
        chip.text = profileLabel(context, templateStore, id)
        chip.tag = id
        chip.isChecked = id == activeId
        chip.setOnClickListener {
          if (id == templateStore.activeProfileId()) {
            return@setOnClickListener
          }
          templateStore.setActiveProfile(id)
          preference.summary = describe(context)
          renderProfiles()
          renderTemplates()
        }
        binding.promptProfiles.addView(chip)
      }
      binding.promptProfileManage.isVisible = true
    }

    showList = {
      editingTemplate = null
      binding.promptListPage.isVisible = true
      binding.promptEditPage.isVisible = false
      binding.promptEditHeader.isVisible = false
      binding.promptListFooter.isVisible = true
      renderProfiles()
      renderTemplates()
      binding.promptScroll.scrollTo(0, 0)
    }

    openEditor = { id ->
      editingTemplate = id
      // 预填**原始**内容：有自定义用自定义原文（保留 {{DEFAULT}} 引用不被展开），
      // 无自定义才用默认文本。
      baselineText =
          templateStore.read(id)?.takeIf { it.isNotBlank() }
              ?: com.tom.rv2ide.ai.agent.prompt.PromptTemplates.defaultFor(id)
      binding.promptEditTitle.text = templateLabel(context, id)
      binding.promptEditSubtitle.text =
          id + " · " + profileLabel(context, templateStore, templateStore.activeProfileId())
      binding.promptEditField.setText(baselineText)
      // 从开头展示：默认模板是整段系统提示词，滚到末尾会让用户以为内容只有后半段。
      binding.promptEditField.setSelection(0)
      updateEditorHints(baselineText)
      binding.promptListPage.isVisible = false
      binding.promptEditPage.isVisible = true
      binding.promptEditHeader.isVisible = true
      binding.promptListFooter.isVisible = false
      binding.promptScroll.scrollTo(0, 0)
    }

    val dialog =
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setView(binding.root)
            .create()
    // 滚动区只包内容，底部操作栏固定；按可用高度（含键盘弹出）限高。
    com.tom.rv2ide.preferences.clampDialogScrollHeight(
        dialog, binding.promptScroll, context, 0.62f) {
          var reserved = 0
          if (binding.promptEditHeader.isVisible) reserved += binding.promptEditHeader.height
          if (binding.promptListFooter.isVisible) reserved += binding.promptListFooter.height
          reserved
        }

    binding.promptDone.setOnClickListener { dialog.dismiss() }
    binding.promptNew.setOnClickListener {
      createProfile(context) {
        preference.summary = describe(context)
        showList()
      }
    }
    binding.promptProfileManage.setOnClickListener {
      val activeId = templateStore.activeProfileId()
      val named = activeId.isNotEmpty()
      android.widget.PopupMenu(context, binding.promptProfileManage).apply {
        var order = 0
        if (named) {
          menu.add(0, 1, order++, context.getString(R.string.ai_agent_prompt_profile_rename))
          menu.add(0, 2, order++, context.getString(R.string.ai_agent_prompt_profile_delete))
        }
        menu.add(0, 3, order, context.getString(R.string.ai_agent_prompt_template_reset_all))
        setOnMenuItemClickListener {
          when (it.itemId) {
            1 ->
                renameProfile(context, activeId) {
                  preference.summary = describe(context)
                  showList()
                }
            2 ->
                confirmDelete(context, activeId) {
                  preference.summary = describe(context)
                  showList()
                }
            3 ->
                confirmResetAll(context) {
                  preference.summary = describe(context)
                  showList()
                }
          }
          true
        }
        show()
      }
    }
    binding.promptEditBack.setOnClickListener {
      val current = binding.promptEditField.text?.toString().orEmpty()
      if (current != baselineText) {
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_agent_prompt_discard_title)
            .setMessage(R.string.ai_agent_prompt_discard_message)
            .setPositiveButton(R.string.ai_agent_prompt_discard_confirm) { _, _ -> showList() }
            .setNegativeButton(R.string.ai_agent_prompt_keep_editing, null)
            .show()
      } else {
        showList()
      }
    }
    binding.promptSave.setOnClickListener {
      val id = editingTemplate ?: return@setOnClickListener
      val text = binding.promptEditField.text?.toString().orEmpty()
      templateStore.write(id, text)
      baselineText = text
      preference.summary = describe(context)
      showList()
    }
    binding.promptReset.setOnClickListener {
      val id = editingTemplate ?: return@setOnClickListener
      templateStore.reset(id)
      baselineText = com.tom.rv2ide.ai.agent.prompt.PromptTemplates.defaultFor(id)
      binding.promptEditField.setText(baselineText)
      updateEditorHints(baselineText)
      preference.summary = describe(context)
    }
    // 编辑页按系统返回键回列表页，而不是直接关掉整个弹窗。
    dialog.setOnKeyListener { _, keyCode, event ->
      if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
          event.action == android.view.KeyEvent.ACTION_UP &&
          binding.promptEditPage.isVisible) {
        binding.promptEditBack.performClick()
        true
      } else {
        false
      }
    }

    showList()
    dialog.show()
  }

  /** 新建方案：输入名字，以当前方案为副本。 */
  private fun createProfile(context: Context, onCreated: () -> Unit) {
    val templateStore = store(context)
    val suggested =
        context.getString(
            R.string.ai_agent_prompt_profile_default_name, templateStore.profileIds().size + 1)
    val field =
        dialogEditTextField(
            context = context,
            labelText = context.getString(R.string.ai_agent_prompt_profile_name),
            initialText = suggested,
            helperText = context.getString(R.string.ai_agent_prompt_profile_new_hint),
        )

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_prompt_profile_new_title)
        .setView(dialogFieldColumn(context, field))
        .setPositiveButton(R.string.ai_agent_prompt_template_save) { _, _ ->
          val name = field.editText?.text?.toString()?.trim().orEmpty().ifEmpty { suggested }
          templateStore.createProfile(name)
          onCreated()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun renameProfile(context: Context, profileId: String, onRenamed: () -> Unit) {
    val templateStore = store(context)
    val field =
        dialogEditTextField(
            context = context,
            labelText = context.getString(R.string.ai_agent_prompt_profile_name),
            initialText = templateStore.profileName(profileId).orEmpty(),
        )

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_prompt_profile_rename_title)
        .setView(dialogFieldColumn(context, field))
        .setPositiveButton(R.string.ai_agent_prompt_template_save) { _, _ ->
          val name = field.editText?.text?.toString()?.trim().orEmpty()
          if (name.isNotEmpty()) {
            templateStore.renameProfile(profileId, name)
            onRenamed()
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun confirmDelete(context: Context, profileId: String, onDeleted: () -> Unit) {
    val templateStore = store(context)
    val name = profileLabel(context, templateStore, profileId)

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_prompt_profile_delete_title)
        .setMessage(context.getString(R.string.ai_agent_prompt_profile_delete_message, name))
        .setPositiveButton(R.string.ai_agent_prompt_profile_delete) { _, _ ->
          templateStore.deleteProfile(profileId)
          onDeleted()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 清空当前方案的全部自定义，回到「全部为默认内容」。 */
  private fun confirmResetAll(context: Context, onReset: () -> Unit) {
    val templateStore = store(context)
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_prompt_template_reset_all)
        .setMessage(R.string.ai_agent_prompt_reset_all_message)
        .setPositiveButton(R.string.ai_agent_prompt_template_reset_all) { _, _ ->
          editableTemplateIds().forEach { templateStore.reset(it) }
          onReset()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 弹窗里展示的模板段：顺序与 AgentPromptBuilder 的拼接顺序一致。 */
  private fun editableTemplateIds(): List<String> =
      listOf(
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.SYSTEM_PROMPT,
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.WORKSPACE_CONTEXT,
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.TOOLS_CONTEXT,
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.TOOL_CALL_FORMAT,
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.TODO_SECTION,
          // 与 AgentPromptBuilder 的拼接顺序一致：TODO_SECTION 之后、NOTES 之前。
          // 此前漏了这一项，guidance 模板在设置里看不到、改不了，但它确实会进提示词。
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.GUIDANCE_SECTION,
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.NOTES,
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
              com.tom.rv2ide.ai.agent.prompt.ChatMode.CHAT),
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
              com.tom.rv2ide.ai.agent.prompt.ChatMode.PLAN),
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
              com.tom.rv2ide.ai.agent.prompt.ChatMode.AGENT),
          com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
              com.tom.rv2ide.ai.agent.prompt.ChatMode.CONTROL),
      )

  /** 模板的人类可读名；未知 ID 原样返回。 */
  private fun templateLabel(context: Context, templateId: String): String =
      when (templateId) {
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.SYSTEM_PROMPT ->
            context.getString(R.string.ai_agent_prompt_label_system)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.WORKSPACE_CONTEXT ->
            context.getString(R.string.ai_agent_prompt_label_workspace)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.TOOLS_CONTEXT ->
            context.getString(R.string.ai_agent_prompt_label_tools)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.TOOL_CALL_FORMAT ->
            context.getString(R.string.ai_agent_prompt_label_tool_format)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.TODO_SECTION ->
            context.getString(R.string.ai_agent_prompt_label_todo)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.GUIDANCE_SECTION ->
            context.getString(R.string.ai_agent_prompt_label_guidance)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.NOTES ->
            context.getString(R.string.ai_agent_prompt_label_notes)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
            com.tom.rv2ide.ai.agent.prompt.ChatMode.CHAT) ->
            context.getString(R.string.ai_agent_prompt_label_mode_chat)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
            com.tom.rv2ide.ai.agent.prompt.ChatMode.PLAN) ->
            context.getString(R.string.ai_agent_prompt_label_mode_plan)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
            com.tom.rv2ide.ai.agent.prompt.ChatMode.AGENT) ->
            context.getString(R.string.ai_agent_prompt_label_mode_agent)
        com.tom.rv2ide.ai.agent.prompt.PromptTemplates.chatModeTemplateId(
            com.tom.rv2ide.ai.agent.prompt.ChatMode.CONTROL) ->
            context.getString(R.string.ai_agent_prompt_label_mode_control)
        else -> templateId
      }
}

/**
 * Agent 管理：**内置 agent（可编辑/启停/恢复默认）** + **自定义 agent（可增删改）**。
 *
 * <p><b>从「自定义 Agent」扩展为「Agent」</b>：此前这里只列自定义 agent，内置预设
 * （代码审查、探索、缺陷定位、测试编写、文档撰写）只存在于运行时，用户在设置里看不到、
 * 也改不了。内置预设的职责与提示词是固定的，而不同项目对「审查时该看什么」的要求差别很大，
 * 因此内置角色也必须可覆盖、可一键恢复默认。
 *
 * <p><b>两类 agent 的存储不同</b>：内置 agent 的默认值随应用提供，用户改动只存**与默认不同
 * 的覆盖项**（{@link com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore}），
 * 「恢复默认」= 删掉覆盖项；自定义 agent 由用户从零定义，整份存在
 * {@link com.tom.rv2ide.ai.agent.command.CustomAgentStore} 里。两类都落在
 * {@code filesDir/ai/} 下，与运行时（{@code AgentOrchestrator}）读取的是同一份文件——
 * 否则设置里改了、助手用的还是旧值。
 *
 * <p><b>为什么先弹动作菜单再进编辑</b>：Android AlertDialog 只有三个按钮槽位，而一个
 * agent 需要「编辑 / 启停 / 恢复默认或删除」三类动作。用一层动作菜单（与
 * {@link McpServersPreference} 同一形态）承载，比把动作硬塞进按钮更清楚。
 *
 * <p><b>summary 的时序</b>：同 [PromptTemplatePreference]——动态摘要必须在
 * [onCreateView]（super 之后）写，否则被基类的静态 summary 覆盖。
 */
@Parcelize
private class AgentsPreference(
    override val key: String = "agents",
    override val title: Int = R.string.ai_agent_agents_title,
    override val summary: Int? = R.string.ai_agent_agents_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply { key = "agents" }

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // super 之后：静态 summary 已写完，动态值才不会被盖掉。
    pref.summary = describe(context)
    return pref
  }

  /** 内置/自定义可用数量 → 一行摘要。 */
  private fun describe(context: Context): String {
    val builtin = builtinStore(context).all().count { it.isUsable() }
    val custom = customStore(context).all().count { it.isUsable() }
    return context.getString(R.string.ai_agent_agents_count, builtin, custom)
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    showList(preference.context, preference)
    return true
  }

  // ---- stores（路径必须与 AgentOrchestrator 一致） ----

  private fun builtinStore(context: Context) =
      com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore(
          java.io.File(java.io.File(context.filesDir, "ai"), "builtin_agents.json"))

  private fun customStore(context: Context) =
      com.tom.rv2ide.ai.agent.command.CustomAgentStore(
          java.io.File(java.io.File(context.filesDir, "ai"), "custom_agents.json"))

  // ---- 列表 ----

  private fun showList(
      context: Context,
      preference: Preference,
  ) {
    val builtin = builtinStore(context)
    val custom = customStore(context)
    val builtinAgents = builtin.all()
    val customAgents = custom.all()

    val labels = mutableListOf<String>()
    for (agent in builtinAgents) {
      val state = if (agent.isUsable()) "✓" else "✗"
      val mark =
          if (builtin.isCustomized(agent.id))
              " · " + context.getString(R.string.ai_agent_agents_customized)
          else ""
      labels.add("[${context.getString(R.string.ai_agent_agents_builtin)}] $state ${agent.name}$mark")
    }
    for (agent in customAgents) {
      val state = if (agent.isUsable()) "✓" else "✗"
      labels.add("[${context.getString(R.string.ai_agent_agents_custom)}] $state ${agent.name}")
    }
    labels.add(context.getString(R.string.ai_agent_agents_add))

    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_agents_title)
        .setItems(labels.toTypedArray()) { _, which ->
          when {
            which < builtinAgents.size ->
                showBuiltinActions(context, builtin, builtinAgents[which], preference)
            which < builtinAgents.size + customAgents.size ->
                showCustomActions(
                    context, custom, customAgents[which - builtinAgents.size], preference)
            else -> editCustom(context, custom, null, preference)
          }
        }
        .setNeutralButton(R.string.ai_agent_agents_reset_all) { _, _ ->
          builtin.clear()
          preference.summary = describe(context)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  // ---- 内置 agent：动作 + 编辑 ----

  private fun showBuiltinActions(
      context: Context,
      store: com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore,
      agent: com.tom.rv2ide.ai.agent.builtin.BuiltinAgent,
      preference: Preference,
  ) {
    val actions =
        arrayOf(
            context.getString(R.string.ai_agent_agents_edit),
            context.getString(
                if (agent.isEnabled) R.string.ai_agent_custom_agents_disable
                else R.string.ai_agent_custom_agents_enable),
            context.getString(R.string.ai_agent_agents_reset),
        )
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(agent.name)
        .setItems(actions) { _, which ->
          when (which) {
            0 -> editBuiltin(context, store, agent, preference)
            1 -> {
              store.save(agent.withEnabled(!agent.isEnabled))
              preference.summary = describe(context)
            }
            else -> {
              store.reset(agent.id)
              preference.summary = describe(context)
            }
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 编辑内置 agent：可改说明、提示词与工具白名单；id/名字固定（是工具的稳定标识）。 */
  private fun editBuiltin(
      context: Context,
      store: com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore,
      existing: com.tom.rv2ide.ai.agent.builtin.BuiltinAgent,
      preference: Preference,
  ) {
    val descriptionField =
        dialogEditTextField(
            context,
            context.getString(R.string.ai_agent_custom_agents_description_hint),
            existing.description,
        )
    val promptField =
        dialogMultilineField(
            context,
            context.getString(R.string.ai_agent_custom_agents_prompt_hint),
            existing.prompt,
            monospace = false,
            minLines = 8,
        )

    // 工具白名单：这是硬边界（不在白名单里的工具根本不会注册给子 agent），不是建议，
    // 因此必须可编辑——例如把「审查员」从只读改成可写以允许它顺手修一处笔误。
    val allTools =
        (com.tom.rv2ide.ai.agent.builtin.BuiltinAgents.readOnlyTools() +
                com.tom.rv2ide.ai.agent.builtin.BuiltinAgents.writeTools())
            .distinct()
    val checks = LinkedHashMap<String, android.widget.CheckBox>()
    val toolsGroup =
        android.widget.LinearLayout(context).apply {
          orientation = android.widget.LinearLayout.VERTICAL
          addView(
              android.widget.TextView(context).apply {
                text = context.getString(R.string.ai_agent_agents_tools_label)
              })
        }
    for (tool in allTools) {
      val box = android.widget.CheckBox(context).apply {
        text = tool
        isChecked = existing.tools.contains(tool)
      }
      checks[tool] = box
      toolsGroup.addView(box)
    }

    val scroll = dialogFieldColumn(context, descriptionField, promptField, toolsGroup)
    val dialog =
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(existing.name)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
              val updated =
                  com.tom.rv2ide.ai.agent.builtin.BuiltinAgent(
                      existing.id,
                      existing.name,
                      descriptionField.editText?.text?.toString().orEmpty(),
                      promptField.editText?.text?.toString().orEmpty(),
                      checks.filter { it.value.isChecked }.keys.toList(),
                      existing.isEnabled,
                  )
              val error = store.save(updated)
              if (error.isNotEmpty()) {
                Toast.makeText(context, error, Toast.LENGTH_LONG).show()
              }
              preference.summary = describe(context)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    com.tom.rv2ide.preferences.clampDialogScrollHeight(dialog, scroll, context)
    dialog.show()
  }

  // ---- 自定义 agent：动作 + 编辑 ----

  private fun showCustomActions(
      context: Context,
      store: com.tom.rv2ide.ai.agent.command.CustomAgentStore,
      agent: com.tom.rv2ide.ai.agent.command.CustomAgent,
      preference: Preference,
  ) {
    val actions =
        arrayOf(
            context.getString(R.string.ai_agent_agents_edit),
            context.getString(
                if (agent.isEnabled) R.string.ai_agent_custom_agents_disable
                else R.string.ai_agent_custom_agents_enable),
            context.getString(R.string.ai_agent_agents_remove),
        )
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(agent.name)
        .setItems(actions) { _, which ->
          when (which) {
            0 -> editCustom(context, store, agent, preference)
            1 -> {
              store.save(agent.withEnabled(!agent.isEnabled))
              preference.summary = describe(context)
            }
            else -> {
              store.remove(agent.name)
              preference.summary = describe(context)
            }
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 编辑一个自定义 agent；existing 为 null 表示新建。 */
  private fun editCustom(
      context: Context,
      store: com.tom.rv2ide.ai.agent.command.CustomAgentStore,
      existing: com.tom.rv2ide.ai.agent.command.CustomAgent?,
      preference: Preference,
  ) {
    val nameField =
        dialogEditTextField(
            context,
            context.getString(R.string.ai_agent_custom_agents_name_hint),
            existing?.name.orEmpty(),
        )
    // 名字是工具的标识，改名等于换一个工具。
    nameField.editText?.isEnabled = existing == null
    val descriptionField =
        dialogEditTextField(
            context,
            context.getString(R.string.ai_agent_custom_agents_description_hint),
            existing?.description.orEmpty(),
        )
    val promptField =
        dialogMultilineField(
            context,
            context.getString(R.string.ai_agent_custom_agents_prompt_hint),
            existing?.prompt.orEmpty(),
            monospace = false,
            minLines = 6,
        )

    val scroll =
        dialogFieldColumn(
            context,
            nameField,
            descriptionField,
            promptField,
            android.widget.TextView(context).apply {
              setText(R.string.ai_agent_custom_agents_hint)
              setTextColor(
                  com.google.android.material.color.MaterialColors.getColor(
                      this, com.google.android.material.R.attr.colorOnSurfaceVariant))
            },
        )
    val dialog =
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(
                if (existing == null) R.string.ai_agent_agents_add
                else R.string.ai_agent_agents_edit)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
              val agent =
                  com.tom.rv2ide.ai.agent.command.CustomAgent(
                      nameField.editText?.text?.toString().orEmpty(),
                      descriptionField.editText?.text?.toString().orEmpty(),
                      promptField.editText?.text?.toString().orEmpty(),
                      existing?.isEnabled ?: true,
                  )
              val error = store.save(agent)
              if (error.isNotEmpty()) {
                Toast.makeText(context, error, Toast.LENGTH_LONG).show()
              }
              preference.summary = describe(context)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    com.tom.rv2ide.preferences.clampDialogScrollHeight(dialog, scroll, context)
    dialog.show()
  }
}

/**
 * skill：查看已加载的 skill 与所在目录。
 *
 * <p><b>为什么需要查看入口</b>：skill 是用户自己放进目录的文档，而「放进去了但没生效」
 * 是最常见的困惑——文件名不对、frontmatter 格式错、正文为空都会导致它被静默跳过。
 * 这里展示实际加载到的名字与目录路径，让用户能自行定位问题。
 */
@Parcelize
private class SkillsPreference(
    override val key: String = "skills",
    override val title: Int = R.string.ai_agent_skills_title,
    override val summary: Int? = R.string.ai_agent_skills_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference {
    val count = skillRegistry(context).size()
    return androidx.preference.Preference(context).apply {
      key = "skills"
      title = context.getString(R.string.ai_agent_skills_title)
      summary =
          if (count == 0) context.getString(R.string.ai_agent_skills_none)
          else context.getString(R.string.ai_agent_skills_count, count)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val registry = skillRegistry(context)
    val skills = registry.all()

    if (skills.isEmpty()) {
      // 无技能：给格式说明引导，避免空清单弹窗。
      com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
          .setTitle(R.string.ai_agent_skills_title)
          .setMessage(
              context.getString(R.string.ai_agent_skills_dir)
                  + "\n"
                  + skillsDir(context).absolutePath
                  + "\n\n"
                  + context.getString(R.string.ai_agent_skills_none)
                  + "\n\n"
                  + context.getString(R.string.ai_agent_skills_format))
          .setPositiveButton(R.string.ai_agent_market_title) { _, _ ->
            showMarket(context, preference)
          }
          .setNeutralButton(R.string.ai_agent_skills_import) { _, _ ->
            importSkill(context, preference)
          }
          .setNegativeButton(android.R.string.ok, null)
          .show()
      return true
    }

    // 有技能：清单为可点列表——市场装的点选即卸载（确认后），手装的提示来源目录。
    fun skillDir(skill: com.tom.rv2ide.ai.tool.skill.Skill): File? {
      // 平铺 .md 的 source 是文件本身；SKILL.md 的 source 也在文件上，取 parent 即目录。
      val file = File(skill.getSource())
      return if (file.name.equals("SKILL.md", ignoreCase = true)) file.parentFile else file.parentFile
    }
    val labels =
        skills.map { skill ->
          val fromMarket = skillDir(skill)?.let {
            com.tom.rv2ide.ai.tool.skill.SkillMarketClient.isMarketInstalled(it)
          } == true
          (if (fromMarket) "⬇ " else "") + skill.toPromptLine()
        }
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_skills_title)
        .setItems(labels.toTypedArray()) { _, which ->
          val skill = skills[which]
          val dir = skillDir(skill)
          if (dir != null &&
              com.tom.rv2ide.ai.tool.skill.SkillMarketClient.isMarketInstalled(dir)) {
            confirmUninstall(context, preference, skill.getName(), dir)
          } else {
            Toast.makeText(
                    context,
                    context.getString(R.string.ai_agent_skills_manual_hint, skill.getName()),
                    Toast.LENGTH_SHORT,
                )
                .show()
          }
        }
        .setPositiveButton(R.string.ai_agent_market_title) { _, _ ->
          showMarket(context, preference)
        }
        .setNeutralButton(R.string.ai_agent_skills_import) { _, _ ->
          importSkill(context, preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }

  /** 卸载确认：市场安装的技能可一键移除。 */
  private fun confirmUninstall(
      context: Context,
      preference: Preference,
      name: String,
      dir: File,
  ) {
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(name)
        .setMessage(R.string.ai_agent_market_uninstall_confirm)
        .setPositiveButton(R.string.ai_agent_market_uninstall) { _, _ ->
          val ok =
              com.tom.rv2ide.ai.tool.skill.SkillMarketClient.uninstall(dir)
          if (ok) {
            preference.summary = summaryAfterImport(context)
            Toast.makeText(
                    context,
                    context.getString(R.string.ai_agent_market_uninstalled, name),
                    Toast.LENGTH_SHORT,
                )
                .show()
          } else {
            Toast.makeText(context, R.string.ai_agent_skills_import_failed, Toast.LENGTH_SHORT)
                .show()
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /**
   * 技能市场：拉在线列表 → 选条目 → 后台安装 → 刷新清单。
   *
   * <p>网络在 IO 线程；列表为空时给出两种可能（无网/上游挂）的提示。
   */
  private fun showMarket(context: Context, preference: Preference) {
    Toast.makeText(context, R.string.ai_agent_market_loading, Toast.LENGTH_SHORT).show()
    CoroutineScope(Dispatchers.IO).launch {
      val client = com.tom.rv2ide.ai.tool.skill.SkillMarketClient()
      val result = client.listDetailed(30)
      withContext(Dispatchers.Main) {
        if (result.skills.isEmpty()) {
          // 全部上游失败（多为网络）与「市场真的空」文案分开。
          val message =
              if (result.error.isNotEmpty())
                context.getString(R.string.ai_agent_market_unreachable, result.error)
              else context.getString(R.string.ai_agent_market_empty)
          Toast.makeText(context, message, Toast.LENGTH_LONG).show()
          return@withContext
        }
        val labels = result.skills.map { it.toLine() }.toTypedArray()
        com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_agent_market_title)
            .setItems(labels) { dialog, which ->
              dialog.dismiss()
              installFromMarket(context, preference, client, result.skills[which])
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
      }
    }
  }

  /** 安装选中的市场技能（IO 线程执行，结果 Toast）。 */
  private fun installFromMarket(
      context: Context,
      preference: Preference,
      client: com.tom.rv2ide.ai.tool.skill.SkillMarketClient,
      skill: com.tom.rv2ide.ai.tool.skill.SkillMarketClient.MarketSkill,
  ) {
    Toast.makeText(context, R.string.ai_agent_market_installing, Toast.LENGTH_SHORT).show()
    CoroutineScope(Dispatchers.IO).launch {
      val result = client.install(skill, skillsDir(context))
      withContext(Dispatchers.Main) {
        if (result.ok) {
          preference.summary = summaryAfterImport(context)
          Toast.makeText(
                  context,
                  context.getString(R.string.ai_agent_market_installed, skill.name),
                  Toast.LENGTH_LONG,
              )
              .show()
        } else {
          Toast.makeText(context, result.message, Toast.LENGTH_LONG).show()
        }
      }
    }
  }

  /** 导入入口。Preference 拿不到 ActivityResultLauncher（注册时机在 Fragment 创建期），
   *  SAF 回调接不进来，因此走「公共 Download 目录 → 就地拷入」的轻方案。 */
  private fun importSkill(context: Context, preference: Preference) {
    copyFromPublicDir(context, preference)
  }

  /**
   * 从公共下载目录把 .md 文件拷进 skills 目录（文件名作 skill 名）。
   *
   * <p>选型说明：Preference 无法注册 ActivityResultLauncher（注册时机在 Fragment 创建期），
   * SAF 在这里接不进回调；而公共目录 Download 用户用任何文件管理器都能放文件进去，
   * 配合系统「下载」应用即可完成流转——比引导用户翻 filesDir 可行得多。
   */
  private fun copyFromPublicDir(context: Context, preference: Preference) {
    val downloads =
        android.os.Environment.getExternalStoragePublicDirectory(
            android.os.Environment.DIRECTORY_DOWNLOADS)
    val candidates =
        downloads?.listFiles { file ->
              file.isFile && file.name.lowercase(java.util.Locale.ROOT).endsWith(".md")
            }
            ?.sortedByDescending { it.lastModified() }
            .orEmpty()
    if (candidates.isEmpty()) {
      Toast.makeText(context, R.string.ai_agent_skills_import_empty, Toast.LENGTH_LONG).show()
      return
    }
    val names = candidates.map { it.name }.toTypedArray()
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_skills_import)
        .setItems(names) { _, which ->
          val src = candidates[which]
          val target = java.io.File(skillsDir(context), src.nameWithoutExtension + ".md")
          try {
            src.copyTo(target, overwrite = true)
            // 重进弹窗即看到新清单；副标题的计数也一并刷新。
            preference.summary = summaryAfterImport(context)
            Toast.makeText(
                    context,
                    context.getString(R.string.ai_agent_skills_import_ok, target.name),
                    Toast.LENGTH_LONG,
                )
                .show()
          } catch (e: Exception) {
            Toast.makeText(context, R.string.ai_agent_skills_import_failed, Toast.LENGTH_LONG)
                .show()
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 导入后条目副标题（重新计数）。 */
  private fun summaryAfterImport(context: Context): String {
    val count = skillRegistry(context).size()
    return if (count == 0) context.getString(R.string.ai_agent_skills_none)
    else context.getString(R.string.ai_agent_skills_count, count)
  }

  private fun skillsDir(context: Context) =
      java.io.File(java.io.File(context.filesDir, "ai"), "skills")

  private fun skillRegistry(context: Context) =
      com.tom.rv2ide.ai.tool.skill.SkillRegistry.load(skillsDir(context))
}

/**
 * 长期记忆：查看、删除、清空。
 *
 * <p><b>为什么必须有查看与删除入口</b>：记忆会进入后续每一轮的提示词。用户看不到
 * 里面存了什么，就无法理解「AI 为什么知道这件事」，也无法纠正一条记错的内容——
 * 而错误的记忆会持续影响所有后续对话。
 */
@Parcelize
private class MemoriesPreference(
    override val key: String = "memories",
    override val title: Int = R.string.ai_agent_memory_title,
    override val summary: Int? = R.string.ai_agent_memory_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference {
    val count = memoryStore(context).size()
    return androidx.preference.Preference(context).apply {
      key = "memories"
      title = context.getString(R.string.ai_agent_memory_title)
      summary =
          if (count == 0) context.getString(R.string.ai_agent_memory_none)
          else context.getString(R.string.ai_agent_memory_count, count)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    showList(preference.context, preference)
    return true
  }

  private fun memoryStore(context: Context) =
      com.tom.rv2ide.ai.tool.memory.MemoryStore(
          java.io.File(java.io.File(context.filesDir, "ai"), "memories.json"))

  private fun showList(
      context: Context,
      preference: Preference,
  ) {
    val store = memoryStore(context)
    val entries = store.all()
    if (entries.isEmpty()) {
      com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
          .setTitle(R.string.ai_agent_memory_title)
          .setMessage(R.string.ai_agent_memory_none)
          .setPositiveButton(android.R.string.ok, null)
          .show()
      return
    }

    val labels = entries.map { it.toLine() }.toTypedArray()
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_memory_title)
        .setItems(labels) { _, which ->
          // 点选**先确认再删**。此前是点选即删：记忆是列表里唯一一个「点一下就永久
          // 消失」的条目，误触没有任何挽回余地，而确认只多一次点击。
          confirmDelete(context, store, entries[which], preference)
        }
        .setNeutralButton(R.string.ai_agent_memory_clear_all) { _, _ ->
          confirmClearAll(context, store, preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 删除单条记忆前确认，正文点名要删的内容。 */
  private fun confirmDelete(
      context: Context,
      store: com.tom.rv2ide.ai.tool.memory.MemoryStore,
      entry: com.tom.rv2ide.ai.tool.memory.MemoryEntry,
      preference: Preference,
  ) {
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_memory_delete)
        .setMessage(entry.toLine())
        .setPositiveButton(R.string.ai_agent_memory_delete) { _, _ ->
          store.remove(entry.getId())
          preference.summary = refreshSummary(context)
          showList(context, preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 清空全部记忆前确认——这是不可撤销的批量删除。 */
  private fun confirmClearAll(
      context: Context,
      store: com.tom.rv2ide.ai.tool.memory.MemoryStore,
      preference: Preference,
  ) {
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_memory_clear_all)
        .setMessage(R.string.ai_agent_memory_clear_all_confirm)
        .setPositiveButton(R.string.ai_agent_memory_clear_all) { _, _ ->
          store.clear()
          preference.summary = refreshSummary(context)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  private fun refreshSummary(context: Context): String {
    val count = memoryStore(context).size()
    return if (count == 0) context.getString(R.string.ai_agent_memory_none)
    else context.getString(R.string.ai_agent_memory_count, count)
  }
}

/**
 * 项目规则：在项目根目录创建 / 编辑 {@code CLAUDE.md}（或回退 {@code AGENTS.md}）。
 *
 * <p><b>为什么需要这个入口</b>：规则文件由运行时按项目根目录读取并注入系统提示词
 * （见 {@code ProjectRulesLoader}），但「知道有这回事」和「真的去项目根新建一个 Markdown」
 * 之间隔着一步——没有入口时用户只能自己猜文件名与位置，猜错就是静默不生效。这里把
 * 创建动作做成一次点击：选中项目 → 选文件 → 写入模板 → 用户改正文。
 *
 * <p><b>为什么列出「已记录项目」而不是只给当前项目</b>：项目清单来自
 * {@code ProjectManager}，与 CodeGraph 索引入口同源。规则是「跟着仓库走」的配置，
 * 用户常常要为多个项目各写一份；只认当前打开的项目会逼他逐个打开一遍。
 */
@Parcelize
private class ProjectRulesPreference(
    override val key: String = "project_rules",
    override val title: Int = R.string.ai_agent_project_rules_title,
    override val summary: Int? = R.string.ai_agent_project_rules_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply {
        key = "project_rules"
        title = context.getString(R.string.ai_agent_project_rules_title)
      }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    // 读项目清单走 DataStore，须在 IO 线程；弹窗回主线程。
    CoroutineScope(Dispatchers.IO).launch {
      val projects =
          try {
            ProjectManager.getInstance(context).getTrackedProjects()
          } catch (e: Exception) {
            emptyList()
          }
      withContext(Dispatchers.Main) { showProjectPicker(context, preference, projects) }
    }
    return true
  }

  /** 选项目 → 选规则文件 → 动作。 */
  private fun showProjectPicker(
      context: Context,
      preference: Preference,
      projects: List<com.tom.androidcodestudio.project.manager.ProjectInfo>,
  ) {
    if (projects.isEmpty()) {
      MaterialAlertDialogBuilder(context)
          .setTitle(R.string.ai_agent_project_rules_title)
          .setMessage(R.string.ai_agent_project_rules_no_projects)
          .setPositiveButton(android.R.string.ok, null)
          .show()
      return
    }

    val labels = projects.map { describeProject(it) }.toTypedArray()
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_project_rules_choose_project)
        .setItems(labels) { _, which ->
          showFilePicker(context, preference, File(projects[which].projectDir))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 选中项目后，列出两个候选文件及其当前状态。 */
  private fun showFilePicker(
      context: Context,
      preference: Preference,
      projectRoot: File,
  ) {
    val claude = ProjectRulesLoader.claudeMd(projectRoot)
    val agents = ProjectRulesLoader.agentsMd(projectRoot)
    val files = listOf(claude, agents)
    val labels =
        files
            .map { file ->
              val state =
                  when {
                    file.isFile && file.length() > 0 ->
                      context.getString(R.string.ai_agent_project_rules_state_exists)
                    file.isFile -> context.getString(R.string.ai_agent_project_rules_state_empty)
                    else -> context.getString(R.string.ai_agent_project_rules_state_missing)
                  }
              "${file.name} · $state"
            }
            .toTypedArray()

    MaterialAlertDialogBuilder(context)
        .setTitle(projectRoot.name)
        .setItems(labels) { _, which -> editRule(context, preference, files[which]) }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /**
   * 编辑（或创建）一个规则文件。
   *
   * <p>用「多行输入框 + 保存」而不是跳转到编辑器 Activity：规则的编写发生在设置流程里，
   * 跳出去再回来会打断上下文；而规则通常只有几十行，对话框足够。超长时由
   * {@link clampDialogScrollHeight} 限制高度，正文在框内滚动。
   */
  private fun editRule(
      context: Context,
      preference: Preference,
      file: File,
  ) {
    val existing = if (file.isFile) runCatching { file.readText() }.getOrDefault("") else ""

    val field =
        dialogMultilineField(
            context,
            file.name,
            existing.ifEmpty { ProjectRulesLoader.template() },
            monospace = false,
            minLines = 10,
            helperText = file.parentFile?.absolutePath,
        )
    val scroll = dialogFieldColumn(context, field)

    val dialog =
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_agent_project_rules_title)
            .setView(scroll)
            .setPositiveButton(android.R.string.ok) { _, _ ->
              val text = field.editText?.text?.toString().orEmpty()
              try {
                file.writeText(text)
                Toast.makeText(
                        context,
                        context.getString(R.string.ai_agent_project_rules_saved, file.name),
                        Toast.LENGTH_SHORT)
                    .show()
              } catch (e: Exception) {
                Toast.makeText(
                        context,
                        context.getString(
                            R.string.ai_agent_project_rules_save_failed, e.message ?: ""),
                        Toast.LENGTH_LONG)
                    .show()
              }
              preference.summary = describe(context, file.parentFile)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    com.tom.rv2ide.preferences.clampDialogScrollHeight(dialog, scroll, context)
    dialog.show()
  }

  private fun describeProject(
      info: com.tom.androidcodestudio.project.manager.ProjectInfo
  ): String {
    val root = File(info.projectDir)
    val mark =
        when {
          ProjectRulesLoader.claudeMd(root).isFile -> "CLAUDE.md"
          ProjectRulesLoader.agentsMd(root).isFile -> "AGENTS.md"
          else -> ""
        }
    return if (mark.isEmpty()) info.projectName
    else "${info.projectName}（$mark）"
  }

  /**
   * 刷新摘要：项目清单须异步读（DataStore），因此与 [CodeGraphPreference] 同样放在
   * [onCreateView] 之后异步写 summary——基类会用静态 summary 覆盖 onCreatePreference
   * 里的赋值，时序见 CodeGraphPreference 的注释。
   */
  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    CoroutineScope(Dispatchers.IO).launch {
      val root =
          try {
            ProjectManager.getInstance(context).getTrackedProjects().firstOrNull()?.let {
              File(it.projectDir)
            }
          } catch (e: Exception) {
            null
          }
      withContext(Dispatchers.Main) { pref.summary = describe(context, root) }
    }
    return pref
  }

  private fun describe(context: Context, root: File?): String {
    if (root == null) {
      return context.getString(R.string.ai_agent_project_rules_no_project)
    }
    val hasRule =
        ProjectRulesLoader.claudeMd(root).isFile || ProjectRulesLoader.agentsMd(root).isFile
    val state =
        if (hasRule) context.getString(R.string.ai_agent_project_rules_state_exists)
        else context.getString(R.string.ai_agent_project_rules_state_missing)
    return "${root.name} · $state"
  }
}

/**
 * MCP server 配置：添加、查看、删除。
 *
 * <p><b>为什么需要这个入口</b>：MCP 的价值在于「接入任意现成的工具服务而不改本项目
 * 代码」，但如果没有配置界面，用户无从告诉应用去连哪个 server——功能等于不存在。
 *
 * <p>列表里显示每个 server 的地址与启用状态；删除即从配置中移除。启用/禁用通过重新
 * 添加控制（保留地址），避免用户为了临时关掉一个 server 而丢掉它的配置。
 */
@Parcelize
private class McpServersPreference(
    override val key: String = "mcp_servers",
    override val title: Int = R.string.ai_agent_mcp_title,
    override val summary: Int? = R.string.ai_agent_mcp_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference {
    val servers = com.tom.rv2ide.artificial.agent.McpServers(context).all()
    return androidx.preference.Preference(context).apply {
      key = "mcp_servers"
      title = context.getString(R.string.ai_agent_mcp_title)
      summary =
          if (servers.isEmpty()) context.getString(R.string.ai_agent_mcp_none)
          else context.getString(R.string.ai_agent_mcp_count, servers.count { it.enabled }, servers.size)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    // 打开 MCP 管理**页面**（取代「列表弹窗 → 动作弹窗 → 表单弹窗」三层链）。
    com.tom.rv2ide.artificial.agent.manage.AssistantManageActivity.start(
        preference.context,
        com.tom.rv2ide.artificial.agent.manage.AssistantManageActivity.SECTION_MCP)
    return true
  }
}

/**
 * 已持久化的危险工具授权规则：查看与逐条撤销。
 *
 * <p><b>为什么必须有这个入口</b>：用户在弹窗里点「始终允许」时只看到一条命令，
 * 不可能记住自己后来放行了什么。没有撤销入口，规则只会越积越多，最终等同于关掉确认——
 * 而用户对此毫无感知。这里让授权可见、可撤销，才使「始终允许」是一个负责任的选择。
 */
@Parcelize
private class AuthorizedToolsPreference(
    override val key: String = "dangerous_rules",
    override val title: Int = R.string.ai_agent_authorized_title,
    override val summary: Int? = R.string.ai_agent_authorized_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference {
    val rules = persistedRules(context)
    return androidx.preference.Preference(context).apply {
      key = "dangerous_rules"
      title = context.getString(R.string.ai_agent_authorized_title)
      summary =
          if (rules.isEmpty()) context.getString(R.string.ai_agent_authorized_none)
          else context.getString(R.string.ai_agent_authorized_count, rules.size)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val rules = persistedRules(context).toTypedArray()
    if (rules.isEmpty()) {
      com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
          .setTitle(R.string.ai_agent_authorized_title)
          .setMessage(R.string.ai_agent_authorized_none)
          .setPositiveButton(android.R.string.ok, null)
          .show()
      return true
    }

    val shown =
        rules.map { com.tom.rv2ide.ai.tool.ToolPermissionRule.describe(it) }.toTypedArray()
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_authorized_title)
        .setItems(shown) { _, which ->
          // 单条撤销：不提供「全部清空」之外的批量操作，避免误触清掉全部授权后
          // 用户不知道哪些被清掉了。撤销前确认——这是安全边界，误触会让下一次
          // 同命令重新走授权流程（本意可能是保留）。
          confirmRevoke(context, preference, rules[which], shown[which])
        }
        .setNeutralButton(R.string.ai_agent_authorized_clear_all) { _, _ ->
          confirmClearAll(context, preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }

  /** 撤销单条持久授权前确认。 */
  private fun confirmRevoke(
      context: Context,
      preference: Preference,
      rule: String,
      description: String,
  ) {
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_authorized_revoke)
        .setMessage(description)
        .setPositiveButton(R.string.ai_agent_authorized_revoke) { _, _ ->
          com.tom.rv2ide.artificial.agent.AgentToolSettings(context)
              .forgetDangerousToolRule(rule)
          preference.summary = describe(context)
          onPreferenceClick(preference)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 清空全部持久授权前确认——撤销后所有危险命令都要重新确认。 */
  private fun confirmClearAll(context: Context, preference: Preference) {
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_authorized_clear_all)
        .setMessage(R.string.ai_agent_authorized_clear_all_confirm)
        .setPositiveButton(R.string.ai_agent_authorized_clear_all) { _, _ ->
          com.tom.rv2ide.artificial.agent.AgentToolSettings(context).clearDangerousToolRules()
          preference.summary = describe(context)
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  /** 当前持久授权条数 → 摘要（复用于撤销后刷新）。 */
  private fun describe(context: Context): String {
    val count = persistedRules(context).size
    return if (count == 0) context.getString(R.string.ai_agent_authorized_none)
    else context.getString(R.string.ai_agent_authorized_count, count)
  }

  private fun persistedRules(context: Context): List<String> {
    // 排序只为让列表稳定：SharedPreferences 的 StringSet 顺序不保证，
    // 不排序时每次打开设置项的展示顺序都可能不同。
    return com.tom.rv2ide.artificial.agent.AgentToolSettings(context)
        .getDangerousToolRules()
        .sorted()
  }
}

/**
 * 代码补全开关。
 *
 * <p>存在独立的 "ai_preferences" 存储里（键 {@code code_completion_enabled}），
 * 不是主 prefManager——{@code CodeCompletionManager} 与 {@code ChatFragment}
 * 都从这个存储读，改这里才会被它们看到。
 *
 * <p>生效方式是写偏好：`ChatFragment` 注册了该存储的变更监听，会据此挂载/卸载补全。
 * 本类不直接调用 CodeCompletionManager——那需要 Activity 级的作用域与编辑器引用，
 * 而设置页两者都没有。
 */
/**
 * 后台项目构建开关。
 *
 * <p>对应 {@code AgentToolSettings.KEY_BACKGROUND_BUILD}（存在 "ai_agent_tools"）。
 * 开关本身只写偏好：{@code AgentOrchestrator} 每次执行构建类工具时现查，
 * 不需要重启助手。
 */
@Parcelize
private class BackgroundBuildSwitch(
    override val key: String = "background_build_enabled",
    override val title: Int = R.string.ai_agent_background_build_title,
    override val summary: Int? = R.string.ai_agent_background_build_summary,
) : SwitchPreference(
    setValue = { enabled ->
      agentPrefs(com.tom.rv2ide.app.BaseApplication.getBaseInstance())
          .edit()
          .putBoolean(AgentToolSettings.KEY_BACKGROUND_BUILD, enabled)
          .apply()
    },
    getValue = {
      agentPrefs(com.tom.rv2ide.app.BaseApplication.getBaseInstance())
          .getBoolean(AgentToolSettings.KEY_BACKGROUND_BUILD, false)
    },
) {
  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).apply {
      key = "background_build_enabled"
      title = context.getString(R.string.ai_agent_background_build_title)
      summary = context.getString(R.string.ai_agent_background_build_summary)
    }
  }
}

@Parcelize
private class CodeCompletionSwitch(
    override val key: String = "code_completion_enabled",
    override val title: Int = R.string.ai_agent_code_completion,
    override val summary: Int? = R.string.ai_agent_code_completion_summary,
) : SwitchPreference(
    setValue = { enabled ->
      com.tom.rv2ide.app.BaseApplication.getBaseInstance()
          .getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
          .edit()
          .putBoolean("code_completion_enabled", enabled)
          .apply()
    },
    getValue = {
      com.tom.rv2ide.app.BaseApplication.getBaseInstance()
          .getSharedPreferences("ai_preferences", Context.MODE_PRIVATE)
          .getBoolean("code_completion_enabled", true)
    },
) {
  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).apply {
      key = "code_completion_enabled"
      title = context.getString(R.string.ai_agent_code_completion)
      summary = context.getString(R.string.ai_agent_code_completion_summary)
    }
  }
}

/**
 * 模型拒绝时自动换策略重跑。
 *
 * <p>读写 "ai_agent_tools" 的 {@code refusal_recovery_enabled}——与 AgentOrchestrator
 * 的 [refusalRecoveryEnabled] 同一份存储、同一键名；也与独立助手 App 的
 * AssistantPrefs.refusalRecoveryEnabled 同名（分属两个 App 的数据目录，互不影响）。
 * 默认开启；关闭 = 只首跑一次，行为等价于未接入该功能。
 */
@Parcelize
private class RefusalRecoverySwitch(
    override val key: String = "refusal_recovery_enabled",
    override val title: Int = R.string.ai_agent_refusal_recovery_title,
    override val summary: Int? = R.string.ai_agent_refusal_recovery_summary,
) : SwitchPreference(
    setValue = { enabled ->
      agentPrefs(com.tom.rv2ide.app.BaseApplication.getBaseInstance())
          .edit()
          .putBoolean("refusal_recovery_enabled", enabled)
          .apply()
    },
    getValue = {
      agentPrefs(com.tom.rv2ide.app.BaseApplication.getBaseInstance())
          .getBoolean("refusal_recovery_enabled", true)
    },
) {
  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).apply {
      key = "refusal_recovery_enabled"
      title = context.getString(R.string.ai_agent_refusal_recovery_title)
      summary = context.getString(R.string.ai_agent_refusal_recovery_summary)
    }
  }
}

/**
 * 拒绝恢复最大尝试次数（含首跑，1-5，默认 3）。
 *
 * <p>单选对话框（与 ShellBackendPreference 同模式）而非自由数字输入：
 * 五个固定选项天然防越界，无需再校验。AgentOrchestrator 构造 Policy 时读同一键。
 */
@Parcelize
private class RefusalRecoveryAttemptsPreference(
    override val key: String = "refusal_recovery_max_attempts",
    override val title: Int = R.string.ai_agent_refusal_attempts_title,
    override val summary: Int? = null,
) : BasePreference() {

  private val values = arrayOf(1, 2, 3, 4, 5)

  private fun current(context: Context): Int =
      agentPrefs(context).getInt("refusal_recovery_max_attempts", 3).coerceIn(1, 5)

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "refusal_recovery_max_attempts"
      title = context.getString(R.string.ai_agent_refusal_attempts_title)
      summary =
          context.getString(R.string.ai_agent_refusal_attempts_summary, current(context))
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val labels = values.map { it.toString() }.toTypedArray()
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(context.getString(R.string.ai_agent_refusal_attempts_title))
        .setSingleChoiceItems(labels, values.indexOf(current(context))) { dialog, which ->
          agentPrefs(context)
              .edit()
              .putInt("refusal_recovery_max_attempts", values[which])
              .apply()
          preference.summary =
              context.getString(R.string.ai_agent_refusal_attempts_summary, values[which])
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }
}

/**
 * 子 agent 的模型槽位（主模型 / 第二 / 第三 / 第四）。
 *
 * <p>探索、审查类子代理通常不需要最强模型，允许改用更便宜的槽位省钱。
 * 读写委托 AgentToolSettings，与 AgentOrchestrator 同一口径（键不散落）；
 * 副槽未配置模型时 AgentModelConfigs.modelIdFor 会回落主模型，不会发出空模型请求。
 */
@Parcelize
private class SubAgentSlotPreference(
    override val key: String = "sub_agent_slot",
    override val title: Int = R.string.ai_agent_sub_agent_slot_title,
    override val summary: Int? = null,
) : BasePreference() {

  private val slots = com.tom.rv2ide.artificial.agent.ProviderConfig.SLOT_ORDER
  private val labelRes =
      listOf(
          R.string.ai_agent_provider_slot_main,
          R.string.manage_provider_slot_second,
          R.string.manage_provider_slot_third,
          R.string.manage_provider_slot_fourth,
      )

  private fun labelOf(context: Context, slot: String): String {
    val index = slots.indexOf(slot).coerceAtLeast(0)
    return context.getString(labelRes[index])
  }

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "sub_agent_slot"
      title = context.getString(R.string.ai_agent_sub_agent_slot_title)
      summary =
          context.getString(
              R.string.ai_agent_sub_agent_slot_summary,
              labelOf(
                  context,
                  com.tom.rv2ide.artificial.agent.AgentToolSettings(context).getSubAgentSlot()),
          )
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val settings = com.tom.rv2ide.artificial.agent.AgentToolSettings(context)
    val labels = slots.map { labelOf(context, it) }.toTypedArray()
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(context.getString(R.string.ai_agent_sub_agent_slot_title))
        .setSingleChoiceItems(
            labels,
            slots.indexOf(settings.getSubAgentSlot()).coerceAtLeast(0),
        ) { dialog, which ->
          settings.setSubAgentSlot(slots[which])
          preference.summary =
              context.getString(R.string.ai_agent_sub_agent_slot_summary, labels[which])
          dialog.dismiss()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }
}

/**
 * 运行中途自动压缩（mid-run auto-compact）。
 *
 * <p>长任务中段早期历史不再被逐轮裁剪无声丢弃，而是先摘要替换（复用入口压缩的
 * 摘要管线）。摘要只作用于本次运行的内存视图、不落盘；关闭 = 回到只有裁剪的旧行为。
 * 读写 "ai_agent_tools" 的 {@code mid_run_compact_enabled}，与 AgentOrchestrator 同键。
 */
@Parcelize
private class MidRunCompactSwitch(
    override val key: String = "mid_run_compact_enabled",
    override val title: Int = R.string.ai_agent_mid_run_compact_title,
    override val summary: Int? = R.string.ai_agent_mid_run_compact_summary,
) : SwitchPreference(
    setValue = { enabled ->
      agentPrefs(com.tom.rv2ide.app.BaseApplication.getBaseInstance())
          .edit()
          .putBoolean("mid_run_compact_enabled", enabled)
          .apply()
    },
    getValue = {
      agentPrefs(com.tom.rv2ide.app.BaseApplication.getBaseInstance())
          .getBoolean("mid_run_compact_enabled", true)
    },
) {
  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).apply {
      key = "mid_run_compact_enabled"
      title = context.getString(R.string.ai_agent_mid_run_compact_title)
      summary = context.getString(R.string.ai_agent_mid_run_compact_summary)
    }
  }
}

/**
 * 用量与成本：按服务商展示今日/累计 token 与估算成本，可重置。
 *
 * <p>数据来自 UsageStatsStore（服务端真实 usage），价格表在 ProviderPresets；
 * 未列价格的服务商只展示 token 数，不估算成本。
 */
@Parcelize
private class UsageStatsPreference(
    override val key: String = "usage_stats",
    override val title: Int = R.string.ai_agent_usage_stats_title,
    override val summary: Int? = R.string.ai_agent_usage_stats_summary,
) : BasePreference() {
  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "usage_stats"
      title = context.getString(R.string.ai_agent_usage_stats_title)
      summary = context.getString(R.string.ai_agent_usage_stats_summary)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val store = com.tom.rv2ide.artificial.agent.UsageStatsStore(context)
    val usages = store.snapshot()
    val body =
        if (usages.isEmpty()) {
          context.getString(R.string.ai_agent_usage_stats_empty)
        } else {
          usages.joinToString("\n\n") { u ->
            val label = com.tom.rv2ide.artificial.agent.ProviderPresets.labelFor(u.providerId)
            val cost =
                if (u.hasPrice()) {
                  String.format(
                      java.util.Locale.US, "\n累计成本约 $%.3f（估算）", u.estimatedCostUsd())
                } else {
                  ""
                }
            "$label\n今日：输入 ${u.todayInput} / 输出 ${u.todayOutput} tokens" +
                "\n累计：输入 ${u.totalInput} / 输出 ${u.totalOutput} tokens$cost"
          }
        }
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_usage_stats_title)
        .setMessage(body + "\n\n" + context.getString(R.string.ai_agent_usage_stats_note))
        .setPositiveButton(android.R.string.ok, null)
        .setNeutralButton("重置") { _, _ -> store.reset() }
        .show()
    return true
  }
}

/**
 * web_search 的 RSS 端点与可选密钥。
 *
 * <p>默认 Bing（RssSearchProvider.DEFAULT_ENDPOINT）；国内网络可填自建/镜像等
 * 兼容 RSS 的搜索端点（如 SearXNG），留空恢复默认。读写 "ai_agent_tools" 的
 * web_search_endpoint / web_search_api_key，与 AgentOrchestrator 同键。
 */
@Parcelize
private class WebSearchEndpointPreference(
    override val key: String = "web_search_endpoint",
    override val title: Int = R.string.ai_agent_web_search_endpoint_title,
    override val summary: Int? = R.string.ai_agent_web_search_endpoint_summary,
) : BasePreference() {

  private fun prefs(context: Context) = agentPrefs(context)

  override fun onCreatePreference(context: Context): Preference {
    return androidx.preference.Preference(context).apply {
      key = "web_search_endpoint"
      title = context.getString(R.string.ai_agent_web_search_endpoint_title)
      summary = context.getString(R.string.ai_agent_web_search_endpoint_summary)
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val padding = (16 * context.resources.displayMetrics.density).toInt()
    val endpointInput =
        android.widget.EditText(context).apply {
          hint = "https://www.bing.com/search"
          setText(prefs(context).getString("web_search_endpoint", ""))
        }
    val keyInput =
        android.widget.EditText(context).apply {
          hint = context.getString(R.string.ai_agent_web_search_key_hint)
          setText(prefs(context).getString("web_search_api_key", ""))
        }
    val layout =
        android.widget.LinearLayout(context).apply {
          orientation = android.widget.LinearLayout.VERTICAL
          setPadding(padding, 0, padding, 0)
          addView(endpointInput)
          addView(keyInput)
        }
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_web_search_endpoint_title)
        .setMessage(R.string.ai_agent_web_search_endpoint_message)
        .setView(layout)
        .setPositiveButton(android.R.string.ok) { _, _ ->
          prefs(context)
              .edit()
              .putString("web_search_endpoint", endpointInput.text.toString().trim())
              .putString("web_search_api_key", keyInput.text.toString().trim())
              .apply()
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }
}

/**
 * 出错时自动切换服务商。
 *
 * <p>原先只有旧侧栏的设置页能改它（`ProviderSwitchDialog.isAutoSwitchEnabled` /
 * `setAutoSwitch`，存在主偏好存储的 {@code auto_switch_providers}）。旧页面移除后
 * 没有入口，这个开关就只能一直保持上一次的值，因此在这里补上。
 */
@Parcelize
private class AutoSwitchProviderSwitch(
    override val key: String = "auto_switch_providers",
    override val title: Int = R.string.ai_agent_auto_switch,
    override val summary: Int? = R.string.ai_agent_auto_switch_summary,
) : SwitchPreference(
    setValue = { enabled -> prefManager.putBoolean("auto_switch_providers", enabled) },
    getValue = { prefManager.getBoolean("auto_switch_providers", false) },
) {
  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).apply {
      key = "auto_switch_providers"
      title = context.getString(R.string.ai_agent_auto_switch)
      summary = context.getString(R.string.ai_agent_auto_switch_summary)
    }
  }
}

/**
 * 助手消息的渲染路径开关（Compose 面板 / XML 列表）。
 *
 * <p><b>为什么自绘而不是用本文件的 [SwitchPreference]</b>：那个基类的读写 lambda 不接收
 * Context（`getValue: () -> Boolean`），只能读全局 `prefManager`；而本开关与权限模式、shell
 * 后端等一样存在 `ai_agent_tools` 里（[agentPrefs]），拿不到 Context 就写不到正确的位置。
 * 故直接继承 [BasePreference]：`onCreatePreference` 与 `onPreferenceChanged` 都能拿到
 * `preference.context`。
 *
 * <p><b>读写的键与存储都委托给开关对象本身</b>，不在本文件里写字符串字面量——键散落两处
 * 时改名必漏一处，而漏掉的那侧不报错，只表现为「开关点了没反应」。
 *
 * <p><b>为什么需要它（原本是内测开关）</b>：Compose 渲染路径此前默认关且**只能靠 adb 改偏好**，
 * 等于普通用户够不到这个功能。补上界面入口后，默认仍为关（两条路径并存、出问题可随时切回），
 * 但用户可以自己打开。
 *
 * <p><b>开关立即生效</b>：宿主 [com.tom.rv2ide.artificial.agent.FloatingAssistantView] 监听该键，
 * 变更后即时装卸面板，不需要重启 App 或重开面板。
 */
@Parcelize
private class ComposeRenderSwitch(
    override val key: String = AssistantComposeRender.KEY_ENABLED,
    override val title: Int = string.ai_agent_compose_render,
    override val summary: Int? = string.ai_agent_compose_render_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.SwitchPreference(context).apply {
        key = AssistantComposeRender.KEY_ENABLED
        isChecked = AssistantComposeRender.isEnabled(context)
      }

  /** 返回 true 才会让开关控件反映新状态；返回 false 会把它弹回原位。 */
  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    AssistantComposeRender.setEnabled(preference.context, newValue as? Boolean ?: false)
    return true
  }
}

/**
 * 工具运行状态条（迷你终端缩略图 + 状态条）的显隐开关。
 *
 * <p>默认关闭——见 [AssistantToolStatusBarPref] 的类文档（与底部一句话播报重复、
 * 且常驻占据输入区上方空间）。
 */
@Parcelize
private class ToolStatusBarSwitch(
    override val key: String = AssistantToolStatusBarPref.KEY_ENABLED,
    override val title: Int = string.ai_agent_tool_status_bar,
    override val summary: Int? = string.ai_agent_tool_status_bar_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.SwitchPreference(context).apply {
        key = AssistantToolStatusBarPref.KEY_ENABLED
        isChecked = AssistantToolStatusBarPref.isEnabled(context)
      }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    AssistantToolStatusBarPref.setEnabled(preference.context, newValue as? Boolean ?: false)
    return true
  }
}

/**
 * 「思考完毕后自动折叠」开关。
 *
 * <p>开启（默认）时思考块在流式期间展开、结束自动折叠；关闭则始终展开。
 * 见 [AssistantThinkingCollapsePref] 的类文档。
 */
@Parcelize
private class ThinkingCollapseSwitch(
    override val key: String = AssistantThinkingCollapsePref.KEY_ENABLED,
    override val title: Int = string.ai_agent_thinking_collapse,
    override val summary: Int? = string.ai_agent_thinking_collapse_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.SwitchPreference(context).apply {
        key = AssistantThinkingCollapsePref.KEY_ENABLED
        isChecked = AssistantThinkingCollapsePref.isEnabled(context)
      }

  override fun onPreferenceChanged(preference: Preference, newValue: Any?): Boolean {
    AssistantThinkingCollapsePref.setEnabled(preference.context, newValue as? Boolean ?: true)
    return true
  }
}

@Parcelize
private class ShellBackendPreference(
    override val key: String = "shell_backend",
    override val title: Int = R.string.ai_agent_shell_backend_title,
    override val summary: Int? = null,
) : BasePreference() {

  private val values = arrayOf("termux", "shizuku", "root", SSH_BACKEND_ID)

  /** 选项文案走字符串资源（新增的 ssh 项不能硬编码中文）。 */
  private fun shown(context: Context) =
      arrayOf(
          context.getString(R.string.ai_agent_shell_backend_termux),
          context.getString(R.string.ai_agent_shell_backend_shizuku),
          context.getString(R.string.ai_agent_shell_backend_root),
          context.getString(R.string.ai_agent_shell_backend_ssh))

  override fun onCreatePreference(context: Context): Preference {
    val current = agentPrefs(context).getString("shell_backend", "termux")
    val labels = shown(context)
    return androidx.preference.Preference(context).apply {
      key = "shell_backend"
      title = context.getString(R.string.ai_agent_shell_backend_title)
      summary = labels[values.indexOf(current).coerceAtLeast(0)]
    }
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val current = agentPrefs(context).getString("shell_backend", "termux")
    val labels = shown(context)
    com.google.android.material.dialog.MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_shell_backend_title)
        .setSingleChoiceItems(labels, values.indexOf(current).coerceAtLeast(0)) { dialog, which ->
          if (values[which] == SSH_BACKEND_ID && sshProfiles(context).active() == null) {
            // 没配置连接就切到 ssh，会让 AI 每次执行命令都失败且看不出原因。
            // 这里不落盘、不切换，直接引导用户去配置（而不是静默切换）。
            dialog.dismiss()
            MaterialAlertDialogBuilder(context)
                .setMessage(R.string.ai_agent_ssh_need_config)
                .setPositiveButton(R.string.ai_agent_ssh_go_configure) { _, _ ->
                  // 引导用户配置完成后，若已有可用连接就把后端切到 ssh。这不是「静默切换」：
                  // 用户先选了 ssh、又主动填完了一条连接，切换是他刚刚表达的意图；
                  // 原先「未配置就不切」是为了避免「切了但用不了」。
                  showSshManagerDialog(context) {
                    if (sshProfiles(context).active() != null) {
                      agentPrefs(context).edit().putString("shell_backend", SSH_BACKEND_ID).apply()
                      preference.summary = labels[values.indexOf(SSH_BACKEND_ID)]
                    }
                  }
                }
                .setNegativeButton(android.R.string.cancel, null)
                .show()
            return@setSingleChoiceItems
          }
          agentPrefs(context).edit().putString("shell_backend", values[which]).apply()
          preference.summary = labels[which]
          dialog.dismiss()
          if (values[which] == ShizukuShellBackend.ID) {
            ensureShizukuAuthorized(context)
          } else if (values[which] == RootShellBackend.ID) {
            // 探测要起一次 su 进程，首次会弹 Magisk 授权框。放到后台线程：
            // 主线程等待用户点授权会直接 ANR。
            Toast.makeText(context, "正在检查 root 权限…", Toast.LENGTH_SHORT).show()
            val appContext = context.applicationContext
            Thread {
                  val backend = RootShellBackend()
                  backend.invalidateCache()
                  val available = backend.isAvailable()
                  val message =
                      if (available) "Root 已就绪（${backend.resolvedSuPath()}）"
                      else backend.unavailableReason()
                  Handler(Looper.getMainLooper())
                      .post { Toast.makeText(appContext, message, Toast.LENGTH_LONG).show() }
                }
                .start()
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
    return true
  }

  /**
   * 切到 shizuku 后端时的授权引导。
   *
   * <p>Shizuku 的授权是独立于 Android 运行时权限的一套流程：必须先有 binder
   * （服务在跑），再由 Shizuku 弹窗让用户勾选本应用。这里在用户选中该后端时就触发，
   * 而不是等到第一次执行命令才失败——后者会表现为「命令莫名报错」，无从下手。
   *
   * <p>三种「不可用」情况都不会弹授权框，直接给出具体原因：
   * 未安装 / 服务未运行（{@code pingBinder()} 为 false）/ 已授权（无需再请求）。
   */
  private fun ensureShizukuAuthorized(context: Context) {
    val backend = ShizukuShellBackend(context)
    if (backend.isAvailable()) {
      Toast.makeText(context, "Shizuku 已就绪，命令将以 adb 权限执行", Toast.LENGTH_SHORT).show()
      return
    }
    // 回调在 Shizuku 的主线程 Handler 上触发，届时设置页可能已关闭，
    // 因此用 applicationContext 弹 Toast，避免持有已销毁的界面上下文。
    val appContext = context.applicationContext
    val requested =
        backend.requestPermission { granted ->
          val message =
              if (granted) "已获得 Shizuku 授权"
              else "Shizuku 授权被拒绝，可在 Shizuku 应用中重新授予"
          Toast.makeText(appContext, message, Toast.LENGTH_SHORT).show()
        }
    if (requested) {
      Toast.makeText(context, "请在 Shizuku 弹窗中允许本应用使用 adb 权限", Toast.LENGTH_LONG).show()
    } else {
      // 未安装 / 服务未运行：不会弹窗，直接告知原因
      Toast.makeText(context, backend.unavailableReason(), Toast.LENGTH_LONG).show()
    }
  }
}

/*
 * ---------------------------- SSH 连接 ----------------------------
 */

/** shell 后端 id：与 `SshShellBackend.id()` 一致。 */
private const val SSH_BACKEND_ID = "ssh"

/** SSH 各存储。每次现造：它们只是 SharedPreferences 的薄封装，不持有连接。 */
private fun sshProfiles(context: Context): SharedPrefsSshProfileStore =
    SharedPrefsSshProfileStore(context.applicationContext)

private fun sshLoginKeys(context: Context): SharedPrefsSshLoginKeyStore =
    SharedPrefsSshLoginKeyStore(context.applicationContext)

private fun sshHostKeys(context: Context): SharedPrefsSshHostKeyStore =
    SharedPrefsSshHostKeyStore(context.applicationContext)

/**
 * SSH 连接配置入口。
 *
 * <p><b>为什么单独成项而不是塞进 Shell 后端弹窗</b>：连接配置有主机、端口、用户名、
 * 两种认证方式、工作区路径与私钥导入，是一个完整表单；塞进单选弹窗会变成「选完还要再
 * 弹一层」，且 shell 后端是「用哪条通道」，SSH 连接是「通道通向哪」——两件事。
 * 后端选中 ssh 时若未配置，会引导到这里（见 [ShellBackendPreference]）。
 */
@Parcelize
private class SshConnectionPreference(
    override val key: String = "ssh_connection",
    override val title: Int = R.string.ai_agent_ssh_title,
    // 静态 summary 为 null：摘要必须是动态值（当前激活配置），见 onCreateView。
    override val summary: Int? = null,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply { key = "ssh_connection" }

  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // super 之后：基类会把静态 summary 写上去，动态值必须放在它后面。
    pref.summary = sshActiveSummary(context)
    return pref
  }

  override fun onPreferenceClick(preference: Preference): Boolean {
    // 只刷新自己的 summary：不能用「传进来的 Preference」，否则从 Shell 后端弹窗
    // 引导过来时会顺手把后端条目的摘要改成 SSH 主机名。
    showSshManagerDialog(preference.context) { preference.summary = sshActiveSummary(preference.context) }
    return true
  }
}

/** 当前激活配置 → 一行摘要（供本条目与 Shell 后端弹窗刷新用）。 */
private fun sshActiveSummary(context: Context): String {
  val active =
      sshProfiles(context).active()
          ?: return context.getString(R.string.ai_agent_ssh_not_configured)
  return context.getString(R.string.ai_agent_ssh_active, active.username, active.host, active.port)
}

/**
 * 连接管理对话框：列出全部配置，点击设为激活，右侧按钮删除。
 *
 * <p><b>为什么用自绘行而不是 `setItems`</b>：`setItems` 只支持「点击整行」，而本页需要
 * 每行一个独立的删除按钮（点击行 = 激活，点击删除 = 删），两种目标必须能分开点。
 */
private fun showSshManagerDialog(context: Context, onChanged: (() -> Unit)? = null) {
  val store = sshProfiles(context)
  val hostKeys = sshHostKeys(context)

  // 每次变更后重开对话框：列表项、激活标记、删除按钮都要跟着变。重开比原地增删控件简单，
  // 也不会留下指向已删配置的闭包。**必须先关掉旧对话框**——否则点几次会叠出好几层，
  // 用户看到的是「点了没反应」。
  var current: androidx.appcompat.app.AlertDialog? = null
  fun reopen() {
    onChanged?.invoke()
    current?.dismiss()
    showSshManagerDialog(context, onChanged)
  }

  val profiles = store.all()
  val activeId = store.activeId()

  val content: View =
      if (profiles.isEmpty()) {
        dialogFieldColumn(
            context,
            android.widget.TextView(context).apply {
              setText(R.string.ai_agent_ssh_empty)
              setTextAppearance(
                  com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
            })
      } else {
        val rows = mutableListOf<View>()
        for (profile in profiles) {
          val active = profile.id == activeId
          val row =
              LinearLayout(context).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = android.view.Gravity.CENTER_VERTICAL
                setPadding(0, dpToPx(context, 6), 0, dpToPx(context, 6))
                // 行内边距收窄：两行文字已经占得不少，再叠 6dp 上下会让行显得松散。
                // 真正的高度上限由 label 自己的固定高度控制（见下）——外层
                // LinearLayout 无法设 maxHeight，而 dialogFieldColumn 会把行包成
                // MATCH_PARENT × WRAP_CONTENT。
                isClickable = true
                setOnClickListener {
                  store.setActiveId(profile.id)
                  reopen()
                }
                // 长按 = 删除（与右侧按钮等价），符合 Android 列表的常见预期。
                isLongClickable = true
                setOnLongClickListener {
                  confirmDeleteSshProfile(context, store, hostKeys, profile) { reopen() }
                  true
                }
              }
          // 两行：第一行是**备注名**（用户起的名字，最好像自己的），第二行才是
              // user@host:port。单行拼在一起时名字被挤到末尾，长主机名一长就看不见了。
              // 名字为空时退回主机名，避免第一行空着。
              val displayName =
                  profile.name.takeIf { it.isNotEmpty() } ?: profile.host
              val label =
                  android.widget.TextView(context).apply {
                    // 两行封顶 + 省略号：备注名和主机名都可能很长，不限制会把两个按钮挤出去。
                    maxLines = 2
                    ellipsize = android.text.TextUtils.TruncateAt.END
                    text =
                        (if (active) "✓ " else "") +
                            displayName +
                            "\n" +
                            context.getString(
                                R.string.ai_agent_ssh_active,
                                profile.username,
                                profile.host,
                                profile.port)
                    setTextAppearance(
                        com.google.android.material.R.style.TextAppearance_Material3_BodyLarge)
                  }
          // label 用**固定高度**而不是 WRAP_CONTENT：这是「高度限制」真正生效的地方。
              // 外层 LinearLayout 设不了 maxHeight，而 dialogFieldColumn 会把行包成
              // WRAP_CONTENT，所以只能在这里封顶。两行文字 + ellipsize 截断，
              // 每行等高、长名字不会把列表撑变形。
              row.addView(
                  label, LinearLayout.LayoutParams(0, dpToPx(context, 44), 1f))
          // 「编辑」与「删除」分成两个按钮：一行里只有「点行 = 激活」的话，
          // 改错主机/密码就只能删了重建（密码还要重输），代价太大。
          row.addView(
              android.widget.Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.ai_agent_ssh_edit)
                setOnClickListener {
                  showSshEditDialog(context, profile) { reopen() }
                }
              })
          row.addView(
              android.widget.Button(context, null, android.R.attr.borderlessButtonStyle).apply {
                setText(R.string.ai_agent_ssh_delete)
                setOnClickListener {
                  confirmDeleteSshProfile(context, store, hostKeys, profile) { reopen() }
                }
              })
          rows.add(row)
        }
        dialogFieldColumn(context, *rows.toTypedArray())
      }

  val dialog =
      MaterialAlertDialogBuilder(context)
          .setTitle(R.string.ai_agent_ssh_manage_title)
          .setView(content)
          .setNeutralButton(R.string.ai_agent_ssh_new, null)
          .setNegativeButton(android.R.string.cancel, null)
          .create()

  dialog.setOnShowListener {
    // 连接多时列表会长过屏幕；限高让按钮栏始终可见（同 AI 设置里其它弹窗的做法）。
    content.layoutParams =
        android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            (context.resources.displayMetrics.heightPixels * 0.45f).toInt(),
        )
    dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
      showSshEditDialog(context, null) { reopen() }
    }
  }
  current = dialog
  dialog.show()
}

/** 删除确认。删配置的同时清掉该主机的指纹：换了服务器/重装后旧指纹会拒绝连接。 */
private fun confirmDeleteSshProfile(
    context: Context,
    store: SharedPrefsSshProfileStore,
    hostKeys: SharedPrefsSshHostKeyStore,
    profile: SshProfile,
    onDone: () -> Unit,
) {
  MaterialAlertDialogBuilder(context)
      .setMessage(context.getString(R.string.ai_agent_ssh_delete_confirm, profile.name))
      .setPositiveButton(R.string.ai_agent_ssh_delete) { _, _ ->
        store.remove(profile.id)
        // 指纹按 host:port 存；同一主机被多条配置引用时这里会一并清掉，
        // 下次连接重新 TOFU，属预期（安全上只会更严格）。
        hostKeys.remove(profile.host, profile.port)
        onDone()
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
}

/**
 * 编辑/新建连接对话框。
 *
 * @param existing null 表示新建
 * @param onSaved 保存成功且对话框关闭后回调（用于刷新上层列表）
 */
private fun showSshEditDialog(
    context: Context,
    existing: SshProfile?,
    onSaved: () -> Unit,
) {
  val loginKeys = sshLoginKeys(context)

  val nameField = dialogEditTextField(context, context.getString(R.string.ai_agent_ssh_name), existing?.name)
  val hostField = dialogEditTextField(context, context.getString(R.string.ai_agent_ssh_host), existing?.host)
  val portField =
      dialogEditTextField(
          context,
          context.getString(R.string.ai_agent_ssh_port),
          (existing?.port ?: 22).toString(),
          inputType = InputType.TYPE_CLASS_NUMBER)
  val usernameField =
      dialogEditTextField(context, context.getString(R.string.ai_agent_ssh_username), existing?.username)
  val workspaceField =
      dialogEditTextField(
          context, context.getString(R.string.ai_agent_ssh_workspace), existing?.remoteWorkspacePath)

  val existingPassword = existing?.auth as? SshAuthRef.Password
  val passwordField =
      dialogEditTextField(
          context,
          context.getString(R.string.ai_agent_ssh_password),
          // 编辑时**不回填**明文密码：Keystore 里只有密文，回填等于把密码摊在界面上。
          "",
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
          helperText =
              if (existingPassword != null)
                  context.getString(R.string.ai_agent_ssh_password_keep)
              else null)
  val passphraseField =
      dialogEditTextField(
          context,
          context.getString(R.string.ai_agent_ssh_passphrase),
          (existing?.auth as? SshAuthRef.LoginKey)?.passphrase,
          inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD)

  val passwordRadio =
      android.widget.RadioButton(context).apply {
        id = View.generateViewId()
        setText(R.string.ai_agent_ssh_auth_password)
      }
  val keyRadio =
      android.widget.RadioButton(context).apply {
        id = View.generateViewId()
        setText(R.string.ai_agent_ssh_auth_key)
      }
  val authGroup =
      android.widget.RadioGroup(context).apply {
        orientation = android.widget.RadioGroup.VERTICAL
        addView(passwordRadio)
        addView(keyRadio)
        check(if (existing?.auth is SshAuthRef.LoginKey) keyRadio.id else passwordRadio.id)
      }

  // 已选私钥：编辑私钥认证时沿用原引用；否则默认第一条（没有则空）。
  var selectedKeyId: String? =
      (existing?.auth as? SshAuthRef.LoginKey)?.loginKeyId ?: loginKeys.entries().firstOrNull()?.id

  val keyLabel =
      android.widget.TextView(context).apply {
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        setPadding(0, dpToPx(context, 6), 0, dpToPx(context, 6))
      }

  fun renderSelectedKey() {
    val key = loginKeys.entries().firstOrNull { it.id == selectedKeyId }
    keyLabel.text =
        if (key == null) {
          context.getString(R.string.ai_agent_ssh_key_none)
        } else {
          key.name + (key.fingerprint?.let { "  ·  $it" } ?: "")
        }
  }

  fun chooseKey() {
    val entries = loginKeys.entries()
    val labels =
        (entries.map { it.name + (it.fingerprint?.let { f -> "  ·  $f" } ?: "") } +
                context.getString(R.string.ai_agent_ssh_import_key))
            .toTypedArray()
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.ai_agent_ssh_auth_key)
        .setItems(labels) { _, which ->
          if (which < entries.size) {
            selectedKeyId = entries[which].id
            renderSelectedKey()
          } else {
            importSshLoginKey(context) { key ->
              if (key != null) {
                selectedKeyId = key.id
                renderSelectedKey()
              }
            }
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  val keySection =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
        addView(keyLabel)
        addView(
            android.widget.Button(context, null, android.R.attr.borderlessButtonStyle).apply {
              setText(R.string.ai_agent_ssh_import_key)
              setOnClickListener {
                // 已有条目时先让用户选，没有就直接进导入（少一次无意义的空列表点击）。
                if (loginKeys.entries().isEmpty()) {
                  importSshLoginKey(context) { key ->
                    if (key != null) {
                      selectedKeyId = key.id
                      renderSelectedKey()
                    }
                  }
                } else {
                  chooseKey()
                }
              }
            })
      }

  renderSelectedKey()

  // 认证方式切换：只改可见性，不销毁控件——两套字段都要保留用户已填的内容。
  fun applyAuthVisibility() {
    val useKey = authGroup.checkedRadioButtonId == keyRadio.id
    passwordField.visibility = if (useKey) View.GONE else View.VISIBLE
    keySection.visibility = if (useKey) View.VISIBLE else View.GONE
    passphraseField.visibility = if (useKey) View.VISIBLE else View.GONE
  }
  authGroup.setOnCheckedChangeListener { _, _ -> applyAuthVisibility() }
  applyAuthVisibility()

  val authLabel =
      android.widget.TextView(context).apply {
        setText(R.string.ai_agent_ssh_auth_label)
        setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
      }

  val scroll =
      dialogFieldColumn(
          context,
          nameField,
          hostField,
          portField,
          usernameField,
          workspaceField,
          authLabel,
          authGroup,
          passwordField,
          keySection,
          passphraseField)

  val dialog =
      MaterialAlertDialogBuilder(context)
          .setTitle(
              if (existing == null) R.string.ai_agent_ssh_new else R.string.ai_agent_ssh_edit)
          .setView(scroll)
          .setPositiveButton(android.R.string.ok, null)
          .setNeutralButton(R.string.ai_agent_ssh_test, null)
          .setNegativeButton(android.R.string.cancel, null)
          .create()

  /** 收集表单 → 配置；校验失败弹 Toast 并返回 null。 */
  fun collect(): SshProfile? {
    val host = hostField.editText?.text?.toString()?.trim().orEmpty()
    if (host.isEmpty()) {
      Toast.makeText(context, R.string.ai_agent_ssh_err_host, Toast.LENGTH_SHORT).show()
      return null
    }
    val username = usernameField.editText?.text?.toString()?.trim().orEmpty()
    if (username.isEmpty()) {
      Toast.makeText(context, R.string.ai_agent_ssh_err_username, Toast.LENGTH_SHORT).show()
      return null
    }
    val port = portField.editText?.text?.toString()?.trim()?.toIntOrNull() ?: 0
    if (port !in 1..65535) {
      Toast.makeText(context, R.string.ai_agent_ssh_err_port, Toast.LENGTH_SHORT).show()
      return null
    }
    val name = nameField.editText?.text?.toString()?.trim().orEmpty().ifEmpty { host }
    val workspace = workspaceField.editText?.text?.toString()?.trim().orEmpty()
    val password = passwordField.editText?.text?.toString().orEmpty()
    val passphrase = passphraseField.editText?.text?.toString()?.takeIf { it.isNotEmpty() }

    val auth: SshAuthRef =
        if (authGroup.checkedRadioButtonId == keyRadio.id) {
          val keyId = selectedKeyId
          if (keyId.isNullOrEmpty()) {
            Toast.makeText(context, R.string.ai_agent_ssh_err_key, Toast.LENGTH_SHORT).show()
            return null
          }
          SshAuthRef.LoginKey(keyId, passphrase)
        } else {
          when {
            password.isNotEmpty() -> SshAuthRef.Password(KeystoreCipher.encryptString(password))
            // 编辑且密码留空：沿用已保存的密文（用户没改密码就不该被迫重输）。
            existingPassword != null -> existingPassword
            else -> {
              Toast.makeText(context, R.string.ai_agent_ssh_err_password, Toast.LENGTH_SHORT).show()
              return null
            }
          }
        }

    // **按「主机+端口+用户名」去重**：这三者相同就是同一台机器上的同一个账号，
// 再存一条只会得到两条视觉上完全一样的条目（列表只显示 user@host:port，名字往往
// 也相同），用户看到的就是「重复项」——真机反馈里的「3 个重复 item」。
    // 已存在时复用那条的 id（等于更新），而不是新增。
    val id =
        existing?.id
            ?: sshProfiles(context)
                .all()
                .firstOrNull { it.host == host && it.port == port && it.username == username }
                ?.id
            ?: UUID.randomUUID().toString()

    return SshProfile(
        id = id,
        name = name,
        host = host,
        port = port,
        username = username,
        auth = auth,
        remoteWorkspacePath = workspace)
  }

  /** 保存并设为激活；失败返回 null。 */
  fun save(): SshProfile? {
    val profile = collect() ?: return null
    return try {
      sshProfiles(context).save(profile)
      // 保存后即设为激活：用户刚填完/刚改过就是要用它，省一次点击；
      // 「测试连接」也只能测激活配置（registry 只认 active），不设激活会测到别的连接。
      sshProfiles(context).setActiveId(profile.id)
      profile
    } catch (e: Exception) {
      // Keystore 不可用时 encryptString 会抛 KeystoreUnavailableException。
      Toast.makeText(
              context,
              context.getString(
                  R.string.ai_agent_ssh_save_fail, e.message ?: e.javaClass.simpleName),
              Toast.LENGTH_LONG)
          .show()
      null
    }
  }

  dialog.setOnShowListener {
    // 限高必须在本监听里做：clampDialogScrollHeight 用的是同一个 setOnShowListener，
    // 先后调用会互相覆盖（它设的会被这里替换掉）。
    scroll.layoutParams =
        android.widget.FrameLayout.LayoutParams(
            android.widget.FrameLayout.LayoutParams.MATCH_PARENT,
            (context.resources.displayMetrics.heightPixels * 0.45f).toInt(),
        )
    dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE).setOnClickListener {
      if (save() != null) {
        dialog.dismiss()
        onSaved()
      }
    }
    dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL).setOnClickListener {
      // 测试必须先落盘：registry 只认已保存的激活配置，拿内存里的临时值去连会连到旧配置。
      if (save() != null) {
        testSshConnection(context)
      }
    }
  }
  dialog.show()
}

/**
 * 导入私钥：选文件 → 加密写入 `filesDir/ssh_keys/` → 算指纹 → 记入登录密钥表。
 *
 * <p><b>为什么在后台线程做</b>：指纹计算要走 sshj 的密钥解析 + BouncyCastle 注册，
 * 首次调用可达数百毫秒；在主线程做会卡界面。文件读取本身也很小，但一并挪走更省心。
 *
 * @param onDone 主线程回调；取消/失败为 null
 */
private fun importSshLoginKey(context: Context, onDone: (SshLoginKey?) -> Unit) {
  val appContext = context.applicationContext
  val main = Handler(Looper.getMainLooper())
  SshKeyPickerActivity.onKeyPicked = picker@{ bytes, displayName ->
    // 回调用完即清：静态引用持有设置页闭包，不清会让设置页无法回收。
    SshKeyPickerActivity.onKeyPicked = null
    if (bytes == null || bytes.isEmpty()) {
      onDone(null)
      return@picker
    }
    Thread {
          var result: SshLoginKey? = null
          var error: String? = null
          try {
            val store = SshPrivateKeyStore()
            val dir = File(appContext.filesDir, "ssh_keys").apply { mkdirs() }
            val id = UUID.randomUUID().toString()
            val path = File(dir, "$id.pem").absolutePath
            store.write(path, bytes)
            // 指纹按**解密后的 PEM** 算：write 落的是密文。
            val pem = store.readPem(path)
            val fingerprint = store.fingerprint(pem)
            val key =
                SshLoginKey(
                    id = id,
                    name = displayName?.takeIf { it.isNotBlank() } ?: "key-${id.take(8)}",
                    path = path,
                    fingerprint = fingerprint)
            sshLoginKeys(appContext).add(key)
            result = key
            if (fingerprint == null) {
              // 带口令的私钥无法在导入时解析出公钥，指纹为空不是失败——连接时用口令解。
              main.post {
                Toast.makeText(
                        appContext,
                        R.string.ai_agent_ssh_key_no_fingerprint,
                        Toast.LENGTH_LONG)
                    .show()
              }
            }
          } catch (e: Exception) {
            error = e.message ?: e.javaClass.simpleName
          }
          main.post {
            if (result == null) {
              Toast.makeText(
                      appContext,
                      appContext.getString(R.string.ai_agent_ssh_import_fail, error ?: "?"),
                      Toast.LENGTH_LONG)
                  .show()
            } else {
              Toast.makeText(appContext, R.string.ai_agent_ssh_import_ok, Toast.LENGTH_SHORT)
                  .show()
            }
            onDone(result)
          }
        }
        .start()
  }
  context.startActivity(Intent(context, SshKeyPickerActivity::class.java))
}

/**
 * 测试当前激活的 SSH 连接（后台线程）。
 *
 * <p><b>必须后台</b>：一次完整握手 + 认证要 1-3 秒，主线程做会 ANR。
 *
 * <p>用空项目路径取会话：注册表把它当「默认」键，与设置页无关的连接共用同一条，
 * 因此测通后再由 AI 使用同一项目路径时能直接复用（这正是「一次登录」的含义）。
 */
private fun testSshConnection(context: Context) {
  val appContext = context.applicationContext
  val main = Handler(Looper.getMainLooper())
  Toast.makeText(appContext, R.string.ai_agent_ssh_testing, Toast.LENGTH_SHORT).show()
  Thread {
        val registry = SshComponents.sessions()
        if (registry == null) {
          main.post {
            Toast.makeText(
                    appContext,
                    appContext.getString(
                        R.string.ai_agent_ssh_test_fail,
                        appContext.getString(R.string.ai_agent_ssh_not_ready)),
                    Toast.LENGTH_LONG)
                .show()
          }
          return@Thread
        }
        val connection =
            try {
              registry.getOrConnect("")
            } catch (e: Exception) {
              null
            }
        val home = connection?.remoteHome
        val error = registry.lastError
        main.post {
          val message =
              if (connection != null) {
                appContext.getString(R.string.ai_agent_ssh_test_ok, home ?: "?")
              } else {
                appContext.getString(
                    R.string.ai_agent_ssh_test_fail, error ?: appContext.getString(R.string.ai_agent_ssh_not_ready))
              }
          Toast.makeText(appContext, message, Toast.LENGTH_LONG).show()
        }
      }
      .start()
}

@Parcelize
private class AIAgentEnabled(
    override val key: String = "ai_agent_enabled",
    override val title: Int = R.string.ai_agent_enable,
    @IgnoredOnParcel private val onStateChanged: ((Boolean) -> Unit)? = null,
) :
    SwitchPreference(
        setValue = { isEnabled ->
          prefManager.putBoolean("ai_agent_enabled", isEnabled)
          onStateChanged?.invoke(isEnabled)
        },
        getValue = { prefManager.getBoolean("ai_agent_enabled", false) },
    ) {

  override fun onCreatePreference(context: Context): Preference {
    return super.onCreatePreference(context).apply {
      key = "ai_agent_enabled"
      title = context.getString(R.string.ai_agent_enable)
      summary = context.getString(R.string.ai_agent_enable_summary)
    }
  }
}


/**
 * CodeGraph 语义索引：安装、状态、卸载。
 *
 * <p><b>为什么状态要显示成三态而不是「装了/没装」</b>：CodeGraph 依赖 Termux 里的
 * Node.js 运行时，而程序本体与运行时的安装是两件独立的事。只判「程序在不在」会把
 * 「程序解包了但 node 没装」显示成可用，然后 AI 一调用就失败——用户拿不到任何线索。
 * 因此拆成「已安装 / 安装不完整（缺 X）/ 未安装」，并把缺的东西直接写在界面上。
 */
@Parcelize
private class CodeGraphPreference(
    override val key: String = "codegraph",
    override val title: Int = R.string.ai_agent_codegraph_title,
    override val summary: Int? = R.string.ai_agent_codegraph_summary,
) : BasePreference() {

  override fun onCreatePreference(context: Context): Preference =
      androidx.preference.Preference(context).apply {
        key = "codegraph"
        title = context.getString(R.string.ai_agent_codegraph_title)
      }

  /**
   * 建好视图后再异步查状态。
   *
   * <p><b>为什么不能在 [onCreatePreference] 里刷</b>：基类
   * {@code BasePreference.onCreateView} 拿到本方法的返回值**之后**，才用静态元数据覆盖
   * summary（`this.summary?.let { pref.summary = context.getString(it) }`）。
   * 在 onCreatePreference 里写 summary 会被它盖掉——实测表现是状态永远显示占位文案
   * 「未安装」，即使装好了也一样。
   *
   * <p>放在 super 之后就没有这个时序问题：那时静态 summary 已经写完了。
   */
  override fun onCreateView(context: Context): Preference {
    val pref = super.onCreateView(context)
    // 状态要读磁盘（程序体积、已索引项目数）并起一次进程跑 --version，不能放主线程。
    refreshSummary(pref)
    return pref
  }

  companion object {
    /** 本条目在偏好树里的 key，供其它入口定位并刷新它。 */
    const val KEY = "codegraph"
  }

  /** 异步查状态并刷新摘要。 */
  internal fun refreshSummary(preference: Preference) {
    val context = preference.context
    val manager = CodeGraphManager(context)
    CoroutineScope(Dispatchers.IO).launch {
      val status =
          try {
            manager.status()
          } catch (e: Exception) {
            null
          }
      withContext(Dispatchers.Main) { preference.summary = describe(context, status) }
    }
  }

  /** 状态 → 一行摘要。 */
  private fun describe(context: Context, status: CodeGraphManager.Status?): String {
    if (status == null) {
      return context.getString(R.string.ai_agent_codegraph_state_missing)
    }
    return when {
      status.installed -> {
        val indexed =
            if (status.indexedProjectCount > 0) {
              " · " +
                  context.getString(
                      R.string.ai_agent_codegraph_indexed, status.indexedProjectCount)
            } else {
              ""
            }
        context.getString(
            R.string.ai_agent_codegraph_state_installed,
            status.version ?: "?",
            formatSize(status.sizeBytes),
        ) + indexed
      }
      // 只有**真的缺 Termux 包**时才报「不完整」并列出包名。反过来（包都齐了、只是程序
      // 没装或 wrapper 缺失）应报「未安装」——那时列不出任何包名，报「缺少」却空着
      // 会让用户完全摸不着头脑。这是真机验证时才暴露的问题。
      status.missingPackages.isNotEmpty() ->
          context.getString(
              R.string.ai_agent_codegraph_state_partial,
              status.missingPackages.joinToString("、"),
          )
      else -> context.getString(R.string.ai_agent_codegraph_state_missing)
    }
  }

  private fun formatSize(bytes: Long): String =
      when {
        bytes <= 0L -> "0"
        bytes >= 1024L * 1024 * 1024 ->
            String.format(java.util.Locale.US, "%.1fG", bytes / 1073741824.0)
        bytes >= 1024L * 1024 ->
            String.format(java.util.Locale.US, "%.0fM", bytes / 1048576.0)
        else -> String.format(java.util.Locale.US, "%.0fK", bytes / 1024.0)
      }

  override fun onPreferenceClick(preference: Preference): Boolean {
    val context = preference.context
    val manager = CodeGraphManager(context)
    // 按当前安装态决定对话框的措辞与按钮。
    //
    // 此前无论装没装，正按钮永远是「安装」——用户装完再点，看到的还是「安装」，
    // 会以为刚才那次没成功。已安装时正按钮改为「重新安装」，并先弹一次确认。
    // isInstalled() 只读三个文件是否存在，同步调用，可直接在主线程判。
    val installed = CodeGraphInstaller.isInstalled()
    // 「初始化项目索引」放在**内容区**而不是按钮栏：按钮栏只有 positive/negative/neutral
    // 三个位置（卸载已占 neutral），硬塞第 4 个会被 Material 的 ButtonBarLayout 判定放不下
    // 而**整体竖排**——4 个按钮各占一行，对话框又高又难看。放进内容区既是弹窗里的按钮，
    // 又不动按钮栏的布局。未安装时不显示（没有程序时建索引必然失败）。
    val about =
        android.widget.TextView(context).apply {
          setText(R.string.ai_agent_codegraph_about)
          setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        }
    val content =
        dialogFieldColumn(
            context,
            about,
            *(
                if (installed) {
                  arrayOf(
                      android.widget.Button(context, null, android.R.attr.borderlessButtonStyle)
                          .apply {
                            setText(R.string.ai_agent_codegraph_index_title)
                            setOnClickListener {
                              CodeGraphIndexActions.start(context, preference)
                            }
                          })
                } else {
                  emptyArray()
                }),
        )
    val dialog =
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.ai_agent_codegraph_title)
            .setView(content)
            .setPositiveButton(
                if (installed) R.string.ai_agent_codegraph_reinstall
                else R.string.ai_agent_codegraph_install,
                null,
            )
            .setNeutralButton(R.string.ai_agent_codegraph_uninstall, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()

    dialog.setOnShowListener {
      val primary = dialog.getButton(android.content.DialogInterface.BUTTON_POSITIVE)
      val uninstall = dialog.getButton(android.content.DialogInterface.BUTTON_NEUTRAL)
      primary.setOnClickListener {
        if (installed) {
          // 重装会重新下载 12.8MB 并覆盖当前程序，先确认。确认后关掉本对话框，
          // 免得两个对话框叠在一起、用户不知道哪个在跑进度。
          MaterialAlertDialogBuilder(context)
              .setMessage(R.string.ai_agent_codegraph_reinstall_confirm)
              .setPositiveButton(R.string.ai_agent_codegraph_reinstall) { _, _ ->
                dialog.dismiss()
                // 对话框已关，按钮没了：进度改由条目摘要承担（startInstall 里的
                // refreshSummary 会在结束时把摘要改成真实安装态）。
                startInstall(context, manager, preference, dialog, primary)
              }
              .setNegativeButton(android.R.string.cancel, null)
              .show()
        } else {
          startInstall(context, manager, preference, dialog, primary)
        }
      }
      uninstall.setOnClickListener {
        // 卸载会删约 134MB 程序，先确认。索引在各项目里，不在此列。
        MaterialAlertDialogBuilder(context)
            .setMessage(R.string.ai_agent_codegraph_uninstall_confirm)
            .setPositiveButton(R.string.ai_agent_codegraph_uninstall) { _, _ ->
              CodeGraphInstaller.uninstall()
              Toast.makeText(context, R.string.ai_agent_codegraph_uninstalled, Toast.LENGTH_SHORT)
                  .show()
              dialog.dismiss()
              refreshSummary(preference)
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
      }
    }
    dialog.show()
    return true
  }

  /**
   * 走完整安装流程，把进度写回按钮文字。
   *
   * <p>进度直接复用对话框的确定按钮，不额外弹一个进度框：安装是用户刚点的动作，
   * 就地反馈最不容易让人以为「没反应」。
   */
  private fun startInstall(
      context: Context,
      manager: CodeGraphManager,
      preference: Preference,
      dialog: androidx.appcompat.app.AlertDialog,
      button: android.widget.Button,
  ) {
    button.isEnabled = false
    button.setText(R.string.ai_agent_codegraph_installing)
    CoroutineScope(Dispatchers.IO).launch {
      // 先查缺哪些 Termux 包：缺了就直接说清楚，别让用户等完 16MB 下载才发现跑不起来。
      val missing = CodeGraphInstaller.missingPackages()
      if (missing.isNotEmpty()) {
        // onOutput 会进对话框按钮文字：镜像兜底的进度行就地反馈，别让用户以为卡住。
        val installLines = StringBuilder()
        val result =
            manager.installTermuxPackages(missing) { line ->
              synchronized(installLines) { installLines.append(line).append('\n') }
              CoroutineScope(Dispatchers.Main).launch {
                button.text = line.take(40)
              }
            }
        if (!result.ok) {
          // 失败输出含 apt 原始输出与镜像兜底的行（installLines 收集），一起给用户看。
          val aptOutput = result.combined()
          val mirrorLines = synchronized(installLines) { installLines.toString() }
          val output = if (mirrorLines.isBlank()) aptOutput else "$aptOutput\n$mirrorLines"
          val message =
              if (output.contains("timed out") || output.contains("Could not connect")) {
                // 设备出网被拦时 apt 会超时。给出可执行的下一步，而不是笼统的「失败」。
                context.getString(
                    R.string.ai_agent_codegraph_missing_deps, missing.joinToString("、"))
              } else {
                context.getString(
                    R.string.ai_agent_codegraph_install_failed, output.take(300))
              }
          withContext(Dispatchers.Main) {
            resetInstallButton(button)
            refreshSummary(preference)
            Toast.makeText(context, message, Toast.LENGTH_LONG).show()
          }
          return@launch
        }
      }

      val result =
          manager.install(
              object : CodeGraphManager.ProgressListener {
                override fun onStage(message: String) {}

                override fun onProgress(fraction: Float?) {
                  if (fraction == null) {
                    return
                  }
                  val percent = (fraction * 100).toInt()
                  // 回调是普通函数（非 suspend），不能直接 withContext；用 launch 切主线程。
                  CoroutineScope(Dispatchers.Main).launch {
                    button.text =
                        context.getString(R.string.ai_agent_codegraph_downloading, percent)
                  }
                }
              })

      withContext(Dispatchers.Main) {
        // 安装结束后**必须刷新摘要**：此前只弹 Toast 就 dismiss，停在设置页时摘要仍是
        // 「未安装」，用户以为没装上、又去点一次。这是「UI 没马上更新」的直接原因。
        refreshSummary(preference)
        if (result.isSuccess) {
          Toast.makeText(context, R.string.ai_agent_codegraph_install_ok, Toast.LENGTH_SHORT)
              .show()
          dialog.dismiss()
        } else {
          resetInstallButton(button)
          Toast.makeText(
                  context,
                  context.getString(
                      R.string.ai_agent_codegraph_install_failed,
                      result.exceptionOrNull()?.message ?: "?",
                  ),
                  Toast.LENGTH_LONG,
              )
              .show()
        }
      }
    }
  }

  /**
   * 安装失败后把按钮恢复成可点，并按**当前真实安装态**决定文案。
   *
   * <p>不能写死回「安装」：重装失败时程序其实还在，写死成「安装」会让人以为程序没了。
   */
  private fun resetInstallButton(button: android.widget.Button) {
    button.isEnabled = true
    button.setText(
        if (CodeGraphInstaller.isInstalled()) R.string.ai_agent_codegraph_reinstall
        else R.string.ai_agent_codegraph_install)
  }
}
