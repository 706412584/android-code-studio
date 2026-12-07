package com.tom.rv2ide.ai.agent.conversation;

import com.tom.rv2ide.ai.tool.ToolExecutionAuditPort;
import org.json.JSONException;
import org.json.JSONObject;

/** 与工具对话分离的执行事实，不因拒绝重试、上下文压缩而被隐藏或改写。 */
public final class ToolExecutionEntry extends ConversationEntry {
  static final String FIELD_EVENT = "event";
  private final ToolExecutionAuditPort.Event event;

  public ToolExecutionEntry(String uuid, String parentUuid, ToolExecutionAuditPort.Event event) {
    super(uuid, parentUuid, event.getTimestamp());
    this.event = event;
  }

  public static ToolExecutionEntry create(ToolExecutionAuditPort.Event event) {
    return new ToolExecutionEntry(null, null, event);
  }

  public ToolExecutionAuditPort.Event getEvent() { return event; }

  @Override public Type getType() { return Type.TOOL_EXECUTION; }

  @Override protected void writeFields(JSONObject json) throws JSONException {
    json.put(FIELD_EVENT, event.toJson());
  }
}
