package com.tom.rv2ide.ai.agent.conversation;

import org.json.JSONException;
import org.json.JSONObject;

/** 用户确认的项目变更；追加记录，不改写创建元数据或对话历史。 */
public final class WorkspaceBindingEntry extends ConversationEntry {
  static final String FIELD_CWD = "cwd";
  private final String cwd;

  public WorkspaceBindingEntry(String uuid, String parentUuid, long timestamp, String cwd) {
    super(uuid, parentUuid, timestamp);
    this.cwd = cwd;
  }

  @Override
  public Type getType() {
    return Type.WORKSPACE_BINDING;
  }

  public String getCwd() {
    return cwd;
  }

  @Override
  protected void writeFields(JSONObject json) throws JSONException {
    json.put(FIELD_CWD, cwd);
  }
}
