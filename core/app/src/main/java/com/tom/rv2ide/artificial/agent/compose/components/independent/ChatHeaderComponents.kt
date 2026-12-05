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

import android.os.Build
import androidx.compose.animation.core.animateDpAsState
import androidx.compose.animation.core.snap
import androidx.compose.animation.core.tween
import androidx.compose.foundation.background
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.BoxWithConstraints
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.RowScope
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.offset
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.foundation.text.selection.SelectionContainer
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.DropdownMenuItem
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.res.stringResource
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import com.tom.rv2ide.artificial.agent.compose.compat.OnboardingStep
import com.tom.rv2ide.artificial.agent.compose.compat.onboardingTarget
import com.tom.rv2ide.R as AppR
import com.tom.rv2ide.artificial.agent.compose.components.markdown.formatTokenCount
import com.tom.rv2ide.artificial.agent.compose.components.tools.AdaptiveModalBottomSheet
import com.tom.rv2ide.artificial.agent.compose.theme.Radius
import com.tom.rv2ide.artificial.agent.compose.theme.Spacing
import com.tom.rv2ide.resources.R
import compose.icons.FeatherIcons
import compose.icons.feathericons.GitBranch
import compose.icons.feathericons.MoreHorizontal
import compose.icons.feathericons.X
import compose.icons.feathericons.Maximize2
import compose.icons.feathericons.Menu
import compose.icons.feathericons.Minimize2
import compose.icons.feathericons.Plus
import compose.icons.feathericons.Settings
import compose.icons.feathericons.Shield
import compose.icons.feathericons.Terminal

/**
 * 远程容器连接状态（Aharou `feature/agent/domain/container/ConnectionState` 照搬）。
 *
 * ACS 暂无容器/远程模式，调用点恒传 null；保留枚举使移植逐字。
 */
internal enum class ConnectionState {
    CONNECTED,
    CONNECTING,
    FAILED,
    DISCONNECTED,
}

/**
 * 顶栏右上角「切换」按钮的状态：图标与无障碍描述都随它变。
 *
 * <p>每个状态描述的是**点击后会做什么**，而不是「当前处于什么形态」——
 * 用户看图标决定要不要点，图标必须承诺点击的结果。
 */
internal enum class HeaderToggleMode {
    /** 宿主不支持切换，该按钮不渲染。 */
    HIDDEN,

    /** 不在全屏、点击进入真全屏（放大图标）。 */
    ENTER_FULLSCREEN,

    /** 已在真全屏、点击退出（缩小图标）。 */
    EXIT_FULLSCREEN,

    /**
     * 应用外悬浮窗：点击折叠回 FAB 图标，不是进入全屏。
     *
     * <p>悬浮窗**刻意不支持真全屏**：拉起 AssistantFullscreenActivity 后 overlay 窗口
     * 仍悬在系统窗口层，两层窗口互相盖住、面板「看起来全屏却缩不回去」（用户实测）。
     */
    COLLAPSE_TO_FAB,
}

