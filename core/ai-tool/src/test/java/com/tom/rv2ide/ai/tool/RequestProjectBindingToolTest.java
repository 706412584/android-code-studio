/*
 * This file is part of AndroidCodeStudio.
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

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolCall;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

final class RequestProjectBindingToolTest {

  /** Only the user-selection boundary is replaced; tool validation and executor remain real. */
  private static class Binding implements ProjectBindingPort {
    private final List<String> reasons = new ArrayList<>();
    private String workspace = "";
    private String selection = "";
    private Exception failure;

    @Override public String getWorkspacePath() { return workspace; }
    @Override public String getSystemPrompt() { return "workspace=" + workspace; }
    @Override public boolean requestBinding(String reason) throws Exception {
      reasons.add(reason);
      if (failure != null) throw failure;
      workspace = selection;
      return !workspace.isEmpty();
    }
  }

  private static JSONObject request(String reason) {
    return new JSONObject().put("reason", reason);
  }

  private static ToolContext context(Binding binding) {
    return ToolContext.builder().projectBinding(binding).build();
  }

  private static void assertRejectedWithoutConsumingRequest(JSONObject input) {
    Binding binding = new Binding();
    RequestProjectBindingTool tool = new RequestProjectBindingTool();
    ToolContext context = context(binding);

    ToolResult rejected = tool.execute(input, context);

    assertTrue(rejected.isError(), rejected.getContent());
    assertTrue(binding.reasons.isEmpty(), "invalid input must not open the project picker");
    assertEquals("", context.getHomePath());
    ToolResult corrected = tool.execute(request("读取源码"), context);
    assertFalse(corrected.isError(), corrected.getContent());
    assertEquals(List.of("读取源码"), binding.reasons,
        "validation failures must not consume the one permitted user request");
  }

  @Test
  void missingBindingPortReturnsActionableError() {
    RequestProjectBindingTool tool = new RequestProjectBindingTool();

    ToolResult absentContext = tool.execute(request("读取源码"), null);
    ToolResult absentPort = tool.execute(request("读取源码"), ToolContext.builder().build());

    assertTrue(absentContext.isError());
    assertTrue(absentPort.isError());
    assertTrue(absentPort.getContent().contains("用户主动选择"), absentPort.getContent());
    Binding binding = new Binding();
    assertFalse(tool.execute(request("读取源码"), context(binding)).isError());
    assertEquals(List.of("读取源码"), binding.reasons);
  }

  @Test
  void alreadyBoundWorkspaceDoesNotAskOrReplaceSelection(@TempDir Path project) {
    Binding binding = new Binding();
    binding.workspace = project.toString();
    binding.selection = project.resolve("different").toString();
    ToolContext context = context(binding);

    ToolResult result = new RequestProjectBindingTool().execute(request("读取源码"), context);

    assertFalse(result.isError(), result.getContent());
    assertTrue(result.getContent().contains(project.toString()));
    assertEquals(project.toString(), context.getHomePath());
    assertTrue(binding.reasons.isEmpty());
  }

  @Test
  void missingNullAndBlankReasonsDoNotConsumeUserRequest() {
    assertAll(
        () -> assertRejectedWithoutConsumingRequest(new JSONObject()),
        () -> assertRejectedWithoutConsumingRequest(request("")),
        () -> assertRejectedWithoutConsumingRequest(request(" \t\n")),
        () -> assertRejectedWithoutConsumingRequest(new JSONObject().put("reason", JSONObject.NULL)));
  }

  @Test
  void nonStringReasonsAreRejectedBeforeOpeningPicker() {
    // The schema requires a string; coercing JSON objects/numbers is not validation.
    assertAll(
        () -> assertRejectedWithoutConsumingRequest(new JSONObject().put("reason", 7)),
        () -> assertRejectedWithoutConsumingRequest(new JSONObject().put("reason", false)),
        () -> assertRejectedWithoutConsumingRequest(new JSONObject().put("reason",
            new JSONObject().put("path", "/model-selected"))));
  }

  @Test
  void modelSuppliedPathsAreRejectedEvenWhenNullOrBlank() {
    assertAll(
        () -> assertRejectedWithoutConsumingRequest(request("读取源码").put("path", "/guessed")),
        () -> assertRejectedWithoutConsumingRequest(request("读取源码").put("cwd", JSONObject.NULL)),
        () -> assertRejectedWithoutConsumingRequest(request("读取源码").put("project_path", "")));
  }

  @Test
  void acceptedSelectionUsesTrimmedReasonAndUpdatesExistingContext(@TempDir Path project) {
    Binding binding = new Binding();
    binding.selection = project.toString();
    ToolContext context = context(binding);
    RequestProjectBindingTool tool = new RequestProjectBindingTool();

    ToolResult accepted = tool.execute(request(" \t读取中文源码\n"), context);
    ToolResult repeated = tool.execute(request("再次申请"), context);

    assertFalse(accepted.isError(), accepted.getContent());
    assertTrue(accepted.getContent().contains(project.toString()));
    assertEquals(project.toString(), context.getHomePath());
    assertTrue(context.allowsTool("file_read"));
    assertFalse(repeated.isError(), repeated.getContent());
    assertEquals(List.of("读取中文源码"), binding.reasons);
  }

  @Test
  void cancelledSelectionDoesNotReopenPickerAfterUserCouldChooseAgain(@TempDir Path project) {
    Binding binding = new Binding();
    ToolContext context = context(binding);
    RequestProjectBindingTool tool = new RequestProjectBindingTool();

    ToolResult cancelled = tool.execute(request("读取源码"), context);
    binding.selection = project.toString();
    ToolResult retry = tool.execute(request("换个理由继续申请"), context);

    assertFalse(cancelled.isError(), "closing the picker is a valid user choice");
    assertTrue(cancelled.getContent().contains("未绑定项目"), cancelled.getContent());
    assertFalse(retry.isError(), retry.getContent());
    assertTrue(retry.getContent().contains("已申请过"), retry.getContent());
    assertEquals(List.of("读取源码"), binding.reasons);
    assertEquals("", context.getHomePath());
    assertFalse(context.allowsTool("file_read"));
  }

  @Test
  void failedSelectionSurfacesErrorAndCannotBeRetriedInSameRun(@TempDir Path project) {
    Binding binding = new Binding();
    binding.failure = new IOException("会话绑定已变化");
    RequestProjectBindingTool tool = new RequestProjectBindingTool();
    ToolContext context = context(binding);

    ToolResult failed = tool.execute(request("读取源码"), context);
    binding.failure = null;
    binding.selection = project.toString();
    ToolResult retry = tool.execute(request("重试"), context);

    assertTrue(failed.isError());
    assertTrue(failed.getContent().contains("会话绑定已变化"), failed.getContent());
    assertFalse(retry.isError(), retry.getContent());
    assertEquals(List.of("读取源码"), binding.reasons);
    assertEquals("", context.getHomePath());
    assertFalse(context.allowsTool("file_write"));
  }

  @Test
  void interruptedSelectionRestoresInterruptAndConsumesRequest() {
    Binding binding = new Binding();
    binding.failure = new InterruptedException("选择已取消");
    RequestProjectBindingTool tool = new RequestProjectBindingTool();
    try {
      ToolResult result = tool.execute(request("读取源码"), context(binding));

      assertTrue(result.isError());
      assertTrue(Thread.currentThread().isInterrupted(), "cancellation must reach the agent loop");
      Thread.interrupted();
      binding.failure = null;
      assertFalse(tool.execute(request("再次申请"), context(binding)).isError());
      assertEquals(List.of("读取源码"), binding.reasons);
      assertEquals("", binding.workspace);
    } finally {
      Thread.interrupted();
    }
  }

  @Test
  void requestLimitIsPerToolInstanceNotSharedAcrossRuns() {
    Binding binding = new Binding();
    ToolContext context = context(binding);

    ToolResult firstRun = new RequestProjectBindingTool().execute(request("第一次运行"), context);
    ToolResult nextRun = new RequestProjectBindingTool().execute(request("新一次运行"), context);

    assertFalse(firstRun.isError());
    assertFalse(nextRun.isError());
    assertEquals(List.of("第一次运行", "新一次运行"), binding.reasons);
    assertEquals("", context.getHomePath());
  }

  @Test
  void secondRequestCannotOpenAnotherPickerWhileFirstIsPending() throws Exception {
    CountDownLatch entered = new CountDownLatch(1);
    CountDownLatch release = new CountDownLatch(1);
    Binding binding = new Binding() {
      @Override public boolean requestBinding(String reason) throws Exception {
        entered.countDown();
        assertTrue(release.await(10, TimeUnit.SECONDS), "test must release the pending picker");
        return super.requestBinding(reason);
      }
    };
    RequestProjectBindingTool tool = new RequestProjectBindingTool();
    ToolContext context = context(binding);
    ExecutorService worker = Executors.newSingleThreadExecutor();
    try {
      Future<ToolResult> first = worker.submit(() -> tool.execute(request("首次申请"), context));
      assertTrue(entered.await(10, TimeUnit.SECONDS), "first request must reach the picker");

      ToolResult second = tool.execute(request("并发申请"), context);

      assertFalse(second.isError(), second.getContent());
      assertTrue(second.getContent().contains("已申请过"), second.getContent());
      release.countDown();
      assertFalse(first.get(10, TimeUnit.SECONDS).isError());
      assertEquals(List.of("首次申请"), binding.reasons);
      assertEquals("", context.getHomePath());
    } finally {
      release.countDown();
      worker.shutdownNow();
      assertTrue(worker.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  @Test
  void malformedArgumentsDoNotConsumeRequestAndKeepCallIdentity() {
    Binding binding = new Binding();
    ToolRegistry registry = new ToolRegistry();
    registry.register(new RequestProjectBindingTool());
    ToolExecutor executor = new ToolExecutor(registry, null, null);

    ToolResult malformed = executor.execute(
        new ToolCall("bad", "request_project_binding", "{broken"), context(binding));
    ToolResult corrected = executor.execute(
        new ToolCall("good", "request_project_binding", request("读取源码").toString()), context(binding));

    assertTrue(malformed.isError());
    assertEquals("bad", malformed.getToolCallId());
    assertEquals("request_project_binding", malformed.getToolName());
    assertFalse(corrected.isError(), corrected.getContent());
    assertEquals("good", corrected.getToolCallId());
    assertEquals(List.of("读取源码"), binding.reasons);
  }

  @Test
  void unboundReadonlySessionCanAskUserToBind(@TempDir Path project) {
    Binding binding = new Binding();
    binding.selection = project.toString();
    ToolSettingsPort readonly = new ToolSettingsPort() {
      @Override public String getPermissionMode() { return PERMISSION_READONLY; }
    };
    ToolRegistry registry = new ToolRegistry();
    registry.register(new RequestProjectBindingTool());
    ToolExecutor executor = new ToolExecutor(registry, new ToolPermissionService(readonly, registry), null);
    ToolContext context = ToolContext.builder().projectBinding(binding).settings(readonly).build();

    ToolResult result = executor.execute(new ToolCall("bind", "request_project_binding",
        request("只读分析源码").toString()), context);

    assertFalse(result.isError(), result.getContent());
    assertEquals("bind", result.getToolCallId());
    assertEquals(project.toString(), context.getHomePath());
    assertEquals(List.of("只读分析源码"), binding.reasons);
  }
}
