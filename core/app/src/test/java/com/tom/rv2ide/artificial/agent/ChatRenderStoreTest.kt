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

package com.tom.rv2ide.artificial.agent

import com.tom.rv2ide.adapters.AssistantMessageAdapter
import com.tom.rv2ide.ai.agent.context.CompactionStatus
import com.tom.rv2ide.artificial.agent.compose.model.AcsMessageMapper
import org.junit.After
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNotSame
import org.junit.Assert.assertSame
import org.junit.Assert.assertTrue
import org.junit.Test

/**
 * 渲染状态的接管与让出。
 *
 * <p><b>为什么值得测</b>：真机上侧栏仍存活时进全屏，两个视图曾共用同一组渲染指针、
 * 却各持一个适配器——指针里的 id 只对其中一个成立，推理流式时双方轮流覆盖
 * `lastThinkingId`，一段推理被拆成一词一块。这里钉死「同时存活 → 各自独立、
 * 先后重建 → 接管同一份」两条规则。
 */
class ChatRenderStoreTest {

  private val viewA = Any()
  private val viewB = Any()
  private val adapters = mutableListOf<AssistantMessageAdapter>()

  private fun newAdapter() = AssistantMessageAdapter().also {
    // mockable android.jar 未初始化 Observable 的观察者列表；这里只验证批内数据，不发送通知。
    it.beginBatch()
    adapters.add(it)
  }

  @After
  fun resetAdapterBatches() {
    // restoreState 是现有无通知的恢复路径，同时清除批量深度，避免 endBatch 触发 Android 桩。
    adapters.forEach { it.restoreState(it.exportState()) }
  }

  private fun acquire(slot: ChatRenderStore.RenderSlot, view: Any, active: String? = "c1") =
      ChatRenderStore.acquire(slot, view, active) { newAdapter() }

  @Test
  fun 同时存活的两个视图各持一份状态() {
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    val b = acquire(slot, viewB)

    assertNotSame(a, b)
    assertNotSame(a.adapter, b.adapter)
    // 指针按状态隔离：A 写的推理块 id 不会被 B 读到。
    a.sessionUi.getOrPut("c1") { SessionUiState() }.lastThinkingId = 7L
    assertSame(null, b.sessionUi["c1"]?.lastThinkingId)
  }

  @Test
  fun 显示会话按视图隔离() {
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    val b = acquire(slot, viewB)

    b.displayedConversationId = "c2"
    assertSame(null, a.displayedConversationId)
  }

  @Test
  fun 重建时接管上一个视图的状态() {
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    a.conversationId = "c1"
    ChatRenderStore.release(slot, a, successor = null)

    val rebuilt = acquire(slot, viewB)
    assertSame(a, rebuilt)
  }

  @Test
  fun 压缩开始和完成更新同一条卡片并透传给Compose() {
    val adapter = newAdapter()
    val running = CompactionStatus.started(CompactionStatus.Trigger.MANUAL, 48_600, 8)
    val id = adapter.upsertCompaction(running)
    assertEquals(id, adapter.upsertCompaction(running))
    val done = running.succeeded(12_300)
    assertEquals(id, adapter.upsertCompaction(done))

    val message = adapter.snapshot().single() as AssistantMessageAdapter.Message
    assertEquals(AssistantMessageAdapter.Role.TRACE, message.role)
    assertSame(done, message.compaction)
    assertEquals(done.toDisplayText(), message.text)
    val mapped = AcsMessageMapper.toUiMessages(adapter.snapshot()).single()
    assertEquals(id.toString(), mapped.id)
    assertTrue(mapped.isTrace)
    assertSame(done, mapped.compaction)
    assertEquals(message.text, mapped.content)
  }

