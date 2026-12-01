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
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 签名管理工具：生成密钥库、把某个密钥库设为签名、取消。
 *
 * <p><b>密码不走对话</b>：工具没有密码参数，结果里也没有密码。生成的密钥库由 IDE 随机生成
 * 密码并保存，构建时直接取用；用户要备份到别处用时在 IDE 的签名管理里查看。模型、对话记录、
 * 工具结果里都不会出现发布密钥的密码。
 *
 * <p>查看现状在只读的 {@link SigningTool}；本工具只做写操作，按写类工具受限（只读模式不可用、
 * 确认模式下需用户同意）。
 */
public final class SigningManageTool extends BaseTool {

  /** 与签名管理界面一致：别名只能用字母、数字、- 和 _。 */
  static final String ALIAS_PATTERN = "[A-Za-z0-9_-]{1,64}";
  static final String DEFAULT_ALIAS = "release";
  static final int DEFAULT_VALIDITY_YEARS = 25;
  static final int MAX_VALIDITY_YEARS = 500;

  @Override
  public String getName() {
    return ToolNames.SIGNING_MANAGE;
  }

  @Override
  public String getDescription() {
    return "管理 release 包的签名（密钥库）。"
        + "action=generate：生成一个新的签名密钥库（RSA 2048，PKCS#12）。"
        + "密码由 IDE 随机生成并保存在签名管理器里——不经对话传递，参数里没有也不要编造密码；"
        + "告诉用户可在「设置 → 构建 & 运行 → 签名管理 → 详情」里查看密码并自行备份。"
        + "此前全局没有应用任何签名时，新生成的会自动成为全局当前签名。"
        + "action=apply：把 key（密钥库 id 或名称，可先用 signing 工具查看）设为签名。"
        + "action=unapply：取消签名。"
        + "scope 决定 apply / unapply 的范围：global（默认）是全局当前签名，对所有没有单独指定的工程生效；"
        + "project 只作用于编辑器当前打开的工程。"
        + "签名只影响之后的构建：工程 build.gradle 里自己配了签名的构建类型不受影响；"
        + "设置后要重新构建，已有的 APK 不会变。"
        + "发布密钥丢失后已上架的应用无法再更新，生成前先和用户确认名称等信息。"
        + "写操作，需要用户确认；只读模式下不可用。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.WRITE;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.GENERIC;
  }

  @Override
  public boolean needsConfirmation() {
    return true;
  }

  @Override
  public boolean isConcurrencySafe() {
    return false;
  }

