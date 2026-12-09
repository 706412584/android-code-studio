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

package com.tom.rv2ide.artificial.agent.compose.components.bubbles

import androidx.compose.animation.core.LinearOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.layout.widthIn
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.LocalTextSelectionColors
import androidx.compose.foundation.text.selection.TextSelectionColors
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.IconButtonDefaults
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.CompositionLocalProvider
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.platform.LocalConfiguration
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.tom.rv2ide.artificial.agent.compose.compat.ChevronRotationStyle
import com.tom.rv2ide.artificial.agent.compose.compat.ContentWidth
import com.tom.rv2ide.artificial.agent.compose.compat.ExpandableChevronIcon
import com.tom.rv2ide.artificial.agent.compose.components.markdown.MarkdownContent
import com.tom.rv2ide.artificial.agent.compose.components.markdown.MarkdownRenderCache
import com.tom.rv2ide.artificial.agent.compose.components.markdown.formatTokenCount
import com.tom.rv2ide.artificial.agent.compose.components.style.ChatHairline
import com.tom.rv2ide.artificial.agent.compose.components.style.ChatMetaText
import com.tom.rv2ide.artificial.agent.compose.components.style.ChatMonoPanel
import com.tom.rv2ide.artificial.agent.compose.components.style.ChatStyle
import com.tom.rv2ide.artificial.agent.compose.components.style.LocalChatAppearance
import com.tom.rv2ide.artificial.agent.compose.components.style.chatMutedSurfaceColor
import com.tom.rv2ide.artificial.agent.compose.components.style.chatUserBubbleColor
import com.tom.rv2ide.artificial.agent.compose.components.style.chatUserBubbleTextColor
import com.tom.rv2ide.artificial.agent.compose.components.style.formatClockTime
import com.tom.rv2ide.artificial.agent.compose.components.tools.MessageAttachmentList
import com.tom.rv2ide.artificial.agent.compose.components.tools.MessageImageStrip
import com.tom.rv2ide.artificial.agent.compose.components.tools.ToolMessageBody
import com.tom.rv2ide.artificial.agent.compose.model.AgentUIMessage
import com.tom.rv2ide.artificial.agent.compose.model.MessageRole
import com.tom.rv2ide.artificial.agent.compose.model.ToolRunStatus
import com.tom.rv2ide.artificial.agent.compose.model.hasVisibleContent
import com.tom.rv2ide.artificial.agent.compose.theme.Brand
import com.tom.rv2ide.artificial.agent.compose.theme.Radius
import com.tom.rv2ide.artificial.agent.compose.theme.Spacing
import com.tom.rv2ide.artificial.agent.compose.theme.semanticColors
import compose.icons.FeatherIcons
import compose.icons.feathericons.Check
import compose.icons.feathericons.ChevronLeft
import compose.icons.feathericons.ChevronRight
import compose.icons.feathericons.Clock
import compose.icons.feathericons.Copy
import compose.icons.feathericons.Database
import compose.icons.feathericons.MessageSquare
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.RotateCcw
import compose.icons.feathericons.Trash2
import compose.icons.feathericons.Volume2
import compose.icons.feathericons.VolumeX
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlin.math.roundToInt

/** 工具卡片入场时长（ms）与上浮起点：略微下移再淡入到位，只走 draw 层不影响布局。 */
private const val MESSAGE_ENTRY_ANIM_MS = 260
private val MESSAGE_ENTRY_RISE = 10.dp

/** 一轮任务的划分结果：轮起点 + 轮内所有助手消息（1 轮 n 步）+ 轮末那条。 */
private data class AgentTurn(
    val startMillis: Long,
    val assistantMessages: List<AgentUIMessage>,
    val endMessage: AgentUIMessage
)

/**
 * 一轮任务内的 token 合计：轮内**每一步**（每次 LLM 调用）的输入/输出/缓存命中求和。
 * 与 [computeTaskDurations] 同挂在轮末那条助手消息下，见 [computeTurnUsage]。
 */
internal data class TurnUsage(
    val inputTokens: Int = 0,
    val outputTokens: Int = 0,
    val cachedInputTokens: Int = 0
)

/**
 * 把消息按「用户消息 → 下一个用户消息之前」切成轮。
 *
 * 轮末判定：其后第一条消息是用户消息，或它就是列表末条且本轮已结束（[lastTurnFinished]，
 * 由 agent 是否空闲给出）。仍在生成中的末轮不计入——耗时与用量都要等本轮收工才成立。
 *
 * 上下文压缩插入的锚点/摘要落在轮内（压缩发生在请求前），若参与划分会把轮起点算到压缩
 * 时刻上，故先剔除。
 *
 * <p><b>ACS 侧数据现状</b>：ACS 的条目模型不携带时间，映射层把 `timestamp` 一律填 0
 * （理由见 `AgentUIMessage.timestamp` 的 KDoc）。因此本函数与 [computeTaskDurations] /
 * [computeTurnUsage] 在 ACS 下会稳定产出空结果（`0 > 0` 恒假），耗时/用量元信息行自然不出现。
 * 保留这两个入口是为了数据源补齐后无需改渲染层。
 */
private fun splitTurns(messages: List<AgentUIMessage>, lastTurnFinished: Boolean): List<AgentTurn> {
    val turnMessages = messages.filter {
        !it.isCompactionMarker && !it.isContextSummary && !it.isCompactionFailure
    }
    if (turnMessages.isEmpty()) return emptyList()
    val turns = mutableListOf<AgentTurn>()
    var turnStart: Long? = null
    var assistants = mutableListOf<AgentUIMessage>()
    turnMessages.forEachIndexed { index, message ->
        when (message.role) {
            MessageRole.USER -> {
                turnStart = message.timestamp
                assistants = mutableListOf()
            }
            MessageRole.ASSISTANT -> {
                val start = turnStart ?: return@forEachIndexed
                assistants += message
                val isTurnEnd = if (index == turnMessages.lastIndex) {
                    lastTurnFinished
                } else {
                    turnMessages[index + 1].role == MessageRole.USER
                }
                if (isTurnEnd) {
                    turns += AgentTurn(start, assistants.toList(), message)
                    assistants = mutableListOf()
                }
            }
            MessageRole.TOOL -> Unit
        }
    }
    return turns
}

