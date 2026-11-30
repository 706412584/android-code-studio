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
import java.io.FileInputStream;
import java.io.IOException;
import java.util.Arrays;
import org.json.JSONObject;

/** 只读取文件前缀，按内容识别格式而非按扩展名猜测。 */
public final class FileTypeTool extends BaseTool {

  private static final int MAX_PREFIX_BYTES = 4096;

  @Override
  public String getName() {
    return ToolNames.FILE_TYPE;
  }

  @Override
  public String getDescription() {
    return "离线识别工作区文件格式。只读取前 4096 字节，按内容识别 ELF、PE、ZIP 等格式，不依赖扩展名。"
        + "小端 ELF 附带架构、类型和入口；依赖请用 native_symbols。";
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
  public boolean isConcurrencySafe() {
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
                    "file_path",
                    new JSONObject().put("type", "string").put("description", "文件路径")))
        .put("required", new org.json.JSONArray().put("file_path"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    String filePath = input.optString("file_path", "").trim();
    if (filePath.isEmpty()) {
      return error("file_path 不能为空");
    }
    File file;
    byte[] head;
    try {
      file = FileToolPathPolicy.resolve(context, filePath);
      if (!file.isFile()) {
        return error("不是可读文件：" + filePath);
      }
      ParseUtil.checkCancelled(context.getCancellation());
      head = readPrefix(file);
    } catch (IOException e) {
      return error("读取失败：" + e.getMessage());
    }
    BinaryFileType.Info info = BinaryFileType.detect(head, file.getName());
    StringBuilder sb = new StringBuilder();
    sb.append("文件: ").append(file.getAbsolutePath()).append('\n');
    sb.append("大小: ").append(file.length()).append(" 字节\n");
    sb.append("类型: ").append(info.name);
    if (!info.mime.isEmpty()) {
      sb.append("  (").append(info.mime).append(')');
    }
    sb.append('\n');
    if (!info.message.isEmpty()) {
      sb.append("magic: ").append(info.message).append('\n');
    }
    if (!info.elfHeader.isEmpty()) {
      sb.append("ELF: ").append(info.elfHeader).append('\n');
    }
    if (!info.note.isEmpty()) {
      sb.append("说明: ").append(info.note).append('\n');
    }
    return ok(sb.toString());
  }

  private static byte[] readPrefix(File file) throws IOException {
    byte[] buffer = new byte[MAX_PREFIX_BYTES];
    try (FileInputStream in = new FileInputStream(file)) {
      int read = 0;
      while (read < buffer.length) {
        int count = in.read(buffer, read, buffer.length - read);
        if (count < 0) {
          break;
        }
        read += count;
      }
      return read == buffer.length ? buffer : Arrays.copyOf(buffer, read);
    }
  }
}
