/*
 * This file is part of AndroidCodeStudio.
 *
 * Adapted from Aharou (https://github.com/520huxiangli/Aharou),
 * licensed under the GNU General Public License v3.0 or later.
 * Modifications for AndroidCodeStudio are licensed under the same terms.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent.compose.components.independent

import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ColumnScope
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.sizeIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.artificial.agent.compose.components.tools.AdaptiveModalBottomSheet
import com.tom.rv2ide.artificial.agent.compose.compat.AgentMode
import com.tom.rv2ide.artificial.agent.compose.compat.ModelMetadata
import com.tom.rv2ide.artificial.agent.compose.compat.ReasoningEffort
import com.tom.rv2ide.artificial.agent.compose.theme.Radius
import com.tom.rv2ide.artificial.agent.compose.theme.Spacing
import com.tom.rv2ide.artificial.agent.compose.theme.semanticColors
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronDown
import compose.icons.feathericons.Zap
import compose.icons.feathericons.X

/** 会话标题与当前模型共用一个顶栏选择入口。 */
@Composable
internal fun ModelSelector(
    sessionTitle: String,
    provider: ProviderSelectionTarget?,
    providers: List<ProviderSelectionTarget>,
    modelMetadata: Map<String, ModelMetadata>,
    onSelectModel: (String, String) -> Unit,
    modifier: Modifier = Modifier,
    forceOpenSheet: Boolean = false,
    onSelectSuccessInOnboarding: (() -> Unit)? = null,
    onSheetDismiss: (() -> Unit)? = null
) {
    var showSheet by remember { mutableStateOf(false) }
    val effectiveShowSheet = showSheet || forceOpenSheet

    val model = provider?.effectiveModel.orEmpty()
    val label = listOfNotNull(provider?.name?.takeIf { it.isNotBlank() && it != model },
        model.takeIf { it.isNotBlank() }).joinToString(" · ").ifBlank { stringResource(R.string.common_model) }
    val description = stringResource(com.tom.rv2ide.R.string.acs_model_selector, label)
    Row(
        modifier = modifier.heightIn(min = 48.dp)
            .clip(RoundedCornerShape(Radius.sm))
            .clickable(onClickLabel = stringResource(R.string.common_model)) { showSheet = true }
            .semantics { contentDescription = description }
            .padding(horizontal = Spacing.sm),
        verticalAlignment = Alignment.CenterVertically,
    ) {
        Column(Modifier.weight(1f).padding(vertical = Spacing.xs)) {
            Text(sessionTitle, style = MaterialTheme.typography.titleSmall,
                fontWeight = FontWeight.SemiBold, maxLines = 1, overflow = TextOverflow.Ellipsis)
            Text(model.ifBlank { stringResource(R.string.common_model) }, style = MaterialTheme.typography.labelSmall,
                color = MaterialTheme.colorScheme.onSurfaceVariant, maxLines = 1, overflow = TextOverflow.Ellipsis)
        }
        Icon(FeatherIcons.ChevronDown, contentDescription = null,
            modifier = Modifier.padding(start = Spacing.xs).size(14.dp), tint = MaterialTheme.colorScheme.onSurfaceVariant)
    }

    if (effectiveShowSheet) {
        ModelSheet(
            providers = providers,
            currentProviderId = provider?.id ?: "",
            currentModel = provider?.effectiveModel ?: "",
            modelMetadata = modelMetadata,
            onSelect = { pId, model ->
                onSelectModel(pId, model)
                showSheet = false
                onSelectSuccessInOnboarding?.invoke()
            },
            onDismiss = {
                showSheet = false
                onSheetDismiss?.invoke()
            }
        )
    }
}

// 选择器的横向留白要克制：单行工具栏要同时装下两个选择器和 4 个操作键，
// 而 354dp 宽的屏上整行只有约 304dp 可用，留白一放宽就会溢出成两行。
internal val ComposerSelectorHorizontalPadding = 4.dp
internal val ComposerSelectorChevronGap = 2.dp

