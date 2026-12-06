package com.tom.rv2ide.ai.tool;

import static org.junit.jupiter.api.Assertions.*;

import com.tom.rv2ide.ai.tool.api.ToolCall;
import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

final class ToolExecutionAuditTest {
  private static final class Probe extends BaseTool {
    final Runnable action;
    Probe(Runnable action) { this.action = action; }
    @Override public String getName() { return "audit_probe"; }
    @Override public String getDescription() { return "假执行器"; }
    @Override public ToolCategory getCategory() { return ToolCategory.WRITE; }
    @Override public JSONObject getParameters() { return new JSONObject(); }
    @Override public ToolResult execute(JSONObject input, ToolContext context) {
      action.run();
      return ok("完成");
    }
  }

  private ToolExecutor executor(Probe probe) {
    ToolRegistry registry = new ToolRegistry();
    registry.register(probe);
    return new ToolExecutor(registry, null, null);
  }

  private ToolContext context(ToolExecutionAuditPort audit) {
    return ToolContext.builder().homePath("/w").conversationId("c")
        .executionScope(ToolExecutionScope.forRun("c", audit, () -> false)).build();
  }

  @Test void dispatchIsDurableBeforeActionAndFinishIsImmediate() {
    List<ToolExecutionAuditPort.Event> events = new ArrayList<>();
    Probe probe = new Probe(() -> assertEquals(ToolExecutionAuditPort.Stage.DISPATCHING,
        events.get(events.size() - 1).getStage()));
    assertFalse(executor(probe).execute(new ToolCall("same", probe.getName(), "{}"),
        context(events::add)).isError());
    assertEquals(List.of(ToolExecutionAuditPort.Stage.REQUESTED,
        ToolExecutionAuditPort.Stage.APPROVED, ToolExecutionAuditPort.Stage.DISPATCHING,
        ToolExecutionAuditPort.Stage.FINISHED), events.stream().map(e -> e.getStage()).toList());
    assertEquals(1, events.stream().map(e -> e.getExecutionId()).distinct().count());
    assertEquals("", events.get(0).getParentExecutionId());
  }

  @Test void durableFailureNeverDispatchesAndStopsFollowingCalls() {
    AtomicInteger actions = new AtomicInteger();
    ToolExecutor executor = executor(new Probe(actions::incrementAndGet));
    ToolContext context = context(event -> { throw new IOException("disk full"); });
    ToolCall call = new ToolCall("call", "audit_probe", "{}");
    assertTrue(executor.executeConfirmed(call, context).isError());
    assertTrue(executor.execute(call, context).isError());
    assertEquals(0, actions.get());
    assertNotNull(context.getExecutionScope().getFailure());
  }

  @Test void resultWriteFailureNeverRepeatsAlreadyDispatchedAction() {
    AtomicInteger actions = new AtomicInteger();
    ToolExecutor executor = executor(new Probe(actions::incrementAndGet));
    ToolContext context = context(event -> {
      if (event.getStage() == ToolExecutionAuditPort.Stage.FINISHED) throw new IOException("disk full");
    });
    ToolCall call = new ToolCall("call", "audit_probe", "{}");
    assertTrue(executor.execute(call, context).getContent().contains("结果可能未知"));
    assertTrue(executor.execute(call, context).isError());
    assertEquals(1, actions.get());
  }

  @Test void repeatedNestedCallIdsGetUniqueExecutionsAndKeepParent() {
    List<ToolExecutionAuditPort.Event> events = new ArrayList<>();
    ToolContext root = context(events::add);
    ToolExecutionScope parent = root.getExecutionScope().child("parent-call", "parent");
    ToolContext child = root.withExecutionScope(parent).withToolCallId("parent-call")
        .withProgressListener(message -> {});
    ToolExecutor executor = executor(new Probe(() -> {}));
    ExecutorToolInvoker invoker = new ExecutorToolInvoker(executor);
    invoker.invoke("audit_probe", new JSONObject(), child);
    invoker.invoke("audit_probe", new JSONObject(), child);
    assertEquals(2, events.stream().map(e -> e.getExecutionId()).distinct().count());
    assertTrue(events.stream().allMatch(e -> parent.getExecutionId().equals(e.getParentExecutionId())));
  }

  @Test void concurrentCallsCannotShareExecutionIdentity() throws Exception {
    List<ToolExecutionAuditPort.Event> events = java.util.Collections.synchronizedList(new ArrayList<>());
    ToolContext context = context(events::add);
    ToolExecutor executor = executor(new Probe(() -> {}));
    java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newFixedThreadPool(4);
    try {
      List<java.util.concurrent.Callable<ToolResult>> calls = new ArrayList<>();
      for (int i = 0; i < 16; i++) calls.add(() -> executor.execute(
          new ToolCall("same", "audit_probe", "{}"), context));
      for (java.util.concurrent.Future<ToolResult> result : pool.invokeAll(calls)) {
        assertFalse(result.get().isError());
      }
      assertEquals(16, events.stream().map(e -> e.getExecutionId()).distinct().count());
    } finally { pool.shutdownNow(); }
  }
}
