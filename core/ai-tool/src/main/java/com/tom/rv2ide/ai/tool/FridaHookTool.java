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
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE. See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio. If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.tool;

import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolDisplayCategory;
import com.tom.rv2ide.ai.tool.api.ToolNames;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import org.json.JSONObject;

/** 保留旧调用名用于解释历史与拒绝请求；不再探测、启动或连接 Frida。 */
public final class FridaHookTool extends BaseTool {
  public FridaHookTool(ShellBackendRegistry registry) {}

  @Override public String getName() { return ToolNames.FRIDA_HOOK; }
  @Override public String getDescription() {
    return "动态注入可能影响系统核心进程，AI 路径禁止执行 Frida，包括列进程与版本探测。";
  }
  @Override public ToolCategory getCategory() { return ToolCategory.SYSTEM; }
  @Override public ToolDisplayCategory getDisplayCategory() { return ToolDisplayCategory.SHELL; }
  @Override public boolean needsConfirmation() { return true; }
  @Override public boolean isSensitiveCall(JSONObject args) { return true; }
  @Override public JSONObject getParameters() {
    return new JSONObject().put("type", "object").put("properties", new JSONObject());
  }
  @Override public ToolResult execute(JSONObject input, ToolContext context) {
    return error("动态注入可能影响系统核心进程，AI 路径禁止执行 Frida；不得改投 shell、脚本或外部服务。");
  }
}
