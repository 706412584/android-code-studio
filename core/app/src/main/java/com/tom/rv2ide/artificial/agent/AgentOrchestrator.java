/*
 * This file is part of AndroidCodeStudio.
 *
 * AndroidCodeStudio is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidCodeStudio is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent;

import android.content.Context;
import com.tom.rv2ide.ai.agent.AgentEvent;
import com.tom.rv2ide.ai.agent.AgentPromptBuilder;
import com.tom.rv2ide.ai.agent.prompt.RunConfiguration;
import com.tom.rv2ide.ai.tool.ToolSettingsPort;
import com.tom.rv2ide.ai.agent.AgentRunResult;
import com.tom.rv2ide.ai.agent.AgentSession;
import com.tom.rv2ide.ai.agent.RefusalDetector;
import com.tom.rv2ide.ai.agent.RefusalRecovery;
import com.tom.rv2ide.ai.agent.context.ContextCompactor;
import com.tom.rv2ide.ai.agent.context.RunContextManager;
import com.tom.rv2ide.ai.agent.context.TokenEstimator;
import com.tom.rv2ide.ai.agent.context.TokenUsageTracker;
import com.tom.rv2ide.ai.agent.conversation.CompactionEntry;
import com.tom.rv2ide.ai.agent.conversation.ConversationCompaction;
import com.tom.rv2ide.ai.agent.conversation.ConversationEntry;
import com.tom.rv2ide.ai.agent.conversation.ConversationHistory;
import com.tom.rv2ide.ai.agent.conversation.ConversationLog;
import com.tom.rv2ide.ai.agent.conversation.ConversationStore;
import com.tom.rv2ide.ai.agent.conversation.ConversationSummary;
import com.tom.rv2ide.ai.agent.conversation.ConversationTitleRefresher;
import com.tom.rv2ide.ai.agent.conversation.FileConversationStore;
import com.tom.rv2ide.ai.agent.conversation.ToolResultEntry;
import com.tom.rv2ide.ai.agent.conversation.UserMessageEntry;
import com.tom.rv2ide.ai.agent.conversation.AssistantMessageEntry;
import com.tom.rv2ide.ai.protocol.ModelCancellationToken;
import com.tom.rv2ide.ai.protocol.ModelClient;
import com.tom.rv2ide.ai.protocol.ModelCompletionResponse;
import com.tom.rv2ide.ai.protocol.ModelConfig;
import com.tom.rv2ide.ai.protocol.ModelMessage;
import com.tom.rv2ide.ai.protocol.ReferenceMeta;
import com.tom.rv2ide.ai.protocol.UserModelMessage;
import com.tom.rv2ide.ai.tool.CodeGraphTool;
import com.tom.rv2ide.artificial.agent.codegraph.CodeGraphInstaller;
import com.tom.rv2ide.ai.tool.DiffStore;
import com.tom.rv2ide.ai.tool.api.ErrorLog;
import com.tom.rv2ide.artificial.agents.Agents;
import com.tom.rv2ide.ai.tool.FileDeleteTool;
import com.tom.rv2ide.ai.tool.FileEditTool;
import com.tom.rv2ide.ai.tool.FileReadTool;
import com.tom.rv2ide.ai.tool.FileWriteTool;
import com.tom.rv2ide.ai.tool.GlobTool;
import com.tom.rv2ide.ai.tool.ListDirectoryTool;
import com.tom.rv2ide.ai.tool.ToolContext;
import com.tom.rv2ide.ai.tool.TodoStateStore;
import com.tom.rv2ide.ai.tool.TodoUpdateTool;
import com.tom.rv2ide.ai.tool.WebFetchTool;
import com.tom.rv2ide.ai.tool.WebSearchTool;
import com.tom.rv2ide.ai.tool.RssSearchProvider;
import com.tom.rv2ide.ai.tool.BaseTool;
import com.tom.rv2ide.ai.tool.ExecutorToolInvoker;
import com.tom.rv2ide.ai.tool.ToolExecutor;
import com.tom.rv2ide.ai.tool.ToolInvoker;
import com.tom.rv2ide.ai.tool.ToolInvokerAware;
import com.tom.rv2ide.ai.tool.ToolPermissionService;
import com.tom.rv2ide.ai.tool.HttpRequestTool;
import com.tom.rv2ide.ai.tool.ImageGenerationTool;
import com.tom.rv2ide.ai.tool.VideoGenerationTool;
import com.tom.rv2ide.ai.tool.ShellBackendRegistry;
import com.tom.rv2ide.ai.tool.ShellExecuteTool;
import com.tom.rv2ide.ai.tool.ToolRegistry;
import com.tom.rv2ide.artificial.agent.tool.GitTool;
import com.tom.rv2ide.artificial.agent.tool.GitWriteTool;
import com.tom.rv2ide.artificial.agent.tool.GradleBuildTool;
import com.tom.rv2ide.artificial.secrets.ApiKey;
import com.tom.rv2ide.artificial.agent.tool.InstallApkTool;
import com.tom.rv2ide.artificial.agent.tool.LayoutPreviewTool;
import com.tom.rv2ide.artificial.agent.tool.RunTestsTool;
import com.tom.rv2ide.artificial.agent.tool.TestCoverageTool;
import com.tom.rv2ide.artificial.agent.tool.LaunchAppTool;
import com.tom.rv2ide.artificial.agent.tool.LogcatReadTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneA11yTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneA11yWriteTool;
import com.tom.rv2ide.artificial.agent.tool.LogWireReadTool;
import com.tom.rv2ide.artificial.agent.tool.LogWireSetEnabledTool;
import com.tom.rv2ide.artificial.agent.tool.LogWireStatusTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneActionCaptureTool;
import com.tom.rv2ide.artificial.agent.tool.ProjectInfoTool;
import com.tom.rv2ide.artificial.agent.tool.SdkInstallTool;
import com.tom.rv2ide.artificial.agent.tool.SdkListTool;
import com.tom.rv2ide.artificial.agent.tool.SdkUninstallTool;
import com.tom.rv2ide.artificial.agent.tool.SshInfoTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneBaselineTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneClearDataTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneClickTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneClickViewTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneCurrentActivityTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneGlobalActionTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneInputTextTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneLongPressTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneMemInfoTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneOcrTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneScreenshotCompareTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneScreenshotTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneSwipeTool;
import com.tom.rv2ide.artificial.agent.tool.VdTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneTestScenarioTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneViewHierarchyTool;
import com.tom.rv2ide.artificial.agent.tool.PhoneWaitForTool;
import com.tom.rv2ide.ai.tool.api.ToolInfo;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * AI 助手在 app 层的入口：装配工具、模型配置与循环，对外暴露一次请求的执行。
 *
 * <p>职责边界：
 * <ul>
 *   <li>负责把纯 Java 的工具/协议/循环栈与 Android 世界接起来（工作区路径、偏好设置）
 *   <li>不负责 UI —— 通过 {@link AgentEvent.Listener} 把过程事件交给调用方渲染
 *   <li>不持有 Activity，可安全地在后台线程运行
 * </ul>
 *
 * <p>会话持久化：每轮结束后把助手消息与工具结果追加到 JSONL 日志，下次请求折叠为
 * 历史传入循环。落盘在监听器里完成，循环本身不知道存储的存在。
 */
public final class AgentOrchestrator {

  /** 提示词验证日志标签：{@code adb logcat -s ACSPrompt}。 */
  private static final org.slf4j.Logger log =
      org.slf4j.LoggerFactory.getLogger("ACSPrompt");

  /**
   * 单次对话允许的工具调用次数上限；{@code <= 0} 表示不限制。
   *
   * <p><b>默认不限</b>：真实的排查/重构任务经常超过 100 次调用（读文件、跑构建、
   * 装包、读日志、再改再跑），此前到 100 次就硬停，任务做了一半被截断，用户只能
   * 手动重新发起并重复已做的工作。额度消耗的约束已由「用户可随时停止」和
   * {@link com.tom.rv2ide.ai.agent.AgentSession} 的总时长预算（默认关闭）承担，
   * 不再用一个固定次数上限来兜底。
   */
  private static final int DEFAULT_TOOL_CALL_LIMIT = 0;

  /**
   * 每次运行最多注入多少条记忆。
   *
   * <p>取 8：记忆的价值在于「精准补充」，注入过多会占满上下文并稀释当前任务的焦点。
   * 宁少勿滥——检索不到相关记忆时不如不注入。
   */
  private static final int MAX_MEMORIES_PER_RUN = 8;

  private final Context appContext;
  private final AgentToolSettings settings;
  private final DiffStore diffStore;
  private final ConversationStore conversationStore;

  /**
   * 会话标题更新回调（可选）。{@link ConversationTitleRefresher} 生成新标题并落盘后
   * 触发，视图（{@code FloatingAssistantView}）据此刷新列表——不必轮询会话文件。
   *
   * <p>用静态字段是因为 orchestrator 可能被多个入口实例化，而标题更新是全局事件：
   * 任何视图都想知道「某个会话的标题变了」。同一时刻只会有一个活动的标题刷新器。
   */
  private static volatile ConversationTitleRefresher.Listener titleUpdateListener;

  /** 注册标题更新回调（视图侧调用）。传 null 取消注册。 */
  public static void setTitleUpdateListener(ConversationTitleRefresher.Listener listener) {
    titleUpdateListener = listener;
  }

  /**
   * 提示词构建器。
   *
   * <p>持有模板存储（而非每次新建），使用户在设置里改完提示词后**下一次运行即生效**——
   * 不必重启应用，也不必重新编译。
   */
  private final AgentPromptBuilder promptBuilder;

  /** 提示词模板存储；与 promptBuilder 共用，日志据此报告当前生效的方案。 */
  private final PrefsPromptTemplateStore promptTemplateStore;

  /** 对话模式存储，跨运行保留。 */
  private final PrefsChatModeStore chatModeStore;

  /**
   * 用户自定义 agent 存储。
   *
   * <p>每次运行读取：用户改完定义后下一次运行即生效，不必重启。
   */
  private final com.tom.rv2ide.ai.agent.command.CustomAgentStore customAgentStore;

  /**
   * 内置子 agent 的用户覆盖存储。
   *
   * <p>与 {@link #customAgentStore} 并列：自定义 agent 由用户从零定义；内置 agent 随应用
   * 提供（审查/探索/定位/写测试/写文档），用户可改提示词与工具集并一键恢复默认。
   */
  private final com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore builtinAgentStore;

  /**
   * 按会话隔离的待办存储。
   *
   * <p><b>为什么必须按会话隔离</b>：待办是「这个会话里正在做的事」。此前用单一全局文件
   * （{@code filesDir/ai/todos.json}）时，在 A 项目开的待办会在 B 项目的会话里照常显示
   * ——用户在别的项目新建会话，看到的却是上一个项目的任务清单，误以为 agent 搞错了项目。
   *
   * <p>键为会话 id（UUID，文件名安全）。缓存实例避免每次 UI 刷新都重读磁盘
   * （{@code refreshTodos} 在每次工具结束后调用，且跑在主线程）。
   */
  private final java.util.Map<String, TodoStateStore> todoStores =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 长期记忆存储，跨会话保留。
   *
   * <p>与待办的区别：待办是本次任务的进度（任务结束即无用），记忆是跨任务的知识
   * （项目约定、用户偏好、环境特性）。
   */
  private final com.tom.rv2ide.ai.tool.memory.MemoryStore memoryStore;

  /**
   * skill 注册表。
   *
   * <p>构造时加载一次：skill 是磁盘上的静态文档，运行期间不会变化；每次运行重新扫描
   * 目录既无必要（用户改完文件重启应用即可）也浪费 I/O。
   */
  private final com.tom.rv2ide.ai.tool.skill.SkillRegistry skillRegistry;

  /**
   * u2 server 管理器（懒创建，跨工具调用复用）。
   *
   * <p><b>为什么不能每次 buildRegistry 新建</b>：u2 server 的生命周期（启动/常驻）
   * 要跨多次工具调用保持——每次新建会让「上次调用启动的 server」失去跟踪，
   * 下次调用重新付启动成本，stop 动作也停不掉之前启动的实例。
   *
   * <p>不是 JVM 级静态单例：实践中 AssistantOrchestratorProvider 是唯一来源，
   * 效果等同；实例字段也便于测试注入。
   */
  private volatile com.tom.rv2ide.artificial.agent.tool.u2.U2ServerManager u2ServerManager;

  /** 当前工作区根目录，由 {@link #setWorkspace} 设置。 */
  private File workspace;

  public interface ProjectBindingHandler {
    File chooseProject(String conversationId, String reason, ModelCancellationToken cancellation)
        throws Exception;
  }

  private volatile ProjectBindingHandler projectBindingHandler;

  public void setProjectBindingHandler(ProjectBindingHandler handler) {
    projectBindingHandler = handler;
  }

  /** 只接受最近项目列表中的用户选择；模型输入不能成为目录。 */
  public ConversationSummary bindConversationProject(String conversationId, File project)
      throws IOException {
    String path = selectableProjectPath(project);
    synchronized (activeCancellations) {
      if (isRunning(conversationId)) {
        throw new IOException("会话正在运行，请通过本次项目申请选择，或停止后再绑定。");
      }
      String expectedCwd = cwdOf(conversationId);
      if (expectedCwd == null || (!expectedCwd.isEmpty() && new File(expectedCwd).isDirectory())) {
        throw new IOException("会话已绑定有效项目，请新建会话后选择其他项目。");
      }
      return conversationStore.bindWorkspace(conversationId, expectedCwd, path);
    }
  }

  private String selectableProjectPath(File project) throws IOException {
    if (project == null || !project.isDirectory()) {
      throw new IOException("项目目录已不存在，请重新选择。");
    }
    String path = project.getCanonicalPath();
    for (File candidate : listSelectableProjects()) {
      if (path.equals(candidate.getCanonicalPath())) return path;
    }
    throw new IOException("项目已不在可选列表中，请重新选择。");
  }

  private final class RunProjectBinding implements com.tom.rv2ide.ai.tool.ProjectBindingPort {
    private final String conversationId;
    private final ModelCancellationToken cancellation;
    private volatile String path;
    private java.util.function.Supplier<String> promptFactory;
    private volatile String systemPrompt;

    RunProjectBinding(String conversationId, String path, ModelCancellationToken cancellation) {
      this.conversationId = conversationId;
      this.path = path;
      this.cancellation = cancellation;
    }

    @Override public String getWorkspacePath() { return path; }

    @Override public boolean requestBinding(String reason) throws Exception {
      ProjectBindingHandler handler = projectBindingHandler;
      if (handler == null || cancellation.isCancelled()) return false;
      File selected = handler.chooseProject(conversationId, reason, cancellation);
      if (selected == null) return false;
      String selectedPath = selectableProjectPath(selected);
      synchronized (cancellation) {
        if (cancellation.isCancelled()
            || activeCancellations.get(conversationId) != cancellation) return false;
        ConversationSummary summary =
            conversationStore.bindWorkspace(conversationId, "", selectedPath);
        path = summary.getCwd();
        systemPrompt = promptFactory.get();
      }
      return true;
    }

    void setPromptFactory(java.util.function.Supplier<String> factory) {
      promptFactory = factory;
      systemPrompt = factory.get();
    }

    @Override public String getSystemPrompt() { return systemPrompt; }
  }

  /** 当前会话 id；为 null 时 {@link #run} 会新建一个。 */
  private String activeConversationId;