  @Test
  fun 迟到的开始快照不覆盖成功失败或取消() {
    for (phase in listOf(CompactionStatus.Phase.SUCCEEDED,
        CompactionStatus.Phase.FAILED, CompactionStatus.Phase.CANCELLED)) {
      val adapter = newAdapter()
      val running = CompactionStatus.started(CompactionStatus.Trigger.AUTO, 48_600, 8)
      val terminal = when (phase) {
        CompactionStatus.Phase.SUCCEEDED -> running.succeeded(12_300)
        CompactionStatus.Phase.FAILED -> running.failed("模拟失败")
        else -> running.cancelled()
      }
      val id = adapter.upsertCompaction(terminal)
      assertEquals(id, adapter.upsertCompaction(running))
      val message = adapter.snapshot().single() as AssistantMessageAdapter.Message
      assertSame(terminal, message.compaction)
      assertEquals(terminal.toDisplayText(), message.text)
    }
  }

  @Test
  fun 不同压缩操作保留各自卡片且普通提示不受影响() {
    val adapter = newAdapter()
    adapter.append(AssistantMessageAdapter.Role.TRACE, "普通提示")
    val first = CompactionStatus.started(CompactionStatus.Trigger.MANUAL, 48_600, 8)
    val second = CompactionStatus.started(CompactionStatus.Trigger.MID_RUN, 60_000, 10)
    adapter.upsertCompaction(first)
    adapter.upsertCompaction(second)
    adapter.upsertCompaction(first.succeeded(12_300))
    val messages = adapter.snapshot().filterIsInstance<AssistantMessageAdapter.Message>()
    assertEquals(3, messages.size)
    assertEquals("普通提示", messages[0].text)
    assertSame(null, messages[0].compaction)
    assertEquals(first.id, messages[1].compaction?.id)
    assertSame(second, messages[2].compaction)
  }

  @Test
  fun 压缩中重建视图接管状态并继续更新原卡片() {
    val slot = ChatRenderStore.RenderSlot()
    val state = acquire(slot, viewA)
    state.conversationId = "c1"
    val running = CompactionStatus.started(CompactionStatus.Trigger.MANUAL, 48_600, 8)
    state.sessionUi.getOrPut("c1") { SessionUiState() }.compaction = running
    val id = state.adapter.upsertCompaction(running)
    ChatRenderStore.release(slot, state, successor = null)

    val rebuilt = acquire(slot, viewB)
    assertSame(running, rebuilt.sessionUi["c1"]?.compaction)
    assertEquals(id, rebuilt.adapter.upsertCompaction(running))
    assertEquals(id, rebuilt.adapter.upsertCompaction(running.cancelled()))
    assertEquals(1, rebuilt.adapter.snapshot().size)
  }

  @Test
  fun 压缩状态按会话和同时存活视图隔离() {
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    val b = acquire(slot, viewB)
    val running = CompactionStatus.started(CompactionStatus.Trigger.AUTO, 48_600, 8)
    a.sessionUi.getOrPut("c1") { SessionUiState() }.compaction = running
    a.adapter.upsertCompaction(running)
    assertSame(null, a.sessionUi.getOrPut("c2") { SessionUiState() }.compaction)
    assertSame(null, b.sessionUi["c1"]?.compaction)
    assertTrue(b.adapter.snapshot().isEmpty())
  }

  @Test
  fun 适配器属于别的会话时不接管() {
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    a.conversationId = "c1"
    ChatRenderStore.release(slot, a, successor = null)

    assertNotSame(a, acquire(slot, viewB, active = "c2"))
  }

  @Test
  fun 后到视图销毁不污染槽位() {
    // 侧栏 A 先在，全屏 B 后到并销毁：A 的状态仍是槽位里那份，A 重建时接管的是持续更新的列表。
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    val b = acquire(slot, viewB)
    ChatRenderStore.release(slot, b, successor = a)

    assertSame(a, slot.state)
  }

  @Test
  fun 先到视图销毁时槽位交给仍存活的视图() {
    // 侧栏 A 先销毁、全屏 B 仍在：槽位改寄存 B 的状态，A 那份（已停止收事件）不再被接管。
    val slot = ChatRenderStore.RenderSlot()
    val a = acquire(slot, viewA)
    val b = acquire(slot, viewB)
    ChatRenderStore.release(slot, a, successor = b)

    assertSame(b, slot.state)
    // 再来一个视图：B 仍被占用，新视图新建而不是接管 A 的旧列表。
    val c = acquire(slot, Any())
    assertNotSame(a, c)
    assertNotSame(b, c)
  }
}
