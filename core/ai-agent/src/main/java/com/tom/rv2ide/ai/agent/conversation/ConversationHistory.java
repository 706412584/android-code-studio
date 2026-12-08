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

import com.tom.rv2ide.ai.protocol.AssistantModelMessage;
import com.tom.rv2ide.ai.protocol.ModelMessage;
import com.tom.rv2ide.ai.protocol.ImageInputPayload;
import com.tom.rv2ide.ai.protocol.ToolModelMessage;
import com.tom.rv2ide.ai.protocol.UserModelMessage;
import com.tom.rv2ide.ai.tool.ToolExecutionAuditPort;
import com.tom.rv2ide.ai.tool.ToolExecutionScope;
import com.tom.rv2ide.ai.tool.api.ToolArgsCleaner;
import com.tom.rv2ide.ai.tool.api.ToolCall;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import org.json.JSONObject;

/**
 * 把会话条目还原为可续接的模型消息列表。
 *
 * <p><b>为什么需要它</b>：{@code AgentSession.run()} 每次都以空消息列表开始，因此
 * 重启后无法续接对话。把历史条目折叠成 {@link ModelMessage} 列表后作为起点传入，
 * 循环就能在既有上下文上继续。
 *
 * <p><b>压缩语义已在此实现</b>：遇到 {@link CompactionEntry} 时，其 {@code upToOrdinal}
 * 之前的条目不再进入历史，改用该条目的摘要作为一条用户消息。P0-2 只需负责产生
 * 压缩条目，读取侧无需改动。
 *
 * <p><b>为什么跳过 meta 与标题条目</b>：它们不参与模型对话，只影响 UI 与摘要。
 * 把它们喂给模型会浪费 token 且可能干扰理解。
 */
public final class ConversationHistory {

  private ConversationHistory() {}

  /**
   * 历史里最多保留多少张图片。
   *
   * <p><b>为什么必须限制</b>：图片 base64 会随历史一路带到每次请求。单张手机截图
   * 的 PNG base64 可达 2–4MB，影子屏自动化一轮几十张——而 512MB 堆在 60–100 张时就满了
   * （真机实测 OOM）。更糟的是每张图在内存里不止一份：原始 base64、包着它的
   * rawInputJson、以及序列化请求体时的副本，合计约 3 倍。
   *
   * <p><b>为什么是 3 张</b>：模型需要看到「最近发生了什么」，而不需要回看几十张截图。
   * 保留最近 3 张足以支撑「刚截的图 → 我点了哪 → 结果如何」这类连续判断；更早的图
   * 仍保留**文字结果**（尺寸、路径、OCR 文本），模型据此仍能理解发生过什么。
   *
   * <p>被丢弃的图片会替换成一句占位说明，避免模型看到「工具返回了空结果」而困惑。
   */
  public static final int MAX_IMAGES_IN_HISTORY = 3;

  /**
   * 折叠条目为模型消息。
   *
   * @param entries 会话全部条目（按序）
   * @return 可直接作为 {@code AgentSession} 起点的消息列表；无有效条目时为空列表
   */
  public static List<ModelMessage> fold(List<ConversationLog.EntryLocation> entries) {
    return fold(entries, MAX_IMAGES_IN_HISTORY);
  }

