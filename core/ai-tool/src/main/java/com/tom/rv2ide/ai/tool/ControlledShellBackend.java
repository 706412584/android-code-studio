package com.tom.rv2ide.ai.tool;

import com.tom.rv2ide.ai.tool.api.ErrorLogRedactor;
import java.util.concurrent.atomic.AtomicBoolean;
import org.json.JSONObject;

/** 仅供 AI 使用的后端装饰器；手动终端与系统安装流程不受此包装影响。 */
public final class ControlledShellBackend implements ShellBackend {
  private final ShellBackend delegate;
  private final ToolContext context;

  public ControlledShellBackend(ShellBackend delegate, ToolContext context) {
    this.delegate = delegate.forExecution();
    this.context = context;
  }

  public ControlledShellBackend forCall(ToolContext context) {
    return new ControlledShellBackend(delegate, context);
  }

  @Override public String id() { return delegate.id(); }
  @Override public String displayName() { return delegate.displayName(); }
  @Override public boolean isAvailable() { return delegate.isPresent(); }
  @Override public boolean isPresent() { return delegate.isPresent(); }
  @Override public String unavailableReason() { return "指定后端未就绪；AI 不会自动切换权限或发起 root 授权。"; }
  @Override public boolean hasAdbPrivileges() { return delegate.hasAdbPrivileges(); }
  @Override public boolean hasRootPrivileges() { return delegate.hasRootPrivileges(); }
  @Override public boolean hasCliToolchain() { return delegate.hasCliToolchain(); }
  @Override public String capabilitySummary() {
    return delegate.capabilitySummary() + "；AI 执行受分级门禁和逐次审批约束，不允许隐式后端回退。";
  }
  @Override public Identity identity() { return delegate.identity(); }

  /** 由可信调用路径创建，模型不能通过 JSON 伪造；UI 仅展示，不保存为规则。 */
  public static final class Approval {
    public final String conversationId;
    public final String executionId;
    public final String backend;
    public final int uid;
    public final String cwd;
    public final String command;
    public final String reason;
    public final String fingerprint;
    private final ToolExecutionScope scope;

    private Approval(ToolExecutionScope scope, String backend, int uid, String cwd,
        String command, String reason, String fingerprint) {
      if (command.length() > (1 << 20) || cwd.length() > 16384) {
        deny(scope, "审批正文超过完整展示上限，拒绝执行，请缩小本次操作。");
      }
      this.scope = scope;
      this.conversationId = scope.getConversationId();
      this.executionId = scope.getExecutionId();
      this.backend = backend;
      this.uid = uid;
      this.cwd = ErrorLogRedactor.redact(cwd);
      this.command = ErrorLogRedactor.redact(command);
      this.reason = reason;
      this.fingerprint = fingerprint;
    }

    public boolean isCancelled() { return scope.isCancelled(); }
    public String displayText() {
      return "会话：" + conversationId + "\n执行：" + executionId + "\n后端：" + backend
          + " / UID " + uid + "\n目录：" + cwd + "\n\n" + reason + "\n\n" + command;
    }
  }

  /** 固定后端、真实身份、精确命令的单次票据；后台只能持有它，不能重新解析偏好。 */
  public static final class Prepared {
    private final ShellBackend backend;
    private final Identity identity;
    private final ShellRequest request;
    private final ToolExecutionScope scope;
    private final JSONObject details;
    private final java.util.Map<java.io.File, String> files;
    private final ToolSettingsPort settings;
    private final AtomicBoolean consumed = new AtomicBoolean();

    private Prepared(ShellBackend backend, Identity identity, ShellRequest request,
        ToolExecutionScope scope, JSONObject details, java.util.Map<java.io.File, String> files,
        ToolSettingsPort settings) {
      this.backend = backend;
      this.identity = identity;
      this.request = request;
      this.scope = scope;
      this.details = details;
      this.files = files;
      this.settings = settings;
    }

    public String getCommand() { return request.getCommand(); }
    public ToolExecutionScope getScope() { return scope; }

    public ShellRequest.ShellResult execute(ShellRequest.ShellOutputSink sink,
        ShellRequest.CancellationSignal extraCancellation) {
      if (!consumed.compareAndSet(false, true)) return ShellRequest.ShellResult.error("单次批准已消费，不能重复执行。");
      scope.requireActive();
      if (!identity.sameAs(backend.identity()) || request.isCancellationRequested()
          || (extraCancellation != null && extraCancellation.isCancelled())) {
        scope.record(ToolExecutionAuditPort.Stage.DENIED,
            new JSONObject().put("reason", "身份发生变化或调用已取消，必须重新审批。"));
        return ShellRequest.ShellResult.error("身份发生变化或调用已取消，未派发命令。");
      }
      for (java.util.Map.Entry<java.io.File, String> file : files.entrySet()) {
        if (!file.getValue().equals(fileDigest(file.getKey()))) {
          deny(scope, "审批后的文件已改变，未执行：" + file.getKey());
        }
      }
      if (ShellSafetyPolicy.classify(request.getCommand(), identity.uid, settings).tier == ShellSafetyPolicy.Tier.DENY) {
        deny(scope, "审批后的目标已不符合允许范围，未执行。");
      }
      ShellRequest bound = request.withCancellation(() -> scope.isCancelled()
          || request.isCancellationRequested()
          || (extraCancellation != null && extraCancellation.isCancelled()));
      scope.record(ToolExecutionAuditPort.Stage.DISPATCHING, details);
      // 后端在真正创建进程时再次核对身份，避免审批后服务重启。
      ShellRequest.ShellResult result;
      try {
        result = backend.execute(bound.withExpectedIdentity(identity), sink);
      } catch (ToolExecutionScope.AuditFailure e) {
        throw e;
      } catch (RuntimeException e) {
        scope.record(ToolExecutionAuditPort.Stage.FINISHED, new JSONObject()
            .put("error", true).put("content", "执行异常，结果未知，勿自动重跑：" + e.getMessage()));
        throw e;
      }
      scope.record(ToolExecutionAuditPort.Stage.FINISHED, new JSONObject()
          .put("exitCode", result.getExitCode()).put("timedOut", result.isTimedOut())
          .put("content", result.toDisplayText()));
      return result;
    }
  }

  public Prepared prepare(ShellRequest request) {
    if (context == null || context.getExecutionScope() == null) {
      throw new SecurityException("AI 执行缺少审计作用域，拒绝创建进程。");
    }
    ToolExecutionScope scope = context.getExecutionScope().child(context.getToolCallId(), "shell_action");
    scope.requireActive();
    Identity identity = delegate.identity();
    if (identity.uid < 0 && delegate instanceof RootShellBackend) {
      ShellSafetyPolicy.Decision preliminary = ShellSafetyPolicy.classify(request.getCommand(), 0, context.getSettings());
      if (preliminary.tier == ShellSafetyPolicy.Tier.DENY) deny(scope, preliminary.reason);
      RootShellBackend root = (RootShellBackend) delegate;
      String probeText = root.identityProbeDescription();
      JSONObject probeDetails = new JSONObject().put("backend", id()).put("command", probeText);
      scope.record(ToolExecutionAuditPort.Stage.REQUESTED, probeDetails);
      if (!context.getSettings().confirmExecution(new Approval(scope, id(), -1, "/", probeText,
          "只批准核实 root 身份；可拒绝，且不会改换其他后端。", ToolExecutionScope.fingerprint(probeText)))) {
        deny(scope, "用户未批准 root 身份探测。");
      }
      scope.requireActive();
      scope.record(ToolExecutionAuditPort.Stage.APPROVED, probeDetails);
      identity = root.refreshIdentity(scope);
    }
    String cwd = request.getCwd().isEmpty() ? "/" : request.getCwd();
    String fingerprint = ToolExecutionScope.fingerprint(new JSONObject()
        .put("backend", id()).put("uid", identity.uid).put("cwd", cwd)
        .put("command", request.getCommand()).put("stdin", request.getStdin())
        .put("timeout", request.getTimeoutMs()).toString());
    JSONObject details = new JSONObject().put("backend", id()).put("uid", identity.uid)
        .put("cwd", cwd).put("command", request.getCommand()).put("fingerprint", fingerprint);
    scope.record(ToolExecutionAuditPort.Stage.REQUESTED, details);
    ShellSafetyPolicy.Decision decision = ShellSafetyPolicy.classify(
        request.getCommand(), identity.uid, context.getSettings());
    if ((identity.uid == 0 || identity.uid == 2000) && request.getStdin() != null
        && !request.getStdin().isEmpty()) {
      deny(scope, "特权命令不接受标准输入脚本。");
    }
    if (ShellSafetyPolicy.containsKnownPrivilegedCode(request.getStdin())) deny(scope, "标准输入含已知提权或危险操作。");
    details.put("reason", decision.reason);
    if (decision.tier == ShellSafetyPolicy.Tier.DENY) deny(scope, decision.reason);
    java.util.Map<java.io.File, String> files = referencedFiles(request.getCommand(), cwd, scope);
    StringBuilder fileSummary = new StringBuilder();
    for (java.util.Map.Entry<java.io.File, String> file : files.entrySet()) {
      fileSummary.append("\n").append(file.getKey()).append(" sha256=").append(file.getValue());
      if (!file.getKey().getName().toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
        try {
          if (file.getKey().length() > 1024 * 1024) deny(scope, "脚本已增大，无法展示全文。");
          String code = new String(java.nio.file.Files.readAllBytes(file.getKey().toPath()), java.nio.charset.StandardCharsets.UTF_8);
          if (!ToolExecutionScope.fingerprint(code).equals(file.getValue())) deny(scope, "脚本内容已改变或并非 UTF-8 文本。");
          fileSummary.append("\n脚本全文：\n").append(code);
        } catch (java.io.IOException e) { deny(scope, "无法展示待批准的脚本。"); }
      }
    }
    fingerprint = ToolExecutionScope.fingerprint(fingerprint + fileSummary);
    details.put("fingerprint", fingerprint).put("files", fileSummary.toString());
    if (decision.tier == ShellSafetyPolicy.Tier.CONFIRM_ONCE) {
      Approval approval = new Approval(scope, id(), identity.uid, cwd,
          request.getCommand() + (request.getStdin() == null ? "" : "\n标准输入：\n" + request.getStdin()) + fileSummary,
          decision.reason, fingerprint);
      if (!context.getSettings().confirmExecution(approval)) deny(scope, "用户未允许本次执行。");
    }
    scope.requireActive();
    if (!identity.sameAs(delegate.identity())) deny(scope, "审批期间后端身份已改变。");
    scope.record(ToolExecutionAuditPort.Stage.APPROVED, details);
    return new Prepared(delegate, identity, request.withCommand(decision.command).withCwd(cwd), scope, details,
        files, context.getSettings());
  }

  private static java.util.Map<java.io.File, String> referencedFiles(String command, String cwd,
      ToolExecutionScope scope) {
    java.util.Map<java.io.File, String> files = new java.util.LinkedHashMap<>();
    java.util.List<String> args = ShellSafetyPolicy.tokenize(command);
    if (args == null) return files; // 兼容模式明确不保证发现动态展开的文件/依赖。
    for (String arg : args) {
      if (!arg.matches("(?i).*(?:\\.sh|\\.py|\\.js|\\.mjs|\\.cjs|\\.apk)")
          && !arg.equals("./gradlew") && !arg.endsWith("/gradlew")) continue;
      java.io.File file = new java.io.File(arg);
      if (!file.isAbsolute()) file = new java.io.File(cwd, arg);
      if (!file.isFile()) continue;
      if (files.size() >= 16) deny(scope, "直接引用文件过多，无法逐项绑定审批。");
      String digest = fileDigest(file);
      if (digest == null) deny(scope, "无法校验待执行文件：" + file);
      if (!arg.toLowerCase(java.util.Locale.ROOT).endsWith(".apk")) {
        if (file.length() > 1024 * 1024) deny(scope, "脚本超过 1 MiB，无法检查已知危险代码。");
        try {
          String code = new String(java.nio.file.Files.readAllBytes(file.toPath()), java.nio.charset.StandardCharsets.UTF_8);
          if (ShellSafetyPolicy.containsKnownPrivilegedCode(code)) deny(scope, "脚本含已知提权或危险操作，拒绝执行。");
        } catch (java.io.IOException e) { deny(scope, "无法读取待执行脚本。"); }
      }
      files.put(file, digest);
    }
    return files;
  }

  private static String fileDigest(java.io.File file) {
    if (!file.isFile() || file.length() > 512L * 1024 * 1024) return null;
    try (java.io.InputStream in = new java.io.FileInputStream(file)) {
      java.security.MessageDigest digest = java.security.MessageDigest.getInstance("SHA-256");
      byte[] buffer = new byte[8192];
      long total = 0;
      int n;
      while ((n = in.read(buffer)) != -1) {
        total += n;
        if (total > 512L * 1024 * 1024) return null;
        digest.update(buffer, 0, n);
      }
      StringBuilder hex = new StringBuilder();
      for (byte b : digest.digest()) hex.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
      return hex.toString();
    } catch (java.io.IOException | java.security.NoSuchAlgorithmException e) { return null; }
  }

  private static void deny(ToolExecutionScope scope, String reason) {
    scope.record(ToolExecutionAuditPort.Stage.DENIED, new JSONObject().put("reason", reason));
    throw new SecurityException(reason);
  }

  public static boolean confirmCode(ToolContext context, String backend, int uid,
      String code, String cwd) {
    if (context == null || context.getExecutionScope() == null
        || context.getExecutionScope().getExecutionId().isEmpty()) return false;
    ToolExecutionScope scope = context.getExecutionScope();
    scope.requireActive();
    String hash = ToolExecutionScope.fingerprint(backend + "\n" + uid + "\n" + cwd + "\n" + code);
    JSONObject details = new JSONObject().put("backend", backend).put("uid", uid)
        .put("cwd", cwd).put("command", code).put("fingerprint", hash);
    scope.record(ToolExecutionAuditPort.Stage.REQUESTED, details);
    if (uid < 10000 || ShellSafetyPolicy.containsKnownPrivilegedCode(code)) {
      scope.record(ToolExecutionAuditPort.Stage.DENIED, details.put("reason", "未知/特权身份或包含已识别的危险代码。"));
      return false;
    }
    boolean approved = context.getSettings().confirmExecution(new Approval(scope, backend, uid, cwd,
        code, "脚本、构建及其依赖仍可能调用已授权 root；本功能不是安全沙箱。仅允许本次执行。", hash));
    scope.requireActive();
    scope.record(approved ? ToolExecutionAuditPort.Stage.APPROVED : ToolExecutionAuditPort.Stage.DENIED,
        details.put("reason", approved ? "已允许一次" : "用户未允许本次执行"));
    return approved;
  }

  @Override public ShellRequest.ShellResult execute(ShellRequest request, ShellRequest.ShellOutputSink sink) {
    try {
      return prepare(request).execute(sink, null);
    } catch (SecurityException | java.util.concurrent.CancellationException e) {
      return ShellRequest.ShellResult.error(e.getMessage());
    }
  }
}