@Composable
internal fun ChatHeader(
    inputTokens: Int,
    outputTokens: Int,
    /** 当前会话 id：定时任务胶囊据此判断本会话是不是某个任务的目标。 */
    sessionId: String? = null,
    onOpenDrawer: () -> Unit,
    onNewChat: () -> Unit,
    onNavigateToTerminal: (() -> Unit)?,
    onNavigateToGit: (() -> Unit)?,
    workspaceTitle: String,
    workspacePath: String?,
    onOpenSettings: () -> Unit,
    onPermissionClick: () -> Unit,
    modelConfiguration: @Composable RowScope.() -> Unit,
    connectionState: ConnectionState? = null,
    showMenuButton: Boolean = true,
    /**
     * 右上角切换按钮的当前语义。
     *
     * <p><b>为什么是三态而不是布尔</b>：按钮点击后会发生什么由**宿主**决定，同一颗按钮
     * 在不同宿主下代表完全不同的动作。早先用 `isFullscreen: Boolean`，只能表达
     * 「已在全屏 / 不在全屏」，于是应用外悬浮窗（点它是折叠回 FAB）被迫沿用非全屏分支的
     * 「全屏」图标与「全屏」描述——图标说的和点击后做的完全不是一回事（用户实测反馈）。
     * 折叠是第三种语义，布尔装不下。
     *
     * @param onToggle 切换动作；[toggleMode] 为 [HeaderToggleMode.HIDDEN] 时该按钮不渲染
     */
    toggleMode: HeaderToggleMode = HeaderToggleMode.HIDDEN,
    onToggle: (() -> Unit)? = null,
    /**
     * 顶栏空白区的拖动回调（卸载的落点增量）。
     *
     * <p>只有**应用外悬浮窗**需要：它的面板是一个独立系统窗口，用户可以把它拖到
     * 屏幕任意位置。Activity 宿主（侧栏/全屏/内联页）的位置由布局决定，传 null 即可
     * ——拖动也不会产生任何效果。
     */
    onHeaderDrag: ((dx: Float, dy: Float) -> Unit)? = null,
) {
    val context = androidx.compose.ui.platform.LocalContext.current
    val permissionPrefs = remember(context) { context.getSharedPreferences("ai_agent_tools", android.content.Context.MODE_PRIVATE) }
    var permissionMode by remember(permissionPrefs) { mutableStateOf(permissionPrefs.getString("permission_mode", "confirm")) }
    androidx.compose.runtime.DisposableEffect(permissionPrefs) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { prefs, key ->
            if (key == "permission_mode") permissionMode = prefs.getString(key, "confirm")
        }
        permissionPrefs.registerOnSharedPreferenceChangeListener(listener)
        onDispose { permissionPrefs.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val permissionLabel = stringResource(when (permissionMode) {
        "auto" -> R.string.ai_assistant_permission_auto
        "readonly" -> R.string.ai_assistant_permission_readonly
        else -> R.string.ai_assistant_permission_confirm
    })
    Surface(color = MaterialTheme.colorScheme.background) {
        // 侧栏和系统悬浮窗的定位已由宿主处理；只有沉浸式 Activity 需要处理状态栏。
        Column(if (toggleMode == HeaderToggleMode.EXIT_FULLSCREEN) Modifier.statusBarsPadding() else Modifier) {
            BoxWithConstraints(Modifier.fillMaxWidth()) {
                // 看面板本身而非屏幕：平板上的窄侧栏也应收起工具。
                val compact = maxWidth < 480.dp
                val overflowNewChat = maxWidth < 360.dp || (onHeaderDrag != null && compact)
                var showTools by remember(compact, workspacePath) { mutableStateOf(false) }
                Row(
                    modifier = Modifier.fillMaxWidth().padding(horizontal = Spacing.xs, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                ) {
                    if (showMenuButton) {
                        HeaderIconButton(FeatherIcons.Menu, stringResource(R.string.chat_open_sidebar),
                            onOpenDrawer, Modifier.onboardingTarget(OnboardingStep.OPEN_SIDEBAR))
                    }
                    modelConfiguration()
                    if (onHeaderDrag != null) {
                        // 独立的命中区，不与模型选择、用量和按钮抢手势。
                        val drag by rememberUpdatedState(onHeaderDrag)
                        val dragLabel = stringResource(AppR.string.acs_header_drag_window)
                        Box(Modifier.size(width = 36.dp, height = BUTTON_SIZE)
                            .semantics { contentDescription = dragLabel }
                            .pointerInput(Unit) {
                                detectDragGestures { change, amount ->
                                    change.consume()
                                    drag(amount.x, amount.y)
                                }
                            }, contentAlignment = Alignment.Center) {
                            Spacer(Modifier.size(width = 18.dp, height = 3.dp)
                                .background(MaterialTheme.colorScheme.outlineVariant, CircleShape))
                        }
                    }
                    if (!overflowNewChat) {
                        HeaderIconButton(FeatherIcons.Plus, stringResource(R.string.chat_new_session), onNewChat, emphasized = true)
                    }
                    if (!compact) {
                        onNavigateToGit?.let { HeaderIconButton(FeatherIcons.GitBranch, stringResource(R.string.chat_open_git), it) }
                        onNavigateToTerminal?.let { HeaderIconButton(FeatherIcons.Terminal, stringResource(R.string.chat_open_terminal), it) }
                    }
                    val optionsLabel = stringResource(AppR.string.assistant_header_more_permission, permissionLabel)
                    val automatic = permissionMode == "auto"
                    IconButton(onClick = { showTools = true },
                        modifier = Modifier.size(BUTTON_SIZE).semantics { contentDescription = optionsLabel }) {
                        Column(
                            Modifier.clip(RoundedCornerShape(Radius.sm))
                                .background(if (automatic) MaterialTheme.colorScheme.errorContainer else androidx.compose.ui.graphics.Color.Transparent)
                                .padding(horizontal = Spacing.xs),
                            horizontalAlignment = Alignment.CenterHorizontally,
                        ) {
                            val tint = if (automatic) MaterialTheme.colorScheme.onErrorContainer else MaterialTheme.colorScheme.onSurfaceVariant
                            Icon(FeatherIcons.MoreHorizontal, contentDescription = null, modifier = Modifier.size(18.dp), tint = tint)
                            Text(stringResource(when (permissionMode) {
                                "auto" -> AppR.string.assistant_permission_auto_short
                                "readonly" -> AppR.string.assistant_permission_readonly_short
                                else -> AppR.string.assistant_permission_confirm_short
                            }), style = MaterialTheme.typography.labelSmall, color = tint, maxLines = 1)
                        }
                    }
                    if (toggleMode != HeaderToggleMode.HIDDEN && onToggle != null) {
                        val label = when (toggleMode) {
                            HeaderToggleMode.EXIT_FULLSCREEN -> R.string.ai_assistant_minimize
                            HeaderToggleMode.COLLAPSE_TO_FAB -> R.string.ai_assistant_collapse
                            else -> R.string.ai_assistant_fullscreen
                        }
                        HeaderIconButton(if (toggleMode == HeaderToggleMode.ENTER_FULLSCREEN) FeatherIcons.Maximize2 else FeatherIcons.Minimize2,
                            stringResource(label), onToggle)
                    }
                }
                if (showTools) {
                    HeaderToolsSheet(
                        workspaceTitle = workspaceTitle,
                        workspacePath = workspacePath,
                        onNewChat = onNewChat.takeIf { overflowNewChat },
                        onGit = onNavigateToGit.takeIf { compact },
                        onTerminal = onNavigateToTerminal.takeIf { compact },
                        onSettings = onOpenSettings,
                        permissionLabel = permissionLabel,
                        onPermission = onPermissionClick,
                        onDismiss = { showTools = false },
                    )
                }
            }
            // 远程模式：左边 SSH 连接状态，右边 token 累计统计
            if (connectionState != null) {
                Row(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(horizontal = Spacing.md, vertical = Spacing.xs),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    ConnectionIndicator(state = connectionState)
                    TokenStats(
                        inputTokens = inputTokens,
                        outputTokens = outputTokens
                    )
                }
            }
            // 本地容器会话没有连接状态，胶囊不能挂在上面那个远程分支里。
            // ACS：任务数据源由 JSONL 会话接线填充（ScheduledTaskSnapshot），当前恒传 null、不占位。
            ScheduledTaskPill(sessionId = sessionId, task = null)
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun HeaderToolsSheet(
    workspaceTitle: String,
    workspacePath: String?,
    onNewChat: (() -> Unit)?,
    onGit: (() -> Unit)?,
    onTerminal: (() -> Unit)?,
    onSettings: () -> Unit,
    permissionLabel: String,
    onPermission: () -> Unit,
    onDismiss: () -> Unit,
) {
    AdaptiveModalBottomSheet(onDismissRequest = onDismiss,
        sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true)) {
        Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState())
            .padding(horizontal = Spacing.md).padding(bottom = Spacing.md)) {
            Row(Modifier.fillMaxWidth().padding(start = Spacing.md), verticalAlignment = Alignment.CenterVertically) {
                Text(stringResource(AppR.string.acs_header_project_tools), modifier = Modifier.weight(1f),
                    style = MaterialTheme.typography.titleMedium, fontWeight = FontWeight.SemiBold)
                HeaderIconButton(FeatherIcons.X, stringResource(R.string.common_close), onDismiss)
            }
            Surface(Modifier.fillMaxWidth().padding(vertical = Spacing.sm),
                shape = RoundedCornerShape(Radius.sm), color = MaterialTheme.colorScheme.surfaceContainerLow) {
                Column(Modifier.padding(Spacing.md)) {
                    Text(stringResource(AppR.string.acs_header_current_project), style = MaterialTheme.typography.labelMedium,
                        color = MaterialTheme.colorScheme.onSurfaceVariant)
                    SelectionContainer {
                        Column {
                            Text(workspaceTitle, style = MaterialTheme.typography.titleSmall)
                            workspacePath?.let { path ->
                                Text(path, modifier = Modifier.padding(top = Spacing.xs),
                                    style = MaterialTheme.typography.bodySmall, color = MaterialTheme.colorScheme.onSurfaceVariant)
                            }
                        }
                    }
                }
            }
            HeaderToolItem(FeatherIcons.Plus, R.string.chat_new_session, onNewChat, onDismiss)
            HeaderToolItem(FeatherIcons.GitBranch, R.string.chat_open_git, onGit, onDismiss)
            HeaderToolItem(FeatherIcons.Terminal, R.string.chat_open_terminal, onTerminal, onDismiss)
            DropdownMenuItem(
                text = {
                    Column {
                        Text(stringResource(AppR.string.settings_tools_permission))
                        Text(permissionLabel, style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant)
                    }
                },
                leadingIcon = { Icon(FeatherIcons.Shield, null, Modifier.size(20.dp)) },
                onClick = { onDismiss(); onPermission() },
            )
            HeaderToolItem(FeatherIcons.Settings, R.string.ai_agent_settings, onSettings, onDismiss)
        }
    }
}

@Composable
private fun HeaderToolItem(icon: ImageVector, label: Int, action: (() -> Unit)?, onDismiss: () -> Unit) {
    if (action == null) return
    DropdownMenuItem(
        text = { Text(stringResource(label)) },
        leadingIcon = { Icon(icon, contentDescription = null, modifier = Modifier.size(20.dp)) },
        onClick = { onDismiss(); action() },
    )
}

@Composable
private fun HeaderIconButton(
    icon: ImageVector,
    contentDescription: String,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    emphasized: Boolean = false,
) {
    IconButton(onClick = onClick, modifier = modifier.size(BUTTON_SIZE)) {
        Box(modifier = if (emphasized) Modifier.size(32.dp)
            .background(MaterialTheme.colorScheme.primaryContainer, RoundedCornerShape(Radius.md)) else Modifier,
            contentAlignment = Alignment.Center) {
            Icon(icon, contentDescription, modifier = Modifier.size(20.dp),
                tint = if (emphasized) MaterialTheme.colorScheme.onPrimaryContainer else MaterialTheme.colorScheme.onSurfaceVariant)
        }
    }
}

private val BUTTON_SIZE = 48.dp

@Composable
private fun ConnectionIndicator(
    state: ConnectionState
) {
    val (dotColor, text) = when (state) {
        ConnectionState.CONNECTED ->
            MaterialTheme.colorScheme.primary to stringResource(R.string.chat_ssh_connected)
        ConnectionState.CONNECTING ->
            MaterialTheme.colorScheme.tertiary to stringResource(R.string.chat_ssh_connecting)
        ConnectionState.FAILED ->
            MaterialTheme.colorScheme.error to stringResource(R.string.chat_ssh_failed)
        ConnectionState.DISCONNECTED ->
            MaterialTheme.colorScheme.outline to stringResource(R.string.chat_ssh_disconnected)
    }
    Row(
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.spacedBy(Spacing.xs)
    ) {
        Box(
            modifier = Modifier
                .size(6.dp)
                .clip(CircleShape)
                .background(dotColor)
        )
        Text(
            text = text,
            style = MaterialTheme.typography.bodySmall,
            color = MaterialTheme.colorScheme.onSurfaceVariant,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
private fun TokenStats(inputTokens: Int, outputTokens: Int) {
    val inStr = formatTokenCount(inputTokens.toLong())
    val outStr = formatTokenCount(outputTokens.toLong())
    Text(
        text = "↑$inStr ↓$outStr",
        style = MaterialTheme.typography.bodySmall,
        color = MaterialTheme.colorScheme.onSurfaceVariant
    )
}

@Composable
internal fun RemoteConnectingPlaceholder(
    state: ConnectionState
) {
    val text = when (state) {
        ConnectionState.CONNECTING -> stringResource(R.string.chat_connecting_remote)
        ConnectionState.FAILED -> stringResource(R.string.chat_remote_connect_failed)
        ConnectionState.DISCONNECTED -> stringResource(R.string.chat_no_remote_connection)
        ConnectionState.CONNECTED -> ""
    }
    Box(
        modifier = Modifier.fillMaxSize(),
        contentAlignment = Alignment.Center
    ) {
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm)
        ) {
            if (state == ConnectionState.CONNECTING) {
                CircularProgressIndicator(
                    modifier = Modifier.size(28.dp),
                    strokeWidth = 2.dp,
                    color = MaterialTheme.colorScheme.onSurfaceVariant
                )
            }
            Text(
                text = text,
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}

@Composable
internal fun WelcomeState(bottomReserve: Dp, modifier: Modifier = Modifier) {
    BoxWithConstraints(
        modifier = modifier.padding(Spacing.xl),
        contentAlignment = Alignment.Center
    ) {
        val targetOffset = minOf(-(maxHeight * 0.13f), -(bottomReserve / 2))
        val animatedOffset by animateDpAsState(
            targetValue = targetOffset,
            animationSpec = if (Build.VERSION.SDK_INT >= 30) snap() else tween(durationMillis = 220),
            label = "welcome-offset"
        )
        Column(
            horizontalAlignment = Alignment.CenterHorizontally,
            verticalArrangement = Arrangement.spacedBy(Spacing.sm),
            modifier = Modifier.offset(y = animatedOffset)
        ) {
            Text(
                text = stringResource(R.string.chat_placeholder),
                style = MaterialTheme.typography.headlineSmall,
                color = MaterialTheme.colorScheme.onBackground
            )
            Spacer(Modifier.height(Spacing.sm))
            Text(
                text = stringResource(R.string.chat_input_hint),
                style = MaterialTheme.typography.bodyMedium,
                color = MaterialTheme.colorScheme.onSurfaceVariant
            )
        }
    }
}