/**
 * 每轮任务的总耗时（毫秒）：轮末助手消息落库时刻 − 该轮用户消息发出时刻，即用户按下发送
 * 到本轮 AI 收工的挂钟时间（含工具执行与等待用户授权的时间）。返回「消息 id → 耗时」，
 * 只有轮末的那条助手消息才有条目。
 *
 * <p>ACS 下因两侧时间戳均为 0 恒被 `filter` 滤掉，返回空表（不显示比显示错的好）。
 */
internal fun computeTaskDurations(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, Long> = splitTurns(messages, lastTurnFinished)
    .filter { it.endMessage.timestamp > it.startMillis }
    .associate { it.endMessage.id to (it.endMessage.timestamp - it.startMillis) }

/**
 * 每轮任务的 token 合计：轮内**所有步骤**的输入/输出/缓存命中求和，返回「消息 id → [TurnUsage]」，
 * 同样只有轮末的那条助手消息才有条目。
 *
 * 口径是「这一轮总共花了多少」，不是「这一步花了多少」：一轮里可能调了 n 次模型（工具循环），
 * 逐步显示会把一次任务的开销拆成碎片，中间步骤的数字对用户也没有意义。
 *
 * <p>ACS 下每条消息的 token 字段恒为 0，本表虽然有条目但全为 0；调用点据此判断
 * 「有值才渲染」（见 [AgentMessageItem] 里 `tokenStats` 的 `> 0` 门槛），不会显示 `↑0 ↓0`。
 */
internal fun computeTurnUsage(
    messages: List<AgentUIMessage>,
    lastTurnFinished: Boolean
): Map<String, TurnUsage> = splitTurns(messages, lastTurnFinished).associate { turn ->
    turn.endMessage.id to TurnUsage(
        inputTokens = turn.assistantMessages.sumOf { it.inputTokens },
        outputTokens = turn.assistantMessages.sumOf { it.outputTokens },
        cachedInputTokens = turn.assistantMessages.sumOf { it.cachedInputTokens }
    )
}

/** 任务耗时格式化：不足 1 分钟显示 `12s`，不足 1 小时显示 `2:05`，更长显示 `1:02:05`。 */
internal fun formatTaskDuration(millis: Long): String {
    val totalSeconds = ((millis + 500) / 1000).coerceAtLeast(1)
    val hours = totalSeconds / 3600
    val minutes = (totalSeconds % 3600) / 60
    val seconds = totalSeconds % 60
    val paddedSeconds = seconds.toString().padStart(2, '0')
    return when {
        hours > 0 -> "$hours:${minutes.toString().padStart(2, '0')}:$paddedSeconds"
        minutes > 0 -> "$minutes:$paddedSeconds"
        else -> "${seconds}s"
    }
}

/**
 * 单条消息的缓存命中率：命中缓存的输入 / 总输入（inputTokens 含缓存命中部分），与设置页 Token 统计同口径。
 * 无输入统计或本次未命中缓存时返回 null（不占位，避免把「渠道不报缓存数据」误示为 0% 命中）。
 *
 * <p>ACS 下两侧恒为 0，函数恒返回 null，因此**不会**出现「缓存命中率 0%」这种无意义读数。
 */
internal fun formatCacheHitRate(inputTokens: Int, cachedInputTokens: Int): String? {
    if (inputTokens <= 0 || cachedInputTokens <= 0) return null
    val rate = (cachedInputTokens * 100.0 / inputTokens).coerceAtMost(100.0)
    return "${rate.roundToInt()}%"
}

@Composable
internal fun AgentMessageItem(
    message: AgentUIMessage,
    /** 是否为整段会话最新的一条消息（只有它挂「复制 / 更多」）。用户消息不受此限：每条都常驻
     *  这一排按钮，随时能复制或回退自己发的话；助手消息只挂最新一条，避免历史回复下面吊满
     *  重复按钮把聊天记录割碎。时间戳与用量、耗时属于信息，不受它控制。 */
    showActions: Boolean = false,
    /** 设置页静态预览隐藏用户消息操作，正常对话保持可操作。 */
    showUserActions: Boolean = true,
    liveOutput: String? = null,
    markdownCache: MarkdownRenderCache? = null,
    onRewindClick: ((String) -> Unit)? = null,
    onMoreClick: ((AgentUIMessage) -> Unit)? = null,
    /** 引用当前消息；参数为选中文字（无选区/读取失败时为 null，由上层回退整条消息）。 */
    onQuote: ((String?) -> Unit)? = null,
    onToolToggle: (() -> Unit)? = null,
    /** 工具行展开态的持久化覆盖（null = 尚未手动开关过，按内容类型取默认）；见 [ToolMessageBody]。 */
    toolExpandedOverride: Boolean? = null,
    /** 工具行手动展开/收起时回传新状态，由上层持久化。 */
    onToolExpandedChange: ((Boolean) -> Unit)? = null,
    /** 本 item 内容的外层内边距：工具调用分组展开时由外层面板传入缩进，用于区分层级。 */
    contentPadding: PaddingValues = PaddingValues(0.dp),
    /** 本轮任务总耗时（ms）：仅轮末助手消息非空，见 [computeTaskDurations]。 */
    taskDurationMs: Long? = null,
    /** 本轮任务的 token 合计（1 轮 n 步求和）：仅轮末助手消息非空，见 [computeTurnUsage]。 */
    turnUsage: TurnUsage? = null,
    /** 新消息入场动画延迟（ms）：null 表示历史消息直接显示；非 null 时首次组合延迟后淡入展开。 */
    entryDelayMs: Long? = null,
    /** 长消息分块渲染：非 null 时正文 MarkdownContent 只渲染该片段。
     *  分块之间气泡无缝衔接（首块带思考、末块带操作行与底部圆角），复制按钮仍复制整条 message.content。 */
    contentSlice: String? = null,
    /** 是否为分块的首块（渲染思考块、顶部圆角）；非分块消息恒为 true。 */
    isChunkHeader: Boolean = true,
    /** 是否渲染本条消息自带的思考块。默认 true；整轮折叠把思考抽出为独立过程项时传 false，避免重复。 */
    reasoningVisible: Boolean = true,
    /** 思考过程耗时（ms）：由上层记录的思考实际耗时。 */
    reasoningDurationMs: Long? = null,
    /**
     * 思考块展开态的持久化覆盖；null = 尚未手动开关过，用组件内部状态。
     *
     * <p><b>为什么必须由外部传</b>：组件内部用 `remember` 存展开态，而 LazyColumn 会回收
     * 滚出视口的条目——remember 随之丢失，用户展开的思考块滚动回来后会被缩回。
     * 与 [toolExpandedOverride] 是同一类问题、同一套解法：状态存数据里，不存控件里。
     * [com.tom.rv2ide.artificial.agent.compose.model.AcsMessageMapper] 已为 Thinking 条目
     * 填好 `AgentUIMessage.expanded`，此处透传即可。
     */
    reasoningExpandedOverride: Boolean? = null,
    /** 思考块手动展开/收起时回传**目标状态**（非增量），由上层持久化。 */
    onReasoningExpandedChange: ((Boolean) -> Unit)? = null,
    /** 是否为分块的末块（渲染操作行、底部圆角、与下一条列表 item 的间距）；非分块消息恒为 true。 */
    isChunkFooter: Boolean = true,
    /** 朗读本条回复；null 时不显示朗读按钮（未配置语音合成模型）。 */
    onReadAloud: ((AgentUIMessage) -> Unit)? = null,
    /** 本条是否正在朗读中（按钮变停止图标）。 */
    isReadingAloud: Boolean = false,
    /** 消息变体：本条在当前变体组中的展示位次（0 起）与版本总数；总数 > 1 时气泡下方显示 ‹ n/N ›。 */
    variantPosition: Int = 0,
    variantCount: Int = 1,
    /** 切换到同组的指定位次；null 时不显示切换器。 */
    onVariantSelect: ((Int) -> Unit)? = null,
    /** 删除当前展示的版本；null 时不显示删除入口。 */
    onVariantDelete: (() -> Unit)? = null,
) {
    if (message.isCompactionMarker) {
        // 压缩内部锚点不再渲染分隔线：摘要卡片已提供压缩反馈，避免与卡片重复。
        return
    }

    if (message.isTrace) {
        // ACS 的 TRACE（过程信息：错误提示、模式切换、压缩结果）必须走**独立分支**。
        //
        // <p>映射层把 TRACE 标成 `role = TOOL, toolName = null`（见 AcsMessageMapper），
        // 若落到工具行渲染，就得到一行「🔧 工具」——工具名兜底文案成了唯一可见内容，
        // 真正的错误文本（如「模型请求失败: HTTP 400…」）藏在**点不开**的折叠里：
        // 折叠态由 expandedOverride 驱动，而 TRACE 是 Message 条目，
        // 宿主的 toggleExpanded 三种翻转都不认它，点了没反应。
        // 用户看到的正是「一个空的工具卡片」。
        TraceNoticeRow(message)
        return
    }

    if (message.isContextSummary) {
        CompactionSummaryCard(message, markdownCache)
        return
    }

    if (message.isCompactionFailure) {
        CompactionFailureCard(message)
        return
    }

    if (message.isBackgroundNotification) {
        BackgroundNotificationBar(message)
        return
    }

    val hasReasoning = message.role == MessageRole.ASSISTANT && !message.reasoning.isNullOrEmpty()
    val hasContent = message.content.hasVisibleContent()
    // ACS 的映射层不给附件（AgentUIMessage.attachments 恒为空表），故本项恒为 false：
    // 附件区整块不渲染，而不是渲染一个空容器。
    val hasAttachments = message.attachments.isNotEmpty()
    // 模型直出的图片走附件落库，纯图消息没有正文与思考，同样要展示（不能提前 return）。
    if (message.role == MessageRole.ASSISTANT && !hasContent && !hasReasoning && !hasAttachments) return

    val isUser = message.role == MessageRole.USER
    // 注：原文件此处还有一个 `val chunked = contentSlice != null`，全文件再无引用（Aharou 侧也是死变量）。
    // 未使用的局部变量会触发 Kotlin 编译告警，而本次移植要求新增文件零告警，故直接删掉。
    val screenWidthDp = LocalConfiguration.current.screenWidthDp
    // 用户气泡随文字撑开，最大撑到与 AI 气泡同宽（消息列宽 - 列表两侧 padding）。
    // 大屏下消息列已限宽居中，气泡上限跟着收窄，不能再拿整个屏宽算。
    val maxUserBubbleWidth = remember(screenWidthDp) {
        minOf(screenWidthDp.dp, ContentWidth.readable) - Spacing.lg * 2
    }
    var copied by remember { mutableStateOf(false) }
    // compose-ui 1.7.6 只有 LocalClipboardManager（返回 ClipboardManager）。
    // Aharou 用的 LocalClipboard / Clipboard / setClipEntry 是 Compose UI 1.8 才引入的 API，
    // 本工作树锁 1.7.6，故这里改用 1.7.6 的等价入口 setText(AnnotatedString)。
    // 代价：丢失 ClipData 的 label（"message" 那个标签）——剪贴板内容本身不变，可接受。
    val clipboard = LocalClipboardManager.current
    val copyScope = rememberCoroutineScope()

    // 工具卡片入场：只对本次浏览期间新追加进来的消息播（entryDelayMs 非空），
    // 历史、切页返回、item 回收重挂载都直接显示（谁该入场由 MessageEntryScheduler 定）。
    // 入场只改 alpha 与 translationY（draw 阶段生效），卡片高度从插入那一帧就到位：
    // 用 AnimatedVisibility 的话未入场的卡片完全不占位，每张卡片入场都让列表高度跳一次，
    // 与贴底跟随的 scrollToItem 叠加就是一连串抖动——而那正是这个动画本来要消除的。
    // 现在列表高度只在消息插入时变一次，之后动画全程不碰布局。
    var entered by rememberSaveable(message.id) { mutableStateOf(entryDelayMs == null) }
    LaunchedEffect(message.id) {
        if (entered) return@LaunchedEffect
        val delayMs = entryDelayMs ?: return@LaunchedEffect
        if (delayMs > 0) delay(delayMs)
        entered = true
    }
    val entryProgress by animateFloatAsState(
        targetValue = if (entered) 1f else 0f,
        animationSpec = tween(durationMillis = MESSAGE_ENTRY_ANIM_MS, easing = LinearOutSlowInEasing),
        label = "tool-entry"
    )

    // 超长助手消息由外层面板拆成多条有界 item（拆块）渲染，这里不再做任何限高内滚；
    // 每条分块都视为普通消息的一段：正文按块渲染、思考只在首块、操作行只在末块。
    Column(
        modifier = Modifier
            .fillMaxWidth()
            // 分组成员的层级缩进（见 contentPadding 注释）：加在最外层，卡片自带的分隔细线与
            // 「指令 / 结果」面板都跟着内缩，不会出现分组头与成员行起始位置齐平的观感。
            .padding(contentPadding)
            // LazyColumn 不再统一 spacedBy：末块（或非分块消息）自带与下一条 item 的间距，
            // 相邻分块之间零间距无缝衔接，整段长回复在外观上仍是连续的一整段。
            // 扁平文档流下正文之间没有气泡边框兜底，紧凑排布分清「轮次」。
            .padding(bottom = if (isChunkFooter) Spacing.sm else 0.dp),
        verticalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        // 注：Aharou 在此处按 showSoulHeader 渲染 SoulChatHeaderRow（SOUL.md 身份行）。
        // ACS 无 SOUL 概念、映射层也没有对应数据，故该参数与调用点一并移除，不保留死参数。
        if (hasReasoning && isChunkHeader && reasoningVisible) {
            // 思考默认收起：折叠行只占一行（显示思考的第一行），要看全文手动点开
            ReasoningBubble(
                text = message.reasoning.orEmpty(),
                cache = markdownCache,
                durationMs = reasoningDurationMs,
                // 展开态透传：内部 remember 会被 LazyColumn 的条目回收吃掉（见参数注释）
                expandedOverride = reasoningExpandedOverride,
                onExpandedChange = onReasoningExpandedChange,
                // 流式标记：映射层给仍在生成的 Thinking 设 RUNNING（见 fromThinking）。
                // 展开窗口据此自动跟随末尾（见 ReasoningBubble 的 autoScrollToBottom）。
                live = message.toolStatus == ToolRunStatus.RUNNING,
            )
        }
        if (hasContent || hasAttachments || message.role != MessageRole.ASSISTANT) {
            Column(
                modifier = Modifier.fillMaxWidth(),
                // 助手消息左对齐，用户消息右对齐
                horizontalAlignment = if (isUser) Alignment.End else Alignment.Start
            ) {
                if (hasContent || message.role == MessageRole.TOOL) {
                    Row(
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (message.role == MessageRole.TOOL) {
                            // 工具行自带 1px 细线与状态图标；这里只负责入场动画（只改 draw 层，不动布局）
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .graphicsLayer {
                                        alpha = entryProgress
                                        translationY = (1f - entryProgress) * MESSAGE_ENTRY_RISE.toPx()
                                    }
                            ) {
                                ToolMessageBody(
                                    message = message,
                                    liveOutput = liveOutput,
                                    expandedOverride = toolExpandedOverride,
                                    onExpandedChange = onToolExpandedChange,
                                    onToggle = onToolToggle
                                )
                            }
                        } else if (isUser) {
                            // 用户消息：右对齐浅色药丸 + 深色文字（不再整块主题色反白）。
                            UserBubble(
                                message = message,
                                maxWidth = maxUserBubbleWidth,
                                onQuote = onQuote,
                            )
                        } else {
                            // 助手正文：不套容器，直接铺在页面底色上（文档流）。分块之间只留一个段落间距，
                            // 整条消息看起来仍是连续的一段正文。
                            MessageSelection(onQuote) {
                                CompositionLocalProvider(
                                    LocalTextSelectionColors provides TextSelectionColors(
                                        handleColor = MaterialTheme.colorScheme.primary,
                                        backgroundColor = MaterialTheme.colorScheme.primary.copy(alpha = 0.32f),
                                    )
                                ) {
                                    MarkdownContent(
                                        text = contentSlice ?: message.content,
                                        color = LocalChatAppearance.current.textColor.let {
                                            if (it == Color.Unspecified) MaterialTheme.colorScheme.onSurface else it
                                        },
                                        modifier = Modifier.fillMaxWidth(),
                                        cache = markdownCache,
                                    )
                                }
                            }
                        }
                    }
                }
                if ((isUser || message.role == MessageRole.ASSISTANT) && hasAttachments) {
                    // 图片走横向缩略图条（点击进全屏图集），其余附件仍走纵向行。
                    // 两类分开渲染：混在一条纵向列表里时，三张图的缩略图各占一行，
                    // 会把对话流挤出一屏，而用户其实只想扫一眼自己发了哪几张。
                    val images = message.attachments.filter { it.isImage }
                    val files = message.attachments.filter { !it.isImage }
                    if (images.isNotEmpty()) {
                        MessageImageStrip(attachments = images)
                    }
                    if (files.isNotEmpty()) {
                        MessageAttachmentList(attachments = files)
                    }
                }
                // 气泡下方的元信息行（工具消息不显示）：用户消息每条都常驻「时间 + 复制/回退/更多」，
                // 助手消息只挂整段会话最新的一条，避免每条回复下面都吊一排按钮把聊天记录割碎。
                // 排列固定为「统计（用量/缓存/耗时）→ 复制 → 更多选项」：信息在前，操作入口收在行尾。
                //
                // 用量与耗时按**本轮合计**（1 轮 n 步的所有调用求和）挂在轮末那条助手消息上：
                // 逐步显示会把一次任务的开销拆成碎片，中间步骤的数字对用户也没有意义。
                val tokenStats = turnUsage
                    ?.takeIf { it.inputTokens > 0 || it.outputTokens > 0 }
                    ?.let {
                        val inStr = formatTokenCount(it.inputTokens.toLong())
                        val outStr = formatTokenCount(it.outputTokens.toLong())
                        "↑$inStr ↓$outStr"
                    }
                val cacheHitRate = turnUsage?.let {
                    formatCacheHitRate(it.inputTokens, it.cachedInputTokens)
                }
                val durationText = taskDurationMs?.let { formatTaskDuration(it) }
                val hasMeta = (isUser && message.timestamp > 0L) || tokenStats != null ||
                    cacheHitRate != null || durationText != null
                val actionsVisible = (isUser && showUserActions) || showActions
                if ((hasContent || hasAttachments) && message.role != MessageRole.TOOL && isChunkFooter &&
                    (actionsVisible || hasMeta)
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        val iconTint = MaterialTheme.colorScheme.onSurfaceVariant
                        // 排过内容才补间隔，否则本行首个元素会被凭空缩进一格
                        var emitted = false
                        // 用户消息：时间戳排在复制按钮之前（对齐参考图里气泡下方的「17:55 ⧉」）。
                        // ACS 的映射层不带时间（timestamp 恒 0），此时整块跳过而不是显示 1970 年
                        // 或时区换算出来的假时刻；`emitted` 保持 false，后面的按钮也就不会被多缩进一格。
                        if (isUser && message.timestamp > 0L) {
                            ChatMetaText(text = formatClockTime(message.timestamp))
                            emitted = true
                        }
                        val copyButton: @Composable () -> Unit = {
                            MessageActionIconButton(
                                icon = if (copied) FeatherIcons.Check else FeatherIcons.Copy,
                                contentDescription = if (copied) BubbleStrings.copied else BubbleStrings.copy,
                                tint = iconTint,
                                onClick = {
                                    copyScope.launch {
                                        clipboard.setText(AnnotatedString(message.content))
                                        copied = true
                                    }
                                }
                            )
                        }
                        // 用户消息：复制紧跟时间戳，回退按钮在其后（保持原顺序）
                        if (isUser && actionsVisible) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            if (hasContent) copyButton()
                            if (onRewindClick != null) {
                                MessageActionIconButton(
                                    icon = FeatherIcons.RotateCcw,
                                    contentDescription = BubbleStrings.rewindTitle,
                                    tint = iconTint,
                                    onClick = { onRewindClick(message.id) }
                                )
                            }
                            emitted = true
                        }
                        if (tokenStats != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            ChatMetaText(text = tokenStats)
                            emitted = true
                        }
                        if (cacheHitRate != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            Icon(
                                FeatherIcons.Database,
                                contentDescription = BubbleStrings.cacheHitRate(cacheHitRate),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(12.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            ChatMetaText(text = cacheHitRate)
                            emitted = true
                        }
                        if (durationText != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            Icon(
                                FeatherIcons.Clock,
                                contentDescription = BubbleStrings.taskDuration(durationText),
                                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                                modifier = Modifier.size(13.dp)
                            )
                            Spacer(Modifier.width(2.dp))
                            ChatMetaText(text = durationText)
                            emitted = true
                        }
                        // 助手消息的复制按钮排在「更多选项」左边（统计信息之后）
                        if (!isUser && actionsVisible && hasContent) {
                            if (emitted) Spacer(Modifier.width(Spacing.sm))
                            copyButton()
                            emitted = true
                        }
                        // 朗读紧跟在复制后面：两者都是对这条回复的整体操作
                        if (!isUser && actionsVisible && hasContent && onReadAloud != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            MessageActionIconButton(
                                icon = if (isReadingAloud) FeatherIcons.VolumeX else FeatherIcons.Volume2,
                                contentDescription = if (isReadingAloud) BubbleStrings.stopReadAloud else BubbleStrings.readAloud,
                                tint = if (isReadingAloud) MaterialTheme.colorScheme.primary else iconTint,
                                onClick = { onReadAloud(message) }
                            )
                            emitted = true
                        }
                        // 「更多选项」排在这一行的**最后**：助手消息里它跟在复制按钮后面（先给信息，
                        // 再给操作入口）；用户消息没有统计项，它自然接着回退按钮，间距与按钮组一致。
                        if (actionsVisible && onMoreClick != null) {
                            if (emitted) Spacer(Modifier.width(Spacing.xs))
                            MessageActionIconButton(
                                icon = FeatherIcons.MoreHorizontal,
                                contentDescription = BubbleStrings.moreOptions,
                                tint = iconTint,
                                onClick = { onMoreClick(message) }
                            )
                        }
                    }
                    // 复制成功 1.5s 后恢复图标
                    if (copied) {
                        LaunchedEffect(copied) {
                            delay(1500)
                            copied = false
                        }
                    }
                }
                // 变体切换器：重新生成后的多个回答在气泡下方左右切换，与操作行同处一个右/左对齐列。
                // ACS 侧没有多版本回答（AgentUIMessage.variantCount 恒为 1），`> 1` 的门槛让整块
                // 自然不出现；参数保留以便将来接入变体数据源时不改渲染层。
                if (isChunkFooter && variantCount > 1 && onVariantSelect != null) {
                    MessageVariantSwitcher(
                        position = variantPosition,
                        count = variantCount,
                        onSelect = onVariantSelect,
                        onDelete = onVariantDelete
                    )
                }
            }
        }
    }
}

