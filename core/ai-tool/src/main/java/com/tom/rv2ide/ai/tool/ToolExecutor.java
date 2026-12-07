/*
 * This file is part of AndroidCodeStudio.
 *
 * Adapted from LineCode Pro (https://github.com/LangLang03/LineCodePro),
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

package com.tom.rv2ide.ai.tool;

import com.tom.rv2ide.ai.tool.api.ErrorLog;
import com.tom.rv2ide.ai.tool.api.PermissionResult;
import com.tom.rv2ide.ai.tool.api.ToolArgsCleaner;
import com.tom.rv2ide.ai.tool.api.ToolCall;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import org.json.JSONObject;

/**
 * 单次工具调用的执行器：校验权限 → 解析参数 → 执行 → 记录 diff。
 *
 * <p><b>关键约定</b>：本类不抛异常表达失败，一律返回 {@link ToolResult} 的 error 变体。
 * 错误要能回灌给模型让它自我修正，而不是中断整轮对话——这是 agent 循环能持续的前提。
 *
 * <p><b>与上游的差异</b>：LineCode Pro 的构造器注入 7 个数据层依赖
 * （ModelStore / SshFileTreeStore / ModelServiceProvider / PromptTemplateRepository /
 * LearningContextStore 等）并在执行时做依赖注入。本移植只保留工具执行真正需要的三样：
 * 注册表、权限服务、可选的 diff 记录器。其余能力已不在移植范围。
 */
public final class ToolExecutor {

  private final ToolRegistry registry;
  private final ToolPermissionService permissionService;
  private final DiffRecorder diffRecorder;

  /**
   * @param registry 工具注册表
   * @param permissionService 权限判定；传 null 则使用默认配置（自动放行）
   * @param diffRecorder diff 记录器；传 null 则不做改动记录
   */
  public ToolExecutor(
      ToolRegistry registry, ToolPermissionService permissionService, DiffRecorder diffRecorder) {
    this.registry = registry;
    this.permissionService =
        permissionService == null
            ? new ToolPermissionService(ToolSettingsPort.defaults(), registry)
            : permissionService;
    this.diffRecorder = diffRecorder;
  }

  /** 执行工具调用。需要确认的工具会被拒绝，除非改用 {@link #executeConfirmed}。 */
  public ToolResult execute(ToolCall toolCall, ToolContext context) {
    return execute(toolCall, context, false);
  }

  /** 在用户已确认的前提下执行工具调用。 */
  public ToolResult executeConfirmed(ToolCall toolCall, ToolContext context) {
    return execute(toolCall, context, true);
  }

  private ToolResult execute(ToolCall toolCall, ToolContext context, boolean confirmed) {
    ToolExecutionScope scope = context == null ? null : context.getExecutionScope();
    if (scope != null && toolCall != null) {
      scope = scope.child(toolCall.getId(), ToolRegistry.canonicalName(toolCall.getName()));
      context = context.withExecutionScope(scope);
      try {
        scope.requireActive();
        scope.record(ToolExecutionAuditPort.Stage.REQUESTED, new JSONObject()
            .put("arguments", toolCall.getArguments()).put("cwd", context.getHomePath())
            .put("fingerprint", ToolExecutionScope.fingerprint(toolCall.getArguments())));
        ToolResult result = executeTool(toolCall, context, confirmed);
        scope.record(scope.wasDispatched() ? ToolExecutionAuditPort.Stage.FINISHED
                : ToolExecutionAuditPort.Stage.DENIED,
            new JSONObject().put("content", result.getContent()).put("error", result.isError()));
        return result;
      } catch (ToolExecutionScope.AuditFailure | java.util.concurrent.CancellationException e) {
        return ToolResult.of(toolCall.getId(), toolCall.getName(), e.getMessage(), true);
      }
    }
    ToolResult result = executeTool(toolCall, context, confirmed);
    if (result.isError()) {
      ErrorLog.record(
          "tool_execution",
          "Tool failed: " + result.getToolName(),
          null,
          "Call: " + result.getToolCallId() + "\n" + result.getContent());
    }
    return result;
  }

  /**
   * 按规则判定是否放行一次危险调用，必要时才询问用户。
   *
   * <p>判定顺序是刻意的：先查已持久化的规则，命中就直接放行。规则按「工具 + 参数粒度」
   * 匹配（见 {@link ToolPermissionRule}），因此用户对 {@code git status} 点过「始终允许」
   * 不会顺带放行 {@code git push --force}。
   *
   * <p>「本次运行内已确认」的记忆交由实现方的 {@code confirmDangerousTool} 维护——
   * 那里能同时记录工具名与参数粒度，比在这里再放一个粗粒度布尔更精确。
   */
  private boolean confirmViaRules(
      ToolSettingsPort settings, String conversationId, String toolName, String arguments) {
    String ruleKey = ToolPermissionRule.keyFor(toolName, arguments);
    // 持久化规则（「始终允许」）跨会话有效，直接放行。
    if (!ruleKey.isEmpty() && settings.hasDangerousToolRule(ruleKey)) {
      return true;
    }
    // 第二维度：用户显式授权的「同类命令前缀」规则（仅 shell 简单命令，见
    // ToolPermissionRule.prefixKeyFor）。只是多查一个键——没有授权时绝不按前缀放行。
    String prefixKey = ToolPermissionRule.prefixKeyFor(toolName, arguments);
    if (!prefixKey.isEmpty() && settings.hasDangerousToolRule(prefixKey)) {
      return true;
    }
    // 否则按**会话**询问：运行内的一次性授权只在产生它的会话里有效，不会泄漏到并行会话。
    return settings.confirmDangerousTool(conversationId, toolName, arguments);
  }

