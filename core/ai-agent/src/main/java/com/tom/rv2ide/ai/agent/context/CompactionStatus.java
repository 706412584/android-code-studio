package com.tom.rv2ide.ai.agent.context;

import java.util.Locale;
import java.util.UUID;

/** 一次上下文压缩的不可变展示状态；token 数均为模型可见消息的估算值。 */
public final class CompactionStatus {
  public enum Trigger { MANUAL, AUTO, MID_RUN }
  public enum Phase { RUNNING, SUCCEEDED, FAILED, CANCELLED }

  private final String id;
  private final Trigger trigger;
  private final Phase phase;
  private final long startedAt;
  private final int beforeTokens;
  private final int afterTokens;
  private final int replacedMessages;
  private final String reason;

  private CompactionStatus(String id, Trigger trigger, Phase phase, long startedAt,
      int beforeTokens, int afterTokens, int replacedMessages, String reason) {
    this.id = id;
    this.trigger = trigger;
    this.phase = phase;
    this.startedAt = startedAt;
    this.beforeTokens = beforeTokens;
    this.afterTokens = afterTokens;
    this.replacedMessages = replacedMessages;
    this.reason = reason;
  }

  public static CompactionStatus started(Trigger trigger, int beforeTokens, int replacedMessages) {
    return new CompactionStatus(UUID.randomUUID().toString(), trigger, Phase.RUNNING,
        System.currentTimeMillis(), beforeTokens, -1, replacedMessages, "");
  }

  /** 压缩已提交；afterTokens 为 -1 表示提交成功但无法取得用量。 */
  public CompactionStatus succeeded(int afterTokens) {
    return finish(Phase.SUCCEEDED, afterTokens, "");
  }

  public CompactionStatus failed(String reason) {
    return finish(Phase.FAILED, -1, reason);
  }

  public CompactionStatus cancelled() {
    return finish(Phase.CANCELLED, -1, "");
  }

  private CompactionStatus finish(Phase phase, int afterTokens, String reason) {
    return new CompactionStatus(id, trigger, phase, startedAt, beforeTokens,
        afterTokens, replacedMessages, reason);
  }

  public String getId() { return id; }
  public Trigger getTrigger() { return trigger; }
  public Phase getPhase() { return phase; }
  public long getStartedAt() { return startedAt; }
  public int getBeforeTokens() { return beforeTokens; }
  public int getAfterTokens() { return afterTokens; }
  public int getReplacedMessages() { return replacedMessages; }
  public String getReason() { return reason; }
  public boolean isRunning() { return phase == Phase.RUNNING; }

  public String toDisplayText() {
    switch (phase) {
      case RUNNING:
        return (trigger == Trigger.MANUAL ? "正在压缩上下文…" : "正在自动压缩上下文…")
            + "（压缩前约 " + formatTokens(beforeTokens) + " tokens）";
      case SUCCEEDED:
        String title = "上下文已压缩（" + replacedMessages + " 条消息）\n";
        if (afterTokens < 0) {
          return title + "压缩前约 " + formatTokens(beforeTokens) + " tokens；压缩后用量暂不可用";
        }
        if (beforeTokens < 0) {
          return title + "压缩前用量暂不可用；压缩后约 " + formatTokens(afterTokens) + " tokens";
        }
        int saved = beforeTokens - afterTokens;
        return title + "约 " + formatTokens(beforeTokens) + " → " + formatTokens(afterTokens)
            + " tokens，" + (saved >= 0 ? "释放约 " : "增加约 ")
            + formatTokens(Math.abs(saved)) + " tokens";
      case CANCELLED:
        return "上下文压缩已取消，原上下文保持不变。";
      default:
        return "上下文压缩失败：" + reason;
    }
  }

  private static String formatTokens(int tokens) {
    return tokens < 0 ? "未知" : String.format(Locale.ROOT, "%.1f K", tokens / 1000.0);
  }
}