  /**
   * 折叠条目为模型消息，并限制历史中保留的图片数量。
   *
   * @param entries 会话全部条目（按序）
   * @param maxImages 最多保留最近多少张图片；{@code <= 0} 表示全部丢弃
   */
  public static List<ModelMessage> fold(
      List<ConversationLog.EntryLocation> entries, int maxImages) {
    List<ModelMessage> messages = new ArrayList<>();
    if (entries == null) {
      return messages;
    }

    // 第一趟：找出被压缩覆盖的最大序号，并按序收集摘要。
    // 必须与追加分开做——压缩条目是**回溯性**标记，它出现在被覆盖条目之后，
    // 单趟遍历时那些条目早已被追加，无法再撤回。
    int compactedUpTo = -1;
    List<String> summaries = new ArrayList<>();
    for (ConversationLog.EntryLocation location : entries) {
      if (location.getEntry() instanceof CompactionEntry) {
        CompactionEntry compaction = (CompactionEntry) location.getEntry();
        if (compaction.getUpToOrdinal() > compactedUpTo) {
          compactedUpTo = compaction.getUpToOrdinal();
        }
        // 摘要无条件保留：后一次压缩可能建立在前一次之上，丢弃会丢失信息。
        if (!compaction.getSummary().isEmpty()) {
          summaries.add(compaction.getSummary());
        }
      }
    }

    // 第二趟：只追加未被压缩覆盖的对话条目，并保证**工具调用与结果成对**。
    //
    // <p><b>为什么必须在这里清洗</b>：真实会话里出现过「流在参数中途断开，调用以残缺
    // JSON 落盘」的历史（Renderer.cpp 那次）。坏调用原样重发时服务端报
    // {@code 400 Assistant tool call arguments must be valid JSON}，且**之后每一次请求
    // 都失败**、与所切换的服务商无关——坏数据在历史里，用户换服务商、换模型都无效。
    // 另一半是孤儿结果：以工具结果开头发请求时多数服务商会报 400（找不到对应 tool_call）。
    // 折叠是发请求前的最后一道，两者都在这里收口。
    Set<String> resultIds = collectResultIds(entries, compactedUpTo);
    // 上一条助手消息中「参数合法且存在配对结果」的调用 id；结果只与它配对。
    Set<String> lastKeptCallIds = new HashSet<>();
    // 已写出的结果 id：同一 id 的重复结果只保留第一条。
    Set<String> emittedResultIds = new HashSet<>();
    // 只对最近 maxImages 张工具截图做水合（从文件读入）；更早的不读取，避免续接时
    // 把历史全部截图一次性读进内存。注意这里先算集合、后建消息，才叫「编码前限制」。
    Set<String> keepImageUuids = recentImageUuids(entries, maxImages);
    for (ConversationLog.EntryLocation location : entries) {
      ConversationEntry entry = location.getEntry();
      if (entry instanceof CompactionEntry) {
        continue;
      }
      if (location.getOrdinal() <= compactedUpTo) {
        continue;
      }
      if (entry instanceof AssistantMessageEntry) {
        AssistantMessageEntry assistantEntry = (AssistantMessageEntry) entry;
        // 被拒的回复整条跳过(与 toMessage 同一语义):不进模型上下文。
        // 它的 toolCalls 在拒绝轮不会被结果配对(模型拒绝时不调工具),直接 continue
        // 也避免了 keptIds 链被无关条目打断。
        if (assistantEntry.isRefused()) {
          continue;
        }
        lastKeptCallIds =
            appendAssistantWithSanitizedCalls(assistantEntry, resultIds, messages);
        continue;
      }
      if (entry instanceof ToolResultEntry) {
        String callId = ((ToolResultEntry) entry).getToolCallId();
        if (!lastKeptCallIds.contains(callId) || !emittedResultIds.add(callId)) {
          continue;
        }
      } else if (entry instanceof UserMessageEntry) {
        // 结果必须紧跟其配对调用；用户消息开启新一轮，之前残留的配对集合作废
        // （正常日志不会出现这种排列，纯防御——宁可丢弃也不发出无配对的 tool 消息）。
        lastKeptCallIds = new HashSet<>();
      }
      append(entry, messages, keepImageUuids);
    }

    // 摘要放在最前：它是被压缩区间的替身，必须出现在后续对话之前。
    if (!summaries.isEmpty()) {
      messages.add(0, new UserModelMessage(String.join("\n\n", summaries)));
    }
    String recovery = executionRecoveryWarning(entries);
    if (!recovery.isEmpty()) messages.add(new UserModelMessage(recovery, "", recovery, false));
    return trimImages(messages, maxImages);
  }

  /**
   * 只保留最近 [maxImages] 张图片，更早的换成一句占位说明。
   *
   * <p>从后往前扫，计数到上限后把带图的 `rawInputJson` 置空、并在正文末尾追加说明。
   * **不改 content 本身**：文字结果（尺寸、路径、OCR）对模型仍有价值，删掉反而丢信息。
   *
   * <p>为什么不在写入侧限制：历史文件是 append-only，旧图已经落盘；而且用户可能
   * 回看很久以前的会话。限制放在**读取侧**（每次续接时重新计算），既不改历史格式，
   * 也能随策略调整立刻生效。
   */
  private static List<ModelMessage> trimImages(List<ModelMessage> messages, int maxImages) {
    return limitImages(messages, maxImages, -1);
  }

