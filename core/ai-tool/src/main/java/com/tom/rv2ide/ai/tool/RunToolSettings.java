package com.tom.rv2ide.ai.tool;

import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** 每次运行的权限上限；只收紧原设置，不能通过模板或嵌套调用放宽。 */
public final class RunToolSettings implements ToolSettingsPort {
  private final ToolSettingsPort delegate;
  private final Set<String> allowedTools;
  private final Set<String> enabledTools;
  private final String permissionMode;
  private final boolean requireConfirmation;

  /** allowedTools 为 null 表示不额外限制，空集合表示禁止所有工具。 */
  public RunToolSettings(ToolSettingsPort delegate, Set<String> allowedTools,
      boolean requireConfirmation) {
    this.delegate = delegate == null ? ToolSettingsPort.defaults() : delegate;
    this.allowedTools = allowedTools == null ? null
        : Collections.unmodifiableSet(new HashSet<>(allowedTools));
    this.enabledTools = Collections.unmodifiableSet(new HashSet<>(this.delegate.getEnabledToolNames()));
    this.permissionMode = this.delegate.getPermissionMode();
    this.requireConfirmation = requireConfirmation;
  }

  @Override public boolean allowsTool(String name) {
    return (allowedTools == null || allowedTools.contains(name)) && delegate.allowsTool(name)
        && (enabledTools.isEmpty() || enabledTools.contains(name));
  }

  @Override public String getPermissionMode() {
    String current = delegate.getPermissionMode();
    if (PERMISSION_READONLY.equals(permissionMode) || PERMISSION_READONLY.equals(current))
      return PERMISSION_READONLY;
    if (requireConfirmation || PERMISSION_CONFIRM.equals(permissionMode)
        || PERMISSION_CONFIRM.equals(current)) return PERMISSION_CONFIRM;
    return PERMISSION_AUTO;
  }

  @Override public Set<String> getEnabledToolNames() { return delegate.getEnabledToolNames(); }
  @Override public String getShellBackendId() { return delegate.getShellBackendId(); }
  @Override public boolean areDangerousToolsConfirmed() {
    return !requireConfirmation && delegate.areDangerousToolsConfirmed();
  }
  @Override public boolean hasDangerousToolRule(String key) {
    return !requireConfirmation && delegate.hasDangerousToolRule(key);
  }
  @Override public void rememberDangerousToolRule(String key) { delegate.rememberDangerousToolRule(key); }
  @Override public boolean confirmDangerousTool(String name, String arguments) {
    return confirmDangerousTool("", name, arguments);
  }
  @Override public boolean confirmDangerousTool(String conversationId, String name, String arguments) {
    return requireConfirmation ? delegate.confirmSensitiveTool(conversationId, name, arguments)
        : delegate.confirmDangerousTool(conversationId, name, arguments);
  }
  @Override public boolean confirmSensitiveTool(String conversationId, String name, String arguments) {
    return delegate.confirmSensitiveTool(conversationId, name, arguments);
  }
  @Override public boolean confirmSensitiveTool(String conversationId, String name, String arguments,
      ToolContext.CancellationSignal cancellation) {
    return delegate.confirmSensitiveTool(conversationId, name, arguments, cancellation);
  }
  @Override public boolean confirmExecution(ControlledShellBackend.Approval request) {
    return delegate.confirmExecution(request);
  }
  @Override public boolean confirmExecutionRecovery(String conversationId, String warning,
      ToolContext.CancellationSignal cancellation) {
    return delegate.confirmExecutionRecovery(conversationId, warning, cancellation);
  }
  @Override public boolean isUserApplication(String packageName) {
    return delegate.isUserApplication(packageName);
  }
  @Override public boolean isInstallableUserApk(String path) {
    return delegate.isInstallableUserApk(path);
  }
  @Override public boolean isDeviceArtifactPath(String path) {
    return delegate.isDeviceArtifactPath(path);
  }
  @Override public void clearRunApprovedRules(String id) { delegate.clearRunApprovedRules(id); }
  @Override public List<String> askUserQuestion(List<Question> questions) {
    return delegate.askUserQuestion(questions);
  }
}