  private ToolResult executeTool(ToolCall toolCall, ToolContext context, boolean confirmed) {
    if (toolCall == null) {
      return ToolResult.error("工具调用为空");
    }
    if (registry == null) {
      return ToolResult.error("工具注册表未初始化");
    }

    String callId = toolCall.getId();
    // 模型可能用别名（如 read 而非 file_read）。权限判定与工具自检都按规范名，
    // 因此这里先归一，后续一律使用规范名。
    String toolName = ToolRegistry.canonicalName(toolCall.getName());

    BaseTool tool = registry.get(toolName);
    if (tool == null) {
      return ToolResult.of(callId, toolName, "未知工具: " + toolName, true);
    }

    ToolContext effectiveContext = context == null ? ToolContext.builder().build() : context;
    ToolPermissionService contextPermissions =
        new ToolPermissionService(effectiveContext.getSettings(), registry);
    PermissionResult contextPermission = contextPermissions.canExecuteTool(toolName, tool.getCategory());
    if (!contextPermission.isAllowed()) {
      return ToolResult.of(callId, toolName, contextPermission.getReason(), true);
    }
    if (!effectiveContext.allowsTool(toolName)) {
      return ToolResult.of(callId, toolName,
          "当前会话未绑定项目，不能执行 " + toolName
              + "。需要工程操作时可使用 request_project_binding，用户拒绝后继续普通聊天。", true);
    }

    PermissionResult permission = permissionService.canExecuteTool(toolName, tool.getCategory());
    if (!permission.isAllowed()) {
      return ToolResult.of(callId, toolName, permission.getReason(), true);
    }

    // 参数先解析：确认闸门要看参数内容（敏感档判定），执行也要用同一份解析结果。
    JSONObject input;
    try {
      String args = ToolArgsCleaner.clean(toolCall.getArguments());
      input = args.trim().isEmpty() ? new JSONObject() : new JSONObject(args);
    } catch (Exception e) {
      ExceptionUtils.restoreInterrupt(e);
      return ToolResult.of(
          callId, toolName, "参数解析失败: " + ExceptionUtils.describeException(e), true);
    }

    if (com.tom.rv2ide.ai.tool.api.ToolNames.FRIDA_HOOK.equals(toolName)) {
      return ToolResult.of(callId, toolName, "动态注入可能影响系统核心进程，AI 路径禁止执行 Frida。", true);
    }

    // 敏感档（如影子屏 label 命中「确认支付」）：逐次确认、不可记忆。**不受 AUTO 模式豁免**
    // ——用户选 AUTO 是为了少弹窗，不是为了让模型静默按下支付按钮。跳过一切规则/全局放行
    // 捷径，直接询问；答复不写入任何记忆——见 confirmSensitiveTool。
    if (!confirmed && tool.isSensitiveCall(input)) {
      ToolSettingsPort callSettings =
          context == null ? ToolSettingsPort.defaults() : context.getSettings();
      String conversationId = context == null ? "" : context.getConversationId();
      ToolContext.CancellationSignal cancellation = effectiveContext.getCancellation();
      if (!callSettings.confirmSensitiveTool(conversationId, toolName, toolCall.getArguments(),
          cancellation == null ? () -> false : cancellation)) {
        return ToolResult.of(
            callId, toolName, "用户拒绝执行敏感操作 " + toolName + "（或未确认）。", true);
      }
    } else if (tool.needsConfirmation()
        && (permissionService.needsConfirmation(toolName) || contextPermissions.needsConfirmation(toolName))
        && !confirmed) {
      // 带上工具名与参数询问，用户才能判断要放行的是什么。
      ToolSettingsPort callSettings =
          context == null ? ToolSettingsPort.defaults() : context.getSettings();
      // 会话 id 从上下文取：危险工具的运行内授权按会话隔离，避免并行会话互相放行。
      String conversationId = context == null ? "" : context.getConversationId();
      if (!confirmViaRules(callSettings, conversationId, toolName, toolCall.getArguments())) {
        return ToolResult.of(
            callId, toolName, "用户拒绝执行工具 " + toolName + "（或未确认）。", true);
      }
    }

    ToolContext callContext =
        context == null
            ? ToolContext.builder().homePath("").build()
            : context.withToolCallId(callId);

    ToolExecutionScope scope = callContext.getExecutionScope();
    if (scope != null) {
      scope.requireActive();
      scope.record(ToolExecutionAuditPort.Stage.APPROVED, new JSONObject());
      scope.record(ToolExecutionAuditPort.Stage.DISPATCHING, new JSONObject());
    }
    try {
      ToolResult result =
          diffRecorder != null && diffRecorder.shouldRecordDiff(tool)
              ? diffRecorder.executeWithDiff(tool, input, callContext)
              : tool.execute(input, callContext);
      return result.withCall(callId, toolName);
    } catch (ToolExecutionScope.AuditFailure e) {
      throw e;
    } catch (Exception e) {
      ExceptionUtils.restoreInterrupt(e);
      return ToolResult.of(
          callId, toolName, "工具执行失败: " + ExceptionUtils.describeException(e), true);
    }
  }
}