  /**
   * 正在运行的会话的取消令牌，按会话 id 隔离。
   *
   * <p><b>为什么是 Map 而不是单个字段</b>：多会话可以同时跑（每个会话一个 job），
   * 单个 {@code activeCancellation} 会被后启动的运行覆盖，用户点「停止」时会杀掉
   * 错误的会话。按会话隔离后，{@link #cancel(String)} 精确命中目标。
   */
  private final java.util.Map<String, ModelCancellationToken> activeCancellations =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 按会话订阅事件流的监听器集合（会话级广播）。
   *
   * <p><b>为什么需要它</b>：三个入口（内联页 / 真全屏 / 应用外悬浮）共享同一个
   * orchestrator 单例，但事件回调原本是**发起方私有**的——{@code run(..., listener)}
   * 只把事件发给发起那次运行的那个视图。于是「A 在跑，B 打开」时 B 收不到任何事件，
   * 只能读磁盘历史，而历史里没有思考过程与工具开始记录。
   *
   * <p>按会话 id 多播后，任何订阅了该会话的视图都能实时收到增量。
   *
   * <p>集合用 {@link java.util.concurrent.CopyOnWriteArrayList}：订阅/退订在
   * 主线程（视图生命周期），而事件在 agent 循环线程发出，二者并发。
   */
  private final java.util.Map<String, java.util.List<AgentEvent.Listener>> conversationListeners =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 「事件落盘 + 转发」与「订阅 + 读历史」之间的互斥锁。
   *
   * <p>没有它就会出现本次要修的这类丢消息竞态：视图订阅前产生的增量既不在它读到的
   * 历史里、也不会发给它，那段内容在界面上凭空消失。加锁后两个操作成为原子，
   * 见 {@link #subscribeWithHistory}。
   *
   * <p>只锁「转发」这一段，不锁整个 agent 循环——工具执行（可能几分钟）不在临界区内。
   */
  private final Object deliveryLock = new Object();

  /**
   * 指定会话是否正在运行。
   *
   * <p>视图据此判断「该排队还是直接发」以及「按钮显示发送还是停止」。判定依据是
   * {@link #activeCancellations} 而不是视图自己的 job 表：运行可能在**另一个入口**
   * 发起（A 在跑、用户在 B 里输入），只有 orchestrator 知道全部正在跑的会话。
   */
  public boolean isRunning(String conversationId) {
    return conversationId != null
        && !conversationId.isEmpty()
        && activeCancellations.containsKey(conversationId);
  }

  // ── 跨会话消息（send_message 工具）─────────────────────────────────────

  /** 目标名前缀：{@code agent:<名字>} 指向子 agent 而非会话。 */
  static final String SEND_MESSAGE_AGENT_PREFIX = "agent:";

  /**
   * 运行中的子代理注册表。
   *
   * <p>进程内共享：注册发生在 {@link SubAgentRunnerImpl}（跑子代理的那一层），
   * 查询发生在下文的 send_message 路由里——两者不在同一调用栈，只能靠共享对象传递。
   * 进程重启后子代理也没了，与它的生命周期一致，无需持久化。
   */
  private final SubAgentRegistry subAgentRegistry = new SubAgentRegistry();

  /**
   * 空闲会话的**入站信箱**：消息先落这里，等该会话下次运行的开场注入。
   *
   * <p><b>为什么不直接落盘成用户消息</b>：那样需要排队一次运行，而排队入口
   * （{@code enqueue}）是给「UI 发起的请求」用的——它需要 provider/model 等运行时参数，
   * 且运行时 {@code PersistingListener} 会再追加一条**空的**用户消息（签名为
   * {@code userRequest=""}），历史里就多出一条幽灵消息。
   *
   * <p>信箱只活在内存里是**刻意的**：跨会话消息的语义是「另一个 agent 现在说的话」，
   * 进程重启后它已不新鲜，重新投递反而会让模型以为事情刚发生。真正的持久化对象是
   * 收件方自己产生的回复。
   */
  private final java.util.Map<String, java.util.ArrayDeque<String>> inboundMailbox =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 跨会话/跨子代理发消息端口的实现（{@code send_message} 工具走它）。
   *
   * <p><b>三段路由</b>，对应 cc-haha 的 SendMessage 语义：
   * <ol>
   *   <li>目标正在跑 → {@link #injectIntoRun}：投进它的注入槽，在「上一轮工具执行完、
   *       下一轮请求前」被取走。失败（恰在收尾）则退回信箱。
   *   <li>目标空闲且会话存在 → 进 {@link #inboundMailbox}，下次该会话运行的开场注入。
   *   <li>目标不存在 → NOT_FOUND，绝不创建孤儿信箱。
   * </ol>
   */
  private final class SessionMessagePortImpl
      implements com.tom.rv2ide.ai.tool.SessionMessagePort {

    @Override
    public List<com.tom.rv2ide.ai.tool.SessionMessagePort.Target> targets(
        String selfConversationId) {
      List<com.tom.rv2ide.ai.tool.SessionMessagePort.Target> out = new ArrayList<>();
      for (ConversationSummary summary : listConversationsQuietly()) {
        String id = summary.getId();
        if (id == null || id.isEmpty() || id.equals(selfConversationId)) {
          continue;
        }
        // 子代理会话不作为可投递的「会话」目标：它们是某个父会话的内部执行单元，
        // 直接往里面发消息会绕过归属校验、且与 agent:<name> 语义重复。
        // 它们经 subAgentTargets()（按名字）暴露。
        if (summary.isSubAgent()) {
          continue;
        }
        out.add(
            new com.tom.rv2ide.ai.tool.SessionMessagePort.Target(
                id, "session", summary.getTitle(), isRunning(id)));
      }
      out.addAll(subAgentTargets(selfConversationId));
      return out;
    }

    @Override
    public com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult send(
        String targetId, String message, String fromConversationId) {
      if (targetId == null || targetId.isEmpty()) {
        return notFound("", "target 为空");
      }
      if (targetId.startsWith(SEND_MESSAGE_AGENT_PREFIX)) {
        return sendToSubAgent(
            targetId.substring(SEND_MESSAGE_AGENT_PREFIX.length()),
            message,
            fromConversationId);
      }
      if (!conversationStore.exists(targetId)) {
        return notFound(targetId, "");
      }
      return deliverToSession(targetId, message, fromConversationId);
    }
  }

  /**
   * 投递到另一个会话。
   *
   * <p>先试注入：目标在跑时这是唯一能让它在**本轮**就看到消息的路径。注入失败
   * （没在跑，或恰在收尾那一瞬）才落信箱——顺序不能反，反了就会让一个正在跑的
   * 会话白等到下次运行。
   */
  private com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult deliverToSession(
      String targetId, String message, String fromConversationId) {
    if (injectIntoRun(targetId, message)) {
      return com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult.of(
          com.tom.rv2ide.ai.tool.SessionMessagePort.Delivery.INJECTED, targetId, "");
    }
    inboundMailbox
        .computeIfAbsent(targetId, k -> new java.util.ArrayDeque<>())
        .addLast(renderIncomingMessage(message, fromConversationId));
    return com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult.of(
        com.tom.rv2ide.ai.tool.SessionMessagePort.Delivery.QUEUED, targetId, "");
  }

  /** 取出并清空某会话的信箱（运行开场注入用；无消息时返回空列表）。 */
  private List<String> drainInboundMailbox(String conversationId) {
    java.util.ArrayDeque<String> box = inboundMailbox.remove(conversationId);
    if (box == null) {
      return new ArrayList<>();
    }
    List<String> out = new ArrayList<>(box);
    box.clear();
    return out;
  }

  /**
   * 跨会话到达的消息在落盘/投递时的**正文**。
   *
   * <p>加来源前缀的理由：模型侧本来就会经 {@code wrapInjectedUserMessage} 得到包装，
   * 但那条包装说的是「用户在你工作期间发来消息」——跨会话场景下这话是**错的**，
   * 发消息的是另一个 agent，不是当前会话的用户。加一句来源让它能区分：
   * 要不要据此行动、要不要回复谁。
   *
   * <p>同进程内无 from（不会发生，防御）时不加前缀。
   */
  private String renderIncomingMessage(String message, String fromConversationId) {
    if (fromConversationId == null || fromConversationId.isEmpty()) {
      return message;
    }
    String fromTitle = fromConversationId;
    for (ConversationSummary summary : listConversationsQuietly()) {
      if (fromConversationId.equals(summary.getId())) {
        fromTitle = summary.getTitle();
        break;
      }
    }
    return "[来自另一个会话「" + fromTitle + "」的消息]\n" + message;
  }

  private com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult notFound(
      String target, String detail) {
    return com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult.of(
        com.tom.rv2ide.ai.tool.SessionMessagePort.Delivery.NOT_FOUND, target, detail);
  }

  /**
   * 子 agent 目标的投递：在跑就注入它的循环，已停止就从它的会话续跑。
   *
   * <p><b>两段路由</b>（照 cc-haha SendMessage 的 in-process 分支）：
   * <ol>
   *   <li>{@link SubAgentRegistry.Entry#canInject()} → 投进它的注入槽，在它下个安全点
   *       被取走。这是最省事也最快的路径：子代理不用重启，立刻就能看到新约束。
   *   <li>已停止 → {@link #resumeSubAgent} 从它的会话续跑。
   *   <li>注册表里没有 → NOT_FOUND。
   * </ol>
   */
  private com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult sendToSubAgent(
      String name, String message, String fromConversationId) {
    String target = SEND_MESSAGE_AGENT_PREFIX + name;
    SubAgentRegistry.Entry entry = subAgentRegistry.find(fromConversationId, name);
    if (entry == null) {
      return notFound(
          target,
          "没有叫 " + name + " 的子代理。可以用不带 target 的调用列出当前可投递的对象。");
    }

    // 归属校验：只允许发给自己派出去的子代理。
    //
    // 名字是会话作用域的——每个父会话各自有一个「reviewer」。若不校验，A 会话发出的
    // agent:reviewer 会命中的是**任意一个**同名子代理（含 B 会话的），甚至把它从
    // B 的历史里唤醒。那等于 A 会话能向 B 的上下文注入指令，是实打实的串扰。
    if (!conversationBelongsTo(entry.getParentId(), fromConversationId)) {
      return notFound(
          target,
          "子代理「" + name + "」属于另一个会话；只能给自己派出的子代理发消息。");
    }

    // 在跑：注入它的循环。
    if (entry.canInject() && entry.getSession().offerInject(message)) {
      return com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult.of(
          com.tom.rv2ide.ai.tool.SessionMessagePort.Delivery.INJECTED,
          target,
          "它是运行中的子代理，消息在它的下一个安全点被取走。");
    }

    // 已停止（或注入被拒）：从它的会话续跑。
    if (entry.getConversationId().isEmpty()) {
      return notFound(
          target, "子代理「" + name + "」已停止，且它当时没有留下可续跑的会话。");
    }
    return resumeSubAgent(name, entry, message);
  }

  /**
   * 判断一个子代理是否属于发消息的会话。
   *
   * @param ownerParentId 子代理的父会话 id
   * @param fromConversationId 发消息方的会话 id；为空（无会话上下文，如测试）时放行
   */
  private static boolean conversationBelongsTo(String ownerParentId, String fromConversationId) {
    if (fromConversationId == null || fromConversationId.isEmpty()) {
      return true;
    }
    return fromConversationId.equals(ownerParentId);
  }

  /**
   * 从一个已停止的子代理的会话续跑。
   *
   * <p><b>只在后台跑，不阻塞调用方</b>：续跑可能要几分钟。发消息的 agent 此刻往往
   * 正忙着自己那轮循环，让它同步等另一条循环结束会白白占住它的工具调用。
   * 这与 cc-haha 的 {@code resumeAgentBackground} 一致——它同样把续跑丢到后台，
   * 完成时通知。
   *
   * <p><b>为什么必须复用同一个会话 id</b>：续跑的语义是「接着上次说」，历史要连上。
   * 建新会话的话模型看不到之前的调查过程，等于从零开始——那就不是唤醒而是重开。
   */
  private com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult resumeSubAgent(
      String name, SubAgentRegistry.Entry entry, String message) {
    String subConversationId = entry.getConversationId();
    // 后台线程不能重新读取输入框选择，否则受控运行可被下一条的设置放宽。
    RunConfiguration parentConfiguration = activeConfigurations.get(entry.getParentId());
    if (parentConfiguration == null || entry.getToolSettings() == null) {
      return com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult.of(
          com.tom.rv2ide.ai.tool.SessionMessagePort.Delivery.UNAVAILABLE,
          SEND_MESSAGE_AGENT_PREFIX + name, "父运行已结束，不能自动续跑子代理。");
    }

    final RunConfiguration configuration = parentConfiguration.inheritTools(entry.getToolSettings());

    // 续跑用的服务商/模型：取**当前设置**里的值。
    //
    // <p>必须显式解析，不能传 null 让下游兜底：{@code runInConversation} 会把 null
    // 交给 {@code AgentModelConfigs.endpointFor(null, null)}，后者返回 null，于是这次
    // 续跑以「服务商 null 未配置 API 密钥」**静默失败**——run() 返回 failed 结果而不是
    // 抛异常，后台线程里没人看它，子会话文件一个字节都不会变。实测就是这个现象：
    // 工具回了「已在后台继续」，而子代理从未启动。
    //
    // 用 UI 发起运行时的同一套来源（Agents 的偏好），保证「用户能发消息的服务商」
    // 就是「续跑能用的服务商」。
    final String providerId = new com.tom.rv2ide.artificial.agents.Agents(appContext).getProvider();
    final String modelId = new com.tom.rv2ide.artificial.agents.Agents(appContext).getAgent();

    // 不在调用线程读取/折叠历史：run() 内部走的就是同一条 read → fold 路径
    // （见 executeRun 的 loadEntries）。这里先读一遍纯属白算——而且它是 O(会话大小)
    // 的磁盘读，会拖慢 send_message 这个本该立刻返回的工具调用。
    Thread worker =
        new Thread(
            () -> {
              boolean success = false;
              try {
                // 复用「在指定会话里运行」的公开入口：它已处理好网络/解析/落盘/取消登记。
                AgentRunResult result =
                    runInConversation(
                        subConversationId,
                        providerId,
                        modelId,
                        message,
                        null,
                        null,
                        null,
                        null,
                        null,
                        message,
                        java.util.Collections.emptyList(),
                        false, configuration);
                // 入队仅表示请求已接收，不能提前发送任务完成通知。
                if (result != null && result.isQueued()) return;
                // 前置校验失败与循环失败都返回 failed=true，而不是抛异常。
                success = result != null && !result.isFailed();
                if (!success) {
                  recordResumeFailure(subConversationId, result == null ? "返回空结果" : result.getOutput());
                }
              } catch (RuntimeException e) {
                // 后台线程的异常不能冒出去（没人接）。但**必须留痕**：
                // 最初这里是个空 catch，结果是「子代理没跑起来」这件事只有 429 日志里
                // 才看得到，而工具已回「已在后台继续」——用户与调用方都被误导了。
                recordResumeFailure(
                    subConversationId, e.getMessage() == null ? e.toString() : e.getMessage());
              }
              // 通知结果。
              //
              // 子会话跑在**另一个**会话 id 上，它的完成事件不进父会话的事件流，
              // 父 agent 因此无法自动感知——这就是这条通知存在的原因（与后台命令
              // 完成时的回退分支同一处理，见 backgroundShellRunner）。
              RunCompletionNotifier.notifyBackgroundTask(appContext, success, subConversationId);
            },
            "subagent-resume");
    worker.setDaemon(true);
    worker.start();

    return com.tom.rv2ide.ai.tool.SessionMessagePort.DeliveryResult.of(
        com.tom.rv2ide.ai.tool.SessionMessagePort.Delivery.RESUMED,
        SEND_MESSAGE_AGENT_PREFIX + name,
        "会话 "
            + subConversationId
            + " 已在后台继续。它是一条**独立运行**，结论不会自动回到本次对话——"
            + "完成后会有系统通知，打开那个会话即可看到它的回复。");
  }

  /** 记录一次后台续跑失败（进 ErrorLog，供 logsender 与用户反馈时排查）。 */
  private void recordResumeFailure(String subConversationId, String reason) {
    com.tom.rv2ide.ai.tool.api.ErrorLog.record(
        "agent", "子代理后台续跑失败（会话 " + subConversationId + "）：" + reason, null, null);
  }

  /**
   * 子 agent 目标列表：**本会话**派出的子代理，附运行态。
   *
   * <p>按父会话过滤而不是列全部：名字是会话作用域的，列出别的会话的子代理既无用
   * （发了会被归属校验拒掉），又会误导模型以为可以跨会话指挥别人的子代理。
   */
  private List<com.tom.rv2ide.ai.tool.SessionMessagePort.Target> subAgentTargets(
      String selfConversationId) {
    List<com.tom.rv2ide.ai.tool.SessionMessagePort.Target> out = new ArrayList<>();
    for (SubAgentRegistry.Entry entry : subAgentRegistry.list(selfConversationId)) {
      out.add(
          new com.tom.rv2ide.ai.tool.SessionMessagePort.Target(
              SEND_MESSAGE_AGENT_PREFIX + entry.getName(),
              "agent",
              entry.getSubagentType(),
              entry.isRunning()));
    }
    return out;
  }

  /**
   * 一次运行中**尚未落盘**的实时态快照。
   *
   * <p>用途：视图重建（切全屏 / 系统回收 / 旋转）后回放磁盘历史时，本轮还没结束的
   * 正文与动作文案没有任何持久化来源——不补这一段，用户看到的是「写了一半的回答
   * 消失了」。视图在 replayMessages 之后读它，把流式气泡与状态条接回去。
   *
   * <p><b>只读且不改变状态</b>：纯查询，拿不到时返回空快照。
   *
   * <p>与事件流的一致性：快照读的是 PersistingListener 的私有缓冲，写入发生在
   * 事件投递线程。这里只做「尽力而为」的读取——拿到的是某一瞬间的正文前缀，
   * 之后到达的增量仍走正常订阅路径追加。因此视图**不要**用快照覆盖已有渲染，
   * 只在「本轮没有任何已渲染内容」时用它起步（见 FloatingAssistantView 的用法）。
   */
  public RunSnapshot currentRunSnapshot(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return RunSnapshot.EMPTY;
    }
    ConversationPersistingListener listener = activeListeners.get(conversationId);
    if (listener == null) {
      return RunSnapshot.EMPTY;
    }
    return listener.snapshot();
  }

  /** 见 {@link #currentRunSnapshot}。 */
  public static final class RunSnapshot {
    static final RunSnapshot EMPTY =
        new RunSnapshot("", "", "", java.util.Collections.emptyList());

    /** 本轮已产生的正文（未落盘部分）；空串表示没有。 */
    public final String text;
    /** 本轮已产生的推理（未落盘部分）；空串表示没有。 */
    public final String reasoning;
    /** 最近一条动作文案；空串表示没有。 */
    public final String lastAction;

    /**
     * 正在执行中的工具调用；null 表示没有（未在跑工具，或工具已结束）。
     *
     * <p><b>为什么快照要带上它</b>：工具开始执行时不落盘（只有 TOOL_FINISHED 落盘），
     * 用户切走再切回一个「正在跑工具」的会话时，回放的历史里没有那张卡片——
     * 没有本字段，视图接不回卡片，之后到达的 TOOL_FINISHED 只能把结果回填到
     * 历史里最后一张无关卡片上（实测反馈的「状态混乱」之一）。
     *
     * <p><b>为什么是列表</b>：并行派遣多个子 agent 时会同时有多张在途卡片。
     * 单槽位只能恢复一张，其余的进度行无处可去。
     */
    public final java.util.List<com.tom.rv2ide.ai.tool.api.ToolCall> pendingToolCalls;

    RunSnapshot(
        String text,
        String reasoning,
        String lastAction,
        java.util.List<com.tom.rv2ide.ai.tool.api.ToolCall> pendingToolCalls) {
      this.text = text == null ? "" : text;
      this.reasoning = reasoning == null ? "" : reasoning;
      this.lastAction = lastAction == null ? "" : lastAction;
      this.pendingToolCalls =
          pendingToolCalls == null
              ? java.util.Collections.emptyList()
              : java.util.Collections.unmodifiableList(new java.util.ArrayList<>(pendingToolCalls));
    }
  }

  /**
   * 当前活跃运行的 PersistingListener，按会话索引。
   *
   * <p>只用于 {@link #currentRunSnapshot}：快照必须读**本次运行**的缓冲
   * （上一轮已清空，下一轮还没建）。运行结束时移除，因此空表 = 没有可查的运行。
   */
  private final java.util.Map<String, ConversationPersistingListener> activeListeners =
      new java.util.concurrent.ConcurrentHashMap<>();

  private final java.util.Map<String, RunConfiguration> activeConfigurations =
      new java.util.concurrent.ConcurrentHashMap<>();

  /** 一条排队的请求：完整记下发起一次运行所需的全部参数。 */
  private static final class QueuedRequest {
    /** 稳定标识：队列面板按它做删除/插入/拖拽的锚点（下标在并发改动下会漂移）。 */
    final String id;
    final String providerId;
    final String modelId;
    final String userRequest;
    final String customBaseUrl;
    final String rawInputJson;
    final String reasoningEffort;
    final String displayContent;
    final boolean userAuthored;
    final List<ReferenceMeta> references;
    /** 该条消息的附件元数据（供界面回放缩略图）；无附件时为空列表。 */
    final List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments;

    final RunConfiguration configuration;

    QueuedRequest(
        String providerId,
        String modelId,
        String userRequest,
        String displayContent,
        String customBaseUrl,
        String rawInputJson,
        String reasoningEffort,
        List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments,
        List<ReferenceMeta> references,
        boolean userAuthored, RunConfiguration configuration) {
      this.configuration = configuration;
      this.id = java.util.UUID.randomUUID().toString();
      this.providerId = providerId;
      this.modelId = modelId;
      this.userRequest = userRequest;
      this.displayContent = displayContent == null ? userRequest : displayContent;
      this.userAuthored = userAuthored;
      this.customBaseUrl = customBaseUrl;
      this.rawInputJson = rawInputJson;
      this.reasoningEffort = reasoningEffort;
      this.attachments = attachments == null ? java.util.Collections.emptyList()
          : java.util.Collections.unmodifiableList(new ArrayList<>(attachments));
      this.references = references == null ? java.util.Collections.emptyList()
          : java.util.Collections.unmodifiableList(new ArrayList<>(references));
    }
  }

  /**
   * 队列条目的只读投影（给 UI 渲染队列面板用）。
   *
   * <p>只暴露稳定 id 与编辑草稿所需的内容，图片原始载荷用于恢复附件；
   * provider/baseUrl 这类运行参数仍由队列条目自己保管。
   */
  public static final class QueuedEntry {
    public final String id;
    public final String text;
    public final String rawInputJson;
    public final List<ReferenceMeta> references;
    public final List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments;

    QueuedEntry(QueuedRequest request) {
      this.id = request.id;
      this.text = request.displayContent;
      this.rawInputJson = request.rawInputJson;
      this.references = request.references;
      this.attachments = request.attachments;
    }
  }

  /**
   * 按会话的待发送队列（串行）。
   *
   * <p><b>为什么队列必须在 orchestrator 而不是视图里</b>：三个入口共享本单例，而运行
   * 可能是**另一个入口**发起的。若队列挂在视图上，用户在 B 里排的消息要等 B 自己发起
   * 的那次运行结束才可能被消化——而那次运行可能是 A 发起的，B 的 finally 永远不会跑，
   * 消息就永久卡在队列里。放在这里，谁发起运行、谁结束运行，都由同一份队列决定下一步。
   */
  private final java.util.Map<String, java.util.ArrayDeque<QueuedRequest>> queuedRequests =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 正在运行的 {@link AgentSession}，按会话索引。
   *
   * <p>只为「运行中立即插入」服务：UI 点插入按钮时要把消息投进正在跑的循环
   * （见 {@link #injectIntoRun}）。运行结束（run 返回后）移除——移除与
   * {@code acceptingInject=false} 有先后竞争，因此 injectIntoRun 对
   * 「拿到的 session 已拒绝」也有回退路径（回退到队列）。
   */
  private final java.util.Map<String, AgentSession> activeSessions =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 运行中立即插入：把一条消息投进**正在跑**的循环，模型在本轮工具全部完成后
   * 就能看到它（cc-haha「Guide now」同款语义，见 AgentSession 的 injectQueue）。
   *
   * <p>返回 false = 该会话没有可接收注入的运行（没在跑、或恰好在收尾），
   * 调用方应回退到普通排队。
   */
  public boolean injectIntoRun(String conversationId, String text) {
    if (conversationId == null || conversationId.isEmpty() || text == null
        || text.trim().isEmpty()) {
      return false;
    }
    AgentSession session = activeSessions.get(conversationId);
    if (session == null) {
      return false;
    }
    return session.offerInjectMessage(new UserModelMessage(text, "", text, false));
  }

  /**
   * 按会话缓存的后台任务执行器。
   *
   * <p><b>为什么按会话缓存而不是每次运行新建</b>：后台任务的生命周期跨运行——一条
   * 8 分钟的构建常常在本次 AI 运行结束后才跑完。若执行器随运行创建、随运行丢弃，
   * 下一轮运行就查不到上一轮启动的任务（`task_output` 会报「找不到任务」）。
   * 按会话持有后，同一会话的任意一轮都能取回此前启动的任务。键与会话同生命周期，
   * 会话删除时无需专门清理（数量极少，且每个只持有一个 map）。
   */
  private final java.util.Map<String, BackgroundShellRunner> backgroundRunners =
      new java.util.concurrent.ConcurrentHashMap<>();

  /**
   * 取得本会话的后台命令执行端口（不存在则创建），并把任务完成通知路由回本会话。
   *
   * <p><b>通知的两条路径</b>：
   * <ul>
   *   <li>会话仍在跑（{@code activeSessions} 命中）→ 把通知投进正在跑的循环，
   *       模型在下一轮自动看到，无需用户介入；
   *   <li>会话已结束 → 发一条状态栏通知（用户在别处也能知道后台命令跑完了）。
   * </ul>
   * 两条都不做的话，后台命令完成就石沉大海——这正是「后台执行」最容易失败的地方：
   * 启动了却没人知道结果。
   */
  private BackgroundShellRunner backgroundShellRunner(String conversationId) {
    return backgroundRunners.computeIfAbsent(
        conversationId == null ? "" : conversationId, key -> new BackgroundShellRunner(
        appContext,
        status -> {
          boolean success = status != null && status.isSuccess();
          String notice =
              "后台任务 "
                  + (status == null ? "?" : status.getTaskId())
                  + " 已"
                  + (success ? "成功完成" : "结束（未成功）")
                  + (status != null && status.hasExitCode()
                      ? "（exit_code=" + status.getExitCode() + "）"
                      : "")
                  + "。命令: "
                  + (status == null ? "" : abbreviateForNotice(status.getCommand()))
                  + "\n用 task_output 取回输出（task_id="
                  + (status == null ? "?" : status.getTaskId())
                  + "）。";
          AgentSession session = activeSessions.get(conversationId);
          if (session == null || !session.offerNotice(notice)) {
            // 会话不在跑：退回状态栏通知。
            RunCompletionNotifier.notifyBackgroundTask(appContext, success, conversationId);
          }
          return kotlin.Unit.INSTANCE;
        }));
  }

  private static String abbreviateForNotice(String command) {
    if (command == null) {
      return "";
    }
    return command.length() <= 80 ? command : command.substring(0, 80) + "…";
  }

  /** 该会话队列的只读投影（面板渲染用）；无队列时为空列表。 */
  public List<QueuedEntry> queuedEntries(String conversationId) {
    List<QueuedEntry> out = new ArrayList<>();
    if (conversationId == null || conversationId.isEmpty()) return out;
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.get(conversationId);
      if (queue != null) {
        for (QueuedRequest request : queue) out.add(new QueuedEntry(request));
      }
    }
    return out;
  }

  /** 按 id 移除一条排队请求。返回是否找到并移除。 */
  public boolean removeQueued(String conversationId, String requestId) {
    if (conversationId == null || conversationId.isEmpty() || requestId == null) {
      return false;
    }
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.get(conversationId);
      if (queue == null) return false;
      boolean removed = queue.removeIf(request -> request.id.equals(requestId));
      if (queue.isEmpty()) {
        queuedRequests.remove(conversationId);
      }
      return removed;
    }
  }

  /** 按 ID 原子摘取并立即插入；拒绝时把原快照放回队首，附件和引用不丢失。 */
  public boolean interjectQueued(String conversationId, String requestId) {
    if (conversationId == null || conversationId.isEmpty()) return false;
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.get(conversationId);
      if (queue == null) return false;
      QueuedRequest selected = null;
      for (QueuedRequest request : queue) {
        if (request.id.equals(requestId)) { selected = request; break; }
      }
      if (selected == null) return false;
      if (!selected.configuration.equals(activeConfigurations.get(conversationId))) return false;
      queue.remove(selected);
      AgentSession session = activeSessions.get(conversationId);
      UserModelMessage message = new UserModelMessage(
          selected.userRequest, selected.rawInputJson, selected.displayContent, selected.userAuthored);
      message.withAttachments(selected.attachments).withReferences(selected.references);
      if (session != null && session.offerInjectMessage(message)) return true;
      queue.addFirst(selected);
      drainQueued(conversationId);
      return false;
    }
  }