/**
 * 变体切换器：「‹ n/N ›」+ 删除当前版本，只在该组有多个版本时渲染。
 * 样式对齐消息操作行的小图标按钮，信息用小号弱化字。
 */
@Composable
private fun MessageVariantSwitcher(
    position: Int,
    count: Int,
    onSelect: (Int) -> Unit,
    onDelete: (() -> Unit)?
) {
    Row(verticalAlignment = Alignment.CenterVertically) {
        MessageActionIconButton(
            icon = FeatherIcons.ChevronLeft,
            contentDescription = BubbleStrings.variantPrevious,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            enabled = position > 0,
            onClick = { onSelect(position - 1) }
        )
        ChatMetaText(text = BubbleStrings.variantCounter(position + 1, count))
        MessageActionIconButton(
            icon = FeatherIcons.ChevronRight,
            contentDescription = BubbleStrings.variantNext,
            tint = MaterialTheme.colorScheme.onSurfaceVariant,
            enabled = position < count - 1,
            onClick = { onSelect(position + 1) }
        )
        if (onDelete != null) {
            MessageActionIconButton(
                icon = FeatherIcons.Trash2,
                contentDescription = BubbleStrings.variantDelete,
                tint = MaterialTheme.colorScheme.onSurfaceVariant,
                onClick = onDelete
            )
        }
    }
}