  /**
   * 就地限制图片数量，并保护指定下标的图片不被剥离。
   *
   * <p><b>为什么运行中的消息列表也要用它</b>：{@link #fold} 只在**续接会话**时生效，
   * 而同一次运行内的 {@code AgentSession} 消息列表是边跑边长的——影子屏自动化一轮
   * 几十张截图全部留在内存里，还没等到续接就把堆撑爆了（真机 OOM 的实际形态）。
   * 因此 {@code RunContextManager} 每轮请求前也要调用本方法。
   *
   * @param messages 就地修改的消息列表
   * @param maxImages 最多保留最近多少张图；{@code <= 0} 表示全部丢弃
   * @param protectedIndex 必须保留其图片的下标（通常是本次用户请求）；{@code < 0} 表示无
   * @return 传入的列表，便于链式调用
   */
  public static List<ModelMessage> limitImages(
      List<ModelMessage> messages, int maxImages, int protectedIndex) {
    int remaining = Math.max(0, maxImages);
    // 从后往前：最近的图优先保留。
    for (int i = messages.size() - 1; i >= 0; i--) {
      ModelMessage message = messages.get(i);
      if (!hasImagePayload(message)) {
        continue;
      }
      if (i == protectedIndex) {
        // 本次用户请求的附件是「当前问题」的一部分，与历史图片不同：剥掉它模型
        // 就看不到用户刚发的图了。它不计入保留名额。
        continue;
      }
      if (remaining > 0) {
        remaining--;
        continue;
      }
      // 超出保留数量：剥掉图片负载，正文保留并加说明。
      messages.set(i, withoutImage(message));
    }
    return messages;
  }

  private static boolean hasImagePayload(ModelMessage message) {
    String raw = message.getRawInputJson();
    return raw != null && !raw.isEmpty();
  }

  /**
   * 复制一份去掉图片负载的消息。
   *
   * <p>只处理工具结果与用户消息两种（当前只有它们可能带 rawInputJson）；
   * 其它类型原样返回，避免为了一个理论上的情况去改协议层。
   */
  private static ModelMessage withoutImage(ModelMessage message) {
    String note = "\n\n（此处的图片已从历史中省略以控制内存；文字结果仍然有效。）";
    if (message instanceof ToolModelMessage) {
      ToolModelMessage tool = (ToolModelMessage) message;
      return new ToolModelMessage(
          tool.getContent() + note,
          tool.getToolCallId(),
          tool.getToolName(),
          tool.isToolError(),
          null,
          tool.getSteps());
    }
    if (message instanceof UserModelMessage) {
      return new UserModelMessage(message.getContent() + note);
    }
    return message;
  }

  private static void append(
      ConversationEntry entry, List<ModelMessage> messages, Set<String> keepImageUuids) {
    boolean includeImage = keepImageUuids.contains(entry.getUuid());
    ModelMessage message = toMessage(entry, includeImage, true);
    if (message == null) {
      return;
    }
    // 超出保留张数的旧截图：留一句占位说明（与 limitImages 对被剥离图片的处理一致），
    // 否则模型会以为工具没返回图。
    if (!includeImage && entry instanceof ToolResultEntry && ((ToolResultEntry) entry).hasImage()) {
      message = withoutImage(message);
    }
    messages.add(message);
  }

  /** 从后往前挑出最近 {@code maxImages} 张带图工具结果的 uuid（不读取图片内容）。 */
  private static Set<String> recentImageUuids(
      List<ConversationLog.EntryLocation> entries, int maxImages) {
    Set<String> keep = new java.util.LinkedHashSet<>();
    int remaining = Math.max(0, maxImages);
    for (int i = entries.size() - 1; i >= 0 && remaining > 0; i--) {
      ConversationEntry entry = entries.get(i).getEntry();
      if (entry instanceof ToolResultEntry && ((ToolResultEntry) entry).hasImage()) {
        keep.add(entry.getUuid());
        remaining--;
      }
    }
    return keep;
  }

