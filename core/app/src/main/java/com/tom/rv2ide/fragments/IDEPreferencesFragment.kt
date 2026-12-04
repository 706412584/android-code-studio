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

package com.tom.rv2ide.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.preference.PreferenceCategory
import androidx.preference.PreferenceGroup
import androidx.preference.PreferenceGroupAdapter
import androidx.preference.PreferenceScreen
import androidx.recyclerview.widget.RecyclerView
import androidx.preference.PreferenceViewHolder
import com.tom.rv2ide.R as AppR
import com.google.android.material.transition.MaterialSharedAxis
import com.tom.rv2ide.preferences.IPreference
import com.tom.rv2ide.preferences.IPreferenceGroup
import com.tom.rv2ide.preferences.IPreferenceScreen
import com.tom.rv2ide.preferences.observers.LSPStateObserver

class IDEPreferencesFragment : BasePreferenceFragment() {

  private var children: List<IPreference> = emptyList()
  private val expandedGroups = mutableSetOf<String>()
  private val collapsibleEntries = mutableMapOf<String, List<androidx.preference.Preference>>()
  private var settingsQuery = ""
  private val isRootSettings get() = children.any { it.key == "idepref_settings_search" }
  private val isAssistantSettings get() = children.any { it.key == "idepref_assistant_current_model" }
  private val isBuildSettings get() = children.any { it.key == "idepref_build_tools" }
  private val isCompactSettings get() = isBuildSettings || isRootSettings || isAssistantSettings ||
      arguments?.getBoolean(EXTRA_COMPACT) == true ||
      children.any { it.key == "idepref_editor_preview" || it.key == "idepref_tools_notice" ||
          it.key == "idepref_assistant_appearance_preview" }

