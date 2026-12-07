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

package com.tom.rv2ide.artificial.agent.compose.components.tools

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.ExperimentalLayoutApi
import androidx.compose.foundation.layout.FlowRow
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.selection.toggleable
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.KeyboardOptions
import androidx.compose.foundation.verticalScroll
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.Checkbox
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.RadioButton
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateMapOf
import androidx.compose.runtime.remember
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.input.ImeAction
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.unit.dp
import com.tom.rv2ide.artificial.agent.compose.compat.AppTextField
import com.tom.rv2ide.artificial.agent.compose.compat.PendingUserQuestion
import com.tom.rv2ide.artificial.agent.compose.compat.QuestionItem
import com.tom.rv2ide.artificial.agent.compose.compat.SingleAnswer
import com.tom.rv2ide.artificial.agent.compose.compat.UserQuestionAnswer
import com.tom.rv2ide.artificial.agent.compose.theme.Radius
import com.tom.rv2ide.artificial.agent.compose.theme.Spacing
import com.tom.rv2ide.resources.R
import compose.icons.FeatherIcons
import compose.icons.feathericons.Folder
import compose.icons.feathericons.Lock
import compose.icons.feathericons.MessageCircle
import compose.icons.feathericons.X

/** 「其他」选项在选中集合内的内部哨兵：用 AI 不可能传出的控制字符前缀，避免与预设选项 label 撞车。 */
private const val OTHER_SENTINEL = "\u0000__other__"

/** 面板文案。TODO(i18n)：Aharou 用 `R.string.ask_*` / `common_*`，ACS 侧先用常量，待统一换资源。 */
/**
 * 面板文案。
 *
 * <p>取值走 ACS 的字符串资源（`R.string.compose_ask_*`），不再内联中文字面量——内联会让这一屏
 * 无法随系统语言切换。用 `@Composable` 访问器而不是把 `stringResource` 散到各调用点：
 * 属性名与原来一一对应，调用点一行都不用改，迁移 diff 只有这一个对象。
 */
private object AskStrings {
  val TITLE: String @Composable get() = stringResource(R.string.compose_ask_title)
  val SUPPLEMENT: String @Composable get() = stringResource(R.string.compose_ask_supplement)
  val CONFIRM: String @Composable get() = stringResource(R.string.compose_ask_confirm)
  val CUSTOM_ANSWER: String @Composable get() = stringResource(R.string.compose_ask_custom_answer)
  val INPUT_HINT: String @Composable get() = stringResource(R.string.compose_ask_input_hint)
  val OTHER: String @Composable get() = stringResource(R.string.compose_ask_other)
}

/**
 * AI 向用户提问的面板：展示 1-4 个结构化问题，每个带 2-4 个预设选项 + 一个「其他」自由输入选项。
 *
 * <p>由宿主 Dialog 限制可用高度，问题列表占用剩余空间并单独滚动，底部操作栏始终可见。
 *
 * <p><b>与 ACS `ask_user_question` 工具的接线</b>（宿主在做，不在本组件内）：
 * ACS 的提问契约是阻塞式的一进一出——`ToolSettingsPort.askUserQuestion(List<Question>)` →
 * `List<String>`（与问题等长，多选以逗号连接，见 `AskUserQuestionTool.renderAnswers`）。
 * 宿主把它接到本面板时走 compat 提供的两个适配函数：
 * 1. 进：`questions.toPendingUserQuestion(id)` → 本面板的 [question]；
 * 2. 出：[onConfirm] 收到的 [UserQuestionAnswer] 经 `toAnswerList()` 转回 `List<String>`。
 * 于是「选中的 label」「其它」的自由文本都按 ACS 既有语义回填（自由文本优先于 label）。
 *
 * @param question 待回答的问题请求。
 * @param onConfirm 用户点击确认后回传答案。
 * @param onSkip 用户点击「补充」「保持未绑定」或标题关闭，沿用宿主的取消回答路径。
 */