/**
 * 整轮任务折叠头（最外层）：一行「执行中 / 已完成 Xs + 箭头」，点一下展开/收起整轮过程。
 *
 * 收起态用右箭头（ChevronRight），展开态用下箭头（ChevronDown）——与参考图一致；
 * 运行中（[running]）只显示「执行中」，完成后显示本轮耗时。
 */
@Composable
internal fun TurnCollapseHeader(
    running: Boolean,
    durationMs: Long?,
    expanded: Boolean,
    onToggle: () -> Unit,
    modifier: Modifier = Modifier
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .heightIn(min = ChatStyle.toolRowMinHeight)
            .clip(RoundedCornerShape(ChatStyle.panelCorner))
            .clickable(
                onClickLabel = if (expanded) BubbleStrings.collapseAction else BubbleStrings.expand,
                onClick = onToggle
            ),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(
            text = if (running) {
                BubbleStrings.turnRunning
            } else {
                BubbleStrings.turnCompleted(durationMs?.let { formatTaskDuration(it) } ?: "")
            },
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            style = MaterialTheme.typography.labelMedium,
            fontWeight = FontWeight.Medium,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Spacer(Modifier.width(Spacing.xs))
        ExpandableChevronIcon(
            expanded = expanded,
            style = ChevronRotationStyle.RIGHT_DOWN,
            contentDescription = if (expanded) BubbleStrings.collapseAction else BubbleStrings.expand,
            tint = Brand.IconGray,
            size = 18.dp
        )
    }
}

