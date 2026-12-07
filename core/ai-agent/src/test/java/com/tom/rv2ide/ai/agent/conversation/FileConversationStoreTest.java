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

package com.tom.rv2ide.ai.agent.conversation;

import static org.junit.jupiter.api.Assertions.assertAll;
import static org.junit.jupiter.api.Assertions.assertArrayEquals;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/** 会话存储的 CRUD 与边界。 */
final class FileConversationStoreTest {

  private static FileConversationStore storeAt(Path dir) {
    return new FileConversationStore(dir.toFile());
  }

  @Test
  void historyPagesUseExclusiveAnchorsAndLatestUserTurn(@TempDir Path dir) throws Exception {
    FileConversationStore store = storeAt(dir);
    String id = store.create("分页标题", "/private/workspace", "m", "confirm").getId();
    UserMessageEntry first = UserMessageEntry.create(null, 1, "较早问题");
    UserMessageEntry second = UserMessageEntry.create(null, 3, "最近问题");
    store.append(id, first);
    store.append(id, AssistantMessageEntry.create(null, 2, "较早回答", "", List.of()));
    store.append(id, second);
    store.append(id, AssistantMessageEntry.create(null, 4, "最近回答", "", List.of()));
    ConversationLog.HistoryPage latest = store.readPage(id, "");
    assertEquals("分页标题", latest.getTitle());
    assertEquals(2, latest.getEntries().size());
    assertEquals(second.getUuid(), latest.getEntries().get(0).getUuid());
    assertTrue(latest.hasMore());
    ConversationLog.HistoryPage older = store.readPage(id, second.getUuid());
    assertEquals(first.getUuid(), older.getEntries().get(0).getUuid());
    assertEquals(2, older.getEntries().size());
    assertFalse(older.hasMore());
    assertThrows(IOException.class, () -> store.readPage(id, java.util.UUID.randomUUID().toString()));
  }