  /** 收集（未被压缩覆盖的）结果条目引用的调用 id。 */
  private static Set<String> collectResultIds(
      List<ConversationLog.EntryLocation> entries, int compactedUpTo) {
    Set<String> ids = new HashSet<>();
    for (ConversationLog.EntryLocation location : entries) {
      if (location.getOrdinal() <= compactedUpTo) {
        continue;
      }
      if (location.getEntry() instanceof ToolResultEntry) {
        ids.add(((ToolResultEntry) location.getEntry()).getToolCallId());
      }
    }
    return ids;
  }

  /**
   * 追加一条助手消息，并清洗其中的工具调用。
   *
   * <p>清洗两条规则（见 {@link #fold} 的注释）：
   * <ol>
   *   <li><b>参数必须是合法 JSON</b>。残缺参数（流中断）原样重发会被服务端
   *       400 拒绝（"arguments must be valid JSON"）。修复不了就丢弃该调用——
   *       宁可少一条历史，也不能让整个会话此后每次都失败。</li>
   *   <li><b>必须有配对结果</b>。严格的服务商要求每个 tool_call 都有对应的
   *       tool 消息应答（"must be followed by tool messages"），没有的丢弃。</li>
   * </ol>
   *
   * @return 保留下来的调用 id，供后续结果条目配对
   */
  private static Set<String> appendAssistantWithSanitizedCalls(
      AssistantMessageEntry assistant, Set<String> resultIds, List<ModelMessage> messages) {
    List<ToolCall> kept = new ArrayList<>();
    Set<String> keptIds = new HashSet<>();
    for (ToolCall call : assistant.getToolCalls()) {
      String repaired = repairArguments(call.getArguments());
      if (repaired == null || !resultIds.contains(call.getId())) {
        continue;
      }
      kept.add(new ToolCall(call.getId(), call.getName(), repaired));
      keptIds.add(call.getId());
    }
    // 清洗后什么都不剩（无正文、无推理、无调用）的消息整条跳过：它本来就只为工具调用
    // 而存在（纯调用轮的 content 常为空），留下一条空 assistant 只会污染上下文。
    if (kept.isEmpty()
        && assistant.getContent().trim().isEmpty()
        && assistant.getReasoningContent().trim().isEmpty()) {
      return keptIds;
    }
    messages.add(
        new AssistantModelMessage(assistant.getContent(), assistant.getReasoningContent(), kept));
    return keptIds;
  }

  /**
   * 把参数修成合法 JSON；修不了返回 null（该调用应被丢弃）。
   *
   * <p>先按原样解析（绝大多数调用一次通过，零开销）。失败时用 {@code ToolArgsCleaner}
   * 修一遍再试——**这与工具执行时的修复是同一套算法**，因此修复后的形态就是当时
   * 实际执行的形态（执行器同样先 clean 再 parse），历史与真实发生的事保持一致。
   * 仍解析失败才判死。空参数归一成 {@code "{}"}（与 {@link ToolCall} 的构造语义一致）。
   */
  private static String repairArguments(String arguments) {
    String raw = arguments == null ? "" : arguments.trim();
    if (raw.isEmpty()) {
      return "{}";
    }
    if (parsesAsJsonObject(raw)) {
      return raw;
    }
    String cleaned = ToolArgsCleaner.clean(raw).trim();
    if (!cleaned.isEmpty() && parsesAsJsonObject(cleaned)) {
      return cleaned;
    }
    return null;
  }

  private static boolean parsesAsJsonObject(String value) {
    try {
      new JSONObject(value);
      return true;
    } catch (org.json.JSONException e) {
      return false;
    }
  }

  /**
   * 把单条条目映射为模型消息；不参与模型对话的条目返回 {@code null}。
   *
   * <p>公开此方法是为了让压缩的预算计算能取到**单条**条目的成本——{@link #fold} 只给
   * 整体列表，而选择压缩边界需要逐条累加。
   */
  public static ModelMessage toMessage(ConversationEntry entry) {
    return toMessage(entry, true, true);
  }