@Composable
private fun MessageActionIconButton(
    icon: ImageVector,
    contentDescription: String,
    tint: Color,
    enabled: Boolean = true,
    onClick: () -> Unit
) {
    IconButton(
        onClick = onClick,
        enabled = enabled,
        modifier = Modifier.size(24.dp),
        colors = IconButtonDefaults.iconButtonColors(contentColor = tint),
    ) {
        Icon(icon, contentDescription = contentDescription, modifier = Modifier.size(14.dp))
    }
}

/**
 * 后台任务完成通知的轻量提示条：不作为普通用户气泡展示，仅以紧凑横条形式告知用户
 * 哪个后台命令结束了、成功与否。从通知文本里提取 <status>/<summary> 字段。
 *
 * 正则提到文件级常量：先在 composable 内构造会在每次重组时重新编译图案，
 * 长会话里后台通知频繁出现时会明显拖慢主线程。
 */
private val BG_STATUS_REGEX = Regex("<status>(.*?)</status>")
private val BG_SUMMARY_REGEX = Regex("<summary>(.*?)</summary>")

@Composable
private fun BackgroundNotificationBar(message: AgentUIMessage) {
    val content = message.content
    val statuses = BG_STATUS_REGEX
        .findAll(content).map { it.groupValues.getOrNull(1)?.trim()?.lowercase() }.filterNotNull().toList()
    val summaries = BG_SUMMARY_REGEX
        .findAll(content).map { it.groupValues.getOrNull(1)?.trim() }.filterNotNull().toList()
    val dotColor = when {
        // status 为 message 的是代理间消息（非失败），用主色；其余非 completed 视为失败。
        statuses.any { it != "completed" && it != "message" } -> MaterialTheme.colorScheme.error
        statuses.any { it == "message" } -> MaterialTheme.colorScheme.primary
        else -> MaterialTheme.semanticColors.success
    }
    val label = when {
        summaries.size <= 1 -> summaries.firstOrNull() ?: BubbleStrings.bgCommandDone
        else -> {
            // 摘要原文由 domain 层生成（同一份还要喂给 AI），这里不按中文标记切字符串取任务名——
            // 换文案或切到英文界面这段解析就废了。多条时只报数量与失败数。
            val failedCount = statuses.count { it != "completed" }
            if (failedCount > 0) {
                BubbleStrings.bgCommandsPartialFailed(summaries.size, failedCount)
            } else {
                BubbleStrings.bgCommandsDone(summaries.size)
            }
        }
    }

    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ChatStyle.toolRowMinHeight),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            Box(
                modifier = Modifier
                    .size(6.dp)
                    .clip(CircleShape)
                    .background(dotColor)
            )
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                maxLines = 2,
                overflow = TextOverflow.Ellipsis
            )
        }
    }
}