  private val serverStateListener = {
    refreshPreferences()
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    
    enterTransition = MaterialSharedAxis(MaterialSharedAxis.Z, true).apply {
        duration = 600
    }
    returnTransition = MaterialSharedAxis(MaterialSharedAxis.Z, false).apply {
        duration = 600
    }
    exitTransition = MaterialSharedAxis(MaterialSharedAxis.Z, true).apply {
        duration = 600
    }
    reenterTransition = MaterialSharedAxis(MaterialSharedAxis.Z, false).apply {
        duration = 600
    }
  }

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View {
    return super.onCreateView(inflater, container, savedInstanceState).apply {
      setPadding(0, resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_sm), 0, 0)
      listView?.apply {
        clipToPadding = false
        setPadding(0, 0, 0, resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_lg))
      }
      if (isCompactSettings) {
        setDivider(android.graphics.drawable.ColorDrawable(
            com.google.android.material.color.MaterialColors.getColor(this, AppR.attr.colorOutlineVariant)))
        setDividerHeight(1)
      } else {
        setDivider(null)
      }
    }
  }

  override fun onCreatePreferences(savedInstanceState: Bundle?, rootKey: String?) {
    super.onCreatePreferences(savedInstanceState, rootKey)

    if (context == null) {
      return
    }

    @Suppress("DEPRECATION")
    this.children = arguments?.getParcelableArrayList(EXTRA_CHILDREN) ?: emptyList()
    expandedGroups.addAll(savedInstanceState?.getStringArrayList(STATE_EXPANDED) ?: emptyList())
    settingsQuery = savedInstanceState?.getString(STATE_QUERY).orEmpty()

    populatePreferences()
  }

  private fun populatePreferences() {
    preferenceScreen.removeAll()
    collapsibleEntries.clear()
    addChildren(this.children, preferenceScreen)
    if (isRootSettings) {
      preferenceScreen.addPreference(androidx.preference.Preference(requireContext()).apply {
        key = "idepref_settings_empty"
        setTitle(AppR.string.settings_root_search_empty)
        isSelectable = false
        isVisible = false
        configureSettingsEntry(this)
      })
      filterSettings()
    }
  }

  override fun onResume() {
    super.onResume()
    LSPStateObserver.addListener(serverStateListener)
    // 从服务商/MCP 管理页返回：那边改过数据就重建一次，让摘要里的计数跟上。
    // 只在真的改过时重建，避免每次返回都重置滚动位置。
    if (com.tom.rv2ide.artificial.agent.manage.ManageChangeSignal.consume()) {
      refreshPreferences()
    }
    refreshAppearanceSummaries()
    refreshAssistantSummaries()
    if (isCompactSettings) {
      listView.adapter?.notifyDataSetChanged()
    }
    val pageTitle = arguments?.getInt(EXTRA_TITLE, 0) ?: 0
    (requireActivity() as androidx.appcompat.app.AppCompatActivity).supportActionBar?.title =
        if (pageTitle != 0) getString(pageTitle) else
            requireActivity().intent.getStringExtra(
                com.tom.rv2ide.activities.PreferencesActivity.EXTRA_DIRECT_TITLE)
                ?: getString(AppR.string.ide_preferences)
  }

  private fun refreshAppearanceSummaries() {
    val theme = getString(com.tom.rv2ide.ui.themes.IThemeManager.getInstance().getCurrentTheme().title)
    val mode = getString(when (com.tom.rv2ide.preferences.internal.GeneralPreferences.uiMode) {
      androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_NO -> AppR.string.uiMode_light
      androidx.appcompat.app.AppCompatDelegate.MODE_NIGHT_YES -> AppR.string.uiMode_dark
      else -> AppR.string.uiMode_system
    })
    if (!isRootSettings) {
      findPreference<androidx.preference.Preference>("idepref_general")?.summary =
          getString(AppR.string.acs_ui_settings_appearance, theme, mode)
    }
    findPreference<androidx.preference.Preference>("idepref_appearance_preview")?.apply {
      title = theme
      summary = mode
    }
    findPreference<androidx.preference.Preference>(
        com.tom.rv2ide.preferences.internal.GeneralPreferences.SELECTED_THEME)?.summary = theme
    findPreference<androidx.preference.Preference>(
        com.tom.rv2ide.preferences.internal.GeneralPreferences.UI_MODE)?.summary = mode
  }

  override fun onPause() {
    super.onPause()
    LSPStateObserver.removeListener(serverStateListener)
  }

  private fun refreshPreferences() {
    if (context == null) {
      return
    }

    val scrollState = listView.layoutManager?.onSaveInstanceState()
    populatePreferences()
    refreshAppearanceSummaries()
    refreshAssistantSummaries()
    listView.layoutManager?.onRestoreInstanceState(scrollState)
  }

  private fun refreshAssistantSummaries() {
    if (!isAssistantSettings) return
    val context = requireContext()
    findPreference<androidx.preference.Preference>("idepref_assistant_current_model")?.summary =
        com.tom.rv2ide.artificial.agent.AssistantModelPicker.summaryLabel(context)
    val tools = context.getSharedPreferences("ai_agent_tools", 0)
    val permission = getString(when (tools.getString("permission_mode", "confirm")) {
      "auto" -> AppR.string.settings_tools_permission_auto
      "readonly" -> AppR.string.settings_tools_permission_readonly
      else -> AppR.string.settings_tools_permission_confirm
    })
    val backend = when (tools.getString("shell_backend", "termux")) {
      "shizuku" -> "Shizuku"; "root" -> "Root"; "ssh" -> "SSH"; else -> "Termux"
    }
    findPreference<androidx.preference.Preference>("idepref_ai_agent_tools")?.summary =
        getString(AppR.string.settings_assistant_tools_value,
            com.tom.rv2ide.artificial.agent.PrefsChatModeStore(context).get().label, permission, backend)
  }

  private fun filterSettings() {
    if (!isRootSettings) return
    val query = settingsQuery.trim()
    val appearance = findPreference<androidx.preference.Preference>("idepref_appearance_preview")
    var matches = 0
    fun filter(group: PreferenceGroup) {
      for (index in 0 until group.preferenceCount) {
        val entry = group.getPreference(index)
        if (entry.key in setOf("idepref_settings_search", "idepref_settings_empty")) continue
        if (entry is PreferenceGroup) {
          filter(entry)
          entry.isVisible = (0 until entry.preferenceCount).any { entry.getPreference(it).isVisible }
        } else if (entry.key in COLLAPSIBLE_GROUPS) {
          entry.isVisible = query.isEmpty()
        } else {
          val keywords = when (entry.key) {
            "idepref_general" -> listOf(
                getString(AppR.string.settings_root_general_summary),
                getString(AppR.string.settings_root_appearance),
                getString(com.tom.rv2ide.resources.R.string.idepref_general_uiMode),
                appearance?.title, appearance?.summary,
            ).joinToString(" ")
            "idepref_build_n_run" -> getString(AppR.string.settings_root_search_build)
            "idepref_editor" -> getString(AppR.string.settings_root_search_editor)
            else -> ""
          }
          val match = query.isEmpty() || "${entry.title} ${entry.summary} $keywords".contains(query, true)
          val hiddenInGroup = collapsibleEntries.any { (key, entries) -> entry in entries && key !in expandedGroups }
          entry.isVisible = match && (query.isNotEmpty() || !hiddenInGroup)
          if (entry.isVisible && entry.key != "idepref_appearance_preview") matches++
        }
      }
    }
    filter(preferenceScreen)
    findPreference<androidx.preference.Preference>("idepref_appearance_preview")?.isVisible = query.isEmpty()
    findPreference<androidx.preference.Preference>("idepref_settings_empty")?.isVisible = matches == 0
  }

  override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
    return object : PreferenceGroupAdapter(preferenceScreen) {
      override fun onBindViewHolder(holder: PreferenceViewHolder, position: Int) {
        val preference = getItem(position)
        super.onBindViewHolder(holder, position)
        val isCategory = preference is PreferenceCategory
        if (isCompactSettings) {
          bindSettingsRow(holder, preference, position)
          return
        }
        holder.isDividerAllowedAbove = false
        holder.isDividerAllowedBelow = false
        holder.itemView.apply {
          if (isCategory) {
            background = null
            minimumHeight = resources.getDimensionPixelSize(AppR.dimen.acs_ui_touch_target)
            setPaddingRelative(
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_xl),
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_lg),
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_xl),
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_sm),
            )
          } else {
            if (children.any { child ->
                  child is IPreferenceScreen ||
                      (child is IPreferenceGroup && child.children.any { it is IPreferenceScreen })
                }) {
              setBackgroundResource(AppR.drawable.acs_ui_preference_background)
            } else {
              val backgroundValue = android.util.TypedValue()
              context.theme.resolveAttribute(android.R.attr.selectableItemBackground, backgroundValue, true)
              setBackgroundResource(backgroundValue.resourceId)
            }
            minimumHeight = resources.getDimensionPixelSize(AppR.dimen.acs_ui_preference_min_height)
            setPaddingRelative(
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_xl),
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_md),
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_xl),
                resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_md),
            )
          }
        }
        (holder.findViewById(android.R.id.title) as? android.widget.TextView)?.apply {
          setTextAppearance(
              if (isCategory) AppR.style.acs_ui_text_caption else AppR.style.acs_ui_text_body)
          setTypeface(
              typeface,
              if (isCategory) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL,
          )
          isSingleLine = false
          maxLines = Int.MAX_VALUE
        }
        (holder.findViewById(android.R.id.summary) as? android.widget.TextView)
            ?.setTextAppearance(AppR.style.acs_ui_text_caption)
      }
    }
  }

  private fun configureSettingsEntry(preference: androidx.preference.Preference) {
    when (preference.key) {
      "idepref_settings_search" -> {
        preference.layoutResource = AppR.layout.layout_settings_search
        preference.isSelectable = false
        preference.isPersistent = false
        return
      }
      "idepref_assistant_appearance_preview" -> return
      "idepref_editor_preview", "idepref_tools_notice" -> {
        preference.layoutResource = if (preference.key == "idepref_editor_preview")
            AppR.layout.layout_editor_settings_preview else AppR.layout.layout_settings_notice
        preference.isSelectable = false
        preference.isPersistent = false
        return
      }
    }
    preference.layoutResource = AppR.layout.layout_build_settings_preference
    if (preference is PreferenceCategory) {
      preference.widgetLayoutResource = 0
    } else if (preference !is androidx.preference.SwitchPreference) {
      preference.widgetLayoutResource = AppR.layout.layout_build_settings_chevron
    }
    when (preference.key) {
      "idepref_lsp_options" -> {
        preference.setTitle(AppR.string.settings_editor_lsp)
        preference.setSummary(AppR.string.settings_editor_lsp_summary)
      }
      "idepref_xml_formattingOptions" -> preference.setTitle(AppR.string.settings_editor_xml)
      "permission_mode" -> preference.setTitle(AppR.string.settings_tools_permission)
      "ai_agent_accessibility" -> preference.setTitle(AppR.string.settings_tools_accessibility)
      "background_build_enabled" -> preference.setSummary(AppR.string.settings_tools_background_summary)
      "refusal_recovery_enabled" -> preference.setSummary(AppR.string.settings_tools_retry_summary)
      "mid_run_compact_enabled" -> preference.setSummary(AppR.string.settings_tools_compact_summary)
      "idepref_general" -> {
        preference.setTitle(AppR.string.settings_root_general)
        preference.setSummary(AppR.string.settings_root_general_summary)
      }
      "idepref_editor" -> preference.setSummary(AppR.string.settings_root_editor_summary)
      "idepref_build_n_run" -> preference.setSummary(AppR.string.settings_root_build_summary)
      "idepref_ai_agent" -> preference.setSummary(AppR.string.settings_root_assistant_summary)
    }
  }

  private fun bindSettingsRow(
      holder: PreferenceViewHolder,
      preference: androidx.preference.Preference?,
      position: Int,
  ) {
    if (preference?.key == "idepref_settings_search") {
      holder.isDividerAllowedAbove = false
      holder.isDividerAllowedBelow = false
      val input = holder.findViewById(AppR.id.settings_search_input) as android.widget.EditText
      (input.getTag(AppR.id.settings_search_input) as? android.text.TextWatcher)?.let(input::removeTextChangedListener)
      if (input.text.toString() != settingsQuery) input.setText(settingsQuery)
      val watcher = object : android.text.TextWatcher {
        override fun beforeTextChanged(text: CharSequence?, start: Int, count: Int, after: Int) {}
        override fun onTextChanged(text: CharSequence?, start: Int, before: Int, count: Int) {
          settingsQuery = text?.toString().orEmpty()
          filterSettings()
        }
        override fun afterTextChanged(text: android.text.Editable?) {}
      }
      input.addTextChangedListener(watcher)
      input.setTag(AppR.id.settings_search_input, watcher)
      return
    }
    if (preference?.key == "idepref_assistant_appearance_preview") {
      holder.isDividerAllowedAbove = false
      holder.isDividerAllowedBelow = false
      val preview = holder.findViewById(AppR.id.assistant_settings_preview) as androidx.compose.ui.platform.ComposeView
      if (preview.getTag(AppR.id.assistant_settings_preview) != true) {
        preview.setTag(AppR.id.assistant_settings_preview, true)
        preview.setViewCompositionStrategy(androidx.compose.ui.platform.ViewCompositionStrategy.DisposeOnViewTreeLifecycleDestroyed)
        val background = com.google.android.material.color.MaterialColors.getColor(preview, AppR.attr.colorSurface)
        val dark = androidx.core.graphics.ColorUtils.calculateLuminance(background) < 0.5
        preview.setContent { com.tom.rv2ide.artificial.agent.compose.AssistantSettingsPreview(dark) }
      }
      return
    }
    if (preference?.key == "idepref_editor_preview" || preference?.key == "idepref_tools_notice") {
      holder.isDividerAllowedAbove = false
      holder.isDividerAllowedBelow = false
      holder.findViewById(AppR.id.settings_notice_surface)?.background =
          android.graphics.drawable.GradientDrawable().apply {
            setColor(com.google.android.material.color.MaterialColors.getColor(
                holder.itemView, AppR.attr.colorSurfaceContainerLow))
            cornerRadius = 12f * resources.displayMetrics.density
          }
      (holder.findViewById(AppR.id.settings_editor_code) as? android.widget.TextView)?.textSize =
          com.tom.rv2ide.preferences.internal.EditorPreferences.fontSize.let {
            if (it.isFinite()) it.coerceIn(6f, 32f) else 14f
          }
      return
    }
    val category = preference is PreferenceCategory
    val toggle = preference?.key in COLLAPSIBLE_GROUPS
    holder.isDividerAllowedAbove = !category && !toggle
    holder.isDividerAllowedBelow = !category && !toggle
    holder.itemView.apply {
      minimumHeight = resources.getDimensionPixelSize(
          if (category) AppR.dimen.acs_ui_space_xl else if (toggle) AppR.dimen.acs_ui_touch_target
          else AppR.dimen.acs_ui_preference_min_height)
      val side = resources.getDimensionPixelSize(AppR.dimen.acs_ui_page_padding)
      val vertical = resources.getDimensionPixelSize(AppR.dimen.acs_ui_space_sm)
      setPaddingRelative(side, if (category && position > 0) vertical * 2 else vertical,
          side, if (category) vertical / 2 else vertical)
      if (category) background = null
      else if (preference?.key in setOf("idepref_appearance_preview", "idepref_assistant_current_model")) {
        background = android.graphics.drawable.GradientDrawable().apply {
          setColor(com.google.android.material.color.MaterialColors.getColor(holder.itemView, AppR.attr.colorSurfaceContainerLow))
          cornerRadius = 12f * resources.displayMetrics.density
        }
      } else {
        val backgroundValue = android.util.TypedValue()
        context.theme.resolveAttribute(android.R.attr.selectableItemBackground, backgroundValue, true)
        setBackgroundResource(backgroundValue.resourceId)
      }
    }
    (holder.findViewById(android.R.id.title) as? android.widget.TextView)?.apply {
      setTextAppearance(if (category || toggle) AppR.style.acs_ui_text_settings_caption
          else AppR.style.acs_ui_text_settings_body)
      typeface = android.graphics.Typeface.create("sans-serif",
          if (category || toggle) android.graphics.Typeface.BOLD else android.graphics.Typeface.NORMAL)
      setTextColor(com.google.android.material.color.MaterialColors.getColor(this,
          if (category || toggle) AppR.attr.colorPrimary else AppR.attr.colorOnSurface))
      isSingleLine = false
    }
    (holder.findViewById(android.R.id.summary) as? android.widget.TextView)
        ?.setTextAppearance(AppR.style.acs_ui_text_settings_caption)
    holder.findViewById(AppR.id.icon_frame)?.let { iconFrame ->
      iconFrame.visibility = if (preference?.icon == null) View.GONE else View.VISIBLE
      iconFrame.background = android.graphics.drawable.GradientDrawable().apply {
        setColor(com.google.android.material.color.MaterialColors.getColor(
            iconFrame, AppR.attr.colorSurfaceContainerLow))
        cornerRadius = 10f * resources.displayMetrics.density
      }
    }
    val summaryView = holder.findViewById(android.R.id.summary) as? android.widget.TextView
    val value = when (preference?.key) {
      "idepref_gradle_mirror" -> {
        summaryView?.setText(AppR.string.build_settings_mirror_summary)
        com.tom.rv2ide.templates.GradleMirror.byId(
            com.tom.rv2ide.preferences.internal.BuildPreferences.gradleMirrorId)?.label
            ?: getString(AppR.string.idepref_gradle_mirror_auto)
      }
      com.tom.rv2ide.preferences.internal.EditorPreferences.FONT_SIZE,
      com.tom.rv2ide.preferences.internal.EditorPreferences.USE_CUSTOM_FONT,
      com.tom.rv2ide.preferences.internal.EditorPreferences.COLOR_SCHEME,
      com.tom.rv2ide.preferences.internal.EditorPreferences.TAB_SIZE -> {
        summaryView?.visibility = View.GONE
        preference.summary
      }
      "chat_mode" -> {
        summaryView?.setText(AppR.string.settings_tools_mode_summary)
        com.tom.rv2ide.artificial.agent.PrefsChatModeStore(requireContext()).get().label
      }
      "permission_mode" -> {
        summaryView?.setText(AppR.string.settings_tools_permission_summary)
        when (requireContext().getSharedPreferences("ai_agent_tools", 0)
            .getString("permission_mode", "confirm")) {
          "auto" -> getString(AppR.string.settings_tools_permission_auto)
          "readonly" -> getString(AppR.string.settings_tools_permission_readonly)
          else -> getString(AppR.string.settings_tools_permission_confirm)
        }
      }
      "shell_backend" -> {
        summaryView?.visibility = View.GONE
        requireContext().getSharedPreferences("ai_agent_tools", 0)
            .getString("shell_backend", "termux").let {
              when (it) { "shizuku" -> "Shizuku"; "root" -> "Root"; "ssh" -> "SSH"; else -> "Termux" }
            }
      }
      "refusal_recovery_max_attempts" -> {
        summaryView?.setText(AppR.string.settings_tools_attempts_summary)
        getString(AppR.string.settings_tools_attempts_value,
            requireContext().getSharedPreferences("ai_agent_tools", 0)
                .getInt("refusal_recovery_max_attempts", 3).coerceIn(1, 5))
      }
      "assistant_theme_preset_pref", "assistant_ui_text_size_pref", "assistant_ui_card_scale_pref" -> {
        summaryView?.visibility = View.GONE
        preference.summary
      }
      "sub_agent_slot" -> {
        summaryView?.visibility = View.GONE
        val slot = com.tom.rv2ide.artificial.agent.AgentToolSettings(requireContext()).getSubAgentSlot()
        val index = com.tom.rv2ide.artificial.agent.ProviderConfig.SLOT_ORDER.indexOf(slot).coerceAtLeast(0)
        getString(listOf(AppR.string.ai_agent_provider_slot_main, AppR.string.manage_provider_slot_second,
            AppR.string.manage_provider_slot_third, AppR.string.manage_provider_slot_fourth)[index])
      }
      else -> null
    }
    (holder.findViewById(AppR.id.build_settings_value) as? android.widget.TextView)?.apply {
      visibility = if (value.isNullOrBlank()) View.GONE else View.VISIBLE
      text = value
    }
    holder.findViewById(AppR.id.build_settings_chevron)?.rotation =
        if (toggle && preference?.key in expandedGroups) 90f else 0f
    androidx.core.view.ViewCompat.setStateDescription(holder.itemView,
        if (toggle) getString(if (preference?.key in expandedGroups) AppR.string.build_env_expanded
            else AppR.string.build_env_collapsed) else null)
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putStringArrayList(STATE_EXPANDED, ArrayList(expandedGroups))
    outState.putString(STATE_QUERY, settingsQuery)
  }

  private fun addChildren(children: List<IPreference>, pref: PreferenceGroup) {
    for (child in children) {
      val preference = child.onCreateView(requireContext())
      if (isCompactSettings) {
        if (child.key in COLLAPSIBLE_GROUPS) {
          val group = child as IPreferenceGroup
          val expanded = child.key in expandedGroups
          val titles = when (child.key) {
            "idepref_build_more" -> AppR.string.build_settings_more to AppR.string.build_settings_less
            "idepref_editor_more" -> AppR.string.settings_editor_more to AppR.string.settings_editor_less
            "idepref_tools_more" -> AppR.string.settings_tools_more to AppR.string.settings_tools_less
            "idepref_root_more" -> AppR.string.settings_root_more to AppR.string.settings_root_less
            else -> AppR.string.settings_assistant_more to AppR.string.settings_assistant_less
          }
          val entries = group.children.map { item ->
            item.onCreateView(requireContext()).also { entry ->
              configureSettingsEntry(entry)
              if (item is IPreferenceScreen) {
                entry.fragment = IDEPreferencesFragment::class.java.name
                entry.extras.putParcelableArrayList(EXTRA_CHILDREN, ArrayList(item.children))
                entry.extras.putInt(EXTRA_TITLE, item.title)
              }
              entry.extras.putBoolean(EXTRA_COMPACT, true)
              entry.isVisible = expanded
            }
          }
          collapsibleEntries[group.key] = entries
          val toggle = androidx.preference.Preference(requireContext()).apply {
            key = group.key
            setTitle(if (expanded) titles.second else titles.first)
            isPersistent = false
          }
          configureSettingsEntry(toggle)
          toggle.setOnPreferenceClickListener {
            val show = if (group.key in expandedGroups) {
              expandedGroups.remove(group.key)
              false
            } else {
              expandedGroups.add(group.key)
              true
            }
            entries.forEach { it.isVisible = show }
            toggle.setTitle(if (show) titles.second else titles.first)
            true
          }
          pref.addPreference(toggle)
          entries.forEach { pref.addPreference(it) }
          continue
        }
        configureSettingsEntry(preference)
      }
      if (child is IPreferenceScreen) {
        preference.fragment = IDEPreferencesFragment::class.java.name
        preference.extras.putParcelableArrayList(EXTRA_CHILDREN, ArrayList(child.children))
        preference.extras.putInt(EXTRA_TITLE, child.title)
        preference.extras.putBoolean(EXTRA_COMPACT, isCompactSettings)
        pref.addPreference(preference)
        continue
      }

      if (child is IPreferenceGroup) {
        pref.addPreference(preference as PreferenceCategory)
        addChildren(child.children, preference)
        continue
      }

      pref.addPreference(preference)
    }
  }

  companion object {
    const val EXTRA_CHILDREN = "ide.preferences.fragment.children"
    private const val STATE_EXPANDED = "expanded_settings_groups"
    private const val STATE_QUERY = "settings_search_query"
    private const val EXTRA_TITLE = "ide.preferences.fragment.title"
    private const val EXTRA_COMPACT = "ide.preferences.fragment.compact"
    private val COLLAPSIBLE_GROUPS = setOf("idepref_build_more", "idepref_editor_more", "idepref_tools_more",
        "idepref_root_more", "idepref_assistant_more")
  }
}