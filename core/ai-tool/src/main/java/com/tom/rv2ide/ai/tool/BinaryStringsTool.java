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
import java.util.List;
import org.json.JSONObject;

/** 离线提取本地构建产物中的可打印文本与文件偏移。 */
public final class BinaryStringsTool extends BaseTool {

  @Override
  public String getName() {
    return ToolNames.BINARY_STRINGS;
  }

  @Override
  public String getDescription() {
    return "离线提取工作区构建产物的可打印文本，返回文件偏移及适用的 ELF 区段。"
        + "默认扫描 ASCII 和 UTF-8；也可选择 UTF-16LE、UTF-16BE 或 all。最大文件 32 MiB。";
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
                .put("file_path", new JSONObject().put("type", "string").put("description", "二进制文件路径"))
                .put(
                    "encoding",
                    new JSONObject().put("type", "string")
                        .put("description", "默认 ascii,utf8；可选 all / ascii / utf8 / utf16le / utf16be，可逗号组合"))
                .put("min_length", new JSONObject().put("type", "integer").put("description", "最短字符数，默认 4"))
                .put("section", new JSONObject().put("type", "string").put("description", "按区段全名扫描，例如 .rodata；留空扫 ELF 的 alloc 区段，无区段表时扫 LOAD 段"))
                .put("limit", new JSONObject().put("type", "integer").put("description", "结果上限，默认 200，最大 2000")))
        .put("required", new org.json.JSONArray().put("file_path"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    String filePath = input.optString("file_path", "").trim();
    if (filePath.isEmpty()) {
      return error("file_path 不能为空");
    }
    String encoding = input.optString("encoding", "ascii,utf8").trim();
    BinaryStrings.Options options = new BinaryStrings.Options();
    options.minLength = clamp(input.optInt("min_length", 4), 1, 64);
    options.section = input.optString("section", "").trim();
    options.maxResults = clamp(input.optInt("limit", 200), 1, 2000);
    try {
      options.encodings(encoding);
      File file = FileToolPathPolicy.resolve(context, filePath);
      if (!file.isFile()) {
        return error("不是可读文件：" + filePath);
      }
      ToolContext.CancellationSignal cancellation = context.getCancellation();
      byte[] data = ParseUtil.readFile(file, ElfFile.MAX_FILE_BYTES, cancellation);
      ElfFile elf = ElfFile.parseLayout(data);
      if (elf == null && ElfFile.hasMagic(data)) {
        return error("仅支持检查布局有效的小端 ELF 文件。");
      }
      List<BinaryStrings.Entry> entries = BinaryStrings.scan(data, elf, options, cancellation);
      return ok(format(file, elf, encoding, options, entries));
    } catch (IOException | IllegalArgumentException e) {
      return error("无法提取字符串：" + e.getMessage());
    }
  }

  private static String format(File file, ElfFile elf, String encoding,
      BinaryStrings.Options options, List<BinaryStrings.Entry> entries) {
    String range = options.section;
    if (range.isEmpty()) {
      range = elf == null ? "整个文件" : elf.sections.isEmpty() ? "LOAD 段" : "alloc 区段";
    }
    StringBuilder sb = new StringBuilder();
    sb.append("文件: ").append(file.getAbsolutePath()).append('\n');
    sb.append("编码: ").append(encoding.isEmpty() ? "ascii,utf8" : encoding)
        .append(", 最短: ").append(options.minLength)
        .append(", 范围: ").append(range).append('\n');
    sb.append("结果: ").append(entries.size());
    if (entries.size() >= options.maxResults) {
      sb.append("（达到上限，可能还有更多）");
    }
    sb.append('\n');
    for (BinaryStrings.Entry entry : entries) {
      if (sb.length() >= 12 * 1024) {
        sb.append("… 已达到输出长度上限。\n");
        break;
      }
      sb.append("file=0x").append(Integer.toHexString(entry.fileOffset)).append(' ');
      if (!entry.section.isEmpty()) {
        sb.append('[').append(entry.section).append("] ");
      }
      sb.append(entry.encoding).append(" \"")
          .append(entry.text.replace("\\", "\\\\").replace("\"", "\\\""))
          .append("\"\n");
    }
    return sb.toString();
  }

  private static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }
}