  /**
   * 同上，但可控制是否水合工具截图。
   *
   * @param includeImage false 时不读取图片（连外置文件都不碰），只给文字结果——用于
   *     {@link #fold} 对超出保留张数的旧截图做「编码前限制」，避免续接时全量读入内存
   */
  public static ModelMessage toMessage(ConversationEntry entry, boolean includeImage) {
    return toMessage(entry, includeImage, false);
  }

  private static ModelMessage toMessage(
      ConversationEntry entry, boolean includeImage, boolean useModelContent) {
    if (entry instanceof UserMessageEntry) {
      UserMessageEntry user = (UserMessageEntry) entry;
      // meta 条目是系统注入，不进入模型对话
      if (user.isMeta()) {
        return null;
      }
      String content = useModelContent ? user.getModelContent() : user.getContent();
      UserModelMessage message =
          new UserModelMessage(content, "", user.getContent(), user.isUserAuthored());
      // 附件与引用元数据只供界面回放，协议序列化不读它们。
      if (!user.getAttachments().isEmpty()) {
        message.withAttachments(new ArrayList<>(user.getAttachments()));
      }
      if (!user.getReferences().isEmpty()) {
        message.withReferences(new ArrayList<>(user.getReferences()));
      }
      return message;
    }
    if (entry instanceof AssistantMessageEntry) {
      AssistantMessageEntry assistant = (AssistantMessageEntry) entry;
      // 被拒的回复不进模型上下文:拒绝原文喂回去,模型大概率顺着「我已经拒过了」
      // 继续拒,且对后续任务没有信息价值。UI 回放仍显示(isRefused 只影响这里)。
      if (assistant.isRefused()) {
        return null;
      }
      return new AssistantModelMessage(
          assistant.getContent(), assistant.getReasoningContent(), assistant.getToolCalls());
    }
    if (entry instanceof ToolResultEntry) {
      ToolResultEntry result = (ToolResultEntry) entry;
      // 带图工具结果：把图片重新编码成 rawInputJson，协议层据此还原 image block。
      // 不这么做的话，历史里的图片在续接会话时会退化成一句文字说明，模型看不到图。
      String imageJson = null;
      if (includeImage && result.hasImage()) {
        String base64 = result.getImageBase64();
        if (!base64.isEmpty()) {
          try {
            imageJson = ImageInputPayload.imageResultJson(result.getImageMimeType(), base64);
          } catch (org.json.JSONException ignored) {
            // 编码失败就退回纯文本，不影响对话继续。
          }
        }
      }
      return new ToolModelMessage(
          result.getContent(),
          result.getToolCallId(),
          result.getToolName(),
          result.isError(),
          imageJson,
          // 步骤随 fold 带给 UI：回放时工具卡片要恢复步骤区（子代理过程不进主对话，
          // 这些行是唯一凭据）。协议序列化不读它，见 ToolModelMessage#getSteps。
          result.getSteps());
    }
    // SessionMetaEntry / TitleEntry / CompactionEntry 不参与模型对话
    return null;
  }

