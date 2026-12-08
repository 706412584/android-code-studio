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
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.ai.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 逆向工具链（jadx/apktool/aapt/radare2/frida）的命令拼装、参数校验与错误诊断。
 *
 * <p>fake backend 按命令关键词匹配返回：探测命令（command -v）给路径或空，
 * 候选检测（test -x）默认失败，实际反编译/反汇编命令给成功或失败。
 */
final class ReverseToolsTest {

  /** 按命令关键词匹配返回预设结果；记录所有请求。 */
  private static final class FakeBackend implements ShellBackend {
    final List<ShellRequest> requests = new ArrayList<>();
    private final Map<String, ShellRequest.ShellResult> byKeyword;
    private final ShellRequest.ShellResult fallback;

    FakeBackend(Map<String, ShellRequest.ShellResult> byKeyword, ShellRequest.ShellResult fallback) {
      this.byKeyword = byKeyword;
      this.fallback = fallback;
    }

    @Override
    public String id() {
      return "fake";
    }

    @Override
    public String displayName() {
      return "假后端";
    }

    @Override
    public boolean isAvailable() {
      return true;
    }

    @Override
    public String unavailableReason() {
      return "";
    }

    @Override
    public ShellRequest.ShellResult execute(ShellRequest request, ShellRequest.ShellOutputSink sink) {
      requests.add(request);
      String cmd = request.getCommand();
      for (Map.Entry<String, ShellRequest.ShellResult> e : byKeyword.entrySet()) {
        String keyword = e.getKey();
        if (keyword.startsWith("command -v ")) keyword = "command -v '" + keyword.substring(11) + "'";
        if (cmd.contains(keyword)) {
          return e.getValue();
        }
      }
      return fallback;
    }
  }

  private static ShellRequest.ShellResult ok(String out) {
    return ShellRequest.ShellResult.success(out);
  }

  private static ShellRequest.ShellResult fail(int code, String err) {
    return new ShellRequest.ShellResult(code, "", err, false, false);
  }

  private static ToolContext ctx() {
    return ToolContext.builder().homePath("/proj").build();
  }

  private static ShellBackendRegistry registry(FakeBackend backend) {
    ShellBackendRegistry registry = new ShellBackendRegistry();
    registry.register(backend);
    return registry;
  }

  private static FakeBackend backend(Map<String, ShellRequest.ShellResult> byKeyword) {
    // 默认：候选路径检测（test -x）与未匹配命令都失败（视为不存在）。
    return new FakeBackend(byKeyword, fail(1, ""));
  }

  private static Map<String, ShellRequest.ShellResult> map(Object... kv) {
    Map<String, ShellRequest.ShellResult> m = new LinkedHashMap<>();
    for (int i = 0; i < kv.length; i += 2) {
      m.put((String) kv[i], (ShellRequest.ShellResult) kv[i + 1]);
    }
    return m;
  }

  /** 假 jar 运行时：记录 prepare 次数；prepare 后视为已安装。 */
  private static final class FakeJarRuntime implements JarToolRuntime {
    final File jar;
    boolean installed;
    int prepareCalls;
    String reason = "";

    FakeJarRuntime(File jar, boolean installed) {
      this.jar = jar;
      this.installed = installed;
    }

    @Override
    public String displayName() {
      return "假 jar";
    }

    @Override
    public boolean isInstalled() {
      return installed;
    }

    @Override
    public String unavailableReason() {
      return reason;
    }

    @Override
    public boolean prepare(ToolContext context) {
      prepareCalls++;
      installed = true;
      return true;
    }

    @Override
    public File jar() {
      return jar;
    }
  }

  /** 找一条包含关键词的请求；找不到时失败并列出全部命令。 */
  private static ShellRequest find(FakeBackend backend, String keyword) {
    return backend.requests.stream()
        .filter(request -> request.getCommand().contains(keyword))
        .findFirst()
        .orElseThrow(
            () -> new AssertionError("没有找到包含 " + keyword + " 的命令：" + backend.requests));
  }

