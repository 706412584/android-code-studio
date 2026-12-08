package com.tom.rv2ide.ai.agent.prompt;

/** 发送时固定；运行、插入消息与队列使用同一份配置。 */
public final class RunConfiguration {
  private final ChatMode chatMode;
  private final WorkStyle workStyle;
  private final com.tom.rv2ide.ai.tool.ToolSettingsPort inheritedSettings;

  public RunConfiguration(ChatMode chatMode, WorkStyle workStyle) {
    this(chatMode, workStyle, null);
  }

  private RunConfiguration(ChatMode chatMode, WorkStyle workStyle,
      com.tom.rv2ide.ai.tool.ToolSettingsPort inheritedSettings) {
    this.inheritedSettings = inheritedSettings;
    this.chatMode = chatMode == null ? ChatMode.DEFAULT : chatMode;
    this.workStyle = workStyle == null ? WorkStyle.DEFAULT : workStyle;
  }

  public ChatMode getChatMode() { return chatMode; }
  public WorkStyle getWorkStyle() { return workStyle; }

  public RunConfiguration inheritTools(com.tom.rv2ide.ai.tool.ToolSettingsPort settings) {
    return new RunConfiguration(chatMode, workStyle, settings);
  }

  public com.tom.rv2ide.ai.tool.ToolSettingsPort toolSettings(
      com.tom.rv2ide.ai.tool.ToolSettingsPort base, java.util.Set<String> readOnlyAgents) {
    if (inheritedSettings != null) base = inheritedSettings;
    java.util.Set<String> allowed = null;
    if (chatMode == ChatMode.CHAT) {
      allowed = java.util.Collections.emptySet();
    } else if (chatMode == ChatMode.PLAN
        || com.tom.rv2ide.ai.tool.ToolSettingsPort.PERMISSION_READONLY.equals(base.getPermissionMode())) {
      // 不按 READ/GENERATE 分类放行：部分混合工具也可写盘、启动任务或访问设备。
      allowed = new java.util.HashSet<>(java.util.Arrays.asList(
          "file_read", "list_dir", "glob", "grep", "codegraph", "diagnostics", "lsp_navigate",
          "workspace_symbol", "project_info", "web_search", "web_fetch", "skill", "todo_update",
          "ask_user_question", "request_project_binding", "conversation_read"));
      allowed.addAll(readOnlyAgents);
    }
    return new com.tom.rv2ide.ai.tool.RunToolSettings(base, allowed, chatMode == ChatMode.CONTROL);
  }

  @Override public boolean equals(Object other) {
    if (!(other instanceof RunConfiguration)) return false;
    RunConfiguration config = (RunConfiguration) other;
    return chatMode == config.chatMode && workStyle == config.workStyle
        && inheritedSettings == config.inheritedSettings;
  }

  @Override public int hashCode() {
    return 31 * (31 * chatMode.hashCode() + workStyle.hashCode()) + System.identityHashCode(inheritedSettings);
  }
}
