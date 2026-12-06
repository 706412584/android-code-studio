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

import java.io.IOException;
import java.util.List;

/**
 * 会话存储的窄接口。
 *
 * <p><b>为什么是接口</b>：与 {@code ShellBackend} / {@code DiffStore} / {@code ToolSettingsPort}
 * 同模式——接口在纯 Java 模块、实现在 app 层。这样会话逻辑可 JVM 单测（现有 75 项测试的基础），
 * 且将来若 P0-8 需要全文检索而引入派生索引，只换实现、接口不变。
 *
 * <p>实现须保证：只追加、不改写历史。所有"变更"（重命名）都是新条目。
 */
public interface ConversationStore {

  /** 列出全部会话摘要，按最近修改倒序。 */
  List<ConversationSummary> list() throws IOException;

  /** 新建会话并写入 {@link SessionMetaEntry}。 */
  ConversationSummary create(String title, String cwd, String model, String permissionMode)
      throws IOException;

  /**
   * 新建一个**子 agent 会话**（带父会话归属）。
   *
   * <p>子代理会话与普通会话共用同一套存储与折叠，只是 meta 里多带
   * {@code parentId} / {@code subagentType} 两个字段。默认实现回落到普通
   * {@link #create}——那是「不记录归属」的可用降级，而不是错误：会话本身仍完整可用，
   * 只是列表里会平铺而不是挂在父会话下。
   *
   * @param parentId 父会话 id
   * @param subagentType 子 agent 的名字/类型
   */
  default ConversationSummary createSubAgent(
      String title, String cwd, String model, String permissionMode,
      String parentId, String subagentType)
      throws IOException {
    return create(title, cwd, model, permissionMode);
  }

  /** 读取一个会话的全部条目。 */
  List<ConversationLog.EntryLocation> read(String conversationId) throws IOException;

  /** 有界读取最近一个真实用户回合；beforeUuid 排除锚点，不支持时明确失败。 */
  default ConversationLog.HistoryPage readPage(String conversationId, String beforeUuid)
      throws IOException {
    throw new IOException("该会话存储未接入有界历史读取");
  }

  /**
   * 追加条目。
   *
   * @return 本条条目的起始字节偏移
   */
  long append(String conversationId, ConversationEntry entry) throws IOException;

  /** 执行边界的可靠落盘；不支持时禁止把普通追加冒充持久化屏障。 */
  default long appendDurable(String conversationId, ConversationEntry entry) throws IOException {
    throw new IOException("该会话存储未接入执行审计的可靠落盘");
  }

  /**
   * 重命名。实现必须表达为追加 {@link TitleEntry}，不得回写历史。
   */
  void rename(String conversationId, String title) throws IOException;

  /** 用户确认后追加项目绑定；expectedCwd 用于拒绝过期的选择结果。 */
  default ConversationSummary bindWorkspace(String conversationId, String expectedCwd, String cwd)
      throws IOException {
    throw new IOException("该会话存储不支持项目绑定");
  }

  /** 删除会话及其日志。 */
  void delete(String conversationId) throws IOException;

  /**
   * 删除指定序号的条目（连带后续的工具结果行由调用方计算传入）。
   *
   * <p>这是 append-only 哲学的**唯一破例**：重写整个文件去掉指定行。
   * 实现必须保证原子性（写临时文件 + rename 覆盖）并留 .bak 备份——
   * 中途崩溃不能让原文件损坏。
   *
   * @param conversationId 会话 id
   * @param ordinals 要删除的条目序号集合（见 {@link ConversationLog.EntryLocation#getOrdinal()}）
   * @return 实际删除的条目数（不存在的序号被忽略）
   */
  default int deleteEntries(String conversationId, List<Integer> ordinals) throws IOException {
    throw new UnsupportedOperationException("deleteEntries 未实现");
  }

  /** @return 会话是否存在。 */
  boolean exists(String conversationId);

  /**
   * 从某个条目分叉出一个新会话：复制前缀（含该条）到新 id，源会话保持不动。
   *
   * <p>典型用法是「从第 N 条用户消息重新来」。实现必须同时复制外置资源
   * （如 {@code <会话文件>.images/} 截图目录），否则分叉后的历史图片全部失效。
   *
   * <p>默认不支持（与 {@link #deleteEntries} 同一降级模式）。
   *
   * @param upToOrdinal 分叉点条目序号（含该条，见 {@link ConversationLog.EntryLocation#getOrdinal()}）
   * @return 新会话摘要
   */
  default ConversationSummary fork(String conversationId, int upToOrdinal) throws IOException {
    throw new UnsupportedOperationException("fork 未实现");
  }
}
