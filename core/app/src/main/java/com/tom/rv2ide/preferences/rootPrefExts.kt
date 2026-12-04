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

import com.tom.rv2ide.resources.R.string
import kotlinx.parcelize.Parcelize

internal fun IDEPreferences.addRootPreferences() {
  addPreference(SettingsSearchEntry())
  addPreference(SettingsAppearanceEntry())
  addPreference(ConfigurationPreferences())
  addPreference(AssistantConfigurationPreferences())
  addPreference(SettingsMorePreferences())
}

@Parcelize
private class SettingsSearchEntry(
    override val key: String = "idepref_settings_search",
    override val title: Int = com.tom.rv2ide.R.string.settings_root_search,
) : SimplePreference()

@Parcelize
private class SettingsAppearanceEntry(
    override val key: String = "idepref_appearance_preview",
    override val title: Int = com.tom.rv2ide.R.string.settings_root_appearance,
    override val icon: Int? = com.tom.rv2ide.R.drawable.ic_palette,
    override val children: List<IPreference> = InterfaceConfig().children,
) : IPreferenceScreen()

@Parcelize
private class AssistantConfigurationPreferences(
    override val key: String = "idepref_assistant_group",
    override val title: Int = com.tom.rv2ide.R.string.settings_root_assistance,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {
  init { addPreference(AIAgentPreferencesScreen()) }
}

@Parcelize
private class SettingsMorePreferences(
    override val key: String = "idepref_root_more",
    override val title: Int = com.tom.rv2ide.R.string.settings_root_more,
    override val children: List<IPreference> = PrivacyPreferences().children +
        DeveloperOptionsPreferences().children + AboutPreferences().children,
) : IPreferenceGroup()

@Parcelize
class ConfigurationPreferences(
    override val key: String = "idepref_configure",
    override val title: Int = com.tom.rv2ide.R.string.settings_root_workflow,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(GeneralPreferencesScreen())
    addPreference(EditorPreferencesScreen())
    addPreference(BuildAndRunPreferences())
    addPreference(TermuxPreferences())
  }
}

@Parcelize
class PrivacyPreferences(
    override val key: String = "idepref_privacy",
    override val title: Int = string.title_privacy,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(StatPreferencesScreen())
  }
}

@Parcelize
class DeveloperOptionsPreferences(
    override val key: String = "idepref_devOpts",
    override val title: Int = string.title_developer_options,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(DeveloperOptionsScreen())
  }
}

@Parcelize
class AboutPreferences(
    override val key: String = "idepref_category_about",
    override val title: Int = string.about,
    override val children: List<IPreference> = mutableListOf(),
) : IPreferenceGroup() {

  init {
    addPreference(changelog)
    addPreference(checkUpdate)
    addPreference(joinGroup)
    addPreference(about)
  }
}