  public boolean queuedConfigurationDiffers(String conversationId, String requestId) {
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.get(conversationId);
      RunConfiguration active = activeConfigurations.get(conversationId);
      if (queue == null || active == null) return false;
      for (QueuedRequest request : queue) {
        if (request.id.equals(requestId)) return !request.configuration.equals(active);
      }
      return false;
    }
  }

  /** 队列内重排（拖拽）。返回是否执行了移动。 */
  public boolean moveQueued(String conversationId, int fromIndex, int toIndex) {
    if (conversationId == null || conversationId.isEmpty()) {
      return false;
    }
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.get(conversationId);
      if (queue == null) return false;
      List<QueuedRequest> list = new ArrayList<>(queue);
      if (fromIndex < 0 || fromIndex >= list.size() || toIndex < 0 || toIndex >= list.size()) {
        return false;
      }
      QueuedRequest moved = list.remove(fromIndex);
      list.add(toIndex, moved);
      queue.clear();
      queue.addAll(list);
      return true;
    }
  }

  /**
   * 把一条请求排进该会话的队列，返回它在队列中的位置（从 1 开始）。
   *
   * <p>入队与运行收尾共用锁；若 UI 检查后运行已结束，入队方负责立即启动下一条。
   *
   * @return 前面已有几条（1 表示下一个就是它）
   */
  public int enqueue(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      String rawInputJson,
      String reasoningEffort) {
    return enqueue(
        conversationId, providerId, modelId, userRequest, customBaseUrl, rawInputJson,
        reasoningEffort, null);
  }

  /** 带附件元数据的入队重载；[attachments] 只影响界面回放，不影响发给模型的内容。 */
  public int enqueue(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments) {
    return enqueue(
        conversationId,
        providerId,
        modelId,
        userRequest,
        userRequest,
        customBaseUrl,
        rawInputJson,
        reasoningEffort,
        attachments,
        java.util.Collections.emptyList());
  }

  /** 带独立显示/模型文本与引用元数据的排队请求。 */
  public int enqueue(
      String conversationId,
      String providerId,
      String modelId,
      String modelContent,
      String displayContent,
      String customBaseUrl,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments,
      List<ReferenceMeta> references) {
    return enqueue(conversationId, providerId, modelId, modelContent, displayContent,
        customBaseUrl, rawInputJson, reasoningEffort, attachments, references, chatModeStore.snapshot());
  }

  public int enqueue(String conversationId, String providerId, String modelId, String modelContent,
      String displayContent, String customBaseUrl, String rawInputJson, String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments, List<ReferenceMeta> references,
      RunConfiguration configuration) {
    if (conversationId == null || conversationId.isEmpty()) {
      return 0;
    }
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue =
          queuedRequests.computeIfAbsent(conversationId, k -> new java.util.ArrayDeque<>());
      queue.addLast(new QueuedRequest(providerId, modelId, modelContent, displayContent,
          customBaseUrl, rawInputJson, reasoningEffort, attachments, references, true, configuration));
      int position = queue.size();
      // UI 的运行态检查可能已过期；收尾之后才入队也必须启动。
      drainQueued(conversationId);
      return position;
    }
  }

  /** 丢弃某会话的待发送队列（会话被删除、或用户取消运行并清空后续时调用）。 */
  public void clearQueue(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return;
    }
    synchronized (activeCancellations) {
      queuedRequests.remove(conversationId);
    }
  }

  /**
   * 把一条请求插到队首（投递失败的回退路径用）。
   *
   * <p>「立即插入」的语义是「这条要**先于**其余排队消息被处理」——注入失败时若按
   * 常规 {@link #enqueue} 追加到队尾，用户点的「立即」就变成了「最后」，与意图相反。
   */
  public void enqueueFront(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      String rawInputJson,
      String reasoningEffort) {
    if (conversationId == null || conversationId.isEmpty()) {
      return;
    }
    synchronized (activeCancellations) {
      java.util.ArrayDeque<QueuedRequest> queue =
          queuedRequests.computeIfAbsent(conversationId, k -> new java.util.ArrayDeque<>());
      queue.addFirst(
          new QueuedRequest(
              providerId, modelId, userRequest, userRequest, customBaseUrl, rawInputJson,
              reasoningEffort, null, null, true, chatModeStore.snapshot()));
      drainQueued(conversationId);
    }
  }

  /**
   * 取出并启动该会话队列里的下一条请求；队列空时什么也不做。
   *
   * <p><b>为什么另起线程</b>：本方法在运行的 `finally` 里被调用，而那次运行的栈还没退完；
   * 直接递归会一直叠栈（用户排 10 条就是 10 层），且会把上一条的收尾拖到下一条之后。
   * 新线程让两条运行彻底串行且互不嵌套——上一次 run 已返回、令牌已移除，新一次从头开始。
   *
   * <p>队列里的请求**没有 listener**：它的所有事件都经会话广播送达各订阅视图
   * （与视图发起时一致）。
   */
  private void drainQueued(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return;
    }
    synchronized (activeCancellations) {
      if (isRunning(conversationId)) return;
      try {
        if (!ConversationHistory.pendingExecutionRecovery(conversationStore.read(conversationId)).isEmpty()) return;
      } catch (IOException | RuntimeException e) {
        // 无法核实旧执行时保留队列，不静默续跑。
        return;
      }
      java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.get(conversationId);
      if (queue == null) return;
      final QueuedRequest next = queue.pollFirst();
      if (queue.isEmpty()) queuedRequests.remove(conversationId);
      if (next == null) return;
      // 启动线程前占用运行槽，防止新请求抢在出队消息前运行。
      ModelCancellationToken cancellation = new ModelCancellationToken();
      activeCancellations.put(conversationId, cancellation);
      activeConfigurations.put(conversationId, next.configuration);
      Thread worker =
          new Thread(
            () ->
                runRegisteredConversation(
                    conversationId,
                    next.providerId,
                    next.modelId,
                    next.userRequest,
                    next.customBaseUrl,
                    // 必须传 null，**不能**传「转发到广播」的包装 listener：
                    // executeRun 的 fanOut 本身已经做了两件事——投递给传入的 listener、
                    // 再广播给该会话的全部订阅者（broadcastExcept(..., listener)）。
                    // 若这里传一个「广播」包装器，事件就会被投递两遍：包装器里广播一次
                    // （它不在订阅表里，broadcastExcept 的排除逻辑对它无效），
                    // fanOut 里再广播一次。订阅方看到的文字会翻倍、工具卡片会出现两张。
                    null,
                    next.rawInputJson,
                    next.reasoningEffort,
                    next.attachments,
                    next.displayContent,
                    next.references,
                    next.userAuthored,
                    cancellation, next.configuration),
            "agent-queued");
      worker.setDaemon(true);
      worker.start();
    }
  }

  /**
   * 订阅一个会话，并**原子地**取回此刻的历史快照。
   *
   * <p><b>为什么必须原子</b>：界面要同时做两件事——把已有历史画出来、接收后续增量。
   * 分两步做必然出错：先订阅再读历史，读到的那段会被画第二遍；先读历史再订阅，
   * 两步之间产生的事件永久丢失（用户看到「中间少了一段」，正是本次要修的问题）。
   *
   * <p>这里用 {@link #deliveryLock} 把「订阅 + 读历史」与「落盘 + 转发」互斥：
   * <ul>
   *   <li>某事件的两步都发生在本次临界区**之前** → 它在快照里，且当时还没订阅 → 不重复
   *   <li>某事件发生在本次临界区**之后** → 订阅已生效会收到它，而它不在快照里 → 不丢
   * </ul>
   * 两个方向都被覆盖，因此「快照 + 后续增量」恰好拼成完整且无重复的视图。
   *
   * <p>代价是 agent 循环在转发事件时会短暂持锁（订阅方回调必须快速返回、不得回调本类；
   * 视图侧只做「切主线程」），以及订阅时会在锁内读一次会话文件。订阅是低频操作
   * （打开面板/切换会话），这点开销换掉一整类丢消息/重复消息的竞态是划算的。
   *
   * @return 该会话折叠后的历史消息；会话不存在时为空列表
   */
  public List<ModelMessage> subscribeWithHistory(
      String conversationId, AgentEvent.Listener listener) {
    if (conversationId == null || conversationId.isEmpty() || listener == null) {
      return new ArrayList<>();
    }
    synchronized (deliveryLock) {
      subscribe(conversationId, listener);
      return loadConversationMessages(conversationId);
    }
  }

  /** 订阅某会话的事件流。重复订阅同一实例不会重复收到事件。 */
  public void subscribe(String conversationId, AgentEvent.Listener listener) {
    if (conversationId == null || conversationId.isEmpty() || listener == null) {
      return;
    }
    java.util.List<AgentEvent.Listener> list =
        conversationListeners.computeIfAbsent(
            conversationId, k -> new java.util.concurrent.CopyOnWriteArrayList<>());
    if (!list.contains(listener)) {
      list.add(listener);
    }
  }

  /**
   * 订阅表总条数（所有会话的订阅者之和）。
   *
   * <p>诊断用：视图销毁未退订会在这里表现为「只增不减」，是泄漏的明确信号
   * （见 memory_analysis 工具）。
   */
  public int subscriberCount() {
    int total = 0;
    for (java.util.List<AgentEvent.Listener> list : conversationListeners.values()) {
      total += list.size();
    }
    return total;
  }

  /** 退订。会话的订阅表空了就移除，避免条目随会话数累积。 */
  public void unsubscribe(String conversationId, AgentEvent.Listener listener) {
    if (conversationId == null || conversationId.isEmpty() || listener == null) {
      return;
    }
    java.util.List<AgentEvent.Listener> list = conversationListeners.get(conversationId);
    if (list == null) {
      return;
    }
    list.remove(listener);
    if (list.isEmpty()) {
      // remove(key, value) 语义：仅当当前值仍是这个空表时才移除，避免并发下误删新表。
      conversationListeners.remove(conversationId, list);
    }
  }

  /**
   * 把一个事件发给该会话的全部订阅者，跳过指定实例（发起方已单独收到，避免重复）。
   *
   * <p>单个订阅者抛异常只吞掉、不中断：事件流是「一个生产者、多个消费者」，
   * 某个视图渲染出错不该让另一个视图看不到后续输出。
   */
  private void broadcastExcept(
      String conversationId, AgentEvent event, AgentEvent.Listener except) {
    java.util.List<AgentEvent.Listener> subs = conversationListeners.get(conversationId);
    if (subs == null) {
      return;
    }
    for (AgentEvent.Listener sub : subs) {
      if (sub == except) {
        continue;
      }
      try {
        sub.onEvent(event);
      } catch (RuntimeException e) {
        // 见方法注释：单个订阅者出错不影响其它视图。
      }
    }
  }

  public AgentOrchestrator(Context context, DiffStore diffStore) {
    this(context, diffStore, new FileConversationStore(defaultConversationDir(context)));
  }

  /** 用默认存储（持久化会话 + 持久化 diff）构造。 */
  public AgentOrchestrator(Context context) {
    this(context, defaultDiffStore(context));
  }

  public AgentOrchestrator(Context context, DiffStore diffStore, ConversationStore conversationStore) {
    this.appContext = context.getApplicationContext();
    this.settings = new AgentToolSettings(appContext);
    this.diffStore = diffStore;
    this.conversationStore = conversationStore;
    // todoStore 不再在此构造：它按会话创建（见 todoStoreFor）。
    this.memoryStore = new com.tom.rv2ide.ai.tool.memory.MemoryStore(defaultMemoryFile(appContext));
    // 先把内置 skill 播种到用户目录，再加载——顺序不能反，否则首次启动时
    // 注册表扫到的是空目录，内置 skill 要等下次构造才出现。
    File skillsDir = defaultSkillsDir(appContext);
    seedBuiltinSkills(appContext, skillsDir);
    this.skillRegistry = com.tom.rv2ide.ai.tool.skill.SkillRegistry.load(skillsDir);
    this.chatModeStore = new PrefsChatModeStore(appContext);
    this.customAgentStore =
        new com.tom.rv2ide.ai.agent.command.CustomAgentStore(defaultCustomAgentsFile(appContext));
    this.builtinAgentStore =
        new com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore(defaultBuiltinAgentsFile(appContext));
    this.promptTemplateStore = new PrefsPromptTemplateStore(appContext);
    this.promptBuilder = new AgentPromptBuilder("ACS AI Agent", this.promptTemplateStore);
  }

  /** 自定义 agent 文件：{@code filesDir/ai/custom_agents.json}。 */
  private static File defaultCustomAgentsFile(Context context) {
    return new File(new File(context.getFilesDir(), "ai"), "custom_agents.json");
  }

  /** 内置 agent 覆盖文件：{@code filesDir/ai/builtin_agents.json}（只存与默认不同的覆盖）。 */
  private static File defaultBuiltinAgentsFile(Context context) {
    return new File(new File(context.getFilesDir(), "ai"), "builtin_agents.json");
  }

  /** 自定义 agent 存储，供设置界面管理。 */
  public com.tom.rv2ide.ai.agent.command.CustomAgentStore getCustomAgentStore() {
    return customAgentStore;
  }

  /** 内置 agent 存储（默认值 + 用户覆盖），供设置界面管理。 */
  public com.tom.rv2ide.ai.agent.builtin.BuiltinAgentStore getBuiltinAgentStore() {
    return builtinAgentStore;
  }

  /** 记忆文件：{@code filesDir/ai/memories.json}。 */
  private static File defaultMemoryFile(Context context) {
    return new File(new File(context.getFilesDir(), "ai"), "memories.json");
  }

  /** skill 目录：{@code filesDir/ai/skills}。 */
  private static File defaultSkillsDir(Context context) {
    return new File(new File(context.getFilesDir(), "ai"), "skills");
  }

  /**
   * 把内置 skill 播种到用户 skill 目录。
   *
   * <p><b>为什么用「只补缺失的」而不是「每次覆盖」</b>：用户与 AI 都可能改这些文件
   * （修正一处过时的说明、按自己项目补充细节）。每次覆盖会把他们的改动冲掉。反过来，
   * 只补缺失的意味着**升级后新增的内置 skill 会装上，但已有同名文件不会被更新**——
   * 这是刻意的取舍：宁可让用户手工删掉旧文件以获取新版，也不能默默丢弃他的编辑。
   *
   * <p>失败一律忽略：播种是锦上添花，不该因为它让 AI 功能起不来。
   */
  private static void seedBuiltinSkills(Context context, File skillsDir) {
    try {
      String[] entries = context.getAssets().list("skills");
      if (entries == null || entries.length == 0) {
        return;
      }
      if (!skillsDir.isDirectory() && !skillsDir.mkdirs()) {
        return;
      }
      for (String name : entries) {
        File targetDir = new File(skillsDir, name);
        File target = new File(targetDir, "SKILL.md");
        // 已存在就跳过——见上面的取舍说明。
        if (target.isFile()) {
          continue;
        }
        String assetPath = "skills/" + name + "/SKILL.md";
        if (!assetExists(context, assetPath)) {
          continue;
        }
        if (!targetDir.isDirectory() && !targetDir.mkdirs()) {
          continue;
        }
        try (java.io.InputStream in = context.getAssets().open(assetPath);
            java.io.OutputStream out = new java.io.FileOutputStream(target)) {
          byte[] buffer = new byte[8192];
          int read;
          while ((read = in.read(buffer)) != -1) {
            out.write(buffer, 0, read);
          }
        }
      }
    } catch (Exception e) {
      com.tom.rv2ide.ai.tool.api.ErrorLog.record("agent", "播种内置 skill 失败", e, null);
    }
  }

  /** assets 里是否存在该条目（assets 的 open 会抛异常，用它判断）。 */
  private static boolean assetExists(Context context, String path) {
    try (java.io.InputStream in = context.getAssets().open(path)) {
      return in != null;
    } catch (java.io.IOException e) {
      return false;
    }
  }

  /** skill 注册表，供设置界面查看。 */
  public com.tom.rv2ide.ai.tool.skill.SkillRegistry getSkillRegistry() {
    return skillRegistry;
  }

  /** 长期记忆存储，供设置界面查看与删除。 */
  public com.tom.rv2ide.ai.tool.memory.MemoryStore getMemoryStore() {
    return memoryStore;
  }

  /** 对话模式存储，供设置界面读写。 */
  public PrefsChatModeStore getChatModeStore() {
    return chatModeStore;
  }

  /** 待办文件：{@code filesDir/ai/todos.json}。 */
  private static File defaultTodoFile(Context context) {
    return new File(new File(context.getFilesDir(), "ai"), "todos.json");
  }

  /**
   * 某会话的待办文件：{@code filesDir/ai/todos/<会话id>.json}。
   *
   * <p>放在子目录而不是平铺在 {@code ai/} 下：待办文件与会话一一对应，数量随会话增长；
   * 平铺会与 {@code diffs.jsonl}、{@code memories.json} 等混在一起，难以清理。
   *
   * <p>会话 id 为 null/空时回退到旧的全局文件：未开始会话时（首次运行前）不该写进
   * 一个以空串命名的文件。
   */
  private static File todoFileFor(Context context, String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return defaultTodoFile(context);
    }
    // 防御：会话 id 是 UUID，但万一将来换成别的格式，路径分隔符会逃出目录。
    String safe = conversationId.replaceAll("[^A-Za-z0-9._-]", "_");
    return new File(new File(new File(context.getFilesDir(), "ai"), "todos"), safe + ".json");
  }

  /** 会话日志目录：{@code filesDir/ai/conversations}。 */
  private static File defaultConversationDir(Context context) {
    return new File(new File(context.getFilesDir(), "ai"), "conversations");
  }

  /**
   * 默认的 diff 存储：{@code filesDir/ai/diffs.jsonl}，跨进程存活。
   *
   * <p>刻意用文件实现而非 {@link com.tom.rv2ide.ai.tool.InMemoryDiffStore}：后者的记录
   * 只活在内存里，用户关掉应用再打开就无法回滚之前的改动。回滚的价值恰恰在于「事后反悔」，
   * 而事后往往就是下一次打开应用。
   */
  public static DiffStore defaultDiffStore(Context context) {
    return new com.tom.rv2ide.ai.tool.FileDiffStore(
        new File(new File(context.getFilesDir(), "ai"), "diffs.jsonl"));
  }

  /** 获取 diff 存储，供 UI 层展示改动与执行回滚。 */
  public DiffStore getDiffStore() {
    return diffStore;
  }

  public ConversationStore getConversationStore() {
    return conversationStore;
  }

  /** 列出全部会话摘要（列表页用）。 */
  public List<ConversationSummary> listConversations() throws IOException {
    return conversationStore.list();
  }

  /** 切换到既有会话；之后的请求会在其历史上续接。 */
  public void openConversation(String conversationId) {
    this.activeConversationId = conversationId;
    // 立刻持久化：用户从历史列表选了某条，下次重开应用就该停在这条。
    persistActiveConversation();
  }

  /**
   * 读取某个会话的历史消息，供界面回放。
   *
   * <p>走的是与「续接对话」完全相同的那条路径（{@code read → fold}），因此界面上看到的
   * 历史与模型实际收到的上下文**必然一致**。若另写一套解析，两者迟早会漂移——比如
   * 界面显示了一条被压缩覆盖掉的消息，而模型那边其实已经看不到它了。
   *
   * <p>压缩条目是回溯性标记（出现在被它覆盖的条目**之后**），fold 内部会做两趟处理，
   * 这里不需要额外关心。
   *
   * @return 该会话的消息列表；会话不存在或读取失败时返回空列表（不抛异常——
   *     回放失败不该让整个界面报错，用户看到空列表比看到崩溃好）
   */
  public List<ModelMessage> loadConversationMessages(String conversationId) {
    // loadEntries 已内部吞掉 IO/运行时异常并返回空列表，这里无需再包一层 try。
    List<ConversationLog.EntryLocation> entries = loadEntries(conversationId);
    if (entries.isEmpty()) {
      return new ArrayList<>();
    }
    // UI 回放用「只转换不清洗」的列表：fold 会丢弃被拒回复、压缩段、无配对调用与旧图，
    // 导致用户切换会话后看不到完整历史（实测「历史丢失」）。续接给模型仍走 fold。
    return ConversationHistory.toDisplayMessages(entries);
  }

  /** @return 当前会话 id，可能为 null（尚未开始任何会话）。 */
  public String getActiveConversationId() {
    return activeConversationId;
  }

  /**
   * 新建会话并切过去。
   *
   * @return 新会话摘要
   */
  public ConversationSummary newConversation() throws IOException {
    return newConversation(null);
  }

  /**
   * 在指定项目目录下新建会话并切过去。
   *
   * <p>{@code cwd} 决定这个会话属于哪个项目（见 {@link #resolveRunWorkspace}）：传 null
   * 表示用当前视图工作区。多项目并行时，用户可以在「新建会话」时直接指定目标项目，
   * 之后这个会话的工具调用就固定在那个项目里，与视图当前显示哪个项目无关。
   *
   * @param cwd 会话绑定的项目绝对路径；null 时用当前工作区
   * @return 新会话摘要
   */
  public ConversationSummary newConversation(String cwd) throws IOException {
    String effectiveCwd = cwd;
    if (effectiveCwd == null) {
      effectiveCwd = workspace == null ? "" : workspace.getAbsolutePath();
    }
    ConversationSummary summary =
        conversationStore.create(
            null,
            effectiveCwd,
            "",
            settings.getPermissionMode());
    activeConversationId = summary.getId();
    persistActiveConversation();
    return summary;
  }

  /**
   * 从指定会话的某个条目分叉：复制前缀（含该条）为新会话并切到它。
   *
   * <p>典型用法是「从第 N 条用户消息重新来」：原会话保持不动，分叉出的会话带着
   * 当时的完整上下文（含外置截图），可独立继续。配合 DiffStore 的回滚可实现
   * 代码与对话的双回滚（diff 部分由 UI 层负责）。
   *
   * @param upToOrdinal 分叉点条目序号（含该条，见 ConversationLog.EntryLocation#getOrdinal）
   * @return 新会话摘要（已置为活动会话）
   */
  public ConversationSummary forkConversation(String conversationId, int upToOrdinal)
      throws IOException {
    ConversationSummary summary = conversationStore.fork(conversationId, upToOrdinal);
    activeConversationId = summary.getId();
    persistActiveConversation();
    return summary;
  }

  /**
   * 分叉点之后的改动文件（限工作区内、未回滚的），供确认弹窗展示影响范围。
   *
   * <p>DiffStore 没有会话维度，只能按「时间 + 工作区路径」近似圈定——
   * 与 {@link #revertDiffsAfter} 同一过滤口径，保证弹窗里的数量就是实际会回滚的数量。
   */
  public java.util.List<String> diffPathsAfter(long timestamp, String workspacePath) {
    java.util.List<String> paths = new ArrayList<>();
    if (diffStore == null || workspacePath == null || workspacePath.isEmpty()) {
      return paths;
    }
    for (com.tom.rv2ide.ai.tool.DiffRecord record : diffStore.getAll()) {
      if (record.getTimestamp() > timestamp
          && !record.isReverted()
          && record.getFilePath() != null
          && record.getFilePath().startsWith(workspacePath)) {
        paths.add(record.getFilePath());
      }
    }
    return paths;
  }

  /**
   * 回滚指定时间之后、工作区内的全部改动（按时间倒序，后写先滚）。
   *
   * <p>配合 {@link #forkConversation} 做「代码 + 对话」双回滚。DiffStore 没有会话维度，
   * 只能按「时间 + 工作区路径」近似圈定——调用方必须先用 {@link #diffPathsAfter}
   * 把影响范围（文件数）明示给用户。
   *
   * @return 成功回滚的条数
   */
  public int revertDiffsAfter(long timestamp, String workspacePath) {
    if (diffStore == null || workspacePath == null || workspacePath.isEmpty()) {
      return 0;
    }
    java.util.List<com.tom.rv2ide.ai.tool.DiffRecord> candidates = new ArrayList<>();
    for (com.tom.rv2ide.ai.tool.DiffRecord record : diffStore.getAll()) {
      if (record.getTimestamp() > timestamp
          && !record.isReverted()
          && record.getFilePath() != null
          && record.getFilePath().startsWith(workspacePath)) {
        candidates.add(record);
      }
    }
    // getAll() 的顺序就是记录插入序（时间正序）：整体反转即得「时间倒序 +
    // 同毫秒后写先滚」。不能用 timestamp 排序——同毫秒时稳定排序会保持正序，
    // A→B→C 的回滚会停在 B 而不是 A。
    java.util.Collections.reverse(candidates);
    com.tom.rv2ide.ai.tool.DiffReverter reverter = new com.tom.rv2ide.ai.tool.DiffReverter(diffStore);
    ToolContext context = ToolContext.builder().homePath(workspacePath).build();
    int reverted = 0;
    for (com.tom.rv2ide.ai.tool.DiffRecord record : candidates) {
      if (reverter.revert(record.getId(), context).isSuccess()) {
        reverted++;
      }
    }
    return reverted;
  }

  /**
   * 该会话是否处于「中断运行」状态：最后一条是用户消息或工具结果，
   * 说明模型还没来得及（完整）回应时运行就结束了（App 被杀、崩溃、强制停止）。
   *
   * <p>判定用「下一条该谁说话」而不是运行标志：append-only 日志里没有 run 收尾
   * 条目，进程死后也没有内存标志可查——但「用户已输入/工具已回灌而助手未回应」
   * 在日志里是明确可辨的。助手条目结尾视为正常（无法区分完整与否，保守不误报）。
   *
   * <p>正在运行的会话恒 false（运行中不是中断）。
   */
  public boolean isInterrupted(String conversationId) throws IOException {
    if (conversationId == null || conversationId.isEmpty() || isRunning(conversationId)) {
      return false;
    }
    java.util.List<ConversationLog.EntryLocation> entries = conversationStore.read(conversationId);
    if (entries.isEmpty()) {
      return false;
    }
    ConversationEntry last = entries.get(entries.size() - 1).getEntry();
    if (last instanceof AssistantMessageEntry) {
      // 末条助手消息**带工具调用**（其后没有 tool_result）：模型产出了调用但
      // 工具没跑完——同样是中断（中断在工具执行前/中），不是正常收尾。
      return !((AssistantMessageEntry) last).getToolCalls().isEmpty();
    }
    return last instanceof UserMessageEntry || last instanceof ToolResultEntry;
  }

  /**
   * 列出可作为会话 cwd 的候选项目目录。
   *
   * <p>来源与主屏「最近项目」一致（{@link com.tom.rv2ide.templates.preferences.WizardPreferences}），
   * 过滤掉已不存在的目录。用于「新建会话时选择已有项目」。
   */
  public List<File> listSelectableProjects() {
    List<File> result = new ArrayList<>();
    java.util.Set<String> seen = new java.util.HashSet<>();
    // 当前工作区排第一：多数情况下用户就是在当前项目里开新会话。
    if (workspace != null && workspace.isDirectory()) {
      result.add(workspace);
      seen.add(workspace.getAbsolutePath());
    }
    for (String path :
        com.tom.rv2ide.templates.preferences.WizardPreferences.INSTANCE.getRecentProjects(
            appContext)) {
      if (path == null || path.isEmpty() || !seen.add(path)) {
        continue;
      }
      File dir = new File(path);
      if (dir.isDirectory()) {
        result.add(dir);
      }
    }
    return result;
  }

  /** 重命名会话。实现为追加标题条目，历史不变。 */
  public void renameConversation(String conversationId, String title) throws IOException {
    conversationStore.rename(conversationId, title);
  }

  /** 删除会话；若删的是当前会话则清空当前指向。 */
  public void deleteConversation(String conversationId) throws IOException {
    String cwd = cwdOf(conversationId);
    conversationStore.delete(conversationId);
    // 待办随会话一起删：它的存储是按会话分的（见 todoStoreFor），
    // 留着会在内存 Map 与磁盘上各积一份永远不会被读到的数据。
    discardTodos(conversationId);
    if (conversationId != null && conversationId.equals(activeConversationId)) {
      activeConversationId = null;
      // 同步清掉持久化记录。不清的话下次启动会恢复到一个已删除的 id，
      // 虽然 restoreLastConversationForWorkspace 有 exists 校验兜底，
      // 但让存储里留着悬空引用没有意义。
      if (cwd != null && !cwd.isEmpty()) {
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
            .edit()
            .remove(lastConversationKey(new File(cwd)))
            .apply();
      }
    }
  }

  /**
   * 上下文用量回调。
   *
   * <p>由 UI 注入（悬浮助手的上下文圆环）。不放进 `run()` 的参数表：它跨越多次运行
   * 持续存在，属于「这个 orchestrator 的观察者」而不是「这一次运行的输入」——
   * 放进参数表会让每个调用点都要重复传一遍同一个对象。
   *
   * <p>回调在 agent 循环线程上触发，实现方需自行切主线程。
   */
  private volatile RunContextManager.UsageListener contextUsageListener;

  public void setContextUsageListener(RunContextManager.UsageListener listener) {
    this.contextUsageListener = listener;
  }

  /**
   * 当前会话的上下文窗口大小；未配置时为 0。
   *
   * <p>用于 UI 在没有运行过（因此还没有用量回调）时先判断「圆环该不该显示」。
   */
  public int contextSizeForActiveConfig() {
    ModelConfig config = resolveCurrentModelConfig();
    return config == null ? 0 : ConversationCompaction.contextSizeOf(config);
  }

  /**
   * 设置工作区根目录。工具只能在此目录内操作。
   *
   * <p><b>切换工作区时恢复该工作区上次打开的会话</b>：用户进入项目后期待接着上次继续，
   * 而不是每次面对一个空会话、还要去历史列表里翻。持久化的键含工作区绝对路径——
   * 用全局单一「上次会话」会让两个项目互相覆盖，用户切回 A 项目却看到 B 的对话。
   */
  public void setWorkspace(File workspace) {
    this.workspace = workspace;
    activeConversationId = null;
    restoreLastConversationForWorkspace();
  }

  /**
   * 取回本工作区上次打开的会话 id。
   *
   * <p>只存 id 不存内容——会话内容本来就在 {@link ConversationStore} 里，
   * 重复存储会产生两份真相。
   *
   * <p><b>两道校验都必须做</b>：
   *
   * <ol>
   *   <li>会话**仍然存在**——用户可能已在历史列表里删了它，指向已删除的 id 会让后续写入失败。
   *   <li>会话的 cwd **就是本工作区**——不能只信这个键。用户可以从全局会话列表里
   *       打开别的项目的会话（UI 会先提示，但允许继续），那时 {@link #openConversation}
   *       会把本工作区的键指向那个会话的 id。此后重开应用，本工作区就会续接另一个
   *       项目的历史：模型看到的上下文属于别的项目，而工具作用于本项目。
   * </ol>
   *
   * <p>cwd 校验失败时**清掉这个键**再走兜底，而不是留着——留着一个指向别的项目的
   * 记录，下次启动还要再判一次，且用户永远看不到问题所在。
   */
  private void restoreLastConversationForWorkspace() {
    if (workspace == null) {
      return;
    }
    // 只列一次：下面两道校验（存在性 + 归属）与兜底挑选都基于同一份快照，
    // 否则最多要读三遍全部会话文件。
    List<ConversationSummary> all = listConversationsQuietly();
    String want = workspace.getAbsolutePath();

    android.content.SharedPreferences prefs =
        androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext);
    String key = lastConversationKey(workspace);
    String saved = prefs.getString(key, null);
    if (saved != null && !saved.isEmpty()) {
      for (ConversationSummary summary : all) {
        if (summary.getId().equals(saved)) {
          if (want.equals(summary.getCwd())) {
            activeConversationId = saved;
            return;
          }
          // 存在，但属于别的项目——见上面 KDoc 里的第 2 条。
          break;
        }
      }
      // 走到这里说明记录不可用（会话已删、文件损坏、或指向别的项目）。
      // 清掉它：留着一个坏记录，下次启动还要再判一次，用户也永远看不到问题所在。
      prefs.edit().remove(key).apply();
    }
    // 兜底：没有记录（首次升级到本版本的用户）、记录已失效、或记录指向别的项目时，
    // 取本工作区最近修改的会话。否则老用户升级后会看到空会话、还得去历史列表里翻
    // ——而会话其实一条都没丢。
    restoreMostRecentConversation(all);
  }

  /** {@link #listConversations()} 的不抛异常版本：读不出来时按「没有会话」处理。 */
  private List<ConversationSummary> listConversationsQuietly() {
    try {
      return conversationStore.list();
    } catch (IOException | RuntimeException e) {
      return new ArrayList<>();
    }
  }

  /**
   * 兜底恢复：从给定快照里取本工作区最近修改的、非空的会话。
   *
   * <p>只在本工作区**从未显式记录过**可用会话时走这条路（升级到本版本的老用户，
   * 或记录指向了别的项目）。
   *
   * <p>cwd 直接取自摘要（{@link ConversationSummary#getCwd()}）——早先摘要不含它，
   * 这里得对每个会话调一次 {@code conversationStore.read()} 反查，是 O(n) 次文件读；
   * cwd 本就在 fold 摘要时经手的 meta 条目里，顺手带出来即可。
   */
  private void restoreMostRecentConversation(List<ConversationSummary> all) {
    String want = workspace.getAbsolutePath();
    ConversationSummary best = null;
    for (ConversationSummary summary : all) {
      if (summary.getMessageCount() <= 0) {
        continue;
      }
      // 必须按 cwd 过滤。不过滤的话：项目 A 从未用过 agent 时，打开 A 会恢复到
      // 项目 B 的会话，紧接着 persistActiveConversation() 把 A 的键指向 B 的 id——
      // 此后在 A 里的对话会追加进 B 的会话文件，模型拿到的历史属于另一个项目。
      if (!want.equals(summary.getCwd())) {
        continue;
      }
      if (best == null || summary.getModifiedAt() > best.getModifiedAt()) {
        best = summary;
      }
    }
    if (best == null) {
      return;
    }
    activeConversationId = best.getId();
    // 立刻落盘，之后就走精确路径。
    persistActiveConversation();
  }

  /** 按会话自身绑定保存位置，主页未绑定会话不能覆盖编辑器项目的恢复记录。 */
  private void persistActiveConversation() {
    String id = activeConversationId;
    String cwd = cwdOf(id);
    if (cwd == null || cwd.isEmpty()) return;
    androidx.preference.PreferenceManager.getDefaultSharedPreferences(appContext)
        .edit()
        .putString(lastConversationKey(new File(cwd)), id)
        .apply();
  }

  /**
   * 按工作区隔离的偏好键。
   *
   * <p>工作区路径直接进键名：SharedPreferences 的键允许任意字符串，
   * 路径里的 `/` 不影响查找。
   */
  private static String lastConversationKey(File workspace) {
    return "ai_agent_last_conversation:" + workspace.getAbsolutePath();
  }

  public File getWorkspace() {
    return workspace;
  }

  /**
   * 取某会话的待办存储，不存在则创建。
   *
   * <p>缓存实例：{@code refreshTodos} 在每次工具结束后都会调用，每次新建会重读磁盘
   * （FileTodoStateStore 构造时 load）——而它跑在主线程。
   */
  private TodoStateStore todoStoreFor(String conversationId) {
    String key = conversationId == null || conversationId.isEmpty() ? "" : conversationId;
    return todoStores.computeIfAbsent(
        key,
        k -> {
          File file = todoFileFor(appContext, k);
          migrateLegacyTodosIfNeeded(k, file);
          return new com.tom.rv2ide.ai.tool.FileTodoStateStore(file);
        });
  }

  /**
   * 把旧版全局待办（{@code ai/todos.json}）迁移到**当前会话**的待办文件。
   *
   * <p><b>为什么需要迁移</b>：待办在早先版本里是单一全局文件。改成按会话隔离后，
   * 老用户升级时那份文件不会被任何会话读到——界面与提示词里同时消失，看起来像
   * 「待办丢了」。它承载的是「上次做到第几步」，丢了用户要重新梳理进度。
   *
   * <p><b>为什么只迁给第一个访问的会话</b>：旧数据没有会话归属，无法知道它属于谁。
   * 归给「升级后第一个打开的会话」是最接近事实的猜测（用户大概率会继续上次的会话）。
   * 迁移后把原文件改名为 {@code todos.json.migrated} 而不是删除：万一猜错，用户
   * 还能手工找回内容；也保证本方法只生效一次（不会每个新会话都继承同一份旧待办）。
   *
   * <p>只在目标文件**尚不存在**时迁移——已有自己待办的会话不该被旧数据覆盖。
   */
  private static void migrateLegacyTodosIfNeeded(String conversationId, File target) {
    if (conversationId.isEmpty() || target.isFile()) {
      return;
    }
    File legacy = defaultTodoFileForMigrationCheck(target);
    if (legacy == null || !legacy.isFile()) {
      return;
    }
    try {
      // 目标目录可能还不存在（首次为某会话建待办）。
      File parent = target.getParentFile();
      if (parent != null && !parent.isDirectory() && !parent.mkdirs()) {
        return;
      }
      java.nio.file.Files.copy(
          legacy.toPath(), target.toPath(), java.nio.file.StandardCopyOption.REPLACE_EXISTING);
      // 改名而非删除：见 KDoc 的取舍说明。
      File renamed = new File(legacy.getPath() + ".migrated");
      if (!legacy.renameTo(renamed)) {
        legacy.delete();
      }
    } catch (IOException | RuntimeException e) {
      // 迁移失败不该阻断待办功能——用户至多是看不到旧清单，而不是无法使用。
      ErrorLog.record("agent", "旧待办迁移失败", e, null);
    }
  }

  /**
   * 定位旧版全局待办文件。
   *
   * <p>从目标路径反推 {@code ai/} 目录而不是再传一次 context：本方法在
   * {@code computeIfAbsent} 的 lambda 里被调用，签名越窄越好。目标形如
   * {@code <filesDir>/ai/todos/<id>.json}，其祖父目录即 {@code ai/}。
   */
  private static File defaultTodoFileForMigrationCheck(File target) {
    File todosDir = target.getParentFile();
    File aiDir = todosDir == null ? null : todosDir.getParentFile();
    if (aiDir == null) {
      return null;
    }
    return new File(aiDir, "todos.json");
  }

  /**
   * 丢弃某会话的待办：清缓存条目并删除磁盘文件。
   *
   * <p>会话被删除时调用。不做的话 {@link #todoStores} 会随会话数无上限增长，
   * 磁盘上也会留下永远读不到的孤儿文件（{@code ai/todos/<id>.json}）。
   */
  private void discardTodos(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return;
    }
    todoStores.remove(conversationId);
    File file = todoFileFor(appContext, conversationId);
    if (file.isFile()) {
      file.delete();
    }
  }

  /**
   * 某会话的任务清单（供界面渲染任务卡片）。
   *
   * <p>按会话隔离：传 null 时读「无会话」的兜底存储（与旧行为一致）。
   *
   * <p>返回副本而不是内部列表：界面在别的线程读，直接给出内部引用会在
   * {@code todo_update} 写入时产生并发修改。
   */
  public List<com.tom.rv2ide.ai.tool.TodoItem> getTodos(String conversationId) {
    try {
      return todoStoreFor(conversationId).getItems();
    } catch (RuntimeException e) {
      return new ArrayList<>();
    }
  }

  public AgentToolSettings getSettings() {
    return settings;
  }

  /** 构建工具注册表：文件工具 + shell 执行 + 运行测试闭环四件套。 */
  public ToolRegistry buildRegistry() {
    return buildRegistry(true, null, null);
  }

  /**
   * 构建工具注册表，可选是否装配外部 MCP 工具。
   *
   * <p><b>为什么要有 {@code includeMcp=false} 这条路径</b>：UI 只为「工具卡片的分类色」
   * 调用本方法（{@code FloatingAssistantView.attach}），而装配 MCP 工具会发起网络请求。
   * 那条调用发生在主线程，且 MCP 客户端只有 {@code run()} 的 finally 会释放——
   * UI 调一次就泄漏一条长连接。UI 传 false，只装内置工具即可（MCP 工具的分类退化为默认色，
   * 无关紧要）。
   *
   * @param includeMcp 是否装配 MCP 工具
   * @param mcpClientsOut 非空时，本次新建的 MCP 客户端登记到这里，由调用方负责释放；
   *     为 null 时（UI 路径）不装配 MCP
   */
  public ToolRegistry buildRegistry(
      boolean includeMcp, java.util.List<com.tom.rv2ide.ai.tool.mcp.McpClient> mcpClientsOut) {
    return buildRegistry(includeMcp, mcpClientsOut, null);
  }

  /**
   * 构建工具注册表（完整参数版）。
   *
   * @param browserToolOut 非空时，本次新建的 {@link BrowserTool} 登记到这里，
   *     由调用方在运行结束时调 {@code close()} 释放 WebView。**必须登记而不是让工具
   *     持有全局单例**：WebView 有线程亲和性且持有 native 资源，每次运行建一个、
   *     运行结束销毁，避免跨会话泄漏。UI 路径（只查分类色）传 null，不装配浏览器。
   */
  public ToolRegistry buildRegistry(
      boolean includeMcp,
      java.util.List<com.tom.rv2ide.ai.tool.mcp.McpClient> mcpClientsOut,
      java.util.List<com.tom.rv2ide.artificial.agent.tool.BrowserTool> browserToolOut) {
    ToolRegistry registry = new ToolRegistry();

    // 文件操作
    registry.register(new FileReadTool());
    registry.register(new FileWriteTool());
    registry.register(new FileEditTool());
    registry.register(new FileDeleteTool());
    // 移动/复制：此前重命名只能 read → write → delete 三步，中途失败会留下半成品。
    // 两者分开注册是因为移动会删源（需确认）、复制不会（免打扰）。
    registry.register(new com.tom.rv2ide.ai.tool.FileMoveTool());
    registry.register(new com.tom.rv2ide.ai.tool.FileCopyTool());
    registry.register(new GlobTool());
    // 按内容搜索。设备自带的 BSD grep 2.5.1 不支持 | 交替、-r 行为也不可靠。
    // 进程内 java.util.regex 为基线；Termux 前缀装了 rg（tools-debs-v1 镜像）时
    // 走 ripgrep 加速（大仓库秒级→百毫秒级），rg 不在或失败自动回退进程内。
    registry.register(new com.tom.rv2ide.ai.tool.GrepTool(new TermuxRgBackend()));
    registry.register(new ListDirectoryTool());
    registry.register(new com.tom.rv2ide.artificial.agent.tool.ConversationReadTool(conversationStore));
    // 编译诊断：经 IDE 语言服务器做静态分析，改完一批文件后一次确认（秒级，
    // 比 gradle_build 快得多）。诊断端口在 executeRun 里注入（需 LSP 注册表）。
    registry.register(new com.tom.rv2ide.ai.tool.DiagnosticsTool());
    // IDE 自身日志（读被测应用日志用 logcat_read，两者目标进程不同）。
    registry.register(new com.tom.rv2ide.ai.tool.IdeLogTool());
    // 压缩/解压 zip：手机上解压 SDK/依赖包、打包产物、备份归档。
    registry.register(new com.tom.rv2ide.ai.tool.ArchiveTool());
    // 代码导航：跳定义/找引用，按符号语义匹配，胜过文本 grep。端口在 executeRun 注入。
    registry.register(new com.tom.rv2ide.ai.tool.LspNavigateTool());
    // 代码格式化（经语言服务器，就地写回）。
    registry.register(new com.tom.rv2ide.ai.tool.FormatCodeTool());
    // 项目结构查询：模块/变体/真实任务名（app 层工具，直接读 IWorkspace）。
    registry.register(new ProjectInfoTool());
    // SSH 连接状态与环境：让模型用 backend="ssh" 前拿到真实主机/路径，而不是靠猜。
    // 只读、不触发连接（同 project_info 的定位）。
    registry.register(new SshInfoTool());


    // Android SDK 组件：查询（只读）与安装分成两个工具，理由同 git / git_write——权限层按
    // 工具分级，装需要确认而查询不该被确认门挡住。后端是官方 sdkmanager（直连 Google 仓库），
    // 替代原来走 IDE 镜像的 idesetup --sdk（镜像 build-tools 最高只到 35.0.1，AGP 9 要 ≥36）。
    registry.register(new SdkListTool());
    registry.register(new SdkInstallTool());
    // 卸载单独成工具：不可逆，权限层要能只对「装」放行而对「卸」收紧（同 file_delete）。
    registry.register(new SdkUninstallTool());

    // ---- 编辑器会话（与用户编辑器状态交互，通用编码 agent 无法获得）----
    // 三个工具共享同一端口（EditorSessionPort）：读状态 / 打开定位 / 保存全部。
    // 端口在 executeRun 注入。
    registry.register(new com.tom.rv2ide.ai.tool.EditorStateTool());
    registry.register(new com.tom.rv2ide.ai.tool.FileOpenTool());
    registry.register(new com.tom.rv2ide.ai.tool.SaveAllTool());

    // ---- IDE 原生能力（类型系统感知 / 项目模型）----
    // 代码动作：类型系统感知的生成/重构（就地写回）。端口在 executeRun 注入。
    registry.register(new com.tom.rv2ide.ai.tool.CodeActionsTool());
    // 构建变体：列出/切换（切换触发完整重新同步）。端口在 executeRun 注入。
    registry.register(new com.tom.rv2ide.ai.tool.BuildVariantTool());
    // 签名管理：查看（只读）/ 生成与应用密钥库（写，需确认）。端口在 executeRun 注入。
    registry.register(new com.tom.rv2ide.ai.tool.SigningTool());
    registry.register(new com.tom.rv2ide.ai.tool.SigningManageTool());
    // 工作区符号搜索：按名找符号声明（走 IDE 内建能力，与 codegraph CLI 互补）。
    registry.register(new com.tom.rv2ide.ai.tool.WorkspaceSymbolTool());
    // 向用户提问（多选/单选）。阻塞式：调用方（FloatingAssistantView）切到主线程弹窗，
    // 用户作答后唤醒 agent 循环继续执行。
    registry.register(new com.tom.rv2ide.ai.tool.AskUserQuestionTool());
    registry.register(new com.tom.rv2ide.ai.tool.RequestProjectBindingTool());

    // shell 执行（后端由配置决定：Termux 或 Shizuku）。
    //
    // 后端注册表**只建一次并共享**给所有需要执行命令的工具（shell_execute 与 phone_*）。
    // 每次 new 一个的话，各工具会各自解析出可能不同的 active 后端，且 setActiveId 的
    // 效果只落在自己那份上——用户切后端后，一部分工具还走旧后端，行为不一致且难排查。
    ShellBackendRegistry shellBackends = buildShellBackends();
    registry.register(new ShellExecuteTool(shellBackends));
    // Python 脚本执行：多行数据处理用 code 参数零转义（python 3.14 由
    // 构建环境页「工具链」标签镜像直装；未装时工具返回安装引导）。
    registry.register(new com.tom.rv2ide.ai.tool.PythonTool(new TermuxPythonBackend()));
    // 单片机支持：ESP32 烧录（ROM loader 协议纯 Java 实现）+ 串口监视。
    // 传输层 usb-serial-for-android（CH340/CP210x/FTDI 全支持）。
    com.tom.rv2ide.ai.tool.mcu.McuFlashTool.SerialPortFactory usbSerial =
        new UsbSerialPortFactory(appContext);
    registry.register(new com.tom.rv2ide.ai.tool.mcu.McuFlashTool(usbSerial));
    registry.register(new com.tom.rv2ide.ai.tool.mcu.McuSerialTool(usbSerial));
    // 备份板上固件：烧录不可逆，出厂固件烧掉就没——先备份再烧是一次调用。
    registry.register(new com.tom.rv2ide.ai.tool.mcu.McuBackupTool(
        usbSerial, new McuStubAssets(appContext)));
    // STM32 族（AN3155 UART bootloader）：与 ESP 协议互不兼容，独立工具防呆。
    registry.register(new com.tom.rv2ide.ai.tool.mcu.McuStm32Tool(usbSerial));
    // 后台任务取回 / 停止（与 shell_execute 的 run_in_background 配对）。
    // 端口在 executeRun 里注入（需要 app 层实现 + 完成回调）。
    registry.register(new com.tom.rv2ide.ai.tool.TaskOutputTool());
    registry.register(new com.tom.rv2ide.ai.tool.TaskStopTool());
    // 终端会话读取：查看用户在终端里手动跑的命令及其输出（shell_execute 看不见）。端口在 executeRun 注入。
    registry.register(new com.tom.rv2ide.ai.tool.TerminalReadTool());

    // 逆向工程工具链：jadx 反编译 / apktool 解包 / aapt 包信息 / radare2 反汇编 / frida 动态插桩。
    // 复用同一个 shell 后端；各工具内部探测可执行文件绝对路径，未安装时给出安装提示。
    // apk_info 改用 Android 原生 PackageManager 解析（aapt 是桌面工具，设备上跑不了）。
    com.tom.rv2ide.ai.tool.ApkInfoTool.setProvider(
        new com.tom.rv2ide.artificial.agent.tool.ApkPackageInfoProvider(appContext));
    // jadx / apktool 的 jar 不随 APK 打包，首次使用时自动下载（与内置 r2 同一套组件分发）。
    registry.register(
        new com.tom.rv2ide.ai.tool.ApkDecompileTool(
            shellBackends, BundledJarTools.jadx(appContext)));
    registry.register(
        new com.tom.rv2ide.ai.tool.ApkResourcesTool(
            shellBackends, BundledJarTools.apktool(appContext)));
    registry.register(new com.tom.rv2ide.ai.tool.ApkInfoTool(shellBackends));
    // 原生库分析：优先用 radare2 + r2ghidra——它不随 APK 打包，首次使用时才下载
    // （没有对应组件包的设备上返回 null）。工具内部在它不可用时回退外部 r2，
    // 再不行退到纯 Java 的 ELF 元数据。
    registry.register(new com.tom.rv2ide.ai.tool.BinaryDisasmTool(
        shellBackends, BundledRadare2.create(appContext)));
    registry.register(new com.tom.rv2ide.ai.tool.FridaHookTool(shellBackends));
    // MT 管理器式不解压浏览（纯 Java ZipFile，无需 backend）+ 重签名 + so 符号表 + JS 美化。
    registry.register(new com.tom.rv2ide.ai.tool.ApkBrowseTool());
    registry.register(new com.tom.rv2ide.ai.tool.ApkResignTool(shellBackends));
    registry.register(new com.tom.rv2ide.ai.tool.NativeSymbolsTool());
    registry.register(new com.tom.rv2ide.ai.tool.FileTypeTool());
    registry.register(new com.tom.rv2ide.ai.tool.BinaryStringsTool());
    registry.register(new com.tom.rv2ide.ai.tool.JsBeautifyTool(shellBackends));
    // 构建（apktool b 回编译 + 重签）与 MT 式不解压编辑（ZipFile 重写 + 重签）。
    registry.register(
        new com.tom.rv2ide.ai.tool.ApkBuildTool(
            shellBackends, BundledJarTools.apktool(appContext)));
    registry.register(new com.tom.rv2ide.ai.tool.ApkEditTool(shellBackends));
    // 纯 Java 的 APK 内省：包内搜索 / DEX 随机访问 / 离线签名证书 / resources.arsc 读取。
    registry.register(new com.tom.rv2ide.ai.tool.ApkSearchTool());
    registry.register(new com.tom.rv2ide.ai.tool.ApkDexTool());
    registry.register(new com.tom.rv2ide.ai.tool.ApkSignatureTool());
    registry.register(new com.tom.rv2ide.ai.tool.ApkArscTool());
    registry.register(new com.tom.rv2ide.ai.tool.ApkArscEditTool(shellBackends));
    registry.register(new com.tom.rv2ide.ai.tool.ApkNativeTool());

    // CodeGraph 代码知识图谱（复用同一个 shell 后端执行 acs-codegraph）。
    // 注册后助手才能主动按符号查源码/调用关系/影响面，而不是靠 shell_execute 手敲
    // —— 后者它并不知道有这个工具，会回答「找不到 codegraph 工具」。
    // 注入就绪探测：纯 Java 的 ai-tool 模块不知道安装路径（在 termux 模块且按包名替换），
    // 由这里告诉它，以便 promptSupplement 只在真装了 codegraph 时才要求「优先使用」。
    CodeGraphTool.setAvailabilityProbe(
        new CodeGraphTool.AvailabilityProbe() {
          @Override
          public boolean isReady() {
            // 自愈：旧版安装（wrapper 未加载 realpath 补丁）在外部存储上索引恒为 0 文件。
            //
            // 判据是「wrapper 是否已引用补丁」而不是「某个固定文件名是否存在」：
            // 补丁文件名不是契约——AI 在现场诊断时生成过 `.cg-realpath-fix.cjs`，
            // 而代码生成的是 `.codegraph-realpath-fix.cjs`。按固定名判定会把已经
            // 修好的设备误判成旧版、重写 wrapper，白做一次 I/O。
            //
            // 只读一次 wrapper（几百字节）；已引用时零副作用。
            if (CodeGraphInstaller.INSTANCE.entryScript().isFile()
                && !CodeGraphInstaller.INSTANCE.wrapperReferencesRealpathFix()) {
              try {
                CodeGraphInstaller.INSTANCE.writeRealpathFix();
                CodeGraphInstaller.INSTANCE.writeWrapper();
              } catch (RuntimeException e) {
                // 写入失败不阻断：交给 isInstalled() 判定。真不可用时用户会看到
                // 「未安装」并可从设置里重装。
              }
            }
            return CodeGraphInstaller.INSTANCE.isInstalled();
          }

          @Override
          public String wrapperPath() {
            // 绝对路径：shell 后端不设 PATH，裸名会 command not found。
            return CodeGraphInstaller.INSTANCE.wrapperFile().getAbsolutePath();
          }
        });
    registry.register(new CodeGraphTool(shellBackends));

    // 项目 git 仓库：只读查询（status/diff/log/branches/remotes）与写操作
    // （stage/commit/branch/remote/push...）分成两个工具——权限层按**工具**分级，
    // 混在一起会让查询也背上确认门。写操作的身份/凭据从 PreferencesManager 取
    // （懒初始化：构造 EncryptedSharedPreferences 有 keystore I/O，而 buildRegistry
    // 会在 UI 线程被调用，不该在那里做盘上操作），经 GitIdentityProvider 注入，
    // 使工具本身保持可 JVM 单测。
    registry.register(new GitTool());
    registry.register(
        new GitWriteTool(
            new GitWriteTool.GitIdentityProvider() {
              @Override
              public String authorName() {
                return gitPrefs().getGitUserName();
              }

              @Override
              public String authorEmail() {
                return gitPrefs().getGitUserEmail();
              }

              @Override
              public String username() {
                return gitPrefs().getUsername();
              }

              @Override
              public String password() {
                return gitPrefs().getPassword();
              }
            }));

    // 布局预览：改完 XML 界面后渲染成图片自查（复用设计器的 inflate + 预览渲染）。
    registry.register(new LayoutPreviewTool(appContext));

    // 运行测试闭环：构建 → 安装 → 启动 → 读日志
    registry.register(new GradleBuildTool(this::lookupBuildService));
    registry.register(new InstallApkTool(appContext));
    // 构建环境工具链安装：与「构建环境 → 工具链」同一安装器（Gitee 镜像 + sha256）。
    // gradle_build 预检报缺 hermesc / Flutter SDK 时，模型可以就地补全再重试构建，
    // 不必让用户自己去设置页。
    registry.register(new com.tom.rv2ide.artificial.agent.tool.InstallBuildToolTool());
    // 测试覆盖率：改完代码后自查「哪里没被测到」（跑 kover + 解析报告，与 gradle_build 同档）。
    registry.register(new TestCoverageTool(this::lookupBuildService));
    // 单元测试结果：覆盖率回答「测到多少」，这个回答「挂了哪几个、为什么挂」。
    // gradle_build 只回 BUILD FAILED，模型还得自己翻 build/test-results/ 的 XML。
    registry.register(new RunTestsTool(this::lookupBuildService));

    // 云编译：GitHub Actions 触发（需确认）与状态查询（只读）分成两个工具，
    // 权限分级才能各归其位（同 git / git_write 的拆分理由）。
    // token 经 TokenProvider 注入而非直接传 CloudBuildTokenStore：store 构造会建
    // EncryptedSharedPreferences（keystore I/O），而 buildRegistry 在 UI 线程被调用
    // ——与 gitPrefs() 同样的懒加载顾虑，真正的读取发生在工具执行的 IO 线程上。
    com.tom.rv2ide.artificial.agent.tool.GitHubActionsBuildTool.TokenProvider cloudToken =
        () -> cloudBuildTokenStore().getToken();
    // 失败日志 zip 的临时目录用 app 的 cacheDir（系统可清理、不进用户项目）。
    registry.register(new com.tom.rv2ide.artificial.agent.tool.GitHubActionsBuildTool(
        cloudToken, appContext.getCacheDir()));
    registry.register(
        new com.tom.rv2ide.artificial.agent.tool.GitHubActionsStatusTool(cloudToken));
    // Issue / PR：读与写各拆成两个工具，理由同 git / git_write——权限层按工具分级，
    // 混在一起会让「看一眼有哪些 issue」也弹确认框。四个工具共用同一个 token 提供者
    // （懒读，真正的 keystore I/O 发生在工具执行的 IO 线程）。
    registry.register(
        new com.tom.rv2ide.artificial.agent.tool.GitHubIssueTool(cloudToken));
    registry.register(
        new com.tom.rv2ide.artificial.agent.tool.GitHubIssueWriteTool(cloudToken));
    registry.register(
        new com.tom.rv2ide.artificial.agent.tool.GitHubPrTool(cloudToken));
    registry.register(
        new com.tom.rv2ide.artificial.agent.tool.GitHubPrWriteTool(cloudToken));
    // 同 LogcatReadTool：必须传共享的 shellBackends。只传 context 会让它自建一个
    // registry（见 LaunchAppTool(Context) 构造），而自建的不知道用户选的后端——
    // 用户配好 Shizuku 时，启动应用仍会退化成「需要用户点确认」的 Intent 路径。
    registry.register(new LaunchAppTool(appContext, shellBackends));
    // 必须传共享的 shellBackends：只传 context 会让工具自建一个 registry
    // （见 LogcatReadTool(Context) 构造），而自建的那个不知道用户选的后端——
    // 实测：用户已配好 Shizuku 且 shell_execute 能跑 logcat，但 logcat_read 因
    // 自建 registry 解析到 Termux（无 adb 权限）而恒失败，模型据此误判「设备缺权限」。
    registry.register(new LogcatReadTool(appContext, shellBackends));
    // LogWire 通道（被构建应用主动上报，无 shell 权限也能读）：
    // logwire_read 读缓冲、logwire_status 查状态（只读，免确认）、
    // logwire_set_enabled 开关 Logsender（写，需确认——它改变后续构建产物）。
    registry.register(new LogWireReadTool(appContext));
    registry.register(new LogWireStatusTool(appContext, shellBackends));
    registry.register(new LogWireSetEnabledTool());

    // ---- 无障碍通道（免 Shizuku/adb，需用户在系统设置开启服务）----
    // 与下面的 shell 系 phone_* 工具互补：那些需要 Shizuku，这两个不需要。
    // 拆成读/写两个工具的理由同 git/git_write：权限层按工具分级，
    // 混在一起会让每次读屏都弹确认框。
    registry.register(new PhoneA11yTool());
    registry.register(new PhoneA11yWriteTool());

    // ---- 真机测试工具集（经 Shizuku 走 adb 级权限，不需要无障碍服务）----
    // 全部复用上面那一份 shell 后端注册表，与 shell_execute 看到同一个 active 后端。

    // 观察类（只读，不改变设备）：截屏 / 节点树 / 前台 Activity / 内存与渲染
    registry.register(new PhoneScreenshotTool(appContext, shellBackends));
    registry.register(new PhoneViewHierarchyTool(appContext, shellBackends));
    registry.register(new PhoneCurrentActivityTool(shellBackends));
    registry.register(new PhoneMemInfoTool(appContext, shellBackends));
    // OCR：把屏幕上的文字读成文本 + 包围盒（Canvas/游戏/WebView 等取不到文本节点的场景）。
    // 工具本身在 app 层（需要 Bitmap 裁剪/缩放），OCR 引擎经 ToolContext 的 OcrPort 注入。
    registry.register(new PhoneOcrTool());

    // 交互类（SYSTEM；needsConfirmation=true，与 shell_execute 同级）。
    // 这些工具能驱动任意应用（点开终端、输入命令、回车执行），若免确认就是绕过
    // shell_execute 确认门的一条通道，因此必须逐次确认；需要无打扰跑闭环请切 AUTO 模式。
    registry.register(new PhoneClickTool(shellBackends));
    registry.register(new PhoneClickViewTool(appContext, shellBackends));
    registry.register(new PhoneSwipeTool(shellBackends));
    registry.register(new PhoneLongPressTool(shellBackends));
    registry.register(new PhoneInputTextTool(shellBackends));
    registry.register(new PhoneGlobalActionTool(shellBackends));
    registry.register(new PhoneWaitForTool(appContext, shellBackends));
    // 清数据：不可逆，且作用于任意包名，因此额外按包名限定授权粒度（见 ToolPermissionRule）。
    registry.register(new PhoneClearDataTool(shellBackends));

    // uiautomator2 代理（Unicode 输入 / 等待消失 / 多点触控 / 滚动到元素）。
    // 端口在 executeRun 注入（.u2Proxy(...)）；server 生命周期由 U2ServerManager 跨调用管理。
    registry.register(new com.tom.rv2ide.ai.tool.PhoneUiautomatorTool());

    // 影子屏（vscreen，移植自 Aharou）：把 App 开到无头虚拟屏上操作，用户主屏零打扰。
    // 与上面 phone_* 工具的分工：那些操作**用户当前屏幕**（跑自动化时用户没法用手机），
    // 本工具操作离屏虚拟屏——第三方 App 自动化测试优先用它。需要 Shizuku。
    registry.register(new VdTool(appContext, shellBackends));

    // 动作级截图回归 / 基线 / 多步场景：内部会调用其它工具来驱动界面。
    //
    // 它们**不接收注册表**。早先的写法是构造时传入 registry、execute 时直接
    // registry.get(name).execute(...)，这绕过了 ToolExecutor 的权限判定与确认门：
    // 一个场景里若嵌了 shell_execute / file_delete / phone_clear_data，
    // 那些工具自身的 needsConfirmation() 不会被复查，用户只在确认框里看到一大坨 steps JSON。
    // 现在改为装配方在执行器构建后注入 ToolInvoker（见 wireToolInvokers）。
    registry.register(new PhoneBaselineTool(appContext));
    registry.register(new PhoneActionCaptureTool(appContext));
    registry.register(new PhoneScreenshotCompareTool(appContext));
    registry.register(new PhoneTestScenarioTool(appContext));

    // 任务计划：把模型的计划外化成可见状态，使长任务不丢进度。
    // 存储按会话隔离（见 todoStoreFor）——这里传解析器，执行时从 ToolContext
    // 取本次运行的会话 id，再取对应的存储。
    registry.register(new TodoUpdateTool(this::todoStoreFor));

    // 长期记忆：跨会话保留的项目约定与用户偏好。
    registry.register(new com.tom.rv2ide.ai.tool.memory.MemoryUpdateTool(memoryStore));

    // skill：按需加载的说明文档。提示词里只放名字与一句话说明（渐进披露）。
    registry.register(new com.tom.rv2ide.ai.tool.skill.SkillTool(skillRegistry));
    // skill 的写入端：让模型能自己沉淀踩过的坑，形成能力自增长。
    // 与上面那个是一对——只有读没有写，踩过的坑就无处可记，下次重踩。
    registry.register(new com.tom.rv2ide.ai.tool.skill.SkillWriteTool(skillRegistry));

    // 网络：先搜索定位页面，再抓取正文。
    AppHttpPort http = new AppHttpPort();
    registry.register(new WebFetchTool(http));
    // 搜索端点可配置：默认 Bing；国内网络可填自建/镜像等兼容 RSS 的端点（设置页）。
    registry.register(
        new WebSearchTool(new RssSearchProvider(http, webSearchEndpoint(), webSearchApiKey())));
    // 通用 HTTP：带自定义方法/头/体，并返回状态码与非 2xx 的错误体（web_fetch 只做 GET 且
    // 非 2xx 当失败）。支持 POST/PUT/DELETE 等可变方法，故为 SYSTEM 且需确认。
    registry.register(new HttpRequestTool(http));
    // 文生图：端点经 ToolContext 注入（能力页配置），未配置时工具明确报错引导用户去配置。
    // 第二个口子用于下载 URL 形式的结果图——部分网关（实测 loomy2api）无视
    // response_format=b64_json，只回外链，必须下载才能拿到字节。
    registry.register(new ImageGenerationTool(http, http));
    // 文生视频：异步任务 + 轮询（cc-haha media-gen 协议）。同上经 ToolContext 注入。
    registry.register(new VideoGenerationTool(http));
    // 图像处理（游戏素材）：色键/亮度键抠图、裁剪、缩放、主色提取。
    // 像素算法在 core/ai-tool 的 ImageOps（纯函数）；编解码经 ImageProcessingPort 注入。
    registry.register(new com.tom.rv2ide.ai.tool.ImageTool(AndroidImageProcessor.INSTANCE));

    // 内存分析：一次性拉取进程内存画像 + 助手各子系统规模（消息数/缓存/队列），
    // 供卡顿与 OOM 排查（用户实测的 Markdown 表格 OOM 之后加的诊断口）。
    registry.register(
        new com.tom.rv2ide.artificial.agent.tool.MemoryAnalysisTool(appContext));

    // 内置浏览器：系统 WebView 加载网页 → 取渲染后正文 / 跑 JS / 截图。
    // 与 web_fetch 的分工：web_fetch 只拿 HTTP 响应的 HTML 源文本（无 JS 渲染），
    // 本工具面向 SPA 与需要视觉确认的场景（先 navigate，再 get_text 或 screenshot）。
    //
    // 只在真实运行路径（browserToolOut != null）装配：UI 的分类色查询路径传 null，
    // 不该在 UI 线程创建 WebView。每次运行新建、运行结束由 executeRun 的 finally
    // 调 close() 释放——WebView 持有 native 资源，跨会话复用会造成泄漏。
    if (browserToolOut != null) {
      com.tom.rv2ide.artificial.agent.tool.BrowserTool browserTool =
          new com.tom.rv2ide.artificial.agent.tool.BrowserTool(appContext);
      registry.register(browserTool);
      browserToolOut.add(browserTool);
    }

    // 外部 MCP server 提供的工具。只有 run() 路径（mcpClientsOut != null）才装配：
    // UI 的分类色查询不该触发网络请求，也不该创建无人释放的连接。
    if (includeMcp && mcpClientsOut != null) {
      registerMcpTools(registry, http, mcpClientsOut);
    }

    // 按需加载工具的发现入口（tool_search）。必须在 MCP 注册**之后**——
    // 它检索的是注册表里的 deferred 目录，早注册会拿到不完整的目录。
    //
    // 注册条件收紧到「本次真的装配了 MCP」：MCP 是唯一的 deferred 来源，
    // 没接 MCP 时目录恒为空，工具没有存在意义。不能只看 includeMcp——
    // UI 路径（buildRegistry() 查分类色）传 includeMcp=true 但 mcpClientsOut=null，
    // 只看 includeMcp 会让 UI 的工具列表里出现一个永远查不到东西的 tool_search。
    if (includeMcp && mcpClientsOut != null) {
      registry.register(new com.tom.rv2ide.ai.tool.ToolSearchTool(registry));
    }

    return registry;
  }

  /**
   * 给编排类工具注入子调用入口，使它们的子调用经过 {@link ToolExecutor} 的权限判定。
   *
   * <p>只对实现了 {@link ToolInvokerAware} 的工具注入。未注入时工具会明确报错，
   * 而不是退回直接 {@code BaseTool.execute}——那样会静默绕过权限门。
   */
  private static void wireToolInvokers(ToolRegistry registry, ToolExecutor executor) {
    ToolInvoker invoker = new ExecutorToolInvoker(executor);
    for (BaseTool tool : registry.getAll()) {
      if (tool instanceof ToolInvokerAware) {
        ((ToolInvokerAware) tool).setToolInvoker(invoker);
      }
    }
  }

  /**
   * 把已配置的 MCP server 的工具注册进来。
   *
   * <p><b>失败一律跳过</b>：MCP 是可选扩展，某个 server 连不上不该让整个 AI 功能不可用。
   * 拉取失败时记一条错误日志（供排查），但不阻断本次运行。
   *
   * <p><b>每次运行重新拉取</b>：工具列表可能随 server 升级而变化，缓存会让用户改了
   * server 后看不到新工具。代价是每次运行多一次网络往返——但只在配置了 server 时才发生，
   * 且 {@link McpToolInfo} 的拉取很轻。
   */
  private void registerMcpTools(
      ToolRegistry registry,
      AppHttpPort http,
      java.util.List<com.tom.rv2ide.ai.tool.mcp.McpClient> clientsOut) {
    java.util.List<McpServers.Server> servers;
    try {
      servers = new McpServers(appContext).enabled();
    } catch (RuntimeException e) {
      return;
    }
    if (servers.isEmpty()) {
      return;
    }

    // 客户端登记到调用方传入的列表（每次运行一份），由 run() 的 finally 释放。
    // 不能登记到 orchestrator 的共享字段：并发两个会话时，一个运行结束会把另一个
    // 仍在使用的连接一并关掉。UI 路径（clientsOut 恒为 run 传入的本地列表）不涉及。
    java.util.Set<String> usedNames = new java.util.HashSet<>();
    for (ToolInfo existing : registry.getAll()) {
      usedNames.add(existing.getName());
    }

    for (McpServers.Server server : servers) {
      try {
        com.tom.rv2ide.ai.tool.mcp.McpClient client =
            new com.tom.rv2ide.ai.tool.mcp.McpClient(
                http,
                server.url,
                java.util.Collections.<String, String>emptyMap(),
                com.tom.rv2ide.ai.tool.mcp.McpClient.Transport.fromId(server.type),
                // stdio：url 槽位存命令名，参数/环境/工作目录随配置下发。
                server.url,
                server.args,
                server.env,
                server.cwd);
        java.util.List<com.tom.rv2ide.ai.tool.mcp.McpToolInfo> tools;
        try {
          tools = client.listTools();
        } catch (Exception e) {
          // 拉列表失败时必须就地释放：SSE 传输此时可能已经建好长连接。
          client.close();
          throw e;
        }
        // 拉成功后才登记：失败的 client 已在上面关掉，登记它只会在收尾时再关一次。
        clientsOut.add(client);
        for (com.tom.rv2ide.ai.tool.mcp.McpToolInfo info : tools) {
          com.tom.rv2ide.ai.tool.mcp.McpToolAdapter adapter =
              new com.tom.rv2ide.ai.tool.mcp.McpToolAdapter(client, info, server.displayName());
          // 名字冲突时跳过而不是覆盖：覆盖会让内置工具静默消失，比缺少一个远程工具更糟。
          if (!usedNames.add(adapter.getName())) {
            continue;
          }
          registry.register(adapter);
        }
      } catch (Exception e) {
        ErrorLog.record("mcp", "拉取 MCP 工具列表失败: " + server.url, e, null);
      }
    }
  }

  /**
   * 释放本次运行建立的 MCP 连接。
   *
   * <p>幂等：重复调用只是对已关闭的客户端再关一次（{@code close} 本身可重入）。
   *
   * <p>只释放**本次运行**建立的连接（列表由 run 持有）。不能用 orchestrator 上的共享
   * 列表：并发两个会话时，一个运行结束会掐断另一个仍在使用的长连接。
   */
  private static void closeMcpClients(
      java.util.List<com.tom.rv2ide.ai.tool.mcp.McpClient> clients) {
    if (clients == null) {
      return;
    }
    for (com.tom.rv2ide.ai.tool.mcp.McpClient client : clients) {
      try {
        client.close();
      } catch (RuntimeException ignored) {
        // 释放失败没有补救手段，且此刻多半正在处理别的失败。
      }
    }
    clients.clear();
  }

  /**
   * 装配 shell 后端注册表。
   *
   * <p>注册顺序决定回退优先级：Termux（无特权但总是可用）→ Shizuku（adb 权限，
   * 需设备端安装并授权）→ Root（su，需设备已 root 且已授权）。用户选择的
   * {@code shell_backend} 优先；未选中或不可用时由注册表按顺序回退，并把实际
   * 使用的后端与回退原因如实报告给模型。
   *
   * <p>Root 放最后：它的可用性探测要起一次 {@code su} 进程（首次还会弹 Magisk
   * 授权框），只有前两个都不满足需求时才会被选中。
   */
  public ShellBackendRegistry buildShellBackends() {
    ShellBackendRegistry registry = new ShellBackendRegistry();
    registry.register(new TermuxShellBackend(appContext));
    registry.register(new ShizukuShellBackend(appContext));
    // 共享实例：探测缓存跨运行复用（见 RootShellBackend.shared 的说明）。
    registry.register(com.tom.rv2ide.ai.tool.RootShellBackend.shared());
    // SSH：按项目路径持有连接，因此传的是「取全局会话表」的 lambda 而非实例——
    // 编辑器标签页与工具层必须共用同一份会话表，否则同一条连接会被建两次，
    // 用户要的「一次登录」就失效了（见 SshComponents 的说明）。
    registry.register(
        new com.tom.rv2ide.ssh.SshShellBackend(
            () -> com.tom.rv2ide.ssh.SshComponents.sessions()));
    registry.setActiveId(settings.getShellBackendId());
    return registry.forCall(null);
  }

  /**
   * u2 server 管理器（懒创建，跨工具调用复用）。
   *
   * <p>自建 registry 与共享的 {@code shellBackends} 是两份实例；{@code ShizukuShellBackend}
   * 无状态（每次调用现查 {@code Shizuku.pingBinder()}），因此两份实例行为一致。
   * <b>不要</b>把 buildRegistry 里的 shellBackends 提升为字段——那会改变既有工具的
   * 后端解析时机，风险大。
   */
  private com.tom.rv2ide.artificial.agent.tool.u2.U2ServerManager u2ServerManager() {
    com.tom.rv2ide.artificial.agent.tool.u2.U2ServerManager existing = u2ServerManager;
    if (existing != null) {
      return existing;
    }
    synchronized (this) {
      if (u2ServerManager == null) {
        com.tom.rv2ide.artificial.agent.tool.u2.U2ServerManager manager =
            new com.tom.rv2ide.artificial.agent.tool.u2.U2ServerManager(
                appContext, buildShellBackends());
        // 「用完即停」偏好：每次调用现查，用户改设置立即生效。
        manager.setStopAfterUseProvider(settings::getU2StopAfterUse);
        u2ServerManager = manager;
      }
      return u2ServerManager;
    }
  }

  /** 通过 Lookup 取构建服务；不可用时返回 null。 */
  /**
   * 按会话工作区取构建连接。
   *
   * <p>优先用注册表按路径查找；注册表未命中时退回全局 Lookup（编辑器连接）。
   * 回退是必要的：注册表在 Service 绑定完成前可能尚未登记，而编辑器连接此时
   * 已经可用——直接返回 null 会让「刚打开项目就构建」失败。
   *
   * @param projectPath 会话 cwd；空串表示用编辑器当前项目
   */
  private com.tom.rv2ide.projects.builder.BuildService lookupBuildService(String projectPath) {
    try {
      com.tom.rv2ide.services.builder.BuildConnectionRegistry registry =
          com.tom.rv2ide.services.builder.BuildConnectionRegistryHolder.get();
      boolean hasPath = projectPath != null && !projectPath.trim().isEmpty();
      if (registry != null && hasPath) {
        com.tom.rv2ide.projects.builder.BuildService byPath = registry.find(projectPath);
        if (byPath != null) {
          return byPath;
        }
        // 未命中：该会话绑定的项目没有连接。
        // 开启后台构建时按需创建（会起一个独立 tooling JVM，默认关闭）；
        // 未开启则返回 null，由工具层给出「尚未建立构建连接」的明确错误。
        if (backgroundBuildEnabled() && appContext != null) {
          return com.tom.rv2ide.services.builder.BackgroundBuildManager.INSTANCE
              .getOrCreate(appContext, projectPath);
        }
        return null;
      }
      return com.tom.rv2ide.lookup.Lookup.getDefault()
          .lookup(com.tom.rv2ide.projects.builder.BuildService.KEY_BUILD_SERVICE);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /** 后台项目构建开关（默认关闭，见 AgentToolSettings.KEY_BACKGROUND_BUILD）。 */
  private boolean backgroundBuildEnabled() {
    try {
      return settings != null && settings.isBackgroundBuildEnabled();
    } catch (RuntimeException e) {
      return false;
    }
  }

  /**
   * 解析需要用户自填 baseUrl 的服务商的端点地址。
   *
   * <p>只有 {@code custom} 与 {@code localllm} 两个预设的 baseUrl 是空的（其余预设都自带
   * 官方地址）。漏传的后果不是「走默认地址」，而是 {@code endpointFor} 判定 baseUrl 为空后
   * 直接返回 null，调用方再把 null 报成配置错误——用户明明填了密钥却被提示密钥有问题。
   *
   * <p>做成静态方法而非各处自行判断：这段逻辑原先在 {@link
   * com.tom.rv2ide.handlers.AgentRequestHandler} 与悬浮助手里各写了一份，而两份都只处理了
   * {@code localllm}、都漏了 {@code custom}。同一个判断写两遍就会漂移。
   *
   * @return 自定义 baseUrl；该服务商不需要自填时返回 {@code null}
   */
  public static String customBaseUrlFor(Context context, String providerId) {
    if (providerId == null) {
      return null;
    }
    switch (providerId) {
      case "custom":
        return ApiKey.INSTANCE.getCustomBaseUrl();
      case "localllm":
        return androidx.preference.PreferenceManager.getDefaultSharedPreferences(context)
            .getString("local_llm_base_url", null);
      default:
        return null;
    }
  }

  /**
   * 判断端点解析失败的**真实**原因，用于给出可操作的错误信息。
   *
   * @return 面向用户的原因描述（不含服务商名前缀）
   */
  private static String diagnoseEndpointFailure(String providerId, String customBaseUrl) {
    ProviderPresets.Preset preset = ProviderPresets.find(providerId);
    if (preset == null) {
      return "不在预设表中，无法识别。";
    }
    String baseUrl = preset.getBaseUrl();
    if (customBaseUrl != null && !customBaseUrl.trim().isEmpty()) {
      baseUrl = customBaseUrl.trim();
    }
    if (baseUrl.isEmpty()) {
      return "未配置端点地址（baseUrl），请在 AI 设置中填写。";
    }
    String apiKey = AgentModelConfigs.API_KEY_LOOKUP.keyFor(providerId);
    if (apiKey == null || apiKey.isEmpty()) {
      return "未配置有效的 API 密钥。";
    }
    return "配置无法解析。";
  }

  /**
   * 执行一次用户请求。
   *
   * @param providerId 服务商标识（openai / deepseek / grok / claude / localllm）
   * @param modelId 模型名
   * @param userRequest 用户请求文本
   * @param customBaseUrl 本地模型的自定义 baseUrl，其它服务商传 null
   * @param listener 过程事件接收者，可为 null
   * @return 执行结果；配置缺失或工作区未设置时返回失败结果
   */
  public AgentRunResult run(
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener) {
    return run(providerId, modelId, userRequest, customBaseUrl, listener, null, null);
  }

  /**
   * 带附件与推理强度的运行重载。
   *
   * @param rawInputJson 多模态输入（图片）的原始 JSON；null 表示纯文本
   * @param reasoningEffort 推理强度（off/low/medium/high，空表示默认）
   */
  public AgentRunResult run(
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort) {
    return run(
        null, providerId, modelId, userRequest, customBaseUrl, listener, rawInputJson,
        reasoningEffort);
  }

  /**
   * 在**指定会话**里运行一次请求。
   *
   * <p><b>为什么必须显式传会话 id</b>：多会话并行时，视图会在运行期间把
   * {@link #activeConversationId} 切到用户当前查看的另一个会话。若 run 隐式使用它，
   * 一个后台运行会在中途「发现」自己换成了别的会话，于是把历史与结果写进错误的文件
   * ——这正是多会话要防的串扰。显式传入后，整个运行期间会话 id 固定不变。
   *
   * @param conversationId 目标会话；null 时用当前活动会话（无则新建）
   */
  public AgentRunResult run(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort) {
    return run(
        conversationId, providerId, modelId, userRequest, customBaseUrl, listener, rawInputJson,
        reasoningEffort, null);
  }

  /**
   * 带附件元数据的运行重载。
   *
   * @param attachments 该条用户消息携带的附件元数据（供界面回放缩略图）；
   *     {@code null} 或空表表示无附件。协议序列化不读它，模型看到的仍是
   *     {@code rawInputJson} 里的图片。
   */
  public AgentRunResult run(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments) {
    return runInConversation(
        conversationId, providerId, modelId, userRequest, customBaseUrl, listener, rawInputJson,
        reasoningEffort, attachments);
  }

  /** 带独立显示/模型文本及结构化引用元数据的运行入口。 */
  public AgentRunResult run(
      String conversationId,
      String providerId,
      String modelId,
      String modelContent,
      String displayContent,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments,
      List<ReferenceMeta> references) {
    return run(conversationId, providerId, modelId, modelContent, displayContent, customBaseUrl,
        listener, rawInputJson, reasoningEffort, attachments, references, chatModeStore.snapshot());
  }

  public AgentRunResult run(String conversationId, String providerId, String modelId,
      String modelContent, String displayContent, String customBaseUrl, AgentEvent.Listener listener,
      String rawInputJson, String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments, List<ReferenceMeta> references,
      RunConfiguration configuration) {
    return runInConversation(
        conversationId,
        providerId,
        modelId,
        modelContent,
        customBaseUrl,
        listener,
        rawInputJson,
        reasoningEffort,
        attachments,
        displayContent,
        references,
        true, configuration);
  }

  private AgentRunResult runInConversation(
      String requestedConversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments) {
    return runInConversation(
        requestedConversationId,
        providerId,
        modelId,
        userRequest,
        customBaseUrl,
        listener,
        rawInputJson,
        reasoningEffort,
        attachments,
        userRequest,
        java.util.Collections.emptyList(),
        true);
  }

  private AgentRunResult runInConversation(
      String requestedConversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments,
      String displayContent,
      List<ReferenceMeta> references,
      boolean userAuthored) {
    return runInConversation(requestedConversationId, providerId, modelId, userRequest, customBaseUrl,
        listener, rawInputJson, reasoningEffort, attachments, displayContent, references,
        userAuthored, chatModeStore.snapshot());
  }

  private AgentRunResult runInConversation(String requestedConversationId, String providerId,
      String modelId, String userRequest, String customBaseUrl, AgentEvent.Listener listener,
      String rawInputJson, String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments, String displayContent,
      List<ReferenceMeta> references, boolean userAuthored, RunConfiguration configuration) {
    // 先确定本次运行属于哪个会话，再据其 cwd 解析工作区。顺序不能反：工具作用的工作区
    // 必须**跟随会话**，而不是跟随「视图当前打开的项目」——后者会让「历史属于 A 项目、
    // 工具却作用于 B 项目」的错配重新出现（见 restoreMostRecentConversation 的注释）。
    String conversationId = ensureConversation(requestedConversationId);
    // 令牌在这里登记，覆盖**整个**运行区间（含前置校验）。
    //
    // 为什么不放在 executeRun 里：它同时是 {@link #isRunning} 的判据，而视图靠它决定
    // 「排队还是直接发」。若登记晚于前置校验，校验失败那次（未设工作区、服务商未配置）
    // 期间 isRunning 为 false——此时用户再发一条会直接发起第二次运行，两条并发写同一份
    // 会话历史。前置校验的窗口虽短，但「配置有问题时用户连发几条」正是最容易撞上的场景。
    ModelCancellationToken runCancellation = new ModelCancellationToken();
    synchronized (activeCancellations) {
      if (activeCancellations.putIfAbsent(conversationId, runCancellation) != null) {
        // 两个入口可能同时通过 UI 的空闲检查；完整请求入队，不能丢掉已消费的草稿。
        java.util.ArrayDeque<QueuedRequest> queue = queuedRequests.computeIfAbsent(
            conversationId, k -> new java.util.ArrayDeque<>());
        queue.addLast(new QueuedRequest(providerId, modelId, userRequest, displayContent,
            customBaseUrl, rawInputJson, reasoningEffort, attachments, references, userAuthored, configuration));
        return AgentRunResult.queued();
      }
      activeConfigurations.put(conversationId, configuration);
    }
    return runRegisteredConversation(conversationId, providerId, modelId, userRequest, customBaseUrl,
        listener, rawInputJson, reasoningEffort, attachments, displayContent, references,
        userAuthored, runCancellation, configuration);
  }

  private AgentRunResult runRegisteredConversation(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments,
      String displayContent,
      List<ReferenceMeta> references,
      boolean userAuthored,
      ModelCancellationToken runCancellation, RunConfiguration configuration) {
    // 保活申请：与 activeCancellations 同一区间——覆盖包括前置校验在内的整个运行。
    // 息屏后 CPU 不 suspend、进程有前台服务保护，循环得以继续（见 AgentKeepAlive）。
    AgentKeepAlive.acquire();
    try {
      return executeRun(
          conversationId,
          providerId,
          modelId,
          userRequest,
          customBaseUrl,
          listener,
          rawInputJson,
          reasoningEffort,
          attachments,
          displayContent,
          references,
          userAuthored, configuration);
    } finally {
      // 保活释放必须无条件执行：嵌套 try/finally 保证下面的收尾（广播、取队列）
      // 即使抛异常也不会跳过它——否则计数永远停在 1，前台服务与 wakelock 会
      // 一直挂着（用户看到一条停不掉的通知）。
      try {
        synchronized (activeCancellations) {
          synchronized (runCancellation) {
            activeCancellations.remove(conversationId, runCancellation);
            activeConfigurations.remove(conversationId);
          }
          // 与登记/冲突入队互斥，避免收尾漏掉刚入队的请求或清掉下一轮的实时态。
          activeListeners.remove(conversationId);
          // 先广播终点、再启动队列，确保各入口看到「结束 → 新的开始」。
          broadcastExcept(conversationId, AgentEvent.runFinished(), null);
          // 前置校验失败也须消费队列，不能只放在 executeRun 的 finally 中。
          drainQueued(conversationId);
        }
      } finally {
        // 排队线程的保活申请由延迟停止窗口衔接，避免服务反复启停。
        AgentKeepAlive.release();
      }
    }
  }

  /** 真正执行一次运行。会话 id 已由 {@link #runInConversation} 解析并负责收尾。 */
  private AgentRunResult executeRun(
      String conversationId,
      String providerId,
      String modelId,
      String userRequest,
      String customBaseUrl,
      AgentEvent.Listener listener,
      String rawInputJson,
      String reasoningEffort,
      List<com.tom.rv2ide.ai.protocol.AttachmentMeta> attachments,
      String displayContent,
      List<ReferenceMeta> references,
      boolean userAuthored, RunConfiguration configuration) {
    String sessionCwd = cwdOf(conversationId);
    if (sessionCwd == null) {
      return new AgentRunResult("无法读取会话项目绑定，请重新打开会话。", 0, 0, true);
    }
    File runWorkspace = resolveRunWorkspace(conversationId);
    if (!sessionCwd.isEmpty() && runWorkspace == null) {
      return new AgentRunResult(
          "该会话绑定的项目目录已不存在：" + sessionCwd + "。请恢复目录，或点击顶部项目入口重新选择。", 0, 0, true);
    }
    List<ConversationLog.EntryLocation> entries;
    try {
      entries = conversationStore.read(conversationId);
      String warning = ConversationHistory.pendingExecutionRecovery(entries);
      if (!warning.isEmpty()) {
        ModelCancellationToken recoveryToken = activeCancellations.get(conversationId);
        if (!userAuthored || recoveryToken == null || !settings.confirmExecutionRecovery(
            conversationId, warning + "\n\n允许一次仅表示继续本次请求，后续命令仍须单独审批。",
            recoveryToken::isCancelled)) {
          return new AgentRunResult(warning, 0, 0, true);
        }
        synchronized (deliveryLock) {
          for (String executionId : ConversationHistory.pendingExecutionIds(entries)) {
            conversationStore.appendDurable(conversationId,
                com.tom.rv2ide.ai.agent.conversation.ToolExecutionEntry.create(
                    new com.tom.rv2ide.ai.tool.ToolExecutionAuditPort.Event(
                        executionId, "", conversationId, "",
                        com.tom.rv2ide.ai.tool.ToolExecutionScope.processInstanceId(), "", "execution_recovery",
                        System.currentTimeMillis(), com.tom.rv2ide.ai.tool.ToolExecutionAuditPort.Stage.RECOVERY_ACKNOWLEDGED,
                        new org.json.JSONObject())));
          }
        }
      }
    } catch (IOException | RuntimeException e) {
      return new AgentRunResult("无法可靠读取或保存执行恢复记录，已停止；未启动后续工具。", 0, 0, true);
    }
    // 只重置**本会话**的危险工具运行内授权：并发会话各有各的桶，
    // 全局清理会让别的会话已批准的规则丢失、重复弹窗。
    settings.beginRun(conversationId);

    AgentModelConfigs.ProviderEndpoint endpoint =
        AgentModelConfigs.endpointFor(providerId, customBaseUrl);
    if (endpoint == null) {
      // endpointFor 返回 null 有多种原因，必须分开报——否则用户会照着错误提示去改
      // 根本没问题的东西。曾经这里统一说「未配置有效的 API 密钥」，而真实原因是
      // 自定义端点没传 baseUrl，排查方向被完全带偏。
      return new AgentRunResult(
          "服务商 " + providerId + " " + diagnoseEndpointFailure(providerId, customBaseUrl),
          0,
          0,
          true);
    }

    // 主运行用主槽位：请求路径只带模型名、不带槽位，modelId 即当前主模型。
    // 显式传 SLOT_MAIN 才能把记录里声明的 [1m] 翻译成 contextSize，否则勾选不生效。
    ModelConfig config =
        AgentModelConfigs.build(
            endpoint, modelId, DEFAULT_TOOL_CALL_LIMIT, ProviderConfig.SLOT_MAIN);

    // 本次运行的 MCP 客户端列表：随本次运行建立、随本次运行释放。不能放 orchestrator
    // 共享字段——并发两个会话时，一个运行结束会把另一个仍在使用的长连接关掉。
    java.util.List<com.tom.rv2ide.ai.tool.mcp.McpClient> mcpClients =
        new java.util.ArrayList<>();
    // 本次运行的浏览器工具实例（同理随运行建立/释放；WebView 持有 native 资源）。
    java.util.List<com.tom.rv2ide.artificial.agent.tool.BrowserTool> browserTools =
        new java.util.ArrayList<>();
    java.util.Set<String> readOnlyAgents = new java.util.HashSet<>();
    for (com.tom.rv2ide.ai.agent.builtin.BuiltinAgent builtin : builtinAgentStore.enabled()) {
      if (builtin.isReadOnly()) readOnlyAgents.add(builtin.toolName());
    }
    ToolSettingsPort runSettings = configuration.toolSettings(settings, readOnlyAgents);
    ToolRegistry registry = buildRegistry(configuration.getChatMode().allowsModification(), mcpClients, browserTools);
    final com.tom.rv2ide.artificial.agent.tool.ConversationReadTool conversationReadTool =
        (com.tom.rv2ide.artificial.agent.tool.ConversationReadTool)
            registry.get(com.tom.rv2ide.ai.tool.api.ToolNames.CONVERSATION_READ);
    ToolPermissionService permissions = new ToolPermissionService(runSettings, registry);
    ToolExecutor executor =
        new ToolExecutor(registry, permissions, diffStore == null ? null : newDiffRecorder());

    // 编排类工具（场景 / 连拍 / 基线 / 截图对比）的子调用必须过权限判定，
    // 因此在这里——执行器建好之后——把调用入口注入它们。执行器依赖注册表、
    // 注册表里又有这些工具，构成环，所以只能在环外补这一针。
    wireToolInvokers(registry, executor);

    // 子 agent：把「需要读很多文件」的调查隔离到独立上下文里。
    //
    // 注册在这里而不是 buildRegistry 里，因为它需要本次运行的 endpoint / 模型 / 取消令牌。
    // 取消令牌必须在 AgentSession 之前创建：子 agent 要挂在它上面才能随父级一起停——
    // 否则用户点了取消，主循环停了而子 agent 仍在烧额度。
    //
    // 令牌在 runInConversation 里就已登记（见那里的注释），这里取回同一个实例，
    // 不重复创建：它同时承担「本会话正在运行」的标志，必须覆盖包括前置校验在内的
    // 整个运行区间。
    ModelCancellationToken cancellation = activeCancellations.get(conversationId);
    if (cancellation == null) {
      // 兜底：正常路径不会走到（runInConversation 已登记）。
      cancellation = new ModelCancellationToken();
      activeCancellations.put(conversationId, cancellation);
    }
    // final 引用供下面的 lambda 捕获（cancellation 有二次赋值，不是 effectively final）。
    final ModelCancellationToken runToken = cancellation;
    RunProjectBinding projectBinding = new RunProjectBinding(conversationId, sessionCwd, runToken);

    // 子 agent 槽位：默认主模型；用户可在设置里改用更便宜的副槽省钱（探索类子代理
    // 通常不需要最强模型）。副槽未配置模型时 modelIdFor 回落主模型，不会发出空模型请求。
    String subAgentSlot = settings.getSubAgentSlot();
    String subAgentModelId =
        ProviderConfig.SLOT_MAIN.equals(subAgentSlot)
            ? modelId
            : AgentModelConfigs.modelIdFor(
                providerId, new Agents(appContext).getAgent(), subAgentSlot);

    SubAgentRunnerImpl subAgentRunner =
        new SubAgentRunnerImpl(
            endpoint,
            subAgentModelId,
            subAgentSlot,
            projectBinding::getWorkspacePath,
            runSettings,
            cancellation,
            diffStore,
            // 子 agent 继承父会话 id：危险工具授权与父会话同桶，避免重复弹窗。
            conversationId,
            // 给子代理建独立会话：过程可回看、停止后可唤醒（见 SubAgentRegistry）。
            conversationStore,
            subAgentRegistry);
    registry.register(new com.tom.rv2ide.ai.tool.AgentTool(subAgentRunner));
    // 多子 agent 依赖编排（同层并行、上游输出注入下游）。
    registry.register(new com.tom.rv2ide.ai.tool.AgentPipelineTool(subAgentRunner));
    // 跨会话/跨子 agent 发消息（照 cc-haha 的 SendMessage）。端口在 toolContext 上注入。
    registry.register(new com.tom.rv2ide.ai.tool.SendMessageTool());

    // 内置子 agent：固定的角色提示词 + 受限工具集（审查/探索/定位/写测试/写文档）。
    // 模型可直接派遣它们，不必每次从零描述角色约束。
    for (com.tom.rv2ide.ai.agent.builtin.BuiltinAgent builtin : builtinAgentStore.enabled()) {
      BuiltinAgentTool tool = new BuiltinAgentTool(builtin, subAgentRunner, 0);
      if (registry.get(tool.getName()) == null) {
        registry.register(tool);
      }
    }

    // 用户自定义 agent：固定的角色提示词，模型只需给出要处理什么。
    for (com.tom.rv2ide.ai.agent.command.CustomAgent custom : customAgentStore.usable()) {
      CustomAgentTool tool = new CustomAgentTool(custom, subAgentRunner, 0);
      // 名字冲突时跳过：覆盖会让另一个自定义 agent 静默消失。
      if (registry.get(tool.getName()) == null) {
        registry.register(tool);
      }
    }

    ModelClient modelClient = new ModelClient();
    boolean nativeTools = modelClient.supportsNativeTools(config);
    com.tom.rv2ide.ai.agent.prompt.ChatMode chatMode = configuration.getChatMode();
    ToolContext visibility = ToolContext.builder().projectBinding(projectBinding).settings(runSettings).build();
    List<ToolInfo> tools = new ArrayList<>(registry.getRequestableTools());
    tools.removeIf(tool -> !visibility.allowsTool(tool.getName()));

    // 绑定后重建完整提示词，避免残留「未绑定」说明或旧项目规则；平时复用缓存。
    projectBinding.setPromptFactory(() -> {
      String path = projectBinding.getWorkspacePath();
      List<ToolInfo> visibleTools = new ArrayList<>(registry.getRequestableTools());
      visibleTools.removeIf(tool -> !visibility.allowsTool(tool.getName()));
      String prompt = promptBuilder.build(
          path, visibleTools, nativeTools, todoStoreFor(conversationId).renderForPrompt(),
          chatMode, new AgentPromptBuilder.ModelInfo(
              providerId, modelId, config.getProtocolType().getLabel()), configuration.getWorkStyle());
      if (!chatMode.allowsTools()) return prompt;
      if (path.isEmpty()) {
        return prompt + "\n\n当前会话未绑定项目。普通聊天、知识问答无需项目。"
            + "需要读取、修改或构建工程时，可调用 request_project_binding 请求用户选择项目。"
            + "用户可以拒绝或关闭；同一任务不要重复申请，不得猜测目录或使用最近项目。";
      }
      String memories = memoryStore.renderForPrompt(userRequest, MAX_MEMORIES_PER_RUN);
      if (!memories.isEmpty()) prompt += "\n\n[ 已知信息 ]\n" + memories;
      String skills = skillRegistry.renderForPrompt();
      if (!skills.isEmpty()) {
        prompt += "\n\n[ 可用 skill ]\n" + skills
            + "\n\n与当前任务相关时，用 skill 工具加载其完整内容。";
      }
      String rules = com.tom.rv2ide.ai.agent.ProjectRulesLoader.renderForPrompt(
          com.tom.rv2ide.ai.agent.ProjectRulesLoader.load(new File(path)));
      return rules.isEmpty() ? prompt : prompt + "\n\n" + rules;
    });
    String systemPrompt = projectBinding.getSystemPrompt();

    // 每次运行一行：方案、模式、工具数、最终字符数与哈希。
    // 切换方案/改模板后对比这一行即可确认「下一条消息是否真的用了新模板」；
    // 只记长度与哈希，不把提示词正文（可能含用户私有约定）写进 logcat。
    log.info(
        "系统提示词就绪 方案={} 模式={} 工作方式={} 工具={} {}字 hash={}",
        promptTemplateStore.activeProfileId(),
        chatMode.getId(),
        configuration.getWorkStyle().getId(),
        tools.size(),
        systemPrompt.length(),
        Integer.toHexString(systemPrompt.hashCode()));

    // 文档同步端口：AI 写盘后通知编辑器刷新。既给 file_write/file_edit 用（builder 链上
    // 注入），也给代码动作适配器用（它写盘后走同一路径通知）——因此先建实例再复用，
    // 不重复 new（两个实例行为一致，但共享一个更省内存也少一处漂移点）。
    com.tom.rv2ide.ai.tool.DocumentSyncPort documentSyncPort =
        new ReportedDocumentSyncPort();
    // 代码动作适配器：构造后把 documentSync 接上（写盘后通知编辑器）。
    ReportedCodeActionsPort codeActionsPort =
        new ReportedCodeActionsPort(
            id ->
                com.tom.rv2ide.lsp.api.ILanguageServerRegistry.getDefault().getServer(id));
    codeActionsPort.setDocumentSync(documentSyncPort);

    ToolContext toolContext =
        ToolContext.builder()
            .projectBinding(projectBinding)
            .executionScope(com.tom.rv2ide.ai.tool.ToolExecutionScope.forRun(conversationId,
                event -> {
                  synchronized (deliveryLock) {
                    conversationStore.appendDurable(conversationId,
                        com.tom.rv2ide.ai.agent.conversation.ToolExecutionEntry.create(event));
                  }
                }, runToken::isCancelled))
            // 编辑器当前打开的项目：构建类工具（gradle_build/build_variant/test_coverage）
            // 走全局构建服务、只服务于它。会话绑定别的项目时由工具层守卫拦截
            //（见 ToolContext.getProjectMismatchReason），而不是静默构建错误的项目。
            .openProjectPath(currentOpenProjectPath())
            .settings(runSettings)
            // 会话 id 随上下文下发：危险工具的运行内授权按会话隔离。
            .conversationId(conversationId)
            // 读图时的缩放实现。工具模块零 Android 依赖，因此由这里注入。
            .imageDataProvider(AndroidImageDataProvider.INSTANCE)
            // 文生图端点（能力页配置）；未配置时为 null，工具侧明确报错。
            .imageGeneration(new AgentImageToolSettings(appContext).resolveEndpoint())
            // 文生视频端点（同上）。
            .videoGeneration(new AgentImageToolSettings(appContext).resolveVideoEndpoint())
            // 图像处理管线端口（image_tool）：解码/编码/缩放的 Android 实现。
            .imageProcessing(AndroidImageProcessor.INSTANCE)
            // OCR 端口：ML Kit bundled 中文（离线，无 GMS 设备可用）。进程级单例。
            .ocr(MlKitOcrPort.INSTANCE)
            // uiautomator2 代理端口：server 生命周期由 U2ServerManager 跨调用管理
            //（懒创建 + 复用——每次新建会丢失对已启动 server 的跟踪）。
            .u2Proxy(new com.tom.rv2ide.artificial.agent.tool.u2.ShizukuU2Proxy(u2ServerManager()))
            // 跨会话消息端口：send_message 走它。实现是内部类，因为路由要用到
            // 本编排器私有的 activeSessions / 队列 / 会话存储——它们都在这里。
            .sessionMessage(new SessionMessagePortImpl())
            // 编译诊断端口：经 IDE 语言服务器做静态分析。
            // 服务器**按调用时现查**（而不是这里固化实例）：用户可能在会话中途才打开
            // 项目编辑器（语言服务器随之启动），固化会永久拿到 null。
            .diagnostics(
                new ReportedDiagnosticsPort(
                    id ->
                        com.tom.rv2ide.lsp.api.ILanguageServerRegistry.getDefault()
                            .getServer(id)))
            // IDE 自身日志源：读 logback 事件的内存环形缓冲（见 IdeLogBufferAppender）。
            .ideLog(com.tom.rv2ide.logging.IdeLogBufferHolder.INSTANCE.get())
            // LSP 导航端口（跳定义/找引用）。与诊断同样按调用时现查语言服务器。
            .lspNavigation(
                new ReportedLspNavigationPort(
                    id ->
                        com.tom.rv2ide.lsp.api.ILanguageServerRegistry.getDefault()
                            .getServer(id)))
            // 代码格式化端口（读文件→格式化→写回，在适配器内完成）。
            .codeFormat(
                new ReportedCodeFormatPort(
                    id ->
                        com.tom.rv2ide.lsp.api.ILanguageServerRegistry.getDefault()
                            .getServer(id)))
            // 编辑器会话端口（editor_state / file_open / save_all 共享）。
            // 状态源是进程级 EditorSessionRegistry 的存活编辑器 Activity。
            .editorSession(new ReportedEditorSessionPort())
            // Java 代码动作端口（生成/重构，就地写回）。与格式化同样按调用时现查语言服务器。
            // documentSync 在构造后接线（写盘后通知编辑器刷新，与 documentSync 端口同一路径）。
            .codeActions(codeActionsPort)
            // 构建变体端口（列出/切换；切换触发完整项目重新同步）。
            .buildVariant(new ReportedBuildVariantPort())
            // 签名管理端口（查看/生成/应用密钥库；密码不经过工具参数与结果）。
            .signing(new AndroidSigningPort())
            // 工作区符号搜索端口（按名找符号声明，走 IDE 内建能力）。
            .workspaceSymbol(new ReportedWorkspaceSymbolPort())
            // 后台命令执行端口：shell_execute 的 run_in_background 走它。
            // 完成回调把通知投进本会话正在跑的循环（会话不在跑则退回状态栏通知）。
            .backgroundShell(backgroundShellRunner(conversationId))
            // 文档同步端口：file_write/file_edit 写盘后通知编辑器刷新，
            // 避免「编辑器显示旧内容」以及自动保存覆盖 AI 修改。
            // 与代码动作适配器共享同一实例（见上方 documentSyncPort 的声明处）。
            .documentSync(documentSyncPort)
            // 终端会话读取端口：读用户在内置终端里手动跑的命令的屏幕内容。
            .terminal(new ReportedTerminalPort())
            // 运行取消信号：长操作（shell 命令、Gradle 构建）在等待循环里查询它，
            // 用户点停止后立刻终止底层进程，而不是等命令跑完或超时。
            .cancellation(runToken::isCancelled)
            .build();

    List<ModelMessage> history =
        entries.isEmpty() ? new ArrayList<>() : ConversationHistory.fold(entries);

    // 落盘与 UI 渲染共用同一事件流：先持久化（不受 UI 影响），再转发给调用方。
    //
    // 转发目标是**广播**：本次运行的发起方 listener 与所有订阅了本会话的视图都收到。
    // 这样「A 在跑、B 打开同一会话」时 B 也能实时看到流式增量，而不是只能读历史。
    // 两条投递路径：
    //  1. 本次运行的 listener（无 UI 的调用方，如测试/子 agent 编排），
    //  2. 该会话的全部订阅者（视图）。
    // 从广播里排除 listener，避免「既传了 listener 又订阅了同一实例」时收到两遍。
    final String broadcastConversationId = conversationId;
    AgentEvent.Listener fanOut =
        event -> {
          if (event.getType() == AgentEvent.Type.USER_MESSAGE
              && event.getUserMessage() != null
              && event.getUserMessage().isUserAuthored()) {
            conversationReadTool.authorizeUserMessage(event.getUserMessage());
          }
          if (listener != null) {
            listener.onEvent(event);
          }
          broadcastExcept(broadcastConversationId, event, listener);
        };
    ConversationPersistingListener persistingListener =
        new ConversationPersistingListener(
            conversationId,
            displayContent,
            userRequest,
            references,
            fanOut,
            attachments,
            conversationStore,
            deliveryLock);

    // 会话标题刷新：累积轮次、按策略（turn 1/3、换话题、每 8 轮）生成标题。
    // 复用当前会话的 ModelConfig（同一服务商/密钥/模型），生成是旁路——
    // 失败只保留现有标题，绝不影响对话。
    com.tom.rv2ide.ai.agent.conversation.ConversationTitleRefresher titleRefresher =
        new com.tom.rv2ide.ai.agent.conversation.ConversationTitleRefresher(
            conversationId, conversationStore, titleUpdateListener);
    titleRefresher.setModelConfig(config);
    persistingListener.setTitleRefresher(titleRefresher);
    // 登记本轮的实时态持有者，供视图重建时拉快照（见 currentRunSnapshot）。
    // 先登记后执行：登记晚于首个增量会让「刚重建的视图」查不到本轮正文。
    activeListeners.put(conversationId, persistingListener);

    // 工具进度（含子 agent 步骤行）经事件流上报。PROGRESS 不落盘（见
    // PersistingListener.persist 的 default 分支），只广播给订阅者。
    //
    // 必须在这里接线而不是上面构造 toolContext 时：进度要经 persistingListener
    // 转发（与其它事件同一条投递路径，订阅方无需第二套通道），而它此刻才建好。
    //
    // **此前这个端口从未接线**：所有工具的 reportProgress 都因「无监听者时静默忽略」
    // 被吞掉——子 agent 运行期间界面因此毫无动静，看起来与卡死无异。
    //
    // 携带 call id：并行派遣多个子 agent 时进度交错到达，订阅方（视图）靠它把
    // 步骤行归到正确的工具卡片上（见 AgentEvent.getProgressCallId）。
    //
    // 用匿名类而不是 lambda：ProgressListener 的单抽象方法是单参 onProgress(String)，
    // 双参版本是 default 方法——lambda 只能实现抽象方法，写双参 lambda 会编译失败。
    toolContext =
        toolContext.withProgressListener(
            new com.tom.rv2ide.ai.tool.ToolContext.ProgressListener() {
              @Override
              public void onProgress(String message) {
                persistingListener.onEvent(AgentEvent.progress(message));
              }

              @Override
              public void onProgress(String callId, String message) {
                persistingListener.onEvent(AgentEvent.progress(callId, message));
              }
            });

    // 运行起点分界，见 AgentEvent.Type.RUN_STARTED。订阅方（运行中途打开另一个入口）
    // 据此把「历史里本轮已完成的那段」与「订阅后到达的新增量」分开，不再拼进同一气泡。
    broadcastExcept(conversationId, AgentEvent.runStarted(), null);

    // 上下文管理（P0-2）：预算里必须扣掉系统提示词与工具定义——它们不占历史预算
    // 但确实占窗口；协议不支持原生工具时工具定义不随请求发出，也就不该扣。
    int overhead =
        TokenEstimator.estimate(systemPrompt)
            + (nativeTools ? TokenEstimator.estimateTools(tools) : 0);
    // 把用量推给 UI（输入区的上下文圆环）。监听器在调用线程上执行，因此实现里
    // 只做「切主线程 + 更新一个 View」，不做 I/O。
    RunContextManager contextManager =
        new RunContextManager(
            new TokenUsageTracker(ConversationCompaction.contextSizeOf(config)),
            overhead,
            contextUsageListener,
            // 真实 usage → 成本统计（轻量 prefs 累计，循环线程上可安全执行）。
            (inputTokens, outputTokens) -> usageStats().record(providerId, inputTokens, outputTokens));

    // 入口处先做一次压缩：把"每次运行都要丢弃同一段早期历史"变成"只摘要一次并落盘"。
    // 这一步在循环之外，因为压缩结果需要持久化，而循环不接触存储。
    maybeCompact(persistingListener, entries, history, config, overhead);

    toolContext.getExecutionScope().startRun();
    try {
      // 拒绝恢复:首跑正常完成则直接返回;模型拒绝执行时**原地重发**(同参数再请求
      // 一次,翻盘靠系统提示词与采样随机性,工具层不做策略升级)。每次尝试重建会话
      // (注入槽在上一档收尾后已关闭),activeSessions 登记、开场 mailbox 注入与收尾
      // 注入回收同样逐次执行——上次没来得及消费的注入放回排队队列,不丢消息。
      //
      // 被拒尝试的助手条目走**延迟提交**(deferAssistantPersistence):收尾时按结果
      // 提交(非拒绝)或丢弃(被拒)。被拒的回复不进模型上下文——下一轮模型看不到
      // 自己拒过,不会顺着「我已经拒过了」继续拒。
      final String baseSystemPrompt = systemPrompt;
      final ToolContext attemptToolContext = toolContext;
      final java.util.concurrent.atomic.AtomicBoolean initialMessagePending =
          new java.util.concurrent.atomic.AtomicBoolean(true);
      final boolean refusalEnabled = refusalRecoveryEnabled();
      persistingListener.setDeferAssistantPersistence(refusalEnabled);
      RefusalRecovery.AttemptRunner attemptRunner =
          (runConfig, eventListener) -> {
                AgentSession session = new AgentSession(modelClient, registry, executor);
                // 登记运行中的 session,供「立即插入」投递(见 injectIntoRun)。
                activeSessions.put(conversationId, session);
                for (String mail : drainInboundMailbox(conversationId)) {
                  session.offerInjectMessage(new UserModelMessage(mail, "", mail, false));
                }
                try {
                  // 用 AttemptRunner 注入的 eventListener 而非外层写死的 persistingListener:
                  // 二者当前恒等(execute 透传同一个),但按接口契约用注入参数,
                  // 将来 execute 传不同监听器时本 lambda 自动跟上。
                  UserModelMessage initialMessage =
                      new UserModelMessage(userRequest, rawInputJson, displayContent, userAuthored);
                  initialMessage.withAttachments(attachments).withReferences(references);
                  return session.run(
                      runConfig,
                      baseSystemPrompt,
                      initialMessage,
                      history,
                      attemptToolContext,
                      runToken,
                      eventListener,
                      contextManager,
                      reasoningEffort,
                      // mid-run 压缩：与入口压缩共用摘要管线（独立压缩模型）。
                      // 摘要**只作用于本次运行的内存视图、不落盘**——JSONL 里保存的
                      // 仍是完整原始条目，续会话由入口 maybeCompact 统一削减；
                      // mid-run 段是内存裁剪后的视图，与条目序号已无稳定对应，
                      // 落 CompactionEntry 反而会破坏 fold。
                      midRunCompactEnabled()
                          ? segment -> ContextCompactor.compact(segment, buildSummarizer(runConfig))
                          : null,
                      initialMessagePending.getAndSet(false));
                } finally {
                  activeSessions.remove(conversationId);
                  // 收尾时把**未被消费**的注入放回队列头部(保持原序)。
                  List<UserModelMessage> leftover = session.drainLeftoverInjectMessages();
                  if (!leftover.isEmpty()) {
                    synchronized (activeCancellations) {
                      java.util.ArrayDeque<QueuedRequest> queue =
                          queuedRequests.computeIfAbsent(conversationId, k -> new java.util.ArrayDeque<>());
                      for (int i = leftover.size() - 1; i >= 0; i--) {
                        queue.addFirst(
                            new QueuedRequest(
                                providerId, modelId, leftover.get(i).getContent(),
                                leftover.get(i).getDisplayContent(), customBaseUrl,
                                leftover.get(i).getRawInputJson(), reasoningEffort,
                                leftover.get(i).getAttachments(), leftover.get(i).getReferences(),
                                leftover.get(i).isUserAuthored(), configuration));
                      }
                    }
                  }
                }
          };
      RefusalRecovery recovery =
          refusalEnabled
              ? new RefusalRecovery(
                  new RefusalDetector(), attemptRunner, refusalRecoveryPolicy())
              // 关:只首跑一次(不检测/不重试),等价未接入本功能。
              : RefusalRecovery.disabled(attemptRunner);
      AgentRunResult runResult = recovery.execute(config, persistingListener);
      // 收尾:拒绝恢复链路已按每次 attempt 的判定提交/丢弃入队轮次（见
      // ConversationPersistingListener.onAttemptFinished），这里只需复位延迟标志。
      // 不再按「最后一次结果」统一提交——那会把中间的工具调用轮全部覆盖丢失。
      persistingListener.resetDeferAssistantPersistence();
      return runResult;
    } finally {
      toolContext.getExecutionScope().finishRun();
      // 丢弃本会话的运行内危险工具授权记忆（「本次运行内允许」随运行结束失效），
      // 避免条目随会话数累积。
      settings.clearRunApprovedRules(conversationId);
      // MCP 的 SSE 传输是一条长连接，必须随本次运行结束而释放，
      // 否则每跑一次对话就多一条悬挂的连接（以及一个守护读线程）。
      // 只释放本次运行建立的连接，不影响并发会话仍在使用的连接。
      closeMcpClients(mcpClients);
      // 浏览器工具持有的 WebView 同理：销毁掉 native 资源，不留悬挂的渲染进程。
      for (com.tom.rv2ide.artificial.agent.tool.BrowserTool browserTool : browserTools) {
        try {
          browserTool.close();
        } catch (Throwable t) {
          com.tom.rv2ide.ai.tool.api.ErrorLog.record("agent", "释放浏览器工具失败", t, null);
        }
      }
    }
  }

  /**
   * 拒绝恢复开关:读共享偏好 {@code ai_agent_tools} 的 {@code refusal_recovery_enabled},默认开。
   * 关闭时 {@link #executeRun} 走 {@link RefusalRecovery#disabled}——只首跑一次,
   * 行为与未接入本功能完全一致(不检测拒绝、不强化约束、不换备用模型)。
   * 与 {@code assistant} 宿主设置页共用同一个键名,但分属两个 App 的数据目录,互不影响。
   */
  private boolean refusalRecoveryEnabled() {
    return appContext
        .getSharedPreferences("ai_agent_tools", Context.MODE_PRIVATE)
        .getBoolean("refusal_recovery_enabled", true);
  }

  /**
   * 拒绝恢复预算:读共享偏好 {@code ai_agent_tools} 的 {@code refusal_recovery_max_attempts}
   * (含首跑,1-5,默认 3)。与设置页 {@code RefusalRecoveryAttemptsPreference} 及独立助手
   * App 的 AssistantPrefs.refusalRecoveryMaxAttempts 同键名(各 App 数据目录独立)。
   * 出界值钳回合法区间——不信任存储。
   */
  private RefusalRecovery.Policy refusalRecoveryPolicy() {
    RefusalRecovery.Policy policy = new RefusalRecovery.Policy();
    int attempts =
        appContext
            .getSharedPreferences("ai_agent_tools", Context.MODE_PRIVATE)
            .getInt("refusal_recovery_max_attempts", 3);
    policy.maxAttempts = Math.max(1, Math.min(attempts, 5));
    return policy;
  }

  /**
   * 手动压缩当前会话（对应 `/compact` 命令）。
   *
   * <p><b>与 {@link #maybeCompact} 的区别</b>：那个由 token 硬阈值自动触发、只压到刚好
   * 低于阈值；这个由用户显式发起，因此**压到最低限度**——用户点它就是要腾出尽可能多的
   * 空间，压一半等于没解决问题。
   *
   * <p>与自动压缩共用 {@link ConversationCompaction#select} 与 {@link ContextCompactor}，
   * 只是传入的预算不同。不另写一套：两条路径产出的压缩条目格式必须一致，否则
   * {@link ConversationHistory#fold} 会解不出来。
   *
   * @return 面向用户的简短结果描述（压掉多少条 / 摘要多少 token）；无可压缩内容或失败时
   *     返回 null，由调用方给出提示。**不抛异常**——压缩是优化，不该让界面崩。
   */
  public String compactConversation(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return null;
    }
    ModelConfig config = resolveCurrentModelConfig();
    if (config == null) {
      return null;
    }
    List<ConversationLog.EntryLocation> entries;
    try {
      entries = conversationStore.read(conversationId);
    } catch (IOException | RuntimeException e) {
      return null;
    }
    if (entries == null || entries.isEmpty()) {
      return null;
    }
    List<ModelMessage> history = ConversationHistory.fold(entries);
    if (history.isEmpty()) {
      return null;
    }
    // 手动压缩压到「最小保留预算」：保留最近的若干轮以便对话能续上，其余全部摘要。
    //
    // **2026-10-13 修正**：原实现取 autoBudget/4，而 autoBudget 与窗口线性相关——
    // 200K 窗口保留 33K token、1M 窗口保留 193K token（19.3%）。实测反馈「手动压缩
    // 感觉没压多少」就是这个放大效应：大窗口下压完仍留一大截。
    // 改为**固定上限**（对齐 cc-haha 的 /compact 语义——那是全量压缩，只保留摘要 +
    // 最近少量上下文）：保留 min(autoBudget/4, MANUAL_KEEP_TOKENS)。
    // 仍留一个下限意义：完全不留最近上下文会让模型立刻丢失用户正在做的事。
    final int MANUAL_KEEP_TOKENS = 8192;
    int autoBudget = ConversationCompaction.historyBudget(config, 0);
    int keepBudget =
        autoBudget == Integer.MAX_VALUE
            ? MANUAL_KEEP_TOKENS
            : Math.max(1, Math.min(autoBudget / 4, MANUAL_KEEP_TOKENS));
    ConversationCompaction.Selection selection =
        ConversationCompaction.select(entries, keepBudget);
    if (selection.isEmpty()) {
      return null;
    }
    ContextCompactor.Summarizer summarizer = buildSummarizer(config);
    if (summarizer == null) {
      return null;
    }
    String summary = ContextCompactor.compact(selection.getMessages(), summarizer);
    if (summary == null || summary.trim().isEmpty()) {
      return null;
    }
    try {
      conversationStore.append(
          conversationId,
          CompactionEntry.create(
              null, System.currentTimeMillis(), summary.trim(), selection.getUpToOrdinal()));
    } catch (IOException e) {
      ErrorLog.record("agent", "手动压缩写入失败", e, null);
      return null;
    }
    // 结果提示带上压缩前后对比：此前只写「X 条消息 → 摘要 Y token」，用户不知道
    // 总共压掉了多少、还剩多少——「感觉没压多少」有一部分就是无从判断。
    int beforeTokens = TokenEstimator.estimate(history);
    int afterTokens;
    try {
      afterTokens =
          TokenEstimator.estimate(summary)
              + TokenEstimator.estimate(
                  ConversationHistory.fold(conversationStore.read(conversationId)));
    } catch (IOException | RuntimeException e) {
      // 对比只是提示信息，读不出来就退回旧格式，不影响压缩本身已成功的事实。
      afterTokens = -1;
    }
    if (afterTokens < 0) {
      return selection.getMessages().size()
          + " 条消息 → 摘要 "
          + TokenEstimator.estimate(summary)
          + " token";
    }
    int savedPercent =
        beforeTokens > 0
            ? (int) Math.round((1.0 - (double) afterTokens / beforeTokens) * 100)
            : 0;
    return selection.getMessages().size()
        + " 条消息 → 摘要 "
        + TokenEstimator.estimate(summary)
        + " token（约 "
        + beforeTokens
        + " → "
        + afterTokens
        + " token，-"
        + Math.max(0, savedPercent)
        + "%）";
  }

  /** 旁路请求和窗口估算与主会话使用同一套服务商、模型及请求头配置。 */
  ModelConfig resolveCurrentModelConfig() {
    try {
      Agents agents = new Agents(appContext);
      String providerId = agents.getProvider();
      String modelId = agents.getAgent();
      if (providerId == null || providerId.isEmpty() || modelId == null || modelId.isEmpty()) {
        return null;
      }
      AgentModelConfigs.ProviderEndpoint endpoint =
          AgentModelConfigs.endpointFor(providerId, customBaseUrlFor(appContext, providerId));
      if (endpoint == null) {
        return null;
      }
      return AgentModelConfigs.build(
          endpoint, modelId, DEFAULT_TOOL_CALL_LIMIT, ProviderConfig.SLOT_MAIN);
    } catch (RuntimeException e) {
      return null;
    }
  }

  /**
   * 若历史已超硬阈值，摘要最旧的一段并追加压缩条目。
   *
   * <p>摘要结果**必须落盘**：{@link ConversationHistory#fold} 靠 {@code CompactionEntry}
   * 跳过被覆盖的条目，只把摘要放进历史。不落盘的话下次运行会重新摘要同一段——
   * 每次都要付一次模型调用，且摘要会越来越长。
   *
   * <p>失败一律静默降级为不压缩：压缩是优化，不能因为它失败让用户发不出消息。
   */
  private void maybeCompact(
      ConversationPersistingListener persistingListener,
      List<ConversationLog.EntryLocation> entries,
      List<ModelMessage> history,
      ModelConfig config,
      int overhead) {
    if (entries == null || entries.isEmpty() || history.isEmpty()) {
      return;
    }
    TokenUsageTracker tracker =
        new TokenUsageTracker(ConversationCompaction.contextSizeOf(config));
    tracker.record(overhead + TokenEstimator.estimate(history), 0);
    if (!tracker.shouldHardCompact()) {
      return;
    }

    int budget = ConversationCompaction.historyBudget(config, overhead);
    ConversationCompaction.Selection selection = ConversationCompaction.select(entries, budget);
    if (selection.isEmpty()) {
      return;
    }

    ContextCompactor.Summarizer summarizer = buildSummarizer(config);
    if (summarizer == null) {
      return;
    }
    String summary = ContextCompactor.compact(selection.getMessages(), summarizer);
    if (summary == null || summary.trim().isEmpty()) {
      return;
    }

    persistingListener.appendEntry(
        CompactionEntry.create(
            null, System.currentTimeMillis(), summary.trim(), selection.getUpToOrdinal()));

    // 压缩是有损的：必须让用户看到"模型已经看不到某些早期对话了"，否则会困惑于
    // 模型为何遗忘先前说过的要求。走同一事件流即可——persist() 对 CONTEXT_COMPACTED
    // 无动作（CompactionEntry 已是持久化记录），只有下游 UI 需要看到它。
    persistingListener.onEvent(
        AgentEvent.contextCompacted(
            selection.getMessages().size(), TokenEstimator.estimate(summary)));
  }

  /** web_search 的自定义 RSS 端点；空串 = 内置默认（Bing）。 */
  private String webSearchEndpoint() {
    return appContext
        .getSharedPreferences("ai_agent_tools", Context.MODE_PRIVATE)
        .getString("web_search_endpoint", "");
  }

  /** web_search 端点的可选密钥；空串 = 不带 key。 */
  private String webSearchApiKey() {
    return appContext
        .getSharedPreferences("ai_agent_tools", Context.MODE_PRIVATE)
        .getString("web_search_api_key", "");
  }

  /**
   * mid-run 自动压缩开关：读共享偏好 {@code ai_agent_tools} 的
   * {@code mid_run_compact_enabled}（默认开）。关闭 = 回到只有逐轮裁剪的旧行为。
   */
  private boolean midRunCompactEnabled() {
    return appContext
        .getSharedPreferences("ai_agent_tools", Context.MODE_PRIVATE)
        .getBoolean("mid_run_compact_enabled", true);
  }

  /** 用量统计（懒加载；内部只是 SharedPreferences 封装，轻量可重复创建）。 */
  private UsageStatsStore usageStats() {
    if (usageStatsStore == null) {
      usageStatsStore = new UsageStatsStore(appContext);
    }
    return usageStatsStore;
  }

  private UsageStatsStore usageStatsStore;

  /**
   * 摘要用的模型调用。
   *
   * <p>用独立的压缩模型（若配置了且非自动）而不是主模型：摘要任务简单，用小模型省钱；
   * 但同一会话的摘要风格应稳定，因此只在配置明确指定时才换模型。
   */
  private ContextCompactor.Summarizer buildSummarizer(ModelConfig config) {
    if (config == null) {
      return null;
    }
    final ModelClient client = new ModelClient();
    final ModelConfig summarizerConfig = config.withModelId(config.getEffectiveCompressionModelId());
    return prompt -> {
      List<ModelMessage> messages = new ArrayList<>();
      messages.add(new UserModelMessage(prompt));
      ModelCompletionResponse response =
          client.complete(summarizerConfig, messages);
      return response == null ? null : response.getText();
    };
  }

  /**
   * @return 当前会话 id；若尚无会话则新建一个。
   *
   * <p>无工作区时 cwd 记为**空串**而不是抛异常或跳过：没有打开项目也能用 AI 助手
   * （问纯知识问题、看代码片段），此时会话不属于任何项目。空 cwd 的会话不会被
   * {@code restoreMostRecentConversation} 的 cwd 匹配命中，这是**有意**的——它本就
   * 不属于任何项目，重开项目时不该被自动续接。原先是直接 {@code workspace.getAbsolutePath()}
   * 解引用，未打开项目时会抛 NPE（{@code newConversation()} 有守卫，这里漏了）。
   */
  private String ensureConversation() {
    return ensureConversation(null);
  }

  /**
   * @param requested 期望的会话 id；非空且存在时直接用它（多会话并行时由视图显式指定）。
   *     为 null 或已失效时回退到当前活动会话，再没有才新建。
   * @return 会话 id；新建落盘失败时返回空串（退化为无历史的内存会话）
   */
  private String ensureConversation(String requested) {
    if (requested != null && !requested.isEmpty() && conversationStore.exists(requested)) {
      return requested;
    }
    String existing = activeConversationId;
    if (existing != null && conversationStore.exists(existing)) {
      return existing;
    }
    try {
      ConversationSummary created =
          conversationStore.create(
              null,
              workspace == null ? "" : workspace.getAbsolutePath(),
              "",
              settings.getPermissionMode());
      activeConversationId = created.getId();
      persistActiveConversation();
      return created.getId();
    } catch (IOException e) {
      // 落盘失败不应阻断对话本身——退化为无历史的内存会话。
      return "";
    }
  }

  /**
   * 读取既有会话的全部条目。
   *
   * <p>读取失败时返回空列表：宁可丢掉上下文，也不该让用户发不出消息。
   *
   * <p>返回**条目**而非折叠后的消息：压缩需要按序号决定边界，而序号只存在于条目层。
   */
  private List<ConversationLog.EntryLocation> loadEntries(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return new ArrayList<>();
    }
    try {
      return conversationStore.read(conversationId);
    } catch (IOException | RuntimeException e) {
      return new ArrayList<>();
    }
  }

  /**
   * 事件落盘监听器：把事件流写进会话日志并向下游转发。
   *
   * <p>实现已提取到 {@link ConversationPersistingListener}——子代理要用**同一套**逻辑
   * 写进它自己的会话（见该类注释）。这里保留字段的原有类型与用法，避免改动订阅、
   * 快照等既有的接线。
   */

  /**
   * 请求取消指定会话正在执行的循环。
   *
   * <p>按会话 id 精确取消：并发多个会话时，停当前显示的会话不该误杀后台会话。
   * 会话 id 为空（未开始任何会话）或该会话没在跑时是 no-op。
   */
  public void cancel(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()) {
      return;
    }
    ModelCancellationToken cancellation = activeCancellations.get(conversationId);
    if (cancellation != null) {
      synchronized (cancellation) {
        cancellation.cancel();
      }
    }
  }

  /** 取消当前活动会话的循环。等价于 {@code cancel(activeConversationId)}。 */
  public void cancel() {
    cancel(activeConversationId);
  }

  /**
   * 取消**所有**正在运行的会话。
   *
   * <p>用途：息屏后用户从保活通知点「停止」——此时界面不可见，用户看不到当前是哪个
   * 会话在跑，也没有「切换会话」的入口，因此停止必须是全局的（与界面内「停止」按钮
   * 按会话精确取消不同，见 {@link #cancel(String)}）。
   *
   * <p>遍历键的快照而非直接迭代 map：{@code cancel} 会让运行线程走到 finally 并
   * 移除自己的键，直接迭代 ConcurrentHashMap 的实时视图虽不抛异常，但可能漏掉
   * 遍历期间新登记的运行。快照语义下「点停止那一刻正在跑的都停掉」是明确且足够的。
   */
  public void cancelAll() {
    for (String id : new java.util.ArrayList<>(activeCancellations.keySet())) {
      cancel(id);
    }
  }

  /**
   * 停止所有后台 shell 任务（{@code shell_execute run_in_background}）。
   *
   * <p>与 {@link #cancelAll} 一起由保活通知的「停止」按钮调用：用户要的是「别再跑了」，
   * 而后台任务能独立于 agent 运行存活（正是它们需要单独的保活名额的原因），
   * 只取消运行会让这些任务继续跑下去。
   */
  public void stopAllBackgroundTasks() {
    for (BackgroundShellRunner runner : backgroundRunners.values()) {
      runner.stopAll();
    }
  }

  /**
   * 解析本次运行实际作用的项目目录。
   *
   * <p><b>为什么工具的工作区必须跟随会话、而不是跟随视图的 {@link #workspace}</b>：
   * 会话列表是全局的，用户可以从当前项目里打开一条属于别的项目的会话。此前 {@code run()}
   * 无条件用视图的 workspace，于是「历史属于 A 项目、工具却作用于 B 项目」——文件被写到
   * 错误的项目里。跨项目确认弹框只能提醒，拦不住这条数据损坏路径。
   *
   * <p>会话的 cwd 存在 {@link com.tom.rv2ide.ai.agent.conversation.SessionMetaEntry} 里，
   * 因此这里以它为准：会话属于哪个项目，工具就作用于哪个项目。这同时让「跨项目保护」
   * 从「弹框阻止」升级为「按会话正确归属」——不再需要拦截用户。
   *
   * <p>会话没有 cwd（未打开项目时建的纯问答会话）时回退到视图工作区，保持旧行为。
   *
   * <p><b>会话有 cwd、但目录已不存在时返回 null，不回退视图工作区</b>：那正是「历史属于
   * A、工具却作用于 B」的数据损坏路径。跨项目确认框已被移除（改为「按会话正确归属」），
   * 因此这里不能再悄悄把工具指向另一个项目——宁可报错让用户显式处理。
   *
   * @return 本次运行的工作区；会话绑定的目录失效或两者都不可用时返回 null（调用方报错）
   */
  private File resolveRunWorkspace(String conversationId) {
    String cwd = cwdOf(conversationId);
    if (cwd != null && !cwd.isEmpty()) {
      File dir = new File(cwd);
      if (dir.isDirectory()) {
        return dir;
      }
      // 会话绑定的项目目录已被删除/移动。不能回退到视图工作区（见 KDoc）。
      return null;
    }
    return null;
  }

  /**
   * 编辑器**当前打开**的项目根路径；未打开项目时返回空串。
   *
   * <p>与 {@link #resolveRunWorkspace} 的区别：那个是「本次运行该作用于哪个项目」
   * （会话绑定优先），这个是「编辑器此刻打开的是哪个项目」（构建服务的实际归属）。
   * 两者不一致时构建类工具必须拒绝执行——构建服务是全局单例，只服务后者。
   *
   * <p>取值经 {@code IProjectManager}：与 {@code ReportedBuildVariantPort} 同一来源，
   * 两处判定不会漂移。任何异常按「未打开项目」处理（不阻断运行）。
   */
  private String currentOpenProjectPath() {
    try {
      File dir =
          com.tom.rv2ide.projects.IProjectManager.getInstance().getProjectDirOrNull();
      return dir == null ? "" : dir.getAbsolutePath();
    } catch (RuntimeException e) {
      return "";
    }
  }

  /**
   * 读取会话绑定的 cwd；读不到返回 null。
   *
   * <p>只读**这一个**会话文件（首条 {@code SessionMetaEntry} 就带 cwd），而不是遍历
   * 全部会话做 O(n) 次文件读——本方法在每次 run 前都会调用。
   */
  private String cwdOf(String conversationId) {
    if (conversationId == null || conversationId.isEmpty()
        || !conversationStore.exists(conversationId)) {
      return null;
    }
    try {
      List<ConversationLog.EntryLocation> entries = conversationStore.read(conversationId);
      if (entries.isEmpty()) return null;
      return com.tom.rv2ide.ai.agent.conversation.ConversationReducer
          .summarize(conversationId, entries).getCwd();
    } catch (IOException | RuntimeException e) {
      // 读取失败不授权任何工作区。
    }
    return null;
  }

  private com.tom.rv2ide.ai.tool.DiffRecorder newDiffRecorder() {
    return new com.tom.rv2ide.ai.tool.DiffRecorder(diffStore);
  }

  /** git 凭据/身份的懒加载缓存。见 {@link #gitPrefs()}。 */
  private volatile com.tom.rv2ide.utils.PreferencesManager gitPrefsCache;

  /** 云编译 token 存储的懒加载缓存。见 {@link #cloudBuildTokenStore()}。 */
  private volatile com.tom.rv2ide.cloudbuild.CloudBuildTokenStore cloudBuildTokenStoreCache;

  /**
   * 云编译 token 存储的懒加载持有者（首次访问时构造并缓存）。
   *
   * <p><b>为什么懒加载</b>：与 {@link #gitPrefs()} 同一原因——构造时会创建
   * {@code EncryptedSharedPreferences}（keystore I/O + 主密钥生成），而
   * {@code buildRegistry} 在 UI 线程被调用，不该在那里做盘上操作；且大多数运行
   * 不碰云编译。真正的读取发生在工具执行时（IO 线程）。
   */
  private com.tom.rv2ide.cloudbuild.CloudBuildTokenStore cloudBuildTokenStore() {
    com.tom.rv2ide.cloudbuild.CloudBuildTokenStore cached = cloudBuildTokenStoreCache;
    if (cached == null) {
      synchronized (this) {
        cached = cloudBuildTokenStoreCache;
        if (cached == null) {
          cached = new com.tom.rv2ide.cloudbuild.CloudBuildTokenStore(appContext);
          cloudBuildTokenStoreCache = cached;
        }
      }
    }
    return cached;
  }

  /**
   * git 凭据/身份的懒加载持有者（首次访问时构造并缓存）。
   *
   * <p><b>为什么懒加载</b>：{@code PreferencesManager} 构造时会创建
   * {@code EncryptedSharedPreferences}（keystore I/O + 主密钥生成），而
   * {@link #buildRegistry()} 会在 UI 线程被调用（悬浮助手挂载时查工具分类色）。
   * 在 UI 线程做盘上操作是 ANR 风险；且大多数运行根本不碰 git 写操作，
   * 提前构造纯属浪费。真正的读取发生在工具执行时（IO 线程），代价可忽略。
   *
   * <p>双重检查锁定：一次 commit 会连续读作者名/邮箱/用户名/密码四次，
   * 不做缓存就会构造四次 EncryptedSharedPreferences（每次都有 keystore I/O）。
   */
  private com.tom.rv2ide.utils.PreferencesManager gitPrefs() {
    com.tom.rv2ide.utils.PreferencesManager cached = gitPrefsCache;
    if (cached == null) {
      synchronized (this) {
        cached = gitPrefsCache;
        if (cached == null) {
          cached = new com.tom.rv2ide.utils.PreferencesManager(appContext);
          gitPrefsCache = cached;
        }
      }
    }
    return cached;
  }
}
