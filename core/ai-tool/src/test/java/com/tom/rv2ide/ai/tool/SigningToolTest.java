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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.SigningPort.Failure;
import com.tom.rv2ide.ai.tool.SigningPort.GenerateRequest;
import com.tom.rv2ide.ai.tool.SigningPort.Key;
import com.tom.rv2ide.ai.tool.SigningPort.Library;
import com.tom.rv2ide.ai.tool.SigningPort.Outcome;
import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;

/**
 * {@link SigningTool} 与 {@link SigningManageTool} 的行为：权限分级、参数校验、文案。
 *
 * <p>重点是两件事：**密码不出现在任何入参和结果里**（端口本身就没有密码这个概念），以及
 * **工程级操作必须落在编辑器打开的工程上**（会话绑定别的项目时要拦）。
 */
class SigningToolTest {

  /** 假端口：持有密钥库列表，记录 apply 的调用参数。 */
  private static final class FakePort implements SigningPort {
    List<Key> keys = new ArrayList<>();
    String activeId = "";
    String projectChoice = "";
    GenerateRequest generated;
    Outcome generateOutcome;
    String appliedId;
    String appliedProject;
    String listProject;
    String materialProject;
    SigningPort.ResignMaterial material;
    Failure failure;

    @Override
    public Library list(String projectPath) throws Failure {
      if (failure != null) {
        throw failure;
      }
      listProject = projectPath;
      return new Library(keys, activeId, projectPath, projectChoice);
    }

    @Override
    public Outcome generate(GenerateRequest request) throws Failure {
      if (failure != null) {
        throw failure;
      }
      generated = request;
      return generateOutcome;
    }

    @Override
    public Outcome apply(String keyId, String projectPath) throws Failure {
      if (failure != null) {
        throw failure;
      }
      appliedId = keyId;
      appliedProject = projectPath;
      if (keyId.isEmpty()) {
        return Outcome.unapplied(!projectPath.isEmpty());
      }
      for (Key key : keys) {
        if (key.getId().equals(keyId)) {
          return Outcome.applied(key, !projectPath.isEmpty());
        }
      }
      throw new Failure("没有这个密钥库");
    }

    @Override
    public SigningPort.ResignMaterial resignMaterial(String projectPath) throws Failure {
      if (failure != null) {
        throw failure;
      }
      materialProject = projectPath;
      if (material == null) {
        throw new Failure("没有可用的签名");
      }
      return material;
    }
  }

  private static Key key(String id, String name, String sha1, String validUntil) {
    return new Key(id, name, "release", "PKCS12", sha1, validUntil, "/signing/" + id + ".p12");
  }

  private static FakePort twoKeys() {
    FakePort port = new FakePort();
    port.keys =
        Arrays.asList(
            key("k1", "ReleaseKeyA", "71:98:FA", "2051-11-25"), key("k2", "DebugKeyB", "", ""));
    port.activeId = "k1";
    return port;
  }

  private static ToolContext contextWith(FakePort port) {
    return contextWith(port, "/proj", "/proj");
  }

  private static ToolContext contextWith(FakePort port, String home, String openProject) {
    return ToolContext.builder().homePath(home).openProjectPath(openProject).signing(port).build();
  }

  private static String contentOf(ToolResult result) {
    return result.getContent();
  }

  private static JSONObject json(Object... pairs) throws Exception {
    JSONObject out = new JSONObject();
    for (int i = 0; i < pairs.length; i += 2) {
      out.put((String) pairs[i], pairs[i + 1]);
    }
    return out;
  }

  // ---- 权限分级 ----

  @Test
  void lookingIsReadOnlyButManagingNeedsConfirmation() {
    SigningTool look = new SigningTool();
    SigningManageTool manage = new SigningManageTool();

    assertEquals(ToolCategory.READ, look.getCategory());
    assertTrue(look.isAllowedInReadonlyMode());
    assertFalse(look.needsConfirmation());

    assertEquals(ToolCategory.WRITE, manage.getCategory());
    assertFalse(manage.isAllowedInReadonlyMode());
    assertTrue(manage.needsConfirmation());
  }

  // ---- 查询 ----

  @Test
  void reportsExplicitErrorWhenPortMissing() throws Exception {
    ToolResult look = new SigningTool().execute(new JSONObject(), ToolContext.builder().build());
    ToolResult manage =
        new SigningManageTool().execute(json("action", "list"), ToolContext.builder().build());

    assertTrue(look.isError());
    assertTrue(look.getContent().contains("未接入"));
    assertTrue(manage.isError());
    assertTrue(manage.getContent().contains("未接入"));
  }

