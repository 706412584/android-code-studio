package com.tom.rv2ide.ai.tool;

import com.tom.rv2ide.ai.tool.api.ErrorLogRedactor;
import java.io.IOException;
import org.json.JSONException;
import org.json.JSONObject;

/** 私有会话日志的可靠追加端口；成功返回必须意味着已经完成持久化屏障。 */
public interface ToolExecutionAuditPort {
  void appendDurable(Event event) throws IOException;

  enum Stage {
    REQUESTED, APPROVED, DENIED, DISPATCHING, BACKGROUND_STARTED, FINISHED, RECOVERY_ACKNOWLEDGED;

    public boolean isTerminal() {
      return this == DENIED || this == FINISHED;
    }
  }

  /** 不可变事件。details 只容纳执行元数据，不接受模型请求头或配置对象。 */
  final class Event {
    private final String executionId;
    private final String parentExecutionId;
    private final String conversationId;
    private final String runId;
    private final String processInstanceId;
    private final String callId;
    private final String toolName;
    private final long timestamp;
    private final Stage stage;
    private final String details;

    public Event(String executionId, String parentExecutionId, String conversationId,
        String runId, String processInstanceId, String callId, String toolName,
        long timestamp, Stage stage, JSONObject details) {
      if (executionId == null || executionId.isEmpty() || stage == null) {
        throw new IllegalArgumentException("执行事件缺少标识或阶段");
      }
      this.executionId = executionId;
      this.parentExecutionId = value(parentExecutionId);
      this.conversationId = value(conversationId);
      this.runId = value(runId);
      this.processInstanceId = value(processInstanceId);
      this.callId = value(callId);
      this.toolName = value(toolName);
      this.timestamp = timestamp;
      this.stage = stage;
      // 在字段级脱敏与限长，避免截断 JSON 后失去可解析性。
      JSONObject safe = new JSONObject();
      if (details != null) {
        java.util.Iterator<String> keys = details.keys();
        int count = 0;
        int remaining = 24576;
        while (keys.hasNext() && count++ < 24 && remaining > 0) {
          String key = keys.next();
          Object item = details.opt(key);
          if (item instanceof Number || item instanceof Boolean) {
            safe.put(key, item);
          } else if (item != null && item != JSONObject.NULL) {
            String text = ErrorLogRedactor.redact(String.valueOf(item));
            int limit = Math.min(16384, remaining);
            safe.put(key, text.length() > limit
                ? text.substring(0, limit) + "\n[记录已截断]" : text);
            remaining -= Math.min(text.length(), limit);
          }
        }
      }
      this.details = safe.toString();
    }

    public String getExecutionId() { return executionId; }
    public String getParentExecutionId() { return parentExecutionId; }
    public String getConversationId() { return conversationId; }
    public String getRunId() { return runId; }
    public String getProcessInstanceId() { return processInstanceId; }
    public String getCallId() { return callId; }
    public String getToolName() { return toolName; }
    public long getTimestamp() { return timestamp; }
    public Stage getStage() { return stage; }
    public JSONObject getDetails() { return new JSONObject(details); }

    public JSONObject toJson() throws JSONException {
      return new JSONObject()
          .put("executionId", executionId).put("parentExecutionId", parentExecutionId)
          .put("conversationId", conversationId).put("runId", runId)
          .put("processInstanceId", processInstanceId).put("callId", callId)
          .put("toolName", toolName).put("timestamp", timestamp)
          .put("stage", stage.name()).put("details", new JSONObject(details));
    }

    public static Event fromJson(JSONObject json) throws JSONException {
      Stage stage;
      try {
        stage = Stage.valueOf(json.getString("stage"));
      } catch (IllegalArgumentException e) {
        throw new JSONException("未知执行阶段");
      }
      String id = json.getString("executionId");
      if (id.isEmpty()) throw new JSONException("执行标识为空");
      return new Event(id, json.optString("parentExecutionId"),
          json.optString("conversationId"), json.optString("runId"),
          json.optString("processInstanceId"), json.optString("callId"),
          json.optString("toolName"), json.getLong("timestamp"), stage,
          json.optJSONObject("details"));
    }

    private static String value(String value) { return value == null ? "" : value; }
  }
}