  /**
   * 把会话条目转成**界面回放**用的消息列表——只转换、不清洗。
   *
   * <p>与 {@link #fold} 的区别：fold 是「发给模型前的清洗」，会丢弃被压缩覆盖的条目、
   * 被拒回复、无配对的工具调用/结果，并把图片限制在最近几张。这些清洗是为了让模型
   * 续接时不报错、不被旧图撑爆上下文，但**不该用在界面回放**——用户回看历史时想看到
   * 完整内容（全部工具调用、思考、图片、被拒的回复、压缩前的原文）。
   *
   * <p>因此本方法逐条转换、不跳过任何对话条目：压缩段照常显示、被拒回复照常显示、
   * 图片全部保留。CompactionEntry/TitleEntry/SessionMeta 不是对话内容，仍不显示。
   *
   * <p>调用方：`AgentOrchestrator.loadConversationMessages`（UI 回放专用，见
   * subscribeWithHistory）。续接给模型仍走 {@link #fold}，不受影响。
   */
  public static List<ModelMessage> toDisplayMessages(
      List<ConversationLog.EntryLocation> entries) {
    List<ModelMessage> messages = new ArrayList<>();
    if (entries == null) {
      return messages;
    }
    java.util.Map<String, Execution> executions = collectExecutions(entries);
    java.util.Map<Integer, List<Execution>> supplements = new java.util.HashMap<>();
    for (Execution execution : executions.values()) {
      Execution parent = executions.get(execution.event.getParentExecutionId());
      // 正常结果优先；没有结果的父调用统一带上子步骤，避免生成两张卡。
      if (execution.hasResult || (parent != null && !parent.hasResult)) continue;
      if (parent != null && !execution.background && !execution.isInterrupted()) continue;
      if (ToolExecutionScope.isActive(execution.event) && !execution.background) continue;
      supplements.computeIfAbsent(execution.ordinal, k -> new ArrayList<>()).add(execution);
    }
    for (ConversationLog.EntryLocation location : entries) {
      ConversationEntry entry = location.getEntry();
      List<Execution> missing = supplements.get(location.getOrdinal());
      if (missing != null) {
        for (Execution execution : missing) {
          List<String> steps = new ArrayList<>();
          for (Execution child : executions.values()) {
            if (execution.event.getExecutionId().equals(child.event.getParentExecutionId())) {
              steps.add(child.displayText());
            }
          }
          String id = execution.event.getParentExecutionId().isEmpty()
              ? execution.event.getCallId() : "audit:" + execution.event.getExecutionId();
          messages.add(new ToolModelMessage(execution.displayText(), id,
              execution.event.getToolName(), execution.isError(), null, steps));
        }
      }
      // 被拒的回复：toMessage 返回 null（不进模型上下文），但界面回放要显示。
      if (entry instanceof AssistantMessageEntry
          && ((AssistantMessageEntry) entry).isRefused()) {
        AssistantMessageEntry refused = (AssistantMessageEntry) entry;
        messages.add(
            new AssistantModelMessage(
                refused.getContent(), refused.getReasoningContent(), refused.getToolCalls()));
        continue;
      }
      ModelMessage message = toMessage(entry, true, false);
      if (message != null) {
        messages.add(message);
      }
    }
    return messages;
  }

  /** 必须传入完整会话，不能把分页中的“尚未读到终态”当作中断。 */
  public static String executionRecoveryWarning(List<ConversationLog.EntryLocation> entries) {
    return executionRecoveryWarning(entries, false);
  }

  public static String pendingExecutionRecovery(List<ConversationLog.EntryLocation> entries) {
    return executionRecoveryWarning(entries, true);
  }

  private static String executionRecoveryWarning(List<ConversationLog.EntryLocation> entries,
      boolean pendingOnly) {
    java.util.Map<String, Execution> executions = collectExecutions(entries);
    Set<String> acknowledged = acknowledgedExecutions(entries);
    StringBuilder warning = new StringBuilder();
    int count = 0;
    for (Execution execution : executions.values()) {
      if (!execution.isInterrupted() || (pendingOnly && acknowledged.contains(execution.event.getExecutionId()))) continue;
      Execution parent = executions.get(execution.event.getParentExecutionId());
      if (parent != null && parent.isInterrupted()) continue;
      count++;
      if (count <= 8) {
        warning.append("\n- ").append(execution.event.getToolName()).append(" / ")
            .append(execution.event.getExecutionId()).append(execution.dispatched
                ? "：执行被中断，结果未知，可能已产生影响。" : "：请求未完成，未记录实际派发。");
      }
    }
    if (count == 0) return "";
    return "执行恢复告警：发现 " + count + " 项没有终态的旧执行。先检查设备、文件及后台任务的实际状态，"
        + "不要自动重跑，不得把缺失结果当成成功。继续操作前须由用户确认。" + warning;
  }

  private static Set<String> acknowledgedExecutions(List<ConversationLog.EntryLocation> entries) {
    Set<String> acknowledged = new HashSet<>();
    if (entries != null) {
      for (ConversationLog.EntryLocation location : entries) {
        if (!(location.getEntry() instanceof ToolExecutionEntry)) continue;
        ToolExecutionAuditPort.Event event = ((ToolExecutionEntry) location.getEntry()).getEvent();
        if (event.getStage() == ToolExecutionAuditPort.Stage.RECOVERY_ACKNOWLEDGED) {
          acknowledged.add(event.getExecutionId());
        }
      }
    }
    return acknowledged;
  }

