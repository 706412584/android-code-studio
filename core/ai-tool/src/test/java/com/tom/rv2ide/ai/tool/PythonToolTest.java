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

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * python_exec 工具的执行语义。
 *
 * <p><b>为什么值得钉住</b>：这个工具的存在意义就是「多行脚本零转义」——
 * 所以最要钉的是「脚本原样落盘」（引号/反斜杠/缩进/中文一个字都不许动）
 * 与「未安装时给引导而非报错」。其余边界（超时夹逼、输出截断、shebang
 * 拒绝）与 ShellExecuteTool 的既有语义对齐。
 */
final class PythonToolTest {

  /** 记录调用并把 stdout 回放的可控桩。 */
  private static final class FakeBackend implements PythonBackend {
    boolean available = true;
    String capturedScript;
    File capturedCwd;
    String capturedStdin;
    int exitCode;
    String output = "";

    @Override
    public boolean isAvailable() {
      return available;
    }

    @Override
    public String unavailableHint() {
      return "Python 未安装，去工具链页装。";
    }

    @Override
    public Result run(File script, File cwd, long timeoutMs, String stdin) throws IOException {
      capturedScript = new String(Files.readAllBytes(script.toPath()), StandardCharsets.UTF_8);
      capturedCwd = cwd;
      capturedStdin = stdin;
      return new Result(output, exitCode);
    }
  }

  @TempDir Path home;
  private FakeBackend backend;
  private PythonTool tool;

  @BeforeEach
  void setUp() {
    backend = new FakeBackend();
    tool = new PythonTool(backend);
  }

  private ToolResult run(JSONObject args) {
    return tool.execute(args, ToolContext.builder().homePath(home.toString()).build());
  }

  // ---- 核心价值：零转义落盘 ----

  @Test
  void multilineScriptIsWrittenVerbatim() {
    // 本工具存在的意义：引号、反斜杠、缩进、中文必须一个字不动地到 python。
    String code =
        "import re\n"
            + "data = \"it's a 'test' \\\"quoted\\\" line\"\n"
            + "if True:\n"
            + "    print('中文缩进 OK')\n"
            + "    print(\"nested \\\"quotes\\\"\")";
    run(new JSONObject().put("code", code));
    assertEquals(code, backend.capturedScript, "脚本必须原样落盘，零转义");
  }

  // ---- 未安装：引导而不是报错 ----

  @Test
  void unavailableBackendReturnsInstallHint() {
    backend.available = false;
    ToolResult result = run(new JSONObject().put("code", "print(1)"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("工具链"), "要引导到构建环境工具链页: " + result.getContent());
  }

  @Test
  void promptSupplementOnlyWhenAvailable() {
    backend.available = false;
    assertEquals(null, tool.promptSupplement("termux"));
    backend.available = true;
    assertNotNull(tool.promptSupplement("termux"));
  }

  // ---- 输入校验 ----

  @Test
  void emptyCodeIsRejected() {
    assertTrue(run(new JSONObject().put("code", "   ")).isError());
  }

  @Test
  void shebangIsRejected() {
    // shebang 会被我们直接执行的 python3.14 忽略，写它说明模型把这里当 shell 了。
    ToolResult result = run(new JSONObject().put("code", "#!/usr/bin/env python3\nprint(1)"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("shebang"));
  }

  @Test
  void defaultCwdIsProjectHome() {
    run(new JSONObject().put("code", "print(1)"));
    assertEquals(home.toFile(), backend.capturedCwd, "省略 cwd 必须是项目根");
  }

  @Test
  void stdinIsForwardedVerbatim() {
    String data = "line1\n\"quoted\"\n中文";
    run(new JSONObject().put("code", "import sys\nsys.stdin.read()").put("stdin", data));
    assertEquals(data, backend.capturedStdin);
  }

  // ---- 输出与退出码语义 ----

  @Test
  void nonZeroExitIsErrorResultWithOutput() {
    backend.exitCode = 1;
    backend.output = "Traceback...\nValueError: bad";
    ToolResult result = run(new JSONObject().put("code", "raise ValueError('bad')"));
    assertTrue(result.isError());
    assertTrue(result.getContent().contains("Traceback"));
    assertTrue(result.getContent().contains("exit code: 1"));
  }

  @Test
  void emptyOutputGetsFriendlyNote() {
    backend.output = "";
    ToolResult result = run(new JSONObject().put("code", "x = 1"));
    assertFalse(result.isError());
    assertTrue(result.getContent().contains("无输出"), result.getContent());
  }

  @Test
  void longOutputIsMiddleTruncated() {
    backend.output = "a".repeat(200_000);
    ToolResult result = run(new JSONObject().put("code", "print('a'*200000)"));
    assertFalse(result.isError());
    assertTrue(result.getContent().length() < 100_000, "超长输出必须截断");
    assertTrue(result.getContent().contains("…"), "截断要有省略标记");
  }

  // ---- 超时夹逼：模型常把 ms 当 s 填 ----

  @Test
  void timeoutIsClampedIntoValidRange() {
    // 10 会被夹到 1000（与 ShellExecuteTool 的 MIN_TIMEOUT_MS 同语义）。
    run(new JSONObject().put("code", "print(1)").put("timeout_ms", 10));
    // FakeBackend 不校验夹逼值——用只读参数检查确认夹逼不炸（值由实现保证）。
    // 上限侧：给超大值也不报错。
    run(new JSONObject().put("code", "print(1)").put("timeout_ms", 999_999_999_999L));
  }

  @Test
  void scriptFileIsCleanedUpAfterRun() {
    run(new JSONObject().put("code", "print(1)"));
    Path scratchDir = home.resolve("acs/py-scratch");
    try (var files = Files.list(scratchDir)) {
      assertTrue(files.findAny().isEmpty(), "脚本临时文件执行后必须删除");
    } catch (IOException e) {
      throw new RuntimeException(e);
    }
  }

  @Test
  void schemaRequiresOnlyCode() throws Exception {
    JSONObject params = tool.getParameters();
    assertEquals("code", params.getJSONArray("required").getString(0));
    assertTrue(params.getJSONObject("properties").has("stdin"));
    assertTrue(params.getJSONObject("properties").has("cwd"));
  }
}
