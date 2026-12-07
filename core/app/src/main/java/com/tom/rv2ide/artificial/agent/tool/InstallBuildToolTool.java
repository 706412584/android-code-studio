/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */
package com.tom.rv2ide.artificial.agent.tool;

import com.tom.rv2ide.ai.tool.BaseTool;
import com.tom.rv2ide.ai.tool.ToolContext;
import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolDisplayCategory;
import com.tom.rv2ide.ai.tool.api.ToolNames;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import com.tom.rv2ide.utils.FlutterMirror;
import com.tom.rv2ide.utils.HermesMirror;
import java.util.LinkedHashMap;
import java.util.Map;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 安装构建环境工具链（与「构建环境 → 工具链」同一批安装器）。
 *
 * <p><b>为什么要有这个工具</b>：RN/Flutter 构建预检会报「缺 arm64 hermesc /
 * Flutter SDK」，手动路径要用户自己去设置页找对应行。AI 助手收到错误后应能
 * 就地补全：调用本工具 → 走同一 Gitee 镜像 + sha256 校验 → 装完直接重试
 * gradle_build。用户与 AI 共享同一条真实安装链路，不存在两套环境。
 *
 * <p><b>安装动作与手动入口完全同源</b>（HermesMirror/FlutterMirror/NodeMirror），
 * 已安装的跳过（幂等），失败返回真实原因。下载量从 2MB（hermesc）到 1.3GB
 * （Flutter SDK）不等，因此 {@link #needsConfirmation()} 为 true——由现有权限
 * 层弹确认，不在这里重复实现。
 */
public final class InstallBuildToolTool extends BaseTool {

  /** 安装过程中的单行输出回调。 */
  interface OnLine {
    void accept(String line);
  }

  /** 安装动作：输出行回调 → 是否成功。全部为长耗时操作，必须异步执行。 */
  private interface Installer {
    boolean install(String arg, OnLine onLine);
  }

  /** 登记表里的一项：显示名、说明、参数说明与安装动作。 */
  private static class ToolEntry {
    final String displayName;
    final String description;
    final Installer installer;
    /** 参数含义；不需要版本参数的填 null。 */
    final String argDescription;

    ToolEntry(String displayName, String description, String argDescription, Installer installer) {
      this.displayName = displayName;
      this.description = description;
      this.argDescription = argDescription;
      this.installer = installer;
    }
  }

  private static Map<String, ToolEntry> buildToolTable() {
    Map<String, ToolEntry> table = new LinkedHashMap<>();
    // hermesc：arg = RN 版本（从工程 node_modules 读，预检文案里已带版本号）。
    table.put(
        "hermesc",
        new ToolEntry(
            "Hermes 工具链",
            "RN 的 arm64 hermesc 编译器（npm 包只带 x86-64）。构建预检报「缺少 arm64 hermesc」时安装。",
            "RN 版本号，如 0.81.4",
            new Installer() {
              @Override
              public boolean install(String version, OnLine onLine) {
                if (version == null || version.trim().isEmpty()) {
                  onLine.accept("hermesc 需要 RN 版本参数（预检错误文案里有，如 0.81.4）。");
                  return false;
                }
                return HermesMirror.INSTANCE.install(version.trim(),
                      line -> {
                        onLine.accept(line);
                        return kotlin.Unit.INSTANCE;
                      });
              }
            }));
    table.put(
        "flutter-sdk",
        new ToolEntry(
            "Flutter SDK 3.51",
            "Flutter 工程本地构建必需（debug/release APK）。下载 122MB，解压后约 1.3GB。",
            null,
            new Installer() {
              @Override
              public boolean install(String arg, OnLine onLine) {
                return FlutterMirror.INSTANCE.install(
                      line -> {
                        onLine.accept(line);
                        return kotlin.Unit.INSTANCE;
                      });
              }
            }));
    table.put(
        "node",
        new ToolEntry(
            "Node.js (Termux)",
            "RN 工程的 npm/Metro 运行时。含 npm 与配套运行库。",
            null,
            new Installer() {
              @Override
              public boolean install(String arg, OnLine onLine) {
                return com.tom.rv2ide.artificial.agent.codegraph.NodeMirror.INSTANCE
                    .install(
                      line -> {
                        onLine.accept(line);
                        return kotlin.Unit.INSTANCE;
                      });
              }
            }));
    return table;
  }

  /**
   * 可安装项登记表。key 是模型传的 tool 名。
   *
   * <p>新增可装项时在 {@link #listTools} 的输出里自动出现——描述与安装器同源，
   * 不会漂移成两套文案。
   */
  private static final Map<String, ToolEntry> TOOLS = buildToolTable();


  @Override
  public String getName() {
    return ToolNames.INSTALL_BUILD_TOOL;
  }

  @Override
  public String getDescription() {
    return "安装构建环境工具链（与「构建环境 → 工具链」同一安装器，含镜像下载与 sha256 校验）。"
        + "构建预检报缺 hermesc / Flutter SDK / Node.js 时调用安装，装完可重试构建。"
        + "已安装的会跳过。list 模式可查当前支持哪些工具。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.SYSTEM;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.GENERIC;
  }

  @Override
  public boolean needsConfirmation() {
    // 下载改变设备状态（最大 1.3GB），逐次经用户确认；确认 UI 由权限层统一提供。
    return true;
  }

  @Override
  public JSONObject getParameters() throws org.json.JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put(
                    "tool",
                    new JSONObject()
                        .put("type", "string")
                        .put(
                            "description",
                            "要安装的工具：" + String.join(" / ", TOOLS.keySet())))
                .put(
                    "version",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "hermesc 需要的 RN 版本号（如 0.81.4），其余工具忽略")))
        .put("required", new JSONArray().put("tool"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    String tool = input.optString("tool", "").trim();
    if (tool.isEmpty()) {
      return listTools();
    }
    if ("list".equals(tool)) {
      return listTools();
    }
    ToolEntry entry = TOOLS.get(tool);
    if (entry == null) {
      return error("未知工具: " + tool + "。可用：" + String.join(" / ", TOOLS.keySet()));
    }
    String version = input.optString("version", "").trim();

    StringBuilder output = new StringBuilder();
    OnLine onLine =
        line -> {
          synchronized (output) {
            output.append(line).append('\n');
            if (context != null) {
              context.reportProgress(line);
            }
          }
        };

    if (context != null) {
      context.reportProgress("安装 " + entry.displayName + "…");
    }
    boolean ok;
    try {
      ok = entry.installer.install(version, onLine);
    } catch (RuntimeException e) {
      return error("安装失败: " + e.getMessage());
    }
    String log = output.toString();
    if (ok) {
      return ok("安装完成：" + entry.displayName + "\n" + log);
    }
    return error("安装失败：" + entry.displayName + "\n" + log);
  }

  private ToolResult listTools() {
    StringBuilder sb = new StringBuilder("可安装的构建工具：\n");
    for (Map.Entry<String, ToolEntry> e : TOOLS.entrySet()) {
      sb.append("- ").append(e.getKey())
          .append("（").append(e.getValue().displayName).append("）：")
          .append(e.getValue().description).append('\n');
      if (e.getValue().argDescription != null) {
        sb.append("  参数：").append(e.getValue().argDescription).append('\n');
      }
    }
    sb.append("传 {\"tool\": \"list\"} 可再次查看本清单。");
    return ok(sb.toString());
  }
}