  @Override
  public JSONObject getParameters() throws JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put(
                    "action",
                    new JSONObject()
                        .put("type", "string")
                        .put("enum", new JSONArray().put("generate").put("apply").put("unapply"))
                        .put("description", "generate=生成密钥库；apply=设为签名；unapply=取消"))
                .put(
                    "scope",
                    new JSONObject()
                        .put("type", "string")
                        .put("enum", new JSONArray().put("global").put("project"))
                        .put(
                            "description",
                            "apply / unapply 的范围：global（默认）= 全局当前签名；project = 只对编辑器当前打开的工程"))
                .put(
                    "key",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "apply 时必填：密钥库的 id 或名称（用 signing 工具查）"))
                .put(
                    "name",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "generate：在签名管理里显示的名称，默认同 alias"))
                .put(
                    "alias",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "generate：密钥别名，默认 release；只能用字母、数字、- 和 _"))
                .put(
                    "validityYears",
                    new JSONObject()
                        .put("type", "number")
                        .put("description", "generate：证书有效期（年），默认 " + DEFAULT_VALIDITY_YEARS))
                .put(
                    "commonName",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "generate：证书通用名称（CN），默认同 name"))
                .put(
                    "organization",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "generate：证书的组织（O），可省略"))
                .put(
                    "country",
                    new JSONObject()
                        .put("type", "string")
                        .put("description", "generate：证书的国家代码（C，两位字母），可省略"))
                .put(
                    "storeType",
                    new JSONObject()
                        .put("type", "string")
                        .put("enum", new JSONArray().put("pkcs12").put("jks").put("bks"))
                        .put(
                            "description",
                            "generate：密钥库格式，默认 pkcs12。jks 用于旧工具链；bks 主要给 BouncyCastle 系的工具，"
                                + "构建签名会自动使用同密钥的 PKCS#12 副本")))
        .put("required", new JSONArray().put("action"));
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
    String action = input.optString("action", "").trim().toLowerCase(Locale.US);
    String scope = input.optString("scope", "global").trim().toLowerCase(Locale.US);
    if (!scope.equals("global") && !scope.equals("project")) {
      return error("未知的 scope：\"" + scope + "\"。可用：global / project。");
    }
    String projectPath = "";
    if (scope.equals("project") && !action.equals("generate")) {
      // 工程级的指定必须落在编辑器打开的那个工程上；会话绑定了别的项目时会写错工程。
      String mismatch = context.getProjectMismatchReason();
      if (!mismatch.isEmpty()) {
        return error(mismatch);
      }
      projectPath = context.getOpenProjectPath();
      if (projectPath.isEmpty()) {
        return error("scope=project 需要编辑器里打开着工程，当前没有打开的工程。"
            + "要给所有工程设置签名请用 scope=global。");
      }
    }
    try {
      switch (action) {
        case "generate":
          return doGenerate(port, input);
        case "apply":
          return doApply(port, input, projectPath);
        case "unapply":
          return ok(formatUnapplied(port.apply("", projectPath), port.list(projectPath)));
        default:
          return error("未知 action：\"" + action + "\"。可用：generate / apply / unapply。");
      }
    } catch (SigningPort.Failure failure) {
      return error(failure.getUserMessage());
    } catch (IllegalArgumentException invalid) {
      return error(invalid.getMessage());
    }
  }

  // ---- generate ----

  private ToolResult doGenerate(SigningPort port, JSONObject input) throws SigningPort.Failure {
    String alias = input.optString("alias", "").trim();
    if (alias.isEmpty()) {
      alias = DEFAULT_ALIAS;
    }
    if (!alias.matches(ALIAS_PATTERN)) {
      throw new IllegalArgumentException("别名「" + alias + "」不合法：只能用字母、数字、- 和 _，最长 64 个字符。");
    }
    String name = input.optString("name", "").trim();
    if (name.isEmpty()) {
      name = alias;
    }
    String country = input.optString("country", "").trim().toUpperCase(Locale.US);
    if (!country.isEmpty() && !country.matches("[A-Z]{2}")) {
      throw new IllegalArgumentException("国家代码「" + country + "」不合法：必须是两位字母（如 CN）。");
    }
    String storeType = input.optString("storeType", "").trim().toLowerCase(Locale.US);
    if (storeType.isEmpty()) {
      storeType = "pkcs12";
    }
    if (!storeType.equals("pkcs12") && !storeType.equals("jks") && !storeType.equals("bks")) {
      throw new IllegalArgumentException(
          "storeType「" + storeType + "」不合法：可用 pkcs12 / jks / bks。");
    }
    SigningPort.GenerateRequest request =
        new SigningPort.GenerateRequest(
            name,
            alias,
            validityYears(input),
            input.optString("commonName", "").trim(),
            input.optString("organization", "").trim(),
            country,
            storeType);
    SigningPort.Outcome outcome = port.generate(request);
    SigningPort.Key key = outcome.getKey();
    StringBuilder sb = new StringBuilder();
    sb.append("已生成签名密钥库「").append(key.getName()).append("」（别名 ").append(key.getAlias());
    if (!key.getStoreType().isEmpty()) {
      sb.append("，格式 ").append(key.getStoreType());
    }
    if (!key.getValidUntil().isEmpty()) {
      sb.append("，证书有效期至 ").append(key.getValidUntil());
    }
    sb.append("）。\n");
    if (outcome.isApplied()) {
      sb.append("此前没有应用任何签名，它已经成为全局当前签名。\n");
    } else {
      sb.append("它还没有被应用；要用它签名请再执行 action=apply。\n");
    }
    sb.append("密码由 IDE 随机生成并保存在签名管理器里，没有经过这次对话，也不要向用户复述或猜测；")
        .append("用户要把密钥库备份到别处使用时，在「设置 → 构建 & 运行 → 签名管理 → 该签名 → 详情」里查看。\n");
    sb.append("下一步：重新构建 release，打出的 APK 会用这个密钥签名；已有的 APK 不会变。");
    return ok(sb.toString());
  }

  private static int validityYears(JSONObject input) {
    int years = input.optInt("validityYears", DEFAULT_VALIDITY_YEARS);
    if (years < 1 || years > MAX_VALIDITY_YEARS) {
      throw new IllegalArgumentException("有效期（年）必须在 1 到 " + MAX_VALIDITY_YEARS + " 之间。");
    }
    return years;
  }

  // ---- apply / unapply ----

  private ToolResult doApply(SigningPort port, JSONObject input, String projectPath)
      throws SigningPort.Failure {
    String reference = input.optString("key", "").trim();
    if (reference.isEmpty()) {
      throw new IllegalArgumentException("apply 需要提供 key（密钥库的 id 或名称）。可先用 signing 工具查看。");
    }
    SigningPort.Library library = port.list(projectPath);
    String keyId = resolveKeyId(library, reference);
    SigningPort.Outcome outcome = port.apply(keyId, projectPath);
    StringBuilder sb = new StringBuilder();
    sb.append("已将「").append(outcome.getKey().getName()).append("」设为");
    sb.append(outcome.isForProject() ? "当前工程的签名（其他工程不受影响）" : "全局当前签名（对所有没有单独指定的工程生效）");
    sb.append("。\n下一步：重新构建 release，打出的 APK 会用这个密钥签名；已有的 APK 不会变。");
    return ok(sb.toString());
  }

  /**
   * 按 id 或名称找密钥库。名称可以重名，重名时要求用 id 指定。
   *
   * @throws IllegalArgumentException 找不到或匹配到多个；文案给用户看
   */
  static String resolveKeyId(SigningPort.Library library, String reference) {
    for (SigningPort.Key key : library.getKeys()) {
      if (key.getId().equals(reference)) {
        return key.getId();
      }
    }
    List<SigningPort.Key> byName = new ArrayList<>();
    for (SigningPort.Key key : library.getKeys()) {
      if (key.getName().equalsIgnoreCase(reference)) {
        byName.add(key);
      }
    }
    if (byName.size() == 1) {
      return byName.get(0).getId();
    }
    if (byName.size() > 1) {
      StringBuilder ids = new StringBuilder();
      for (SigningPort.Key key : byName) {
        if (ids.length() > 0) {
          ids.append("、");
        }
        ids.append(key.getId());
      }
      throw new IllegalArgumentException("有多个密钥库都叫「" + reference + "」，请改用 id 指定：" + ids + "。");
    }
    StringBuilder available = new StringBuilder();
    for (SigningPort.Key key : library.getKeys()) {
      if (available.length() > 0) {
        available.append("、");
      }
      available.append(key.getName()).append("（").append(key.getId()).append("）");
    }
    throw new IllegalArgumentException(
        "找不到密钥库「" + reference + "」。"
            + (available.length() == 0 ? "签名管理器里还没有密钥库，可先用 action=generate 生成。" : "可用：" + available + "。"));
  }

  /** 包内可见以便 JVM 单测。 */
  static String formatUnapplied(SigningPort.Outcome outcome, SigningPort.Library library) {
    if (outcome.isForProject()) {
      StringBuilder sb = new StringBuilder("已清除当前工程的单独指定，回到跟随全局。");
      if (library.getActiveId().isEmpty()) {
        sb.append("全局当前没有应用签名：这个工程没有自带签名的 release 构建不会签名。");
      } else {
        sb.append("现在跟随全局，之后用全局当前签名（id=").append(library.getActiveId()).append("）。");
      }
      return sb.toString();
    }
    return "已取消全局当前签名：之后没有自带签名的 release 构建不会签名，打出的 APK 装不上。"
        + "单独指定了签名的工程不受影响。";
  }
}
