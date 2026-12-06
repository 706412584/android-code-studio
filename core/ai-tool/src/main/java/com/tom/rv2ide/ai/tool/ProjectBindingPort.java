package com.tom.rv2ide.ai.tool;

/** 仅由宿主的用户选择更新；模型不能传入目录。实例只属于一次运行。 */
public interface ProjectBindingPort {
  String getWorkspacePath();

  /** 取消、拒绝、超时返回 false；持久化成功后才更新工作目录。 */
  boolean requestBinding(String reason) throws Exception;

  /** 当前项目与工具对应的完整系统提示词，在下一轮请求前刷新。 */
  String getSystemPrompt();
}
