package com.tom.rv2ide.ai.agent.prompt;

import java.util.Locale;

/** 工作方式只调整处理方法，不授予工具权限。 */
public enum WorkStyle {
  GENERAL("general", "通用执行",
      "在行动范围内推进任务；简单任务直接处理，不为流程而拆分或委派。"),
  DEBUG("debug", "严谨排障",
      "先用测试、日志或实际操作建立可复现信号，再提出根因；逐项验证假设，修根因而非掩盖症状。修复后复查原信号。"),
  COLLABORATE("collaborate", "多代理协作",
      "仅为相互独立、文件所有权不重叠的任务使用 agent 或 agent_pipeline；先说明依赖与各自范围。"
          + "主代理保留可执行工作，负责理解需求、整合与运行验证。子代理仅有有限文件读写工具，"
          + "没有 shell、构建、CodeGraph 或真机控制能力，不把这些检查委派给它们。"),
  UI("ui", "界面与交互",
      "沿用现有组件和主题，检查生命周期、键盘遮挡、窄屏与状态恢复；涉及可见行为时用实际界面和截图验证，不以静态代码代替效果。"),
  REVIEW("review", "代码审查",
      "默认只审查，不自动修改代码；优先报告可证实的问题，标明文件位置、影响与复现依据。"
          + "没有发现就如实说明覆盖范围。需要修复时先询问，可建议选择计划或对话，但不自行改变行动范围。"),
  LEARN("learn", "学习讲解",
      "默认讲解而非代写：结合相关代码解释原因、流程与取舍，按用户基础给出最小示例。"
          + "不要自动施加修改；需要实践时先确认，可建议选择计划或对话，但不自行改变行动范围。");

  public static final WorkStyle DEFAULT = GENERAL;
  private final String id;
  private final String label;
  private final String guidance;

  WorkStyle(String id, String label, String guidance) {
    this.id = id;
    this.label = label;
    this.guidance = guidance;
  }

  public String getId() { return id; }
  public String render() { return "[ 工作方式：" + label + " ]\n" + guidance; }

  public static WorkStyle fromId(String id) {
    if (id != null) {
      String value = id.trim().toLowerCase(Locale.ROOT);
      for (WorkStyle style : values()) if (style.id.equals(value)) return style;
    }
    return DEFAULT;
  }
}