@Composable
internal fun ModeSelector(mode: AgentMode, label: String, onChange: (AgentMode) -> Unit) {
    var showSheet by remember { mutableStateOf(false) }
    val color = when (mode) {
        AgentMode.PLAN -> MaterialTheme.colorScheme.primaryContainer
        AgentMode.AUTO -> MaterialTheme.colorScheme.error
        AgentMode.BUILD -> MaterialTheme.semanticColors.success
    }
    val textColor = when (mode) {
        AgentMode.PLAN -> MaterialTheme.colorScheme.onPrimaryContainer
        AgentMode.AUTO -> MaterialTheme.colorScheme.onError
        AgentMode.BUILD -> MaterialTheme.semanticColors.onSuccess
    }
    val description = stringResource(when (mode) {
        AgentMode.BUILD -> com.tom.rv2ide.R.string.acs_ui_assistant_build
        AgentMode.PLAN -> com.tom.rv2ide.R.string.acs_ui_assistant_plan
        AgentMode.AUTO -> com.tom.rv2ide.R.string.acs_ui_assistant_auto
    })
    Box(Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
        .clickable { showSheet = true }
        .semantics { contentDescription = description }, contentAlignment = Alignment.Center) {
        Row(Modifier.background(color, CircleShape).padding(horizontal = ComposerSelectorHorizontalPadding, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically) {
            Text(label, maxLines = 1, color = textColor,
                style = MaterialTheme.typography.labelMedium, fontWeight = FontWeight.Bold)
            Icon(FeatherIcons.ChevronDown, contentDescription = null, tint = textColor,
                modifier = Modifier.padding(start = ComposerSelectorChevronGap).size(12.dp))
        }
    }
    if (showSheet) {
        ComposerChoiceSheet(stringResource(R.string.ai_agent_chat_mode_title), { showSheet = false }) {
            AgentMode.entries.forEach { candidate ->
                ComposerChoiceRow(stringResource(candidate.labelRes()), candidate == mode, onClick = {
                    showSheet = false
                    onChange(candidate)
                })
            }
        }
    }
}

internal fun AgentMode.labelRes(): Int = when (this) {
    AgentMode.BUILD -> com.tom.rv2ide.R.string.acs_composer_build
    AgentMode.PLAN -> com.tom.rv2ide.R.string.acs_composer_plan
    AgentMode.AUTO -> com.tom.rv2ide.R.string.acs_composer_auto
}

/**
 * 思考强度选择器：紧凑文本入口，点击弹出底部档位选择。
 * [availableEfforts] 由调用方按当前模型元数据生成，元数据未命中时给出全部档位。
 */
@Composable
internal fun ReasoningEffortSelector(
    effort: ReasoningEffort,
    label: String,
    availableEfforts: List<ReasoningEffort>,
    onChange: (ReasoningEffort) -> Unit,
    enabled: Boolean
) {
    var showSheet by remember { mutableStateOf(false) }
    Box {
        val description = stringResource(com.tom.rv2ide.R.string.acs_ui_assistant_reasoning, stringResource(effort.labelRes()))
        Row(
            verticalAlignment = Alignment.CenterVertically,
            modifier = Modifier.sizeIn(minWidth = 48.dp, minHeight = 48.dp)
                .clip(RoundedCornerShape(Radius.sm))
                .clickable(enabled = enabled) { showSheet = true }
                .semantics { contentDescription = description }
                .padding(horizontal = ComposerSelectorHorizontalPadding)
        ) {
            val tint = if (enabled) MaterialTheme.colorScheme.onSurfaceVariant else MaterialTheme.colorScheme.onSurfaceVariant.copy(alpha = 0.38f)
            Text(label, style = MaterialTheme.typography.labelMedium, color = tint, maxLines = 1)
            Icon(FeatherIcons.ChevronDown, contentDescription = null,
                modifier = Modifier.padding(start = ComposerSelectorChevronGap).size(12.dp), tint = tint)
        }
    }

    if (showSheet) {
        ComposerChoiceSheet(stringResource(R.string.chat_reasoning_effort), { showSheet = false }) {
            availableEfforts.forEach { candidate ->
                ComposerChoiceRow(stringResource(candidate.labelRes()), candidate == effort, FeatherIcons.Zap) {
                    showSheet = false
                    onChange(candidate)
                }
            }
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
internal fun ComposerChoiceSheet(title: String, onDismiss: () -> Unit, content: @Composable ColumnScope.() -> Unit) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg).padding(bottom = Spacing.xl)) {
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Text(title, modifier = Modifier.weight(1f), style = MaterialTheme.typography.titleMedium,
                    fontWeight = FontWeight.Bold, color = MaterialTheme.colorScheme.onSurface)
                IconButton(onClick = onDismiss, modifier = Modifier.size(48.dp)) {
                    Icon(FeatherIcons.X, stringResource(R.string.common_close), modifier = Modifier.size(20.dp))
                }
            }
            content()
        }
    }
}

@Composable
private fun ComposerChoiceRow(label: String, selected: Boolean, icon: ImageVector? = null, onClick: () -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp).clip(RoundedCornerShape(Radius.sm))
        .selectable(selected = selected, role = Role.RadioButton, onClick = onClick)
        .padding(horizontal = Spacing.md, vertical = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
        icon?.let {
            Icon(it, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurfaceVariant)
            Spacer(Modifier.width(Spacing.md))
        }
        Text(label, modifier = Modifier.weight(1f), style = MaterialTheme.typography.bodyLarge,
            color = if (selected) MaterialTheme.colorScheme.primary else MaterialTheme.colorScheme.onSurface,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (selected) {
            Icon(FeatherIcons.Check, contentDescription = null, modifier = Modifier.size(20.dp),
                tint = MaterialTheme.colorScheme.primary)
        }
    }
}

internal fun ReasoningEffort.labelRes(): Int = when (this) {
    ReasoningEffort.DEFAULT -> R.string.ai_assistant_reasoning_auto
    ReasoningEffort.NONE -> com.tom.rv2ide.R.string.acs_composer_reasoning_off
    ReasoningEffort.LOW -> R.string.chat_reasoning_effort_low
    ReasoningEffort.MEDIUM -> R.string.chat_reasoning_effort_medium
    ReasoningEffort.HIGH -> R.string.chat_reasoning_effort_high
    ReasoningEffort.XHIGH -> R.string.chat_reasoning_effort_xhigh
    ReasoningEffort.MAX -> R.string.chat_reasoning_effort_max
}

/**
 * 模型选择弹窗：复用设置页默认模型的 [ModelSelectionSheet]（iOS 胶囊搜索框、提供商分组卡片、能力 Tag）。
 */
@Composable
internal fun ModelSheet(
    providers: List<ProviderSelectionTarget>,
    currentProviderId: String,
    currentModel: String,
    modelMetadata: Map<String, ModelMetadata>,
    onSelect: (String, String) -> Unit,
    onDismiss: () -> Unit
) {
    ModelSelectionSheet(
        title = stringResource(R.string.common_model),
        noModelsText = stringResource(R.string.chat_no_models_hint),
        providers = providers,
        currentProviderId = currentProviderId,
        currentModel = currentModel,
        modelMetadata = modelMetadata,
        onSelect = onSelect,
        onClear = null,
        onDismiss = onDismiss
    )
}