/**
 * TRACE 过程信息行：一行「圆点 + 文本」，扁平行 + 弱底面板，与压缩提示同构。
 *
 * <p><b>为什么必须与工具行分开</b>：TRACE 在映射层是 `role = TOOL, toolName = null`，
 * 若走工具行渲染就只剩「🔧 工具」这个兜底标签——错误正文藏在点不开的折叠里，
 * 用户看到一张空卡片。本行直接铺文本，错误信息一眼可见。
 *
 * <p><b>为什么用本地展开态而不是数据里的 expanded</b>：TRACE 是 `Message` 条目，
 * 数据模型里没有展开位，宿主也不提供翻转通道（同 [CompactionSummaryCard]）。
 * 过程信息通常只有一两行，超过折叠阈值时点开看全文即可。
 *
 * <p>⚠️ 开头的行（错误/警告，见宿主 `appendTrace("⚠️ …")`）用 error 色圆点；
 * 其余（模式切换、压缩完成等）用主色，与压缩卡片一致。
 */
@Composable
private fun TraceNoticeRow(message: AgentUIMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    val content = message.content
    val compaction = message.compaction
    val isWarning = compaction?.phase == com.tom.rv2ide.ai.agent.context.CompactionStatus.Phase.FAILED ||
        content.trimStart().startsWith("⚠️")
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .heightIn(min = ChatStyle.toolRowMinHeight)
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm),
            verticalAlignment = Alignment.Top,
        ) {
            if (compaction?.isRunning == true) {
                CircularProgressIndicator(
                    modifier = Modifier.padding(top = 2.dp).size(12.dp),
                    strokeWidth = 1.5.dp,
                )
            } else {
                Box(
                    modifier = Modifier
                        .padding(top = 5.dp)
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(
                            if (isWarning) MaterialTheme.colorScheme.error
                            else MaterialTheme.colorScheme.primary
                        )
                )
            }
            Spacer(Modifier.width(Spacing.sm))
            Text(
                text = content,
                color = MaterialTheme.colorScheme.onSurfaceVariant,
                style = MaterialTheme.typography.bodySmall,
                // 折叠态限 4 行：错误消息常含长 URL/JSON，不限会整屏占满；
                // 点开看全文（与压缩卡片同一交互）。
                maxLines = if (expanded) Int.MAX_VALUE else 4,
                overflow = TextOverflow.Ellipsis,
                modifier = Modifier.weight(1f),
            )
        }
    }
}