  @Test
  void historyPageIsBoundedAndDoesNotHydrateImages(@TempDir Path dir) throws Exception {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1, "截图"));
    store.append(id, ToolResultEntry.create(null, 2,
        com.tom.rv2ide.ai.tool.api.ToolResult.withImage("capture", "截图成功", "secret-image", "image/png")));
    ToolResultEntry image = (ToolResultEntry) store.readPage(id, "").getEntries().get(1);
    assertTrue(image.hasImage());
    assertEquals("", image.getImageBase64());
    store.append(id, UserMessageEntry.create(null, 3, "x".repeat(ConversationLog.HISTORY_LINE_BYTES)));
    assertThrows(IOException.class, () -> store.readPage(id, ""));
  }

  @Test
  void historyPageSkipsBrokenTailAndCapsEntryCount(@TempDir Path dir) throws Exception {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1, "长回合"));
    for (int i = 0; i < 120; i++) {
      store.append(id, AssistantMessageEntry.create(null, i + 2, "步骤 " + i, "", List.of()));
    }
    Files.writeString(dir.resolve(id + ".jsonl"), "{broken", java.nio.file.StandardOpenOption.APPEND);
    ConversationLog.HistoryPage page = store.readPage(id, "");
    assertEquals(100, page.getEntries().size());
    assertTrue(page.hasMore());
  }

  @Test
  void createsListsAndReadsConversation(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    ConversationSummary created = store.create("第一个会话", "/workspace", "agnes-2.5-flash", "confirm");

    assertFalse(created.getId().isEmpty());
    assertEquals("第一个会话", created.getTitle());
    // 摘要要带出工作区：列表页靠它标注「这条会话属于哪个项目」，
    // AgentOrchestrator 也靠它判断会话归属，不必再逐个读会话文件。
    assertEquals("/workspace", created.getCwd());
    assertTrue(store.exists(created.getId()));

    List<ConversationSummary> list = store.list();
    assertEquals(1, list.size());
    assertEquals(created.getId(), list.get(0).getId());
    assertEquals("/workspace", list.get(0).getCwd());

    // 首条应为 session-meta
    List<ConversationLog.EntryLocation> entries = store.read(created.getId());
    assertEquals(ConversationEntry.Type.SESSION_META, entries.get(0).getEntry().getType());
    SessionMetaEntry meta = assertInstanceOf(SessionMetaEntry.class, entries.get(0).getEntry());
    assertEquals("/workspace", meta.getCwd());
    assertEquals("agnes-2.5-flash", meta.getModel());
    assertEquals("confirm", meta.getPermissionMode());
  }

  /** 摘要在整个会话生命周期里都带着创建时的工作区。 */
  @Test
  void summaryKeepsWorkspaceAcrossLaterAppends(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/project/alpha", "m", "confirm").getId();

    store.append(id, UserMessageEntry.create(null, 1L, "继续"));
    store.append(id, AssistantMessageEntry.create(null, 2L, "好", "", List.of()));
    store.rename(id, "换个标题");

    List<ConversationSummary> list = store.list();
    assertEquals(1, list.size());
    assertEquals("/project/alpha", list.get(0).getCwd());
  }

  /**
   * 追加第二条 meta 时，仍是**第一条**的 cwd 生效。
   *
   * <p>这条才真正钉住「第一条生效」这个不变量。只追加一条 meta 的测试挡不住
   * 「取最后一条」的实现——那种写法同样会通过。生产代码目前没有追加第二条 meta
   * 的路径，但语义必须先定死，否则将来加「会话中途换工作区」时无从判断该改哪边。
   */
  @Test
  void summaryKeepsFirstMetaCwdWhenSecondMetaAppended(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/project/first", "m", "confirm").getId();

    store.append(id, SessionMetaEntry.create(2L, "/project/second", "m2", "confirm"));

    List<ConversationSummary> list = store.list();
    assertEquals(1, list.size());
    assertEquals("/project/first", list.get(0).getCwd());
  }

  /**
   * 首条 meta 的 cwd 为空串时，仍以它为准，不被后面的非空 meta 顶掉。
   *
   * <p>这正是「用 isEmpty() 判是否已取过」会写错的地方：那样写会让第二条生效，
   * 与「第一条生效」矛盾。用 cwdTaken 标记才对。
   */
  @Test
  void summaryKeepsEmptyCwdFromFirstMeta(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "", "m", "confirm").getId();

    store.append(id, SessionMetaEntry.create(2L, "/project/second", "m2", "confirm"));

    List<ConversationSummary> list = store.list();
    assertEquals(1, list.size());
    assertEquals("", list.get(0).getCwd());
  }

  /** 无 meta 的会话（旧版本或外部生成的日志）cwd 为空串，调用方按「不匹配」处理而不是崩。 */
  @Test
  void summaryCwdIsEmptyWhenNoMetaEntry(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();

    // 覆盖成不含 meta 的日志
    ConversationLog log = new ConversationLog(new File(dir.toFile(), id + ".jsonl"));
    assertTrue(log.delete());
    log.append(UserMessageEntry.create(null, 1L, "没有 meta 的会话"));

    List<ConversationSummary> list = store.list();
    assertEquals(1, list.size());
    assertEquals("", list.get(0).getCwd());
  }

  @Test
  void bindingPreservesHistoryMetadataAndFork(@TempDir Path dir) throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    ConversationSummary original = store.createSubAgent("标题", "", "m", "confirm", "parent", "explore");
    String id = original.getId();
    store.append(id, UserMessageEntry.create(null, 1, "你好"));
    store.append(id, AssistantMessageEntry.create(null, 2, "你好", "", List.of()));
    List<ConversationLog.EntryLocation> before = store.read(id);
    Path logFile = store.getDirectory().toPath().resolve(id + ".jsonl");
    byte[] originalBytes = Files.readAllBytes(logFile);
    String project = Files.createDirectory(dir.resolve("project")).toFile().getCanonicalPath();
    ConversationSummary bound = store.bindWorkspace(id, "", project);
    assertEquals(id, bound.getId());
    assertEquals(project, bound.getCwd());
    assertEquals(original.getCreatedAt(), bound.getCreatedAt());
    assertEquals("标题", bound.getTitle());
    assertEquals("parent", bound.getParentId());
    assertEquals("explore", bound.getSubagentType());
    assertEquals(2, bound.getMessageCount());
    FileConversationStore reopened = storeAt(dir.resolve("conversations"));
    List<ConversationLog.EntryLocation> after = reopened.read(id);
    byte[] boundBytes = Files.readAllBytes(logFile);
    assertArrayEquals(originalBytes, java.util.Arrays.copyOf(boundBytes, originalBytes.length),
        "绑定只能追加，不能重序列化或改写任何历史字节");
    assertEquals(project, reopened.list().get(0).getCwd(), "重开后摘要必须采用绑定日志");
    assertEquals("", assertInstanceOf(SessionMetaEntry.class, after.get(0).getEntry()).getCwd(),
        "不能偷偷回写创建时的 cwd");
    List<ConversationEntry> visible = reopened.readPage(id, "").getEntries();
    assertEquals(2, visible.size(), "绑定元数据不得出现在可见聊天历史中");
    assertEquals("你好", assertInstanceOf(UserMessageEntry.class, visible.get(0)).getContent());
    assertEquals("你好", assertInstanceOf(AssistantMessageEntry.class, visible.get(1)).getContent());
    assertEquals(before.size() + 1, after.size());
    for (int i = 0; i < before.size(); i++) {
      assertEquals(ConversationCodec.toLine(before.get(i).getEntry()),
          ConversationCodec.toLine(after.get(i).getEntry()));
    }
    assertEquals(project, assertInstanceOf(WorkspaceBindingEntry.class,
        after.get(after.size() - 1).getEntry()).getCwd());
    assertEquals(project, store.fork(id, after.size() - 1).getCwd());
    assertEquals("", store.fork(id, before.size() - 1).getCwd());
    store.bindWorkspace(id, project, project);
    assertEquals(after.size(), store.read(id).size());
  }

  @Test
  void bindingRejectsStaleSelectionMissingConversationAndInvalidDirectory(@TempDir Path dir)
      throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    String id = store.create(null, "", "m", "confirm").getId();
    String first = Files.createDirectory(dir.resolve("first")).toString();
    String second = Files.createDirectory(dir.resolve("second")).toString();
    store.bindWorkspace(id, "", first);
    assertThrows(IOException.class, () -> store.bindWorkspace(id, "", second));
    assertThrows(IOException.class, () -> store.bindWorkspace(id, first, "relative"));
    assertThrows(IOException.class, () -> store.bindWorkspace(id, first, dir.resolve("missing").toString()));
    assertThrows(IOException.class, () -> store.bindWorkspace(id, first, dir.getRoot().toString()));
    String canonicalFirst = new File(first).getCanonicalPath();
    store.bindWorkspace(id, canonicalFirst, second);
    assertEquals(new File(second).getCanonicalPath(), store.list().get(0).getCwd());
    store.delete(id);
    assertThrows(IOException.class, () -> store.bindWorkspace(id, "", first));
    assertFalse(store.exists(id));
    assertFalse(Files.exists(store.getDirectory().toPath().resolve(id + ".jsonl")),
        "过期选择不能复活已删除的会话");
    assertTrue(storeAt(store.getDirectory().toPath()).list().isEmpty());
  }

  @Test
  void invalidWorkspaceSelectionLeavesLogBytesUnchanged(@TempDir Path dir) throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    String id = store.create("保留历史", "", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1, "尚未选择项目"));
    Path log = store.getDirectory().toPath().resolve(id + ".jsonl");
    byte[] before = Files.readAllBytes(log);
    Path regularFile = Files.writeString(dir.resolve("not-a-directory"), "文件不是项目");

    assertAll(
        () -> assertBindingRejectedWithoutWriting(store, id, null, log, before),
        () -> assertBindingRejectedWithoutWriting(store, id, "", log, before),
        () -> assertBindingRejectedWithoutWriting(store, id, " \t\n", log, before),
        () -> assertBindingRejectedWithoutWriting(store, id, "relative/project", log, before),
        () -> assertBindingRejectedWithoutWriting(store, id, dir.getRoot().toString(), log, before),
        () -> assertBindingRejectedWithoutWriting(store, id, regularFile.toString(), log, before),
        () -> assertBindingRejectedWithoutWriting(store, id, dir.resolve("missing").toString(), log, before));
    assertEquals("", storeAt(store.getDirectory().toPath()).list().get(0).getCwd());
  }

  private static void assertBindingRejectedWithoutWriting(
      FileConversationStore store, String id, String selection, Path log, byte[] before)
      throws IOException {
    assertThrows(IOException.class, () -> store.bindWorkspace(id, "", selection));
    assertArrayEquals(before, Files.readAllBytes(log), "拒绝绑定不得向日志追加或回写");
  }

  @Test
  void canonicalWorkspaceIsPersistedAndEquivalentSelectionIsANoOp(@TempDir Path dir)
      throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    String id = store.create(null, "", "m", "confirm").getId();
    Path project = Files.createDirectories(dir.resolve("中文 项目"));
    Path child = Files.createDirectory(project.resolve("child"));
    String selected = child.resolve("..").toString();
    String canonical = project.toFile().getCanonicalPath();

    ConversationSummary bound = store.bindWorkspace(id, "", selected);

    assertEquals(canonical, bound.getCwd());
    Path log = store.getDirectory().toPath().resolve(id + ".jsonl");
    byte[] afterFirstBind = Files.readAllBytes(log);
    FileConversationStore reopened = storeAt(store.getDirectory().toPath());
    assertEquals(canonical, reopened.bindWorkspace(id, canonical, selected).getCwd());
    assertArrayEquals(afterFirstBind, Files.readAllBytes(log),
        "等价路径不能制造重复绑定记录");
    assertEquals(2, reopened.read(id).size());
  }

  @Test
  void staleExpectedWorkspaceCannotSucceedEvenForAlreadyBoundTarget(@TempDir Path dir)
      throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    String id = store.create(null, "", "m", "confirm").getId();
    String project = Files.createDirectory(dir.resolve("project")).toFile().getCanonicalPath();
    store.bindWorkspace(id, "", project);
    Path log = store.getDirectory().toPath().resolve(id + ".jsonl");
    byte[] beforeRetry = Files.readAllBytes(log);
    FileConversationStore reopened = storeAt(store.getDirectory().toPath());

    IOException stale = assertThrows(IOException.class,
        () -> reopened.bindWorkspace(id, "", project));
    assertThrows(IOException.class, () -> reopened.bindWorkspace(id, null, project));

    assertTrue(stale.getMessage().contains("绑定已变化"), stale.getMessage());
    assertArrayEquals(beforeRetry, Files.readAllBytes(log));
    assertEquals(project, reopened.list().get(0).getCwd());
  }

  @Test
  void invalidOrMissingSessionCannotCreateConversationDuringBinding(@TempDir Path dir)
      throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    String retained = store.create("保留", "", "m", "confirm").getId();
    String project = Files.createDirectory(dir.resolve("project")).toString();
    Path retainedLog = store.getDirectory().toPath().resolve(retained + ".jsonl");
    byte[] before = Files.readAllBytes(retainedLog);

    assertAll(
        () -> assertThrows(IOException.class, () -> store.bindWorkspace(null, "", project)),
        () -> assertThrows(IOException.class, () -> store.bindWorkspace("", "", project)),
        () -> assertThrows(IOException.class, () -> store.bindWorkspace("../escape", "", project)),
        () -> assertThrows(IOException.class, () -> store.bindWorkspace("deadbeef", "", project)));

    assertArrayEquals(before, Files.readAllBytes(retainedLog));
    assertEquals(List.of(retained), store.list().stream().map(ConversationSummary::getId).toList());
    assertFalse(Files.exists(store.getDirectory().toPath().resolve("deadbeef.jsonl")));
    assertFalse(Files.exists(dir.resolve("escape.jsonl")));
  }

  @Test
  void concurrentSelectionsWithSameExpectedWorkspaceAppendExactlyOneBinding(@TempDir Path dir)
      throws Exception {
    FileConversationStore store = storeAt(dir.resolve("conversations"));
    String id = store.create(null, "", "m", "confirm").getId();
    String first = Files.createDirectory(dir.resolve("first")).toFile().getCanonicalPath();
    String second = Files.createDirectory(dir.resolve("second")).toFile().getCanonicalPath();
    CountDownLatch ready = new CountDownLatch(2);
    CountDownLatch start = new CountDownLatch(1);
    ExecutorService workers = Executors.newFixedThreadPool(2);
    try {
      Future<ConversationSummary> firstResult = workers.submit(() -> {
        ready.countDown();
        assertTrue(start.await(10, TimeUnit.SECONDS));
        return store.bindWorkspace(id, "", first);
      });
      Future<ConversationSummary> secondResult = workers.submit(() -> {
        ready.countDown();
        assertTrue(start.await(10, TimeUnit.SECONDS));
        return store.bindWorkspace(id, "", second);
      });
      assertTrue(ready.await(10, TimeUnit.SECONDS));
      start.countDown();

      List<Object> outcomes = List.of(bindingOutcome(firstResult), bindingOutcome(secondResult));

      assertEquals(1L, outcomes.stream().filter(ConversationSummary.class::isInstance).count(),
          "同一 expectedCwd 的两个选择只能提交一次");
      IOException stale = (IOException) outcomes.stream()
          .filter(IOException.class::isInstance).findFirst().orElseThrow();
      assertTrue(stale.getMessage().contains("绑定已变化"), stale.getMessage());
      ConversationSummary winner = (ConversationSummary) outcomes.stream()
          .filter(ConversationSummary.class::isInstance).findFirst().orElseThrow();
      FileConversationStore reopened = storeAt(store.getDirectory().toPath());
      List<ConversationLog.EntryLocation> entries = reopened.read(id);
      assertEquals(2, entries.size(), "仅创建元数据和获胜的绑定记录");
      assertEquals(winner.getCwd(), assertInstanceOf(WorkspaceBindingEntry.class,
          entries.get(1).getEntry()).getCwd());
      assertEquals(winner.getCwd(), reopened.list().get(0).getCwd());
    } finally {
      start.countDown();
      workers.shutdownNow();
      assertTrue(workers.awaitTermination(10, TimeUnit.SECONDS));
    }
  }

  private static Object bindingOutcome(Future<ConversationSummary> result) throws Exception {
    try {
      return result.get(10, TimeUnit.SECONDS);
    } catch (ExecutionException e) {
      return assertInstanceOf(IOException.class, e.getCause(), "绑定竞争只能以过期选择失败");
    }
  }

  @Test
  void appendAddsEntriesReadableAfterReopen(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/workspace", "m", "confirm").getId();

    store.append(id, UserMessageEntry.create(null, 1L, "你好"));
    store.append(id, AssistantMessageEntry.create(null, 2L, "你好，有什么可以帮你", "", List.of()));

    // 重新打开（模拟进程重启）后消息仍在
    FileConversationStore reopened = storeAt(dir);
    List<ConversationLog.EntryLocation> entries = reopened.read(id);
    assertEquals(3, entries.size());
    assertEquals(
        "你好", assertInstanceOf(UserMessageEntry.class, entries.get(1).getEntry()).getContent());
    assertEquals(
        "你好，有什么可以帮你",
        assertInstanceOf(AssistantMessageEntry.class, entries.get(2).getEntry()).getContent());
  }

  @Test
  void renameAppendsInsteadOfRewriting(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create("原标题", "/w", "m", "confirm").getId();
    long sizeBefore = store.read(id).size();

    store.rename(id, "新标题");

    List<ConversationLog.EntryLocation> entries = store.read(id);
    // 只追加一条，历史条目一条不动
    assertEquals(sizeBefore + 1, entries.size());
    ConversationEntry last = entries.get(entries.size() - 1).getEntry();
    assertInstanceOf(TitleEntry.class, last);
    assertEquals("新标题", ((TitleEntry) last).getTitle());

    // 摘要取最后一条标题
    assertEquals("新标题", store.list().get(0).getTitle());
  }

  @Test
  void summaryTitlePrefersUserRenameOverAiTitle(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1L, "帮我看看这个 bug 怎么修"));
    store.append(id, TitleEntry.aiTitle(null, 2L, "模型标题"));
    store.append(id, TitleEntry.customTitle(null, 3L, "用户标题"));

    assertEquals("用户标题", store.list().get(0).getTitle());
  }

  @Test
  void summaryTitleFallsBackToFirstUserMessage(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1L, "第一条用户消息"));

    assertEquals("第一条用户消息", store.list().get(0).getTitle());
  }

  @Test
  void summaryTitleTruncatesLongUserMessage(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    StringBuilder longText = new StringBuilder();
    for (int i = 0; i < 100; i++) {
      longText.append("很长");
    }
    store.append(id, UserMessageEntry.create(null, 1L, longText.toString()));

    String title = store.list().get(0).getTitle();
    assertTrue(title.length() <= 41, "标题应被截断，实际长度 " + title.length());
    assertTrue(title.endsWith("…"));
  }

  @Test
  void summaryTitleFallsBackToPlaceholderWhenEmpty(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    store.create(null, "/w", "m", "confirm");
    assertEquals(ConversationSummary.UNTITLED, store.list().get(0).getTitle());
  }

  @Test
  void summaryCountsOnlyVisibleMessages(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1L, "用户消息"));
    store.append(id, new UserMessageEntry(null, null, 2L, "系统注入", true));
    store.append(id, AssistantMessageEntry.create(null, 3L, "回复", "", List.of()));

    // meta 条目不计入，否则列表页的条数会包含用户看不到的内部消息
    assertEquals(2, store.list().get(0).getMessageCount());
  }

  @Test
  void listSortsByMostRecentlyModified(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String older = store.create("较早", "/w", "m", "confirm").getId();
    String newer = store.create("较晚", "/w", "m", "confirm").getId();
    // 给较早的会话追加一条更晚的消息，它应排到前面
    store.append(older, UserMessageEntry.create(null, System.currentTimeMillis() + 10_000L, "新消息"));

    assertEquals(older, store.list().get(0).getId());
    assertEquals(2, store.list().size());
  }

  @Test
  void deleteRemovesConversation(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create("待删", "/w", "m", "confirm").getId();
    assertTrue(store.exists(id));

    store.delete(id);
    assertFalse(store.exists(id));
    assertEquals(0, store.list().size());
  }

  @Test
  void rejectsPathTraversalInConversationId(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    store.create("正常", "/w", "m", "confirm");

    // 会话 id 参与文件名，必须拒绝穿越——否则可被诱导删除任意文件
    assertThrows(IllegalArgumentException.class, () -> store.read("../../etc/passwd"));
    assertThrows(IllegalArgumentException.class, () -> store.delete("../other"));
    assertThrows(IllegalArgumentException.class, () -> store.read("a/b"));
    assertThrows(IllegalArgumentException.class, () -> store.read(""));
    assertThrows(IllegalArgumentException.class, () -> store.read(null));
    assertFalse(store.exists("../../etc/passwd"));
  }

  @Test
  void skipsCorruptConversationInList(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    store.create("正常会话", "/w", "m", "confirm");

    // 一个完全损坏的文件不应让整个列表不可用
    Path corrupt = dir.resolve("deadbeef-0000-0000-0000-000000000000.jsonl");
    Files.write(corrupt, "完全不是 JSON\n也不是\n".getBytes(StandardCharsets.UTF_8));

    // 损坏会话因无可解析条目，摘要为占位标题；关键是列表仍能返回
    List<ConversationSummary> list = store.list();
    assertEquals(2, list.size());
  }

  @Test
  void ignoresNonJsonlFilesInDirectory(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    store.create("会话", "/w", "m", "confirm");
    Files.write(dir.resolve("README.txt"), "无关文件".getBytes(StandardCharsets.UTF_8));
    Files.createDirectory(dir.resolve("subdir.jsonl"));

    assertEquals(1, store.list().size(), "非 jsonl 文件与目录应被忽略");
  }

  @Test
  void listOnMissingDirectoryReturnsEmpty(@TempDir Path dir) throws IOException {
    FileConversationStore store = new FileConversationStore(dir.resolve("不存在").toFile());
    assertEquals(0, store.list().size());
  }

  @Test
  void multipleConversationsAreIsolated(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    // 带标题的 create 写 session-meta + custom-title 两条，故基线为 2
    String first = store.create("甲", "/w", "m", "confirm").getId();
    String second = store.create("乙", "/w", "m", "confirm").getId();
    assertEquals(2, store.read(second).size());

    store.append(first, UserMessageEntry.create(null, 1L, "只属于甲"));

    assertEquals(3, store.read(first).size());
    assertEquals(2, store.read(second).size(), "会话之间不应串数据");
    // 隔离性的直接断言：该消息只出现在 first 里
    assertTrue(
        store.read(first).stream()
            .anyMatch(e -> e.getEntry() instanceof UserMessageEntry
                && "只属于甲".equals(((UserMessageEntry) e.getEntry()).getContent())));
    assertFalse(
        store.read(second).stream()
            .anyMatch(e -> e.getEntry() instanceof UserMessageEntry));
  }

  // ── 子 agent 会话 ─────────────────────────────────────────────────────

  /**
   * 子代理会话带父会话归属，且**不影响**普通会话。
   *
   * <p>钉住两件事：归属字段能落盘再读回（否则会话列表无法把子代理挂在父会话下），
   * 以及普通会话的 meta 里不出现这两个字段（否则历史文件的 diff 会平白多出空字段）。
   */
  @Test
  void subAgentConversationRecordsParent(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);

    ConversationSummary sub =
        store.createSubAgent("调研缓存实现", "/w", "m", "confirm", "parent-1", "reviewer");

    assertTrue(sub.isSubAgent());
    assertEquals("parent-1", sub.getParentId());
    assertEquals("reviewer", sub.getSubagentType());

    // 落盘再读回：走 codec 的完整往返，而不是只看内存对象。
    ConversationSummary reread =
        store.list().stream().filter(s -> s.getId().equals(sub.getId())).findFirst().orElseThrow();
    assertEquals("parent-1", reread.getParentId());
    assertEquals("reviewer", reread.getSubagentType());
  }

  /** 普通会话不是子代理会话——parentId 为空。 */
  @Test
  void normalConversationIsNotSubAgent(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    ConversationSummary normal = store.create("普通", "/w", "m", "confirm");

    assertFalse(normal.isSubAgent());
    assertTrue(normal.getParentId().isEmpty());

    // meta 里不写 parentId 字段：普通会话的历史文件与改动前保持一致。
    File log = new File(store.getDirectory(), normal.getId() + ".jsonl");
    String raw = String.join("", Files.readAllLines(log.toPath(), StandardCharsets.UTF_8));
    assertFalse(raw.contains("parentId"), "普通会话不应写出 parentId 字段");
  }

  // ── 会话分叉 ─────────────────────────────────────────────────────────

  @Test
  void forkCopiesPrefixIntoIndependentConversation(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create("原始会话", "/w", "m", "confirm").getId();
    store.append(id, UserMessageEntry.create(null, 1L, "第一条"));
    store.append(id, AssistantMessageEntry.create(null, 2L, "回复一", "", List.of()));
    store.append(id, UserMessageEntry.create(null, 3L, "第二条"));
    store.append(id, AssistantMessageEntry.create(null, 4L, "回复二", "", List.of()));

    // create 带标题 = meta + title 两条；随后 4 条消息 → 共 6 条（ordinal 0..5）。
    // 分叉点取「回复一」（ordinal 3）：前缀 = meta + title + 第一条 + 回复一。
    ConversationSummary forked = store.fork(id, 3);

    assertFalse(forked.getId().equals(id), "分叉必须是新会话 id");
    List<ConversationLog.EntryLocation> forkedEntries = store.read(forked.getId());
    assertEquals(5, forkedEntries.size(), "前缀 4 条 + 分叉标题 1 条");
    assertEquals("第一条", ((UserMessageEntry) forkedEntries.get(2).getEntry()).getContent());
    assertEquals("回复一", ((AssistantMessageEntry) forkedEntries.get(3).getEntry()).getContent());
    assertTrue(forked.getTitle().contains("分叉"), "标题应标注分叉来源: " + forked.getTitle());

    // 源会话保持不动；分叉后可独立追加
    assertEquals(6, store.read(id).size());
    store.append(forked.getId(), UserMessageEntry.create(null, 5L, "分叉后的新消息"));
    assertEquals(6, store.read(forked.getId()).size());
    assertEquals(6, store.read(id).size());
  }

  @Test
  void forkRejectsEmptyPrefix(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    assertThrows(IOException.class, () -> store.fork(id, -1));
  }

  @Test
  void forkCopiesExternalImages(@TempDir Path dir) throws IOException {
    FileConversationStore store = storeAt(dir);
    String id = store.create(null, "/w", "m", "confirm").getId();
    // 带内联图片的工具结果：append 时外置为 <id>.jsonl.images/<uuid>.b64
    store.append(
        id,
        ToolResultEntry.create(
            null, 1L, com.tom.rv2ide.ai.tool.api.ToolResult.withImage(
                "vscreen", "截图", "image/png", "QUJD")));

    ConversationSummary forked = store.fork(id, 1);

    File imageDir = new File(store.getDirectory(), forked.getId() + ".jsonl.images");
    assertTrue(imageDir.isDirectory(), "分叉应复制外置图片目录");
    File[] images = imageDir.listFiles();
    assertTrue(images != null && images.length == 1, "外置图片文件应随分叉复制");
    // 分叉后的图片引用必须能真正读回（懒加载走新目录的文件），不只是目录存在
    List<ConversationLog.EntryLocation> entries = store.read(forked.getId());
    ToolResultEntry result = (ToolResultEntry) entries.get(1).getEntry();
    assertEquals("QUJD", result.getImageBase64());
  }
}