  @Test
  void listsKeysWithTheActiveOneMarkedAndTheProjectChoiceExplained() throws Exception {
    FakePort port = twoKeys();
    port.projectChoice = "k2";

    ToolResult result = new SigningTool().execute(new JSONObject(), contextWith(port));

    String content = contentOf(result);
    assertFalse(result.isError());
    assertTrue(content.contains("签名密钥库（2 个）"));
    assertTrue(content.contains("「ReleaseKeyA」 id=k1 别名=release 类型=PKCS12"));
    assertTrue(content.contains("证书 SHA-1: 71:98:FA"));
    assertTrue(content.contains("有效期至: 2051-11-25"));
    assertTrue(content.contains("（全局当前签名）"));
    assertTrue(content.contains("全局当前签名：「ReleaseKeyA」"));
    assertTrue(content.contains("工程 /proj：单独指定为「DebugKeyB」（不跟随全局）"));
    // 列表是按会话所在的那个工程查的
    assertEquals("/proj", port.listProject);
  }

  @Test
  void projectChoiceIsNotReadWhenTheSessionBelongsToAnotherProject() throws Exception {
    FakePort port = twoKeys();
    port.projectChoice = "k2";

    ToolResult result = new SigningTool().execute(new JSONObject(), contextWith(port, "/a", "/b"));

    assertFalse(result.isError());
    assertEquals("", port.listProject);
    assertFalse(contentOf(result).contains("单独指定为"));
    assertTrue(contentOf(result).contains("本会话绑定的项目是 /a"));
  }

  @Test
  void explainsThatNothingWillBeSignedWhenNoSigningIsApplied() throws Exception {
    FakePort port = new FakePort();

    String content = contentOf(new SigningTool().execute(new JSONObject(), contextWith(port)));

    assertTrue(content.contains("还没有任何密钥库"));
    assertTrue(content.contains("全局当前签名：未应用"));
  }

  @Test
  void turnsPortFailuresIntoErrorResults() throws Exception {
    FakePort port = new FakePort();
    port.failure = new Failure("当前 JDK 里没有 keytool");

    ToolResult result = new SigningTool().execute(new JSONObject(), contextWith(port));
    ToolResult generate =
        new SigningManageTool().execute(json("action", "generate"), contextWith(port));

    assertTrue(result.isError());
    assertEquals("当前 JDK 里没有 keytool", result.getContent());
    assertTrue(generate.isError());
    assertEquals("当前 JDK 里没有 keytool", generate.getContent());
    assertNull(port.generated);
  }

  // ---- 生成 ----

  @Test
  void generateFillsInSensibleDefaults() throws Exception {
    FakePort port = new FakePort();
    port.generateOutcome = Outcome.generated(key("k9", "release", "", "2051-12-01"), true);

    ToolResult result =
        new SigningManageTool().execute(json("action", "generate"), contextWith(port));

    assertFalse(result.isError());
    assertEquals("release", port.generated.getAlias());
    assertEquals("release", port.generated.getName());
    assertEquals(25, port.generated.getValidityYears());
    assertEquals("", port.generated.getCommonName());
    assertEquals("pkcs12", port.generated.getStoreType());
  }

  @Test
  void generatePassesThroughWhatWasAskedFor() throws Exception {
    FakePort port = new FakePort();
    port.generateOutcome = Outcome.generated(key("k9", "我的发布密钥", "", "2051-12-01"), false);

    ToolResult result =
        new SigningManageTool()
            .execute(
                json(
                    "action", "generate",
                    "name", "我的发布密钥",
                    "alias", "shop_release",
                    "validityYears", 30,
                    "commonName", "Shop App",
                    "organization", "Shop Ltd",
                    "country", "cn",
                    "storeType", "jks"),
                contextWith(port));

    assertFalse(result.isError());
    assertEquals("我的发布密钥", port.generated.getName());
    assertEquals("shop_release", port.generated.getAlias());
    assertEquals(30, port.generated.getValidityYears());
    assertEquals("Shop App", port.generated.getCommonName());
    assertEquals("Shop Ltd", port.generated.getOrganization());
    assertEquals("CN", port.generated.getCountry());
    assertEquals("jks", port.generated.getStoreType());
    assertTrue(contentOf(result).contains("还没有被应用"));
  }

  @Test
  void generateResultTellsWhereThePasswordLivesWithoutCarryingIt() throws Exception {
    FakePort port = new FakePort();
    port.generateOutcome = Outcome.generated(key("k9", "release", "", "2051-12-01"), true);

    String content =
        contentOf(
            new SigningManageTool().execute(json("action", "generate"), contextWith(port)));

    assertTrue(content.contains("已生成签名密钥库「release」"));
    assertTrue(content.contains("它已经成为全局当前签名"));
    assertTrue(content.contains("密码由 IDE 随机生成"));
    assertTrue(content.contains("签名管理"));
    // 工具的参数表里不能有密码：有了一个，模型就会往里填。
    String parameters = new SigningManageTool().getParameters().toString();
    assertFalse(parameters.contains("password"));
    assertFalse(parameters.contains("密码"));
  }