/**
 * 上下文压缩成功行：默认折叠为「圆点 + 上下文已压缩 + 箭头」，点击展开查看摘要全文。
 * 扁平行 + 弱底面板，与工具行同构，只用圆点颜色区分事件类型。
 */
@Composable
private fun CompactionSummaryCard(message: AgentUIMessage, markdownCache: MarkdownRenderCache?) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.primary)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = BubbleStrings.contextCompressed,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.weight(1f)
                )
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = if (expanded) BubbleStrings.collapseAction else BubbleStrings.expand,
                    tint = Brand.IconGray,
                    size = 16.dp
                )
            }
            if (expanded && message.content.hasVisibleContent()) {
                Spacer(Modifier.height(Spacing.xs))
                MarkdownContent(
                    text = message.content,
                    color = MaterialTheme.colorScheme.onSurface,
                    modifier = Modifier.fillMaxWidth(),
                    cache = markdownCache
                )
            }
        }
    }
}

/**
 * 上下文压缩失败行：默认折叠为「圆点 + 压缩失败 + 原因首行 + 箭头」，点击展开查看完整原因。
 * 与工具行同构的扁平行，用 error 色圆点区分。
 */
@Composable
private fun CompactionFailureCard(message: AgentUIMessage) {
    var expanded by remember(message.id) { mutableStateOf(false) }
    val reason = message.content.ifBlank { BubbleStrings.compactionFailed }
    Column(modifier = Modifier.fillMaxWidth().padding(vertical = Spacing.xs)) {
        ChatHairline()
        Column(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(ChatStyle.panelCorner))
                .background(chatMutedSurfaceColor())
                .clickable { expanded = !expanded }
                .padding(horizontal = Spacing.sm, vertical = Spacing.sm)
        ) {
            Row(verticalAlignment = Alignment.CenterVertically) {
                Box(
                    modifier = Modifier
                        .size(6.dp)
                        .clip(CircleShape)
                        .background(MaterialTheme.colorScheme.error)
                )
                Spacer(Modifier.width(Spacing.sm))
                Text(
                    text = BubbleStrings.compactionFailed,
                    color = MaterialTheme.colorScheme.onSurface,
                    style = MaterialTheme.typography.labelMedium,
                    fontWeight = FontWeight.Medium
                )
                if (!expanded) {
                    Spacer(Modifier.width(Spacing.sm))
                    Text(
                        text = reason.replace("\n", " ").trim(),
                        color = MaterialTheme.colorScheme.onSurfaceVariant,
                        style = MaterialTheme.typography.bodySmall,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis,
                        modifier = Modifier.weight(1f)
                    )
                } else {
                    Spacer(Modifier.weight(1f))
                }
                ExpandableChevronIcon(
                    expanded = expanded,
                    contentDescription = if (expanded) BubbleStrings.collapseAction else BubbleStrings.expand,
                    tint = Brand.IconGray,
                    size = 16.dp
                )
            }
            if (expanded && reason.isNotBlank()) {
                Spacer(Modifier.height(Spacing.xs))
                ChatMonoPanel {
                    Text(
                        text = reason,
                        color = MaterialTheme.colorScheme.onSurface,
                        style = MaterialTheme.typography.bodySmall.copy(fontFamily = FontFamily.Monospace)
                    )
                }
            }
        }
    }
}

/**
 * 用户消息气泡。消息引用渲染成**卡片**（与编辑框里那颗胶囊同语义），其余正文正常显示，
 * 而不是把整段 `> 引用自 …` 多行块直接倒进气泡——那会把一条短消息撑成一屏。
 *
 * <p>正文与引用按区间交错：引用卡片在上、用户实际输入的摘要在下。区间来自落盘的
 * `message.references`（见 `composeRequestTexts`），与正文坐标一致；缺失或越界的引用
 * 按普通文本处理（不凭字面量猜）。纯展示，不改变已发出的内容。
 */
@Composable
private fun UserBubble(
    message: AgentUIMessage,
    maxWidth: androidx.compose.ui.unit.Dp,
    onQuote: ((String?) -> Unit)?,
) {
    // ReferenceMeta → ComposerReference：quote 卡片只需 label / path / 区间。
    val quotes = remember(message.references) {
        message.references
            .filter { it.kind == "quote" }
            .map {
                com.tom.rv2ide.artificial.agent.compose.components.independent.ComposerReference(
                    kind = it.kind, id = it.id, label = it.label, path = it.path,
                    start = it.start, end = it.end)
            }
    }
    val segments = remember(message.content, quotes) {
        com.tom.rv2ide.artificial.agent.compose.components.independent.splitMessageByQuotes(
            message.content, quotes)
    }
    val hasQuote = segments.any { it is com.tom.rv2ide.artificial.agent.compose.components.independent.MessageSegment.Quote }
    val appearance = LocalChatAppearance.current
    val bubblePadding = Modifier.padding(horizontal = Spacing.md * appearance.cardScale, vertical = Spacing.sm * appearance.cardScale)
    val textStyle = MaterialTheme.typography.bodyMedium.copy(lineHeight = 20.sp * appearance.textScale)
    Surface(
        shape = RoundedCornerShape(ChatStyle.bubbleCorner),
        color = chatUserBubbleColor(),
        modifier = Modifier.widthIn(max = maxWidth)
    ) {
        MessageSelection(onQuote) {
            CompositionLocalProvider(
                LocalTextSelectionColors provides TextSelectionColors(
                    handleColor = MaterialTheme.colorScheme.onPrimaryContainer,
                    backgroundColor = MaterialTheme.colorScheme.onPrimaryContainer.copy(alpha = 0.24f),
                )
            ) {
                if (!hasQuote) {
                    Text(
                        text = message.content,
                        color = chatUserBubbleTextColor(),
                        style = textStyle,
                        modifier = bubblePadding
                    )
                } else {
                    Column(modifier = bubblePadding) {
                        var first = true
                        segments.forEach { seg ->
                            when (seg) {
                                is com.tom.rv2ide.artificial.agent.compose.components.independent.MessageSegment.Quote -> {
                                    if (!first) Spacer(Modifier.height(Spacing.xs))
                                    QuoteCard(label = seg.label)
                                    first = false
                                }
                                is com.tom.rv2ide.artificial.agent.compose.components.independent.MessageSegment.Text -> {
                                    val bodyText = seg.text.trim()
                                    if (bodyText.isNotEmpty()) {
                                        if (!first) Spacer(Modifier.height(Spacing.xs))
                                        Text(
                                            text = bodyText,
                                            color = chatUserBubbleTextColor(),
                                            style = textStyle,
                                        )
                                        first = false
                                    }
                                }
                            }
                        }
                    }
                }
            }
        }
    }
}

/** 气泡内的一条引用卡片：单行、圆角、带对话图标，视觉与输入区引用胶囊一致。 */
@Composable
private fun QuoteCard(label: String) {
    Surface(
        shape = RoundedCornerShape(Radius.mdLarge),
        color = MaterialTheme.colorScheme.secondaryContainer.copy(alpha = 0.5f),
        modifier = Modifier.widthIn(max = 220.dp)
    ) {
        Row(
            modifier = Modifier.padding(horizontal = Spacing.sm, vertical = Spacing.xs),
            verticalAlignment = Alignment.CenterVertically,
        ) {
            Icon(
                FeatherIcons.MessageSquare,
                contentDescription = null,
                tint = MaterialTheme.colorScheme.onSecondaryContainer,
                modifier = Modifier.size(14.dp)
            )
            Spacer(Modifier.width(Spacing.xs))
            Text(
                text = label,
                color = MaterialTheme.colorScheme.onSecondaryContainer,
                style = MaterialTheme.typography.labelMedium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis,
            )
        }
    }
}
