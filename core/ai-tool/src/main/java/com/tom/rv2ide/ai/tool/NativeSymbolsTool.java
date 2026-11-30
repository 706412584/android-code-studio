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

package com.tom.rv2ide.ai.tool;

import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolDisplayCategory;
import com.tom.rv2ide.ai.tool.api.ToolNames;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.File;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;

/**
 * ELF 元数据：header / sections / segments / symbols / needed。
 *
 * <p>纯 Java 读取小端 ELF32/64，不启动外部进程。
 */
public final class NativeSymbolsTool extends BaseTool {

  private static final int MAX_OUTPUT_CHARS = 12 * 1024;
  private static final int MAX_SYMBOL_LINES = 400;
  private static final int MAX_SECTION_LINES = 200;

  @Override
  public String getName() {
    return ToolNames.NATIVE_SYMBOLS;
  }

  @Override
  public String getDescription() {
    return "离线读取工作区内最大 32 MiB 的小端 ELF32/64 文件。"
        + "symbols（默认）列定义和未定义符号；header 看架构/类型/入口；"
        + "needed 看 DT_NEEDED 依赖；sections 看区段；segments 看段表。不支持大端。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.READ;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.READ;
  }

  @Override
  public boolean isAllowedInReadonlyMode() {
    return true;
  }