  // ---- jadx 反编译 ----

  @Test
  void jadxBuildsDecompileCommandAndReportsOutputDir() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v jadx", ok("/usr/bin/jadx\n"),
                "-d", ok(""),
                "find", ok("sources\nJAVA_FILES=42")));
    ToolResult r =
        new ApkDecompileTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertFalse(r.isError(), r.getContent());
    // 探测到绝对路径后，以其调用并 quote 路径。
    String cmd = b.requests.get(1).getCommand();
    assertTrue(cmd.startsWith("'/usr/bin/jadx' -d "), cmd);
    assertTrue(cmd.contains("'app.apk.jadx'"), "默认输出目录为 <apk>.jadx: " + cmd);
    assertTrue(cmd.endsWith("'app.apk'"), cmd);
    assertTrue(r.getContent().contains("app.apk.jadx"), r.getContent());
    assertTrue(r.getContent().contains("JAVA_FILES=42"), r.getContent());
  }

  @Test
  void jadxRejectsEmptyApkPath() throws Exception {
    FakeBackend b = backend(map());
    ToolResult r = new ApkDecompileTool(registry(b)).execute(new JSONObject(), ctx());
    assertTrue(r.isError());
    assertEquals(0, b.requests.size(), "空路径不应执行任何命令");
  }

  @Test
  void jadxNotInstalledGivesInstallHint() throws Exception {
    // command -v 与候选 test -x 全部失败 → probeExecutable 返回 null。
    FakeBackend b = backend(map("command -v jadx", fail(1, "")));
    ToolResult r =
        new ApkDecompileTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertTrue(r.isError());
    assertTrue(r.getContent().contains("未检测到可用的 jadx"), r.getContent());
    assertTrue(r.getContent().contains("安装"), r.getContent());
  }

  @Test
  void jadxFailureIncludesExitCodeAndStderr() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v jadx", ok("/usr/bin/jadx\n"),
                "-d", fail(2, "java.lang.OutOfMemoryError")));
    ToolResult r =
        new ApkDecompileTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertTrue(r.isError());
    assertTrue(r.getContent().contains("退出码 2"), r.getContent());
    assertTrue(r.getContent().contains("OutOfMemoryError"), r.getContent());
  }

  @Test
  void jadxPathWithSingleQuoteIsEscaped() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v jadx", ok("/usr/bin/jadx\n"),
                "-d", ok(""),
                "find", ok("")));
    new ApkDecompileTool(registry(b))
        .execute(new JSONObject().put("apk_path", "it's.apk"), ctx());
    // 单引号必须被转义，否则提前闭合引号造成注入。
    assertTrue(b.requests.get(1).getCommand().contains("it'\\''s.apk"), b.requests.get(1).getCommand());
  }

  @Test
  void jadxUsesBundledJarWhenAlreadyInstalled(@TempDir Path temp) throws Exception {
    File jar = temp.resolve("jadx-1.5.1-all.jar").toFile();
    Files.write(jar.toPath(), new byte[] {1});
    FakeJarRuntime runtime = new FakeJarRuntime(jar, true);
    FakeBackend b =
        backend(
            map(
                "command -v java", ok("/usr/bin/java\n"),
                "jadx.cli.JadxCLI", ok(""),
                "find", ok("")));

    ToolResult r =
        new ApkDecompileTool(registry(b), runtime)
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertFalse(r.isError(), r.getContent());
    assertEquals(0, runtime.prepareCalls, "已安装时不应再下载");
    String cmd = find(b, "jadx.cli.JadxCLI").getCommand();
    assertTrue(
        cmd.startsWith(
            "'/usr/bin/java' -cp '" + jar.getAbsolutePath() + "' jadx.cli.JadxCLI -d "),
        "jadx-all.jar 的 Main-Class 是 GUI，必须显式指定 CLI 主类：" + cmd);
  }

  @Test
  void jadxDownloadsBundledJarOnFirstUse(@TempDir Path temp) throws Exception {
    File jar = temp.resolve("jadx-1.5.1-all.jar").toFile();
    FakeJarRuntime runtime = new FakeJarRuntime(jar, false);
    FakeBackend b =
        backend(
            map(
                "command -v java", ok("/usr/bin/java\n"),
                "jadx.cli.JadxCLI", ok(""),
                "find", ok("")));

    ToolResult r =
        new ApkDecompileTool(registry(b), runtime)
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertFalse(r.isError(), r.getContent());
    assertEquals(1, runtime.prepareCalls, "首次使用要先下载");
    assertTrue(find(b, "jadx.cli.JadxCLI").getCommand().contains(jar.getAbsolutePath()));
  }

  @Test
  void jadxTimeoutSecIsClampedToBounds() throws Exception {
    FakeBackend tooSmall =
        backend(
            map(
                "command -v jadx", ok("/usr/bin/jadx\n"),
                "-d", ok(""),
                "find", ok("")));
    new ApkDecompileTool(registry(tooSmall))
        .execute(new JSONObject().put("apk_path", "app.apk").put("timeout_sec", 5), ctx());
    assertEquals(30_000L, find(tooSmall, " -d ").getTimeoutMs(), "小于下限时按 30 秒");

    FakeBackend tooLarge =
        backend(
            map(
                "command -v jadx", ok("/usr/bin/jadx\n"),
                "-d", ok(""),
                "find", ok("")));
    new ApkDecompileTool(registry(tooLarge))
        .execute(new JSONObject().put("apk_path", "app.apk").put("timeout_sec", 99_999), ctx());
    assertEquals(1_800_000L, find(tooLarge, " -d ").getTimeoutMs(), "大于上限时按 30 分钟");
  }

  @Test
  void jadxCustomTimeoutIsUsed() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v jadx", ok("/usr/bin/jadx\n"),
                "-d", ok(""),
                "find", ok("")));
    new ApkDecompileTool(registry(b))
        .execute(new JSONObject().put("apk_path", "app.apk").put("timeout_sec", 900), ctx());
    assertEquals(900_000L, find(b, " -d ").getTimeoutMs());
  }

  // ---- apktool 解包 ----

  @Test
  void apktoolBuildsCommandAndExtractsManifest() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v apktool", ok("/usr/bin/apktool\n"),
                "d -o", ok(""),
                "grep", ok("package=\"com.example\"\nuses-permission android.permission.INTERNET")));
    ToolResult r =
        new ApkResourcesTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertFalse(r.isError(), r.getContent());
    String cmd = b.requests.get(1).getCommand();
    assertTrue(cmd.startsWith("'/usr/bin/apktool' d -o "), cmd);
    assertTrue(r.getContent().contains("AndroidManifest.xml"), r.getContent());
    assertTrue(r.getContent().contains("com.example"), r.getContent());
  }

  // ---- aapt 包信息 ----

  @Test
  void aaptReadsBadging() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v aapt", ok("/usr/bin/aapt\n"),
                "dump badging", ok("package: name='com.example' versionCode='7'\nuses-permission: INTERNET")));
    ToolResult r =
        new ApkInfoTool(registry(b)).execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertFalse(r.isError(), r.getContent());
    assertTrue(b.requests.get(1).getCommand().contains("dump badging"), b.requests.get(1).getCommand());
    assertTrue(r.getContent().contains("com.example"), r.getContent());
  }

  @Test
  void aaptFallsBackToSdkBuildTools() throws Exception {
    // PATH 找不到 aapt，但 SDK build-tools 有。
    FakeBackend b =
        backend(
            map(
                "command -v aapt", fail(1, ""),
                "build-tools", ok("/sdk/build-tools/35.0.0/aapt\n"),
                "dump badging", ok("package: name='com.example'")));
    ToolResult r =
        new ApkInfoTool(registry(b)).execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertFalse(r.isError(), r.getContent());
    assertTrue(
        b.requests.get(b.requests.size() - 1).getCommand().contains("/sdk/build-tools/35.0.0/aapt"),
        "应回退到 SDK 的 aapt");
  }

  @Test
  void aaptPrefersPackageManagerProvider() {
    // 注入 app 层 provider（PackageManager）：应优先用它，不调 aapt/shell。
    ApkInfoTool.setProvider(apkPath -> "package: com.example\nversionCode: 7");
    try {
      FakeBackend b = backend(map());
      ToolResult r =
          new ApkInfoTool(registry(b)).execute(new JSONObject().put("apk_path", "app.apk"), ctx());
      assertFalse(r.isError(), r.getContent());
      assertTrue(r.getContent().contains("com.example"), r.getContent());
      assertEquals(0, b.requests.size(), "provider 可用时不应调 aapt/shell");
    } finally {
      ApkInfoTool.setProvider(null); // 复位，避免影响其它 aapt 测试
    }
  }

  // ---- radare2：内置引擎不可用时回退外部 r2（内置引擎路径见 BinaryDisasmToolTest） ----

  @TempDir Path r2Workspace;

  /** 建一个工作区，里面放一个带符号表的小 ELF（JNI_OnLoad @ 0x100e8）。 */
  private Path r2Project() throws IOException {
    Path home = Files.createDirectory(r2Workspace.resolve("proj"));
    Files.write(home.resolve("lib foo.so"), new ElfFixture(true, true).build());
    return home;
  }

  @Test
  void externalR2DisassemblesOnlyTheRequestedFunction() throws Exception {
    Path home = r2Project();
    FakeBackend b = backend(
        map("command -v r2", ok("/usr/bin/r2\n"), "-c", ok("0x100e8      ret")));
    ToolResult r =
        new BinaryDisasmTool(registry(b))
            .execute(
                new JSONObject().put("file_path", "lib foo.so").put("action", "pdf")
                    .put("function", "JNI_OnLoad"),
                ToolContext.builder().homePath(home.toString()).build());

    assertFalse(r.isError(), r.getContent());
    assertTrue(r.getContent().contains("ret"), r.getContent());
    String cmd = b.requests.get(1).getCommand();
    assertTrue(cmd.startsWith("'/usr/bin/r2' -N -e scr.color=0 "), cmd);
    assertTrue(cmd.contains(" -q -c 's 0x100e8;af;pdf' "), "只分析这一个函数: " + cmd);
    File lib = FileToolPathPolicy.resolve(ToolContext.builder().homePath(home.toString()).build(), "lib foo.so");
    assertTrue(cmd.endsWith("-c 's 0x100e8;af;pdf' " + ReverseToolSupport.quote(lib.getAbsolutePath())), cmd);
  }

  @Test
  void functionListFromSymbolsNeverNeedsTheShell() throws Exception {
    Path home = r2Project();
    FakeBackend b = backend(map());
    ToolResult r =
        new BinaryDisasmTool(registry(b))
            .execute(
                new JSONObject().put("file_path", "lib foo.so").put("action", "afl")
                    .put("depth", "light"),
                ToolContext.builder().homePath(home.toString()).build());
    assertFalse(r.isError(), r.getContent());
    assertTrue(r.getContent().contains("JNI_OnLoad"), r.getContent());
    assertEquals(0, b.requests.size(), "符号表能回答的问题不该去探测或调用外部 r2");
  }

  @Test
  void externalR2ErrorsOnStderrFailTheCall() throws Exception {
    Path home = r2Project();
    FakeBackend b = backend(map(
        "command -v r2", ok("/usr/bin/r2\n"),
        "-c", new ShellRequest.ShellResult(
            0, "entry0 garbage", "INFO: Analyzing\nERROR: Cannot seek to unknown address", false, false)));
    ToolResult r =
        new BinaryDisasmTool(registry(b))
            .execute(
                new JSONObject().put("file_path", "lib foo.so").put("action", "pdf")
                    .put("address", "0x100e8"),
                ToolContext.builder().homePath(home.toString()).build());
    assertTrue(r.isError(), "退出码 0 但 stderr 有 ERROR 行：不能把 entry0 的内容当成结果");
    assertTrue(r.getContent().contains("ERROR: Cannot seek to unknown address"), r.getContent());
    assertFalse(r.getContent().contains("entry0 garbage"), r.getContent());
  }

  @Test
  void unknownOrUnsafeFunctionNamesNeverReachTheShell() throws Exception {
    Path home = r2Project();
    FakeBackend b = backend(map("command -v r2", ok("/usr/bin/r2\n"), "-c", ok("x")));
    ToolContext context = ToolContext.builder().homePath(home.toString()).build();
    for (String name : new String[] {"main;rm -rf", "main@0", "nope"}) {
      ToolResult r =
          new BinaryDisasmTool(registry(b))
              .execute(
                  new JSONObject().put("file_path", "lib foo.so").put("action", "pdf")
                      .put("function", name),
                  context);
      assertTrue(r.isError(), name);
    }
    assertEquals(0, b.requests.size(), "非法或不存在的 function 不应执行命令");
  }

  @Test
  void disasmNeedsAFunctionOrAnAddress() throws Exception {
    Path home = r2Project();
    FakeBackend b = backend(map());
    ToolResult r =
        new BinaryDisasmTool(registry(b))
            .execute(new JSONObject().put("file_path", "lib foo.so").put("action", "pdf"),
                ToolContext.builder().homePath(home.toString()).build());
    assertTrue(r.isError());
    assertEquals(0, b.requests.size());
  }

  @Test
  void noR2AnywhereExplainsWhatStillWorks() throws Exception {
    Path home = r2Project();
    FakeBackend b = backend(
        map("command -v r2", fail(1, ""), "command -v radare2", fail(1, "")));
    ToolResult r =
        new BinaryDisasmTool(registry(b))
            .execute(
                new JSONObject().put("file_path", "lib foo.so").put("action", "pdf")
                    .put("address", "0x100e8"),
                ToolContext.builder().homePath(home.toString()).build());
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("未检测到外部 radare2"), r.getContent());
    assertTrue(r.getContent().contains("native_symbols"), "应指出还能用纯 Java 做什么");
  }

  // ---- 重签接签名管理器 ----

  private static SigningPort signingWith(SigningPort.ResignMaterial material) {
    return new SigningPort() {
      @Override
      public Library list(String projectPath) {
        return new Library(Collections.emptyList(), "", projectPath, "");
      }

      @Override
      public Outcome generate(GenerateRequest request) {
        return null;
      }

      @Override
      public Outcome apply(String keyId, String projectPath) {
        return null;
      }

      @Override
      public ResignMaterial resignMaterial(String projectPath) {
        return material;
      }
    };
  }

  @Test
  void resignUsesSigningManagerWhenKeystoreOmitted(@TempDir Path temp) throws Exception {
    File storePass = temp.resolve("store.pass").toFile();
    File keyPass = temp.resolve("key.pass").toFile();
    Files.write(storePass.toPath(), "store-secret".getBytes());
    Files.write(keyPass.toPath(), "key-secret".getBytes());
    SigningPort.ResignMaterial material =
        new SigningPort.ResignMaterial(
            "/signing/release.p12", "release", storePass.getAbsolutePath(), keyPass.getAbsolutePath());
    FakeBackend b =
        backend(
            map(
                "command -v java", ok("/usr/bin/java\n"),
                "apksigner.jar", ok("/sdk/build-tools/36.0.0/lib/apksigner.jar\n"),
                " sign", ok("")));
    ToolContext context =
        ToolContext.builder()
            .homePath("/proj")
            .openProjectPath("/proj")
            .signing(signingWith(material))
            .build();

    ToolResult r =
        new ApkResignTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), context);

    assertFalse(r.isError(), r.getContent());
    String cmd = find(b, " sign").getCommand();
    assertTrue(cmd.contains("--ks '/signing/release.p12'"), cmd);
    assertTrue(cmd.contains("--ks-pass 'file:" + storePass.getAbsolutePath() + "'"), cmd);
    assertTrue(cmd.contains("--ks-key-alias 'release'"), cmd);
    assertTrue(r.getContent().contains("签名管理器"), r.getContent());
    assertFalse(storePass.exists() || keyPass.exists(), "临时密码文件用完要删");
  }

  @Test
  void resignKeepsExplicitKeystoreWhenProvided() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v java", ok("/usr/bin/java\n"),
                "apksigner.jar", ok("/sdk/build-tools/36.0.0/lib/apksigner.jar\n"),
                " sign", ok("")));
    ToolContext context =
        ToolContext.builder().homePath("/proj").signing(signingWith(null)).build();

    ToolResult r =
        new ApkResignTool(registry(b))
            .execute(
                new JSONObject()
                    .put("apk_path", "app.apk")
                    .put("keystore", "/my.jks")
                    .put("ks_pass", "secret"),
                context);

    assertFalse(r.isError(), r.getContent());
    String cmd = find(b, " sign").getCommand();
    assertTrue(cmd.contains("--ks '/my.jks'"), cmd);
    assertTrue(cmd.contains("--ks-pass 'pass:secret'"), cmd);
  }

  @Test
  void resignExplainsWhenNeitherKeystoreNorSigningManager() throws Exception {
    FakeBackend b =
        backend(
            map(
                "command -v java", ok("/usr/bin/java\n"),
                "apksigner.jar", ok("/sdk/build-tools/36.0.0/lib/apksigner.jar\n")));
    ToolResult r =
        new ApkResignTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), ctx());

    assertTrue(r.isError());
    assertTrue(r.getContent().contains("签名管理器"), r.getContent());
    assertEquals(0, b.requests.stream().filter(x -> x.getCommand().contains(" sign")).count());
  }

  @Test
  void resignReportsWhenSigningManagerHasNoActiveKey() throws Exception {
    SigningPort port =
        new SigningPort() {
          @Override
          public Library list(String projectPath) {
            return new Library(Collections.emptyList(), "", projectPath, "");
          }

          @Override
          public Outcome generate(GenerateRequest request) {
            return null;
          }

          @Override
          public Outcome apply(String keyId, String projectPath) {
            return null;
          }

          @Override
          public ResignMaterial resignMaterial(String projectPath) throws Failure {
            throw new Failure("还没有签名");
          }
        };
    FakeBackend b =
        backend(
            map(
                "command -v java", ok("/usr/bin/java\n"),
                "apksigner.jar", ok("/sdk/build-tools/36.0.0/lib/apksigner.jar\n")));
    ToolContext context = ToolContext.builder().homePath("/proj").signing(port).build();

    ToolResult r =
        new ApkResignTool(registry(b))
            .execute(new JSONObject().put("apk_path", "app.apk"), context);

    assertTrue(r.isError());
    assertTrue(r.getContent().contains("还没有签名"), r.getContent());
  }

  // ---- frida 动态插桩 ----

  @Test
  void fridaPsNeverProbesOrCreatesProcess() throws Exception {
    FakeBackend b = backend(map());
    ToolResult r = new FridaHookTool(registry(b)).execute(new JSONObject().put("action", "ps"), ctx());
    assertTrue(r.isError(), r.getContent());
    assertEquals(0, b.requests.size());
  }

  @Test
  void fridaIsSensitiveAndRequiresConfirmation() {
    FridaHookTool tool = new FridaHookTool(new ShellBackendRegistry());
    assertTrue(tool.isSensitiveCall(new JSONObject()), "动态插桩必须逐次确认");
    assertFalse(tool.isAllowedInReadonlyMode(), "只读模式不应放行动态插桩");
    assertEquals(com.tom.rv2ide.ai.tool.api.ToolCategory.SYSTEM, tool.getCategory());
  }

  @Test
  void fridaSpawnRequiresPackageAndScript() throws Exception {
    FakeBackend b = backend(map());
    ToolResult r =
        new FridaHookTool(registry(b))
            .execute(new JSONObject().put("action", "spawn"), ctx());
    assertTrue(r.isError());
    assertEquals(0, b.requests.size());
  }
}
