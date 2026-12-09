package com.tom.rv2ide.ai.agent.context;

import static org.junit.jupiter.api.Assertions.*;

import com.tom.rv2ide.ai.agent.AgentEvent;
import org.junit.jupiter.api.Test;

class CompactionStatusTest {
  @Test
  void lifecyclePreservesIdentityAndStartingEstimate() {
    CompactionStatus started = CompactionStatus.started(CompactionStatus.Trigger.MANUAL, 48600, 8);
    CompactionStatus done = started.succeeded(12300);
    assertTrue(started.isRunning());
    assertFalse(done.isRunning());
    assertEquals(started.getId(), done.getId());
    assertEquals(started.getStartedAt(), done.getStartedAt());
    assertEquals(48600, done.getBeforeTokens());
    assertEquals(12300, done.getAfterTokens());
    assertEquals(8, done.getReplacedMessages());
    assertEquals(CompactionStatus.Trigger.MANUAL, done.getTrigger());
    assertEquals(CompactionStatus.Phase.SUCCEEDED, done.getPhase());
    assertTrue(done.toDisplayText().contains("48.6 K → 12.3 K tokens，释放约 36.3 K"));
    assertTrue(started.toDisplayText().contains("正在压缩上下文"));
    AgentEvent event = AgentEvent.compaction(done);
    assertEquals(AgentEvent.Type.CONTEXT_COMPACTION, event.getType());
    assertSame(done, event.getCompaction());
    assertEquals(done.toDisplayText(), event.getMessage());
  }

  @Test
  void estimatesNeverPretendGrowthOrUnknownUsageIsSavings() {
    CompactionStatus started = CompactionStatus.started(CompactionStatus.Trigger.AUTO, 1000, 2);
    assertTrue(started.toDisplayText().contains("正在自动压缩"));
    assertTrue(started.succeeded(1500).toDisplayText().contains("增加约 0.5 K"));
    assertFalse(started.succeeded(1500).toDisplayText().contains("释放"));
    assertTrue(started.succeeded(-1).toDisplayText().contains("压缩后用量暂不可用"));
    assertFalse(started.succeeded(-1).toDisplayText().contains("0.0 K"));
    CompactionStatus unknownBefore = CompactionStatus.started(CompactionStatus.Trigger.MANUAL, -1, 2);
    assertTrue(unknownBefore.succeeded(1000).toDisplayText().contains("压缩前用量暂不可用"));
    assertTrue(unknownBefore.succeeded(1000).toDisplayText().contains("压缩后约 1.0 K tokens"));
    assertFalse(unknownBefore.succeeded(1000).toDisplayText().contains("增加"));
    assertFalse(unknownBefore.succeeded(1000).toDisplayText().contains("释放"));
    assertTrue(started.succeeded(1000).toDisplayText().contains("释放约 0.0 K"));
    assertTrue(started.failed("没有可压缩的内容").toDisplayText().contains("失败：没有可压缩的内容"));
    assertTrue(started.cancelled().toDisplayText().contains("已取消"));
    assertEquals(CompactionStatus.Phase.CANCELLED, started.cancelled().getPhase());
    assertEquals(CompactionStatus.Phase.FAILED, started.failed("失败").getPhase());
  }
}
