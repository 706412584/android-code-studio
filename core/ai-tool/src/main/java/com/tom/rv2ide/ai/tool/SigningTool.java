/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.tool;

import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolDisplayCategory;
import com.tom.rv2ide.ai.tool.api.ToolNames;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 签名查询工具：看签名管理器里有什么、现在用的是哪个。只读。
 *
 * <p>改签名（生成、应用、取消）在 {@link SigningManageTool}，两个工具分开是为了让「看一眼」
 * 在只读模式下也能用、也不用每次确认——权限是按工具判定的，拆开才能分出轻重。
 *
 * <p>app 层能力经 {@link SigningPort} 注入（ai-tool 零 Android 依赖）。
 */
public final class SigningTool extends BaseTool {

  @Override
  public String getName() {
    return ToolNames.SIGNING;
  }

  @Override
  public String getDescription() {
    return "查看 IDE 签名管理器：有哪些签名密钥库（id、名称、别名、证书 SHA-1 指纹、有效期），"
        + "全局「当前签名」是哪个，以及当前工程有没有单独指定。"
        + "不改任何东西，也不返回密码。"
        + "release 包因为「未签名」装不上时，先用它看现状，再用 signing_manage 生成或应用签名，然后重新构建。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.READ;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.GENERIC;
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
  public JSONObject getParameters() throws JSONException {
    return new JSONObject().put("type", "object").put("properties", new JSONObject());
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    if (context == null) {
      return error("工具上下文缺失（内部错误）。");
    }
    SigningPort port = context.getSigning();
    if (port == null) {
      return error("当前环境未接入签名管理（signing 端口未注入）。");
    }
    // 工程级的指定要按「编辑器打开的那个工程」来查；会话绑定了别的项目时说不清是哪个工程，不查。
    String mismatch = context.getProjectMismatchReason();
    String projectPath = mismatch.isEmpty() ? context.getOpenProjectPath() : "";
    try {
      String report = formatLibrary(port.list(projectPath));
      return ok(mismatch.isEmpty() ? report : report + "\n\n注意：" + mismatch);
    } catch (SigningPort.Failure failure) {
      return error(failure.getUserMessage());
    }
  }

  /** 包内可见以便 JVM 单测。 */
  static String formatLibrary(SigningPort.Library library) {
    StringBuilder sb = new StringBuilder();
    if (library.getKeys().isEmpty()) {
      sb.append("签名管理器里还没有任何密钥库。");
    } else {
      sb.append("签名密钥库（").append(library.getKeys().size()).append(" 个）：");
    }
    for (SigningPort.Key key : library.getKeys()) {
      sb.append('\n');
      formatKey(sb, key, "  ");
      if (key.getId().equals(library.getActiveId())) {
        sb.append("\n  （全局当前签名）");
      }
    }
    sb.append('\n');
    if (library.getActiveId().isEmpty()) {
      sb.append("全局当前签名：未应用——没有自带签名的 release 构建不会签名，打出的 APK 装不上。");
    } else {
      sb.append("全局当前签名：")
          .append(nameOf(library, library.getActiveId()))
          .append("（对所有没有单独指定的工程生效）");
    }
    if (!library.getProjectPath().isEmpty()) {
      sb.append('\n').append("工程 ").append(library.getProjectPath()).append("：");
      String choice = library.getProjectChoice();
      if (SigningPort.Library.NONE.equals(choice)) {
        sb.append("单独指定了不签名——这个工程的 release 包不带签名。");
      } else if (SigningPort.Library.INHERIT.equals(choice)) {
        sb.append("跟随全局。");
      } else {
        sb.append("单独指定为").append(nameOf(library, choice)).append("（不跟随全局）。");
      }
    } else {
      sb.append('\n').append("当前没有打开的工程，未查看工程级的指定。");
    }
    return sb.toString();
  }

  private static void formatKey(StringBuilder sb, SigningPort.Key key, String indent) {
    sb.append(indent).append("「").append(key.getName()).append("」");
    sb.append(" id=").append(key.getId());
    sb.append(" 别名=").append(key.getAlias());
    if (!key.getStoreType().isEmpty()) {
      sb.append(" 类型=").append(key.getStoreType());
    }
    if (!key.getSha1().isEmpty()) {
      sb.append('\n').append(indent).append("证书 SHA-1: ").append(key.getSha1());
    }
    if (!key.getValidUntil().isEmpty()) {
      sb.append('\n').append(indent).append("有效期至: ").append(key.getValidUntil());
    }
    if (!key.getFile().isEmpty()) {
      sb.append('\n').append(indent).append("文件: ").append(key.getFile());
    }
  }

  private static String nameOf(SigningPort.Library library, String id) {
    for (SigningPort.Key key : library.getKeys()) {
      if (key.getId().equals(id)) {
        return "「" + key.getName() + "」";
      }
    }
    return "（id=" + id + " 的密钥库已不存在）";
  }
}