  @Test
  void generateRejectsBadInputBeforeTouchingTheStore() throws Exception {
    FakePort port = new FakePort();

    String[][] badInputs = {
      {"alias", "my key"},
      {"alias", "a/b"},
      {"country", "CHN"},
      {"country", "1A"},
      {"validityYears", "0"},
      {"validityYears", "1000"},
      {"storeType", "bks-v1"},
    };
    for (String[] bad : badInputs) {
      JSONObject input = json("action", "generate");
      input.put(bad[0], bad[1]);
      ToolResult result = new SigningManageTool().execute(input, contextWith(port));
      assertTrue(result.isError(), bad[0] + "=" + bad[1]);
      assertNull(port.generated, "the store must not be touched");
    }
  }

  // ---- 应用 / 取消 ----

  @Test
  void applyResolvesTheKeyByIdOrNameAndReportsTheScope() throws Exception {
    FakePort port = twoKeys();

    ToolResult byId =
        new SigningManageTool().execute(json("action", "apply", "key", "k2"), contextWith(port));

    assertFalse(byId.isError());
    assertEquals("k2", port.appliedId);
    assertEquals("", port.appliedProject);
    assertTrue(contentOf(byId).contains("「DebugKeyB」设为全局当前签名"));

    ToolResult byName =
        new SigningManageTool()
            .execute(json("action", "apply", "key", "debugkeyb", "scope", "project"), contextWith(port));

    assertFalse(byName.isError());
    assertEquals("k2", port.appliedId);
    assertEquals("/proj", port.appliedProject);
    assertTrue(contentOf(byName).contains("「DebugKeyB」设为当前工程的签名"));
  }

  @Test
  void applyRefusesAmbiguousOrUnknownKeys() throws Exception {
    FakePort port = twoKeys();
    port.keys = Arrays.asList(key("k1", "Same", "", ""), key("k2", "same", "", ""));

    ToolResult ambiguous =
        new SigningManageTool().execute(json("action", "apply", "key", "SAME"), contextWith(port));
    assertTrue(ambiguous.isError());
    assertTrue(contentOf(ambiguous).contains("k1、k2"));
    assertNull(port.appliedId);

    ToolResult unknown =
        new SigningManageTool().execute(json("action", "apply", "key", "ghost"), contextWith(port));
    assertTrue(unknown.isError());
    assertTrue(contentOf(unknown).contains("找不到密钥库「ghost」"));
    assertNull(port.appliedId);

    ToolResult missing = new SigningManageTool().execute(json("action", "apply"), contextWith(port));
    assertTrue(missing.isError());
    assertTrue(contentOf(missing).contains("需要提供 key"));
  }

  @Test
  void projectScopeOnlyTargetsTheProjectOpenInTheEditor() throws Exception {
    FakePort port = twoKeys();

    ToolResult noProject =
        new SigningManageTool()
            .execute(
                json("action", "apply", "key", "k1", "scope", "project"),
                contextWith(port, "/proj", ""));
    assertTrue(noProject.isError());
    assertTrue(contentOf(noProject).contains("需要编辑器里打开着工程"));
    assertNull(port.appliedId);

    ToolResult otherProject =
        new SigningManageTool()
            .execute(
                json("action", "apply", "key", "k1", "scope", "project"),
                contextWith(port, "/a", "/b"));
    assertTrue(otherProject.isError());
    assertTrue(contentOf(otherProject).contains("本会话绑定的项目是 /a"));
    assertNull(port.appliedId);
  }

  @Test
  void unapplyClearsTheRequestedScope() throws Exception {
    FakePort port = twoKeys();

    ToolResult project =
        new SigningManageTool()
            .execute(json("action", "unapply", "scope", "project"), contextWith(port));
    ToolResult global =
        new SigningManageTool().execute(json("action", "unapply"), contextWith(port));

    assertEquals("", port.appliedId);
    assertEquals("", port.appliedProject);
    assertTrue(contentOf(project).contains("回到跟随全局"));
    assertTrue(contentOf(project).contains("现在跟随全局"));
    assertTrue(contentOf(global).contains("已取消全局当前签名"));
  }

  @Test
  void rejectsUnknownActionOrScope() throws Exception {
    FakePort port = twoKeys();

    assertTrue(
        new SigningManageTool().execute(new JSONObject(), contextWith(port)).isError());
    assertTrue(
        new SigningManageTool()
            .execute(json("action", "delete"), contextWith(port))
            .isError());
    assertTrue(
        new SigningManageTool()
            .execute(json("action", "apply", "scope", "everywhere"), contextWith(port))
            .isError());
    assertNull(port.appliedId);
  }
}