  public static List<String> pendingExecutionIds(List<ConversationLog.EntryLocation> entries) {
    Set<String> acknowledged = acknowledgedExecutions(entries);
    List<String> ids = new ArrayList<>();
    for (Execution execution : collectExecutions(entries).values()) {
      if (execution.isInterrupted() && !acknowledged.contains(execution.event.getExecutionId())) {
        ids.add(execution.event.getExecutionId());
      }
    }
    return ids;
  }

  private static java.util.Map<String, Execution> collectExecutions(
      List<ConversationLog.EntryLocation> entries) {
    java.util.Map<String, Execution> executions = new java.util.LinkedHashMap<>();
    java.util.Map<String, Execution> pending = new java.util.HashMap<>();
    if (entries == null) return executions;
    for (ConversationLog.EntryLocation location : entries) {
      ConversationEntry entry = location.getEntry();
      if (entry instanceof ToolExecutionEntry) {
        ToolExecutionAuditPort.Event event = ((ToolExecutionEntry) entry).getEvent();
        if (event.getStage() == ToolExecutionAuditPort.Stage.RECOVERY_ACKNOWLEDGED) continue;
        Execution execution = executions.get(event.getExecutionId());
        if (execution == null) {
          execution = new Execution(event, location.getOrdinal());
          executions.put(event.getExecutionId(), execution);
        }
        execution.update(event, location.getOrdinal());
        if (event.getStage() == ToolExecutionAuditPort.Stage.REQUESTED
            && !event.getCallId().isEmpty() && !"shell_action".equals(event.getToolName())
            && !"root_identity_probe".equals(event.getToolName())) {
          pending.put(event.getCallId(), execution);
        }
      } else if (entry instanceof ToolResultEntry) {
        ToolResultEntry result = (ToolResultEntry) entry;
        Execution execution = pending.remove(result.getToolCallId());
        if (execution != null && execution.event.getToolName().equals(result.getToolName())) {
          execution.hasResult = true;
        }
      }
    }
    return executions;
  }

  private static final class Execution {
    ToolExecutionAuditPort.Event event;
    final JSONObject details = new JSONObject();
    int ordinal;
    boolean dispatched;
    boolean background;
    boolean hasResult;

    Execution(ToolExecutionAuditPort.Event event, int ordinal) {
      this.event = event;
      this.ordinal = ordinal;
    }

    void update(ToolExecutionAuditPort.Event next, int location) {
      event = next;
      JSONObject added = next.getDetails();
      java.util.Iterator<String> keys = added.keys();
      while (keys.hasNext()) {
        String key = keys.next();
        details.put(key, added.get(key));
      }
      dispatched |= next.getStage() == ToolExecutionAuditPort.Stage.DISPATCHING;
      background |= next.getStage() == ToolExecutionAuditPort.Stage.BACKGROUND_STARTED;
      if (background) ordinal = location;
    }

    boolean isInterrupted() {
      return !event.getStage().isTerminal() && !ToolExecutionScope.isActive(event);
    }

    boolean isError() {
      return isInterrupted() || event.getStage() == ToolExecutionAuditPort.Stage.DENIED
          || details.optBoolean("error") || details.optBoolean("timedOut")
          || (details.has("exitCode") && details.optInt("exitCode") != 0);
    }

    String displayText() {
      String status;
      if (event.getStage() == ToolExecutionAuditPort.Stage.DENIED) status = "执行被拒绝，未派发本次操作。";
      else if (event.getStage() == ToolExecutionAuditPort.Stage.FINISHED) status = "执行已结束（审计恢复）。";
      else if (ToolExecutionScope.isActive(event)) status = background ? "后台任务仍在运行，启动不代表成功。" : "执行仍在进行。";
      else status = dispatched ? "执行被中断，结果未知，可能已产生影响。请先检查状态，勿自动重跑。"
          : "执行请求已中断，未记录实际派发，不能推断已执行。";
      StringBuilder text = new StringBuilder(status).append("\n执行：").append(event.getExecutionId());
      String[] fields = {"backend", "uid", "cwd", "command", "args", "files", "reason", "taskId", "outputFile", "exitCode", "content"};
      for (String field : fields) {
        if (details.has(field)) text.append("\n").append(field).append("：").append(details.opt(field));
      }
      return text.toString();
    }
  }
}
