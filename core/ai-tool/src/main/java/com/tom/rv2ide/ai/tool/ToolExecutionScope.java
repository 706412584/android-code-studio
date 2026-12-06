package com.tom.rv2ide.ai.tool;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.NoSuchAlgorithmException;
import java.util.UUID;
import java.util.concurrent.atomic.AtomicReference;
import org.json.JSONObject;

/** 显式传递的运行/调用作用域；并行、嵌套与后台共享中止状态，不共享批准票据。 */
public final class ToolExecutionScope implements ToolContext.CancellationSignal {
  private static final String PROCESS_INSTANCE_ID = UUID.randomUUID().toString();
  private static final java.util.Map<String, String> ACTIVE_RUNS = new java.util.concurrent.ConcurrentHashMap<>();
  private static final java.util.Map<String, String> ACTIVE_BACKGROUND = new java.util.concurrent.ConcurrentHashMap<>();

  public void startRun() { ACTIVE_RUNS.put(run.id, run.conversationId); }
  public void finishRun() { ACTIVE_RUNS.remove(run.id); }
  public void startBackground() { ACTIVE_BACKGROUND.put(executionId, run.conversationId); }
  public void finishBackground() { ACTIVE_BACKGROUND.remove(executionId); }

  /** 只认当前进程实际登记的运行；相同进程中已结束的旧运行也不能冒充仍在执行。 */
  public static boolean isActive(ToolExecutionAuditPort.Event event) {
    return PROCESS_INSTANCE_ID.equals(event.getProcessInstanceId())
        && (event.getConversationId().equals(ACTIVE_RUNS.get(event.getRunId()))
            || event.getConversationId().equals(ACTIVE_BACKGROUND.get(event.getExecutionId())));
  }

  private static final class Run {
    final String id = UUID.randomUUID().toString();
    final String conversationId;
    final ToolExecutionAuditPort audit;
    final ToolContext.CancellationSignal cancellation;
    final AtomicReference<String> failure;

    Run(String conversationId, ToolExecutionAuditPort audit,
        ToolContext.CancellationSignal cancellation, AtomicReference<String> failure) {
      this.conversationId = conversationId;
      this.audit = audit;
      this.cancellation = cancellation;
      this.failure = failure;
    }
  }

  private final Run run;
  private final String executionId;
  private final String parentExecutionId;
  private final String callId;
  private final String toolName;
  private boolean dispatched;

  public static ToolExecutionScope forRun(String conversationId, ToolExecutionAuditPort audit,
      ToolContext.CancellationSignal cancellation) {
    if (audit == null) throw new IllegalArgumentException("执行审计端口未接入");
    return new ToolExecutionScope(new Run(conversationId, audit, cancellation, new AtomicReference<>()), "", "", "");
  }

  private ToolExecutionScope(Run run, String parentExecutionId, String callId, String toolName) {
    this.run = run;
    this.executionId = toolName.isEmpty() ? "" : UUID.randomUUID().toString();
    this.parentExecutionId = parentExecutionId;
    this.callId = callId;
    this.toolName = toolName;
  }

  public ToolExecutionScope child(String callId, String toolName) {
    return new ToolExecutionScope(run, executionId.isEmpty() ? parentExecutionId : executionId, callId, toolName);
  }

  public ToolExecutionScope subRun(String conversationId, ToolExecutionAuditPort audit,
      ToolContext.CancellationSignal cancellation) {
    return new ToolExecutionScope(new Run(conversationId, audit,
        () -> isCancelled() || (cancellation != null && cancellation.isCancelled()), run.failure),
        executionId, "", "");
  }

  public String getExecutionId() { return executionId; }
  public String getCallId() { return callId; }
  public String getConversationId() { return run.conversationId; }
  public static String processInstanceId() { return PROCESS_INSTANCE_ID; }
  public String getFailure() { return run.failure.get(); }
  public boolean wasDispatched() { return dispatched; }

  public boolean isCancelled() {
    return run.failure.get() != null || Thread.currentThread().isInterrupted()
        || (run.cancellation != null && run.cancellation.isCancelled());
  }

  public void requireActive() {
    String reason = run.failure.get();
    if (reason != null) throw new AuditFailure(reason);
    if (isCancelled()) throw new java.util.concurrent.CancellationException("执行已取消");
  }

  public void record(ToolExecutionAuditPort.Stage stage, JSONObject details) {
    // 取消后仍须保存终态，不能因为停止按钮而抹掉已产生的影响。
    if (stage == ToolExecutionAuditPort.Stage.DISPATCHING) requireActive();
    try {
      run.audit.appendDurable(new ToolExecutionAuditPort.Event(executionId, parentExecutionId,
          run.conversationId, run.id, PROCESS_INSTANCE_ID, callId, toolName,
          System.currentTimeMillis(), stage, details));
    } catch (IOException | RuntimeException e) {
      String message = "执行记录保存失败，已停止后续操作。"
          + (dispatched ? "已派发操作的结果可能未知，请先检查状态，不要自动重跑。" : "本次操作未派发。");
      run.failure.compareAndSet(null, message);
      throw new AuditFailure(message, e);
    }
    if (stage == ToolExecutionAuditPort.Stage.DISPATCHING) dispatched = true;
  }

  /** 绑定未经脱敏的完整执行对象；正文只进入私有审计日志，不输出到 logcat。 */
  public static String fingerprint(String value) {
    try {
      byte[] digest = MessageDigest.getInstance("SHA-256")
          .digest(value.getBytes(StandardCharsets.UTF_8));
      StringBuilder out = new StringBuilder(64);
      for (byte b : digest) out.append(String.format(java.util.Locale.ROOT, "%02x", b & 0xff));
      return out.toString();
    } catch (NoSuchAlgorithmException e) {
      throw new IllegalStateException(e);
    }
  }

  public static final class AuditFailure extends RuntimeException {
    public AuditFailure(String message) { super(message); }
    public AuditFailure(String message, Throwable cause) { super(message, cause); }
  }
}
