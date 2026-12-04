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
  private var moreBuildSettingsExpanded = false
  private val isBuildSettings get() = children.any { it.key == "idepref_build_tools" }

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
      if (isBuildSettings) {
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
    moreBuildSettingsExpanded = savedInstanceState?.getBoolean(STATE_BUILD_MORE) ?: false

    preferenceScreen.removeAll()
    addChildren(this.children, preferenceScreen)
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
    findPreference<androidx.preference.Preference>("idepref_general")?.summary =
        getString(AppR.string.acs_ui_settings_appearance, theme, mode)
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

    preferenceScreen.removeAll()
    addChildren(this.children, preferenceScreen)
  }

  override fun onCreateAdapter(preferenceScreen: PreferenceScreen): RecyclerView.Adapter<*> {
    return object : PreferenceGroupAdapter(preferenceScreen) {
      override fun onBindViewHolder(holder: PreferenceViewHolder, position: Int) {
        super.onBindViewHolder(holder, position)
        val preference = getItem(position)
        val isCategory = preference is PreferenceCategory
        if (isBuildSettings) {
          bindBuildSettingsRow(holder, preference, position)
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

  private fun configureBuildSettingsEntry(preference: androidx.preference.Preference) {
    preference.layoutResource = AppR.layout.layout_build_settings_preference
    if (preference is PreferenceCategory) {
      preference.widgetLayoutResource = 0
    } else if (preference !is androidx.preference.SwitchPreference) {
      preference.widgetLayoutResource = AppR.layout.layout_build_settings_chevron
    }
  }

  private fun bindBuildSettingsRow(
      holder: PreferenceViewHolder,
      preference: androidx.preference.Preference?,
      position: Int,
  ) {
    val category = preference is PreferenceCategory
    val toggle = preference?.key == "idepref_build_more"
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
    }
    (holder.findViewById(android.R.id.title) as? android.widget.TextView)?.apply {
      setTextAppearance(if (category || toggle) AppR.style.acs_ui_text_caption
          else AppR.style.acs_ui_text_body)
      typeface = android.graphics.Typeface.create("sans-serif-medium", android.graphics.Typeface.BOLD)
      setTextColor(com.google.android.material.color.MaterialColors.getColor(this,
          if (category || toggle) AppR.attr.colorPrimary else AppR.attr.colorOnSurface))
      isSingleLine = false
    }
    (holder.findViewById(android.R.id.summary) as? android.widget.TextView)
        ?.setTextAppearance(AppR.style.acs_ui_text_caption)
    holder.findViewById(AppR.id.icon_frame)?.let { iconFrame ->
      iconFrame.visibility = if (preference?.icon == null) View.GONE else View.VISIBLE
      iconFrame.background = android.graphics.drawable.GradientDrawable().apply {
        setColor(com.google.android.material.color.MaterialColors.getColor(
            iconFrame, AppR.attr.colorSurfaceContainerLow))
        cornerRadius = 10f * resources.displayMetrics.density
      }
    }
    val mirror = preference?.key == "idepref_gradle_mirror"
    holder.findViewById(AppR.id.build_settings_value)?.let { value ->
      value.visibility = if (mirror) View.VISIBLE else View.GONE
      if (mirror) {
        (value as android.widget.TextView).text =
            com.tom.rv2ide.templates.GradleMirror.byId(
                com.tom.rv2ide.preferences.internal.BuildPreferences.gradleMirrorId)?.label
                ?: getString(AppR.string.idepref_gradle_mirror_auto)
        (holder.findViewById(android.R.id.summary) as android.widget.TextView)
            .setText(AppR.string.build_settings_mirror_summary)
      }
    }
    holder.findViewById(AppR.id.build_settings_chevron)?.rotation =
        if (toggle && moreBuildSettingsExpanded) 90f else 0f
    androidx.core.view.ViewCompat.setStateDescription(holder.itemView,
        if (toggle) getString(if (moreBuildSettingsExpanded) AppR.string.build_env_expanded
            else AppR.string.build_env_collapsed) else null)
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putBoolean(STATE_BUILD_MORE, moreBuildSettingsExpanded)
  }

  private fun addChildren(children: List<IPreference>, pref: PreferenceGroup) {
    for (child in children) {
      val preference = child.onCreateView(requireContext())
      if (isBuildSettings) {
        if (child.key == "idepref_build_more") {
          val group = child as IPreferenceGroup
          val entries = group.children.map { item ->
            item.onCreateView(requireContext()).also { entry ->
              configureBuildSettingsEntry(entry)
              if (item is IPreferenceScreen) {
                entry.fragment = IDEPreferencesFragment::class.java.name
                entry.extras.putParcelableArrayList(EXTRA_CHILDREN, ArrayList(item.children))
                entry.extras.putInt(EXTRA_TITLE, item.title)
              }
              entry.isVisible = moreBuildSettingsExpanded
            }
          }
          val toggle = androidx.preference.Preference(requireContext()).apply {
            key = group.key
            setTitle(if (moreBuildSettingsExpanded) AppR.string.build_settings_less
                else AppR.string.build_settings_more)
            isPersistent = false
          }
          configureBuildSettingsEntry(toggle)
          toggle.setOnPreferenceClickListener {
            moreBuildSettingsExpanded = !moreBuildSettingsExpanded
            entries.forEach { it.isVisible = moreBuildSettingsExpanded }
            toggle.setTitle(if (moreBuildSettingsExpanded) AppR.string.build_settings_less
                else AppR.string.build_settings_more)
            true
          }
          pref.addPreference(toggle)
          entries.forEach { pref.addPreference(it) }
          continue
        }
        configureBuildSettingsEntry(preference)
      }
      if (child is IPreferenceScreen) {
        preference.fragment = IDEPreferencesFragment::class.java.name
        preference.extras.putParcelableArrayList(EXTRA_CHILDREN, ArrayList(child.children))
        preference.extras.putInt(EXTRA_TITLE, child.title)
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
    private const val STATE_BUILD_MORE = "build_settings_more"
    private const val EXTRA_TITLE = "ide.preferences.fragment.title"
  }
}