@OptIn(ExperimentalLayoutApi::class)
@Composable
internal fun AskUserQuestionPanel(
    question: PendingUserQuestion,
    onConfirm: (UserQuestionAnswer) -> Unit,
    onSkip: () -> Unit,
) {
  // 每个问题的已选 label 集合
  val selectedMap =
      remember(question.id) {
        mutableStateMapOf<Int, MutableList<String>>().apply {
          question.questions.forEachIndexed { idx, _ -> this[idx] = mutableStateListOf() }
        }
      }
  // 每个问题的「其他」自由文本
  val customTexts =
      remember(question.id) {
        mutableStateMapOf<Int, String>().apply {
          question.questions.forEachIndexed { idx, _ -> this[idx] = "" }
        }
      }
  val colors = MaterialTheme.colorScheme
  Column(modifier = Modifier.fillMaxWidth()) {
    Row(
        modifier = Modifier.fillMaxWidth().padding(start = Spacing.lg, end = Spacing.sm, top = Spacing.md, bottom = Spacing.md),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.md)) {
      Surface(color = colors.primaryContainer, shape = RoundedCornerShape(Radius.mdLarge)) {
        Icon(
            imageVector = if (question.isProjectBinding) FeatherIcons.Folder else FeatherIcons.MessageCircle,
            contentDescription = null,
            tint = colors.onPrimaryContainer,
            modifier = Modifier.padding(Spacing.sm).size(20.dp))
      }
      Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
        Text(
            text = if (question.isProjectBinding) stringResource(com.tom.rv2ide.R.string.acs_assistant_bind_project) else AskStrings.TITLE,
            style = MaterialTheme.typography.titleMedium,
            color = colors.onSurface,
            fontWeight = FontWeight.SemiBold)
        Text(
            text = stringResource(if (question.isProjectBinding) com.tom.rv2ide.R.string.acs_assistant_bind_subtitle else com.tom.rv2ide.R.string.acs_assistant_question_subtitle),
            style = MaterialTheme.typography.labelSmall,
            color = colors.onSurfaceVariant)
      }
      IconButton(onClick = onSkip, modifier = Modifier.size(48.dp)) {
        Icon(
            imageVector = FeatherIcons.X,
            contentDescription = stringResource(R.string.common_close),
            tint = colors.onSurfaceVariant,
            modifier = Modifier.size(20.dp))
      }
    }

    Column(
        modifier = Modifier.weight(1f, fill = false).verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.lg)) {
      question.questions.forEachIndexed { idx, q ->
        QuestionCard(
            item = q,
            selected = selectedMap[idx] ?: mutableListOf(),
            customText = customTexts[idx] ?: "",
            onSelectionChanged = { newSelection ->
              selectedMap[idx] = newSelection.toMutableList()
            },
            onCustomTextChanged = { customTexts[idx] = it },
            isProjectBinding = question.isProjectBinding)
      }
    }

    // 操作区不参与滚动；窄窗口时按钮换行，拒绝入口始终可见。
    Spacer(Modifier.height(Spacing.md))
    HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
    Column(
        modifier = Modifier.fillMaxWidth().padding(Spacing.lg),
        verticalArrangement = Arrangement.spacedBy(Spacing.md)) {
      if (question.isProjectBinding) {
        Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
          Icon(FeatherIcons.Lock, contentDescription = null, tint = colors.onSurfaceVariant, modifier = Modifier.size(12.dp))
          Text(
              text = stringResource(com.tom.rv2ide.R.string.acs_assistant_bind_scope),
              style = MaterialTheme.typography.labelSmall,
              color = colors.onSurfaceVariant)
        }
      }
      FlowRow(
          modifier = Modifier.fillMaxWidth(),
          horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
          verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        OutlinedButton(
            onClick = onSkip,
            modifier = Modifier.widthIn(min = 128.dp).weight(if (question.isProjectBinding) 1.4f else 1f).heightIn(min = 48.dp),
            shape = RoundedCornerShape(Radius.mdLarge),
            border = BorderStroke(1.dp, colors.outlineVariant),
            contentPadding = PaddingValues(horizontal = Spacing.sm, vertical = Spacing.sm),
            colors = ButtonDefaults.outlinedButtonColors(contentColor = colors.onSurface)) {
          Text(
              text = if (question.isProjectBinding) stringResource(com.tom.rv2ide.R.string.acs_assistant_keep_unbound) else AskStrings.SUPPLEMENT,
              style = MaterialTheme.typography.labelMedium,
              textAlign = TextAlign.Center)
        }
        Button(
            enabled = !question.isProjectBinding || selectedMap[0]?.isNotEmpty() == true,
            modifier = Modifier.widthIn(min = 96.dp).weight(1f).heightIn(min = 48.dp),
            shape = RoundedCornerShape(Radius.mdLarge),
            contentPadding = PaddingValues(horizontal = Spacing.sm, vertical = Spacing.sm),
            onClick = {
              val answers =
                  question.questions.mapIndexed { i, q ->
                    val sel = selectedMap[i] ?: emptyList<String>()
                    val custom =
                        customTexts[i]?.takeIf {
                          it.isNotBlank() && OTHER_SENTINEL in sel
                        }
                    SingleAnswer(
                        question = q.question,
                        selected = sel.filter { it != OTHER_SENTINEL },
                        customText = custom)
                  }
              onConfirm(UserQuestionAnswer(answers))
            }) {
          Text(
              text = if (question.isProjectBinding) stringResource(com.tom.rv2ide.R.string.acs_assistant_bind_confirm) else AskStrings.CONFIRM,
              style = MaterialTheme.typography.labelMedium,
              textAlign = TextAlign.Center)
        }
      }
    }
  }
}

/** 单个问题的卡片区域。 */
@Composable
private fun QuestionCard(
    item: QuestionItem,
    selected: List<String>,
    customText: String,
    onSelectionChanged: (List<String>) -> Unit,
    onCustomTextChanged: (String) -> Unit,
    isProjectBinding: Boolean,
) {
  val colors = MaterialTheme.colorScheme
  Column {
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surfaceVariant.copy(alpha = 0.5f),
        shape = RoundedCornerShape(Radius.mdLarge)) {
      Column(modifier = Modifier.padding(Spacing.md), verticalArrangement = Arrangement.spacedBy(Spacing.sm)) {
        if (isProjectBinding || item.header.isNotBlank()) {
          Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(Spacing.xs)) {
            Icon(
                imageVector = if (isProjectBinding) FeatherIcons.Lock else FeatherIcons.MessageCircle,
                contentDescription = null,
                tint = colors.primary,
                modifier = Modifier.size(14.dp))
            Text(
                text = if (isProjectBinding) stringResource(com.tom.rv2ide.R.string.acs_assistant_bind_why) else item.header,
                style = MaterialTheme.typography.labelSmall,
                color = colors.primary,
                fontWeight = FontWeight.SemiBold)
          }
        }
        Text(text = item.question, style = MaterialTheme.typography.bodyMedium, color = colors.onSurface)
      }
    }

    Row(
        modifier = Modifier.fillMaxWidth().padding(top = Spacing.lg, bottom = Spacing.sm),
        horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
        verticalAlignment = Alignment.CenterVertically) {
      Text(
          text = stringResource(when {
            isProjectBinding -> com.tom.rv2ide.R.string.acs_assistant_bind_recent
            item.multiSelect -> com.tom.rv2ide.R.string.acs_assistant_question_multi
            else -> com.tom.rv2ide.R.string.acs_assistant_question_single
          }),
          modifier = Modifier.weight(1f),
          style = MaterialTheme.typography.labelSmall,
          color = colors.onSurfaceVariant)
      Text(
          text = if (isProjectBinding) stringResource(com.tom.rv2ide.R.string.acs_assistant_bind_count, item.options.size)
              else stringResource(com.tom.rv2ide.R.string.acs_assistant_question_custom_hint),
          style = MaterialTheme.typography.labelSmall,
          color = colors.onSurfaceVariant,
          modifier = Modifier.weight(1f),
          textAlign = TextAlign.End)
    }

    // 项目只能从最近列表选择；普通提问保留独立的「其他」哨兵。
    val allOptions = item.options.map { it.label } + if (isProjectBinding) emptyList() else listOf(OTHER_SENTINEL)
    Surface(
        modifier = Modifier.fillMaxWidth(),
        color = colors.surfaceVariant.copy(alpha = 0.15f),
        shape = RoundedCornerShape(Radius.lg),
        border = BorderStroke(1.dp, colors.outlineVariant.copy(alpha = 0.6f))) {
      Column(modifier = if (item.multiSelect) Modifier else Modifier.selectableGroup()) {
        allOptions.forEachIndexed { optIdx, label ->
          val isOther = label == OTHER_SENTINEL
          val isSelected = label in selected
          val description = if (isOther) AskStrings.CUSTOM_ANSWER else item.options[optIdx].description
          if (optIdx > 0) HorizontalDivider(color = colors.outlineVariant.copy(alpha = 0.6f))
          Row(
              modifier = Modifier.fillMaxWidth()
                  .background(if (isSelected) colors.primaryContainer else Color.Transparent)
                  .then(if (item.multiSelect) {
                    Modifier.toggleable(value = isSelected, role = Role.Checkbox) { checked ->
                      onSelectionChanged(if (checked) selected + label else selected - label)
                    }
                  } else {
                    Modifier.selectable(selected = isSelected, role = Role.RadioButton) {
                      onSelectionChanged(listOf(label))
                    }
                  })
                  .heightIn(min = 64.dp)
                  .padding(Spacing.md),
              horizontalArrangement = Arrangement.spacedBy(Spacing.sm),
              verticalAlignment = Alignment.CenterVertically) {
            if (isProjectBinding) {
              Icon(FeatherIcons.Folder, contentDescription = null,
                  tint = if (isSelected) colors.primary else colors.onSurfaceVariant,
                  modifier = Modifier.size(18.dp))
            }
            Column(modifier = Modifier.weight(1f), verticalArrangement = Arrangement.spacedBy(Spacing.xs)) {
              Text(
                  text = if (isOther) AskStrings.OTHER else label,
                  style = MaterialTheme.typography.bodyMedium,
                  color = if (isSelected) colors.onPrimaryContainer else colors.onSurface,
                  fontWeight = if (isSelected) FontWeight.SemiBold else FontWeight.Medium)
              if (description.isNotBlank()) {
                Text(text = description, style = MaterialTheme.typography.bodySmall,
                    color = if (isSelected) colors.onPrimaryContainer else colors.onSurfaceVariant)
              }
            }
            if (item.multiSelect) {
              Checkbox(checked = isSelected, onCheckedChange = null, modifier = Modifier.size(20.dp))
            } else {
              RadioButton(selected = isSelected, onClick = null, modifier = Modifier.size(20.dp))
            }
          }
        }
      }
    }

    if (!isProjectBinding && OTHER_SENTINEL in selected) {
      Spacer(Modifier.height(Spacing.sm))
      AppTextField(
          value = customText,
          onValueChange = onCustomTextChanged,
          placeholder = AskStrings.INPUT_HINT,
          modifier = Modifier.fillMaxWidth(),
          textStyle = MaterialTheme.typography.bodySmall,
          singleLine = true,
          keyboardOptions = KeyboardOptions(imeAction = ImeAction.Done))
    }
  }
}