  @Override
  public JSONObject getParameters() throws org.json.JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put("file_path", new JSONObject().put("type", "string").put("description", "ELF/.so 路径"))
                .put(
                    "action",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "symbols（默认）/ header / needed / sections / segments")))
        .put("required", new org.json.JSONArray().put("file_path"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    String filePath = input.optString("file_path", "").trim();
    if (filePath.isEmpty()) {
      return error("file_path 不能为空");
    }
    String action = input.optString("action", "symbols").trim().toLowerCase(Locale.ROOT);
    switch (action) {
      case "symbols":
      case "header":
      case "needed":
      case "sections":
      case "segments":
        break;
      default:
        return error("未知 action：" + action + "。可选 symbols / header / needed / sections / segments。");
    }
    try {
      File file = FileToolPathPolicy.resolve(context, filePath);
      if (!file.isFile()) {
        return error("不是可读文件：" + filePath);
      }
      ToolContext.CancellationSignal cancel = context.getCancellation();
      byte[] data = ParseUtil.readFile(file, ElfFile.MAX_FILE_BYTES, cancel);
      if (!ElfFile.hasMagic(data)) {
        return error("不是 ELF 文件：" + filePath);
      }
      if (data.length >= 16 && data[5] == 2) {
        return error("不支持大端 ELF；仅离线解析小端 ELF32/64。");
      }
      ElfFile elf = ElfFile.parse(data, action.equals("symbols"));
      ParseUtil.checkCancelled(cancel);
      return elf == null ? error("ELF 头或表损坏，或使用了未支持的布局。") : ok(format(elf, action));
    } catch (IOException e) {
      return error("读取 ELF 失败：" + e.getMessage());
    }
  }

  private String format(ElfFile elf, String action) {
    switch (action) {
      case "header":
        return formatHeader(elf);
      case "needed":
        return formatNeeded(elf);
      case "sections":
        return formatSections(elf);
      case "segments":
        return formatSegments(elf);
      case "symbols":
      default:
        return formatSymbols(elf);
    }
  }

  private String formatHeader(ElfFile elf) {
    StringBuilder sb = new StringBuilder();
    sb.append(elf.headerLine()).append('\n');
    sb.append("flags: 0x").append(Long.toHexString(elf.flags)).append('\n');
    if (!elf.soname.isEmpty()) {
      sb.append("SONAME: ").append(elf.soname).append('\n');
    }
    if (!elf.rpath.isEmpty()) {
      sb.append("RPATH: ").append(elf.rpath).append('\n');
    }
    if (!elf.runpath.isEmpty()) {
      sb.append("RUNPATH: ").append(elf.runpath).append('\n');
    }
    if (!elf.needed.isEmpty()) {
      sb.append("DT_NEEDED: ").append(join(elf.needed)).append('\n');
    }
    if (elf.dynamicIncomplete) {
      sb.append("动态表: 解析不完整\n");
    }
    return appendTruncated(sb.toString(), MAX_OUTPUT_CHARS);
  }

  private String formatNeeded(ElfFile elf) {
    StringBuilder sb = new StringBuilder();
    if (!elf.hasDynamic) {
      sb.append("动态表: 未找到 SHT_DYNAMIC 或 PT_DYNAMIC\n");
    } else {
      sb.append(elf.dynamicIncomplete ? "动态表: 解析不完整\n" : "动态表: 已解析\n");
    }
    if (elf.needed.isEmpty()) {
      sb.append(elf.dynamicIncomplete ? "DT_NEEDED: 未能确认\n" : "DT_NEEDED: 无\n");
    } else {
      sb.append("DT_NEEDED (").append(elf.needed.size()).append("):\n");
      for (String lib : elf.needed) {
        sb.append("  ").append(lib).append('\n');
      }
    }
    if (!elf.soname.isEmpty()) {
      sb.append("SONAME: ").append(elf.soname).append('\n');
    }
    return appendTruncated(sb.toString(), MAX_OUTPUT_CHARS);
  }

  private String formatSections(ElfFile elf) {
    StringBuilder sb = new StringBuilder();
    sb.append(elf.headerLine()).append('\n');
    sb.append("区段 (").append(elf.sections.size()).append("):\n");
    int count = 0;
    for (int i = 0; i < elf.sections.size() && count < MAX_SECTION_LINES; i++, count++) {
      ElfFile.Section s = elf.sections.get(i);
      sb.append(String.format(java.util.Locale.ROOT,
          "  [%d] %-20s %-10s %-4s addr=0x%x off=0x%x size=0x%x\n",
          i, s.name.isEmpty() ? "-" : s.name, elf.sectionTypeName(s.type),
          elf.sectionFlags(s.flags), s.addr, s.offset, s.size));
    }
    if (elf.sections.size() > MAX_SECTION_LINES) {
      sb.append("  ... 省略 ").append(elf.sections.size() - MAX_SECTION_LINES).append(" 个区段\n");
    }
    return appendTruncated(sb.toString(), MAX_OUTPUT_CHARS);
  }

  private String formatSegments(ElfFile elf) {
    StringBuilder sb = new StringBuilder();
    sb.append(elf.headerLine()).append('\n');
    sb.append("段 (").append(elf.segments.size()).append("):\n");
    int count = 0;
    for (ElfFile.Segment s : elf.segments) {
      if (count++ >= MAX_SECTION_LINES) {
        break;
      }
      sb.append(String.format(java.util.Locale.ROOT,
          "  %-12s flags=%s off=0x%x vaddr=0x%x filesz=0x%x memsz=0x%x align=0x%x\n",
          elf.segmentTypeName(s.type), elf.segmentFlags(s.flags), s.offset, s.vaddr, s.filesz,
          s.memsz, s.align));
    }
    if (elf.segments.size() > MAX_SECTION_LINES) {
      sb.append("  ... 省略 ").append(elf.segments.size() - MAX_SECTION_LINES).append(" 个段\n");
    }
    return appendTruncated(sb.toString(), MAX_OUTPUT_CHARS);
  }

  private String formatSymbols(ElfFile elf) {
    List<ElfFile.Symbol> defined = new ArrayList<>();
    List<ElfFile.Symbol> undefined = new ArrayList<>();
    for (ElfFile.Symbol s : elf.symbols) {
      if (s.name.isEmpty()) {
        continue;
      }
      if (s.defined()) {
        defined.add(s);
      } else {
        undefined.add(s);
      }
    }
    StringBuilder sb = new StringBuilder();
    sb.append(elf.headerLine()).append('\n');
    if (elf.sections.isEmpty()) {
      return sb.append("没有区段表，无法读取 .dynsym/.symtab；可用 needed 查询动态依赖。\n").toString();
    }
    sb.append("符号: 定义 ").append(defined.size()).append(", 未定义 ").append(undefined.size())
        .append('\n');
    int lines = 0;
    sb.append("定义（含非导出符号）:\n");
    for (ElfFile.Symbol s : defined) {
      if (lines++ >= MAX_SYMBOL_LINES) {
        break;
      }
      sb.append(String.format(java.util.Locale.ROOT,
          "  0x%x %6d %-8s %-7s %s\n",
          s.value, s.size, elf.symbolTypeName(s.info), elf.symbolBindName(s.info), s.name));
    }
    lines = 0;
    sb.append("未定义/导入:\n");
    for (ElfFile.Symbol s : undefined) {
      if (lines++ >= MAX_SYMBOL_LINES) {
        break;
      }
      sb.append(String.format(java.util.Locale.ROOT,
          "  %-8s %-7s %s\n", elf.symbolTypeName(s.info), elf.symbolBindName(s.info), s.name));
    }
    if (defined.size() > MAX_SYMBOL_LINES || undefined.size() > MAX_SYMBOL_LINES) {
      sb.append("... 每类最多列出 ").append(MAX_SYMBOL_LINES).append(" 条\n");
    }
    if (elf.symbolsLimited) {
      sb.append("符号解析不完整：部分条目损坏或超过读取上限。\n");
    }
    return appendTruncated(sb.toString(), MAX_OUTPUT_CHARS);
  }

  private static String join(List<String> values) {
    StringBuilder sb = new StringBuilder();
    for (String value : values) {
      if (sb.length() > 0) {
        sb.append(", ");
      }
      sb.append(value);
    }
    return sb.toString();
  }

  private static String appendTruncated(String value, int max) {
    return ReverseToolSupport.truncate(value, max);
  }
}
