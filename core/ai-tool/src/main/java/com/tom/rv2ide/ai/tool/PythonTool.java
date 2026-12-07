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
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * 执行 Python 3 脚本（数据分析、批量处理、日志解析类任务的专用工具）。
 *
 * <p><b>为什么不用 shell_execute 跑 {@code python -c}</b>：多行脚本经
 * JSON→shell→python 三层转义必踩坑（引号嵌套、缩进丢失），实测模型在
 * shell 转义上的失败率显著（ShellExecuteTool 的 timeout 误填先例：15 次
 * 调用 5 次踩坑）。本工具把脚本放 {@code code} 参数里——**纯 JSON 字符串，
 * 零转义**，落盘成临时 .py 再执行，多行/缩进天然正确。
 *
 * <p><b>与 shell_execute 的分工</b>：单行小命令（重命名一个文件、看一眼
 * 目录）仍用 shell_execute；**多行逻辑、数据处理、需要 for/函数/缩进的**
 * 用本工具。两者能力重叠但语义不同——本工具的脚本天然可重放（code 就是
 * 完整记录），也方便用户把脚本存回项目。
 *
 * <p><b>python 从哪来</b>：构建环境页「工具链」标签的 Python 3.14（镜像
 * 直装，[com.tom.rv2ide.utils.PythonMirror]）。未安装时本工具**不报错**而
 * 返回安装引导（工具不可用是环境状态，指路比报错有用）。
 *
 * <p><b>危险面</b>：脚本能做任何 shell 能做的事（写文件、起进程）。
 * 因此 {@code needsConfirmation} 为 true（确认模式下经用户同意），且
 * 执行目录限制在项目根（脚本文件本身写在 app 私有区，但 cwd 是项目根，
 * 相对路径操作都落在项目内）。
 */
public final class PythonTool extends BaseTool {

  /** 默认超时 5 分钟：数据分析类脚本的主流时长，长任务应建议拆步。 */
  private static final long DEFAULT_TIMEOUT_MS = 5 * 60 * 1000L;

  /** 上限 15 分钟，与 shell_execute 的 MAX_TIMEOUT_MS 对齐精神。 */
  private static final long MAX_TIMEOUT_MS = 15 * 60 * 1000L;

  /** 输出上限 64KB（比 shell 的 32KB 大：数据统计常带表格）。 */
  private static final int MAX_OUTPUT_CHARS = 64 * 1024;

  /** 脚本长度上限：64KB 足够任何单次分析，防误传整个数据集进来。 */
  private static final int MAX_CODE_CHARS = 64 * 1024;

  private final PythonBackend backend;

  public PythonTool(PythonBackend backend) {
    this.backend = backend;
  }

  @Override
  public String getName() {
    return ToolNames.PYTHON_EXEC;
  }

  @Override
  public String getDescription() {
    return "执行 Python 3 脚本并返回输出。适合多行逻辑：数据统计、批量重命名、"
        + "日志解析、文件聚合等 shell 循环写不好或写不稳的任务。"
        + "code 参数是纯文本脚本（UTF-8，支持多行与缩进），在项目根目录下执行，"
        + "print() 的内容会返回。需要第三方库时先在脚本里检查 import 是否可用，"
        + "标准库（json/csv/re/hashlib/sqlite3 等）开箱即用。"
        + "单行小命令仍建议用 shell_execute。";
  }

  @Override
  public ToolCategory getCategory() {
    return ToolCategory.SYSTEM;
  }

  @Override
  public ToolDisplayCategory getDisplayCategory() {
    return ToolDisplayCategory.SHELL;
  }

  @Override
  public boolean needsConfirmation() {
    // 脚本能写文件、起进程，与 shell_execute 同级危险面。
    return true;
  }

  @Override
  public boolean isConcurrencySafe() {
    // 脚本可能读写同一批文件，串行更可预期（与 shell_execute 一致）。
    return false;
  }

  @Override
  public String promptSupplement(String executionMode) {
    // 提示词补充只在「python 可用」时有意义，未装时引导已由 execute 自己给。
    if (backend == null || !backend.isAvailable()) {
      return null;
    }
    return "python_exec 可用（Python 3.14）。数据处理优先用它而不是 shell 循环——"
        + "脚本写多行不用转义，print 结果直接回传。";
  }

  @Override
  public JSONObject getParameters() throws org.json.JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put(
                    "code",
                    new JSONObject()
                        .put("type", "string")
                        .put(
                            "description",
                            "Python 3 脚本全文（UTF-8 纯文本，直接写多行，无需任何转义）。"
                                + "不要写 shebang。print() 输出会返回给执行环境。"))
                .put(
                    "cwd",
                    new JSONObject()
                        .put("type", "string")
                        .put(
                            "description",
                            "执行目录。**省略时默认项目根**；脚本里的相对路径以此为基准。"))
                .put(
                    "stdin",
                    new JSONObject()
                        .put("type", "string")
                        .put(
                            "description",
                            "喂给脚本标准输入的内容（可选）。脚本用 sys.stdin/read() 读取。"))
                .put(
                    "timeout_ms",
                    new JSONObject()
                        .put("type", "number")
                        .put(
                            "description",
                            "超时毫秒数（默认 5 分钟，上限 15 分钟）。")))
        .put("required", new JSONArray().put("code"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    if (backend == null) {
      return error("Python 执行后端未接入。");
    }
    if (!backend.isAvailable()) {
      return error(backend.unavailableHint());
    }

    String code = input.optString("code", "");
    if (code.trim().isEmpty()) {
      return error("code 不能为空");
    }
    if (code.length() > MAX_CODE_CHARS) {
      return error("脚本过长（" + code.length() + " 字符，上限 " + MAX_CODE_CHARS + "）。请拆分任务。");
    }

    // 拒绝 shebang：我们用 python3.14 直接跑，shebang 无意义且可能掩盖首行缩进错误。
    if (code.startsWith("#!")) {
      return error("不要写 shebang（#!），脚本由 python3.14 直接执行。");
    }

    long timeout = input.has("timeout_ms")
        ? Math.min(Math.max(input.optLong("timeout_ms", DEFAULT_TIMEOUT_MS), 1000L), MAX_TIMEOUT_MS)
        : DEFAULT_TIMEOUT_MS;

    try {
      // cwd 解析复用文件工具的路径策略：限制在项目根，越界报错（与 file_write 同规矩）。
      File cwd = FileToolPathPolicy.resolve(context, input.optString("cwd", ""));

      // 脚本落盘：app 私有区（filesDir 由注入方管理），本工具只负责内容。
      File script = writeScript(code, context);

      String stdin = input.optString("stdin", "");
      PythonBackend.Result result;
      try {
        result = context.getExecutionScope() == null
            ? backend.run(script, cwd, timeout, stdin)
            : backend.runControlled(script, cwd, timeout, stdin, context,
                ToolExecutionScope.fingerprint(code));
      } finally {
        script.delete();
      }

      if (result == null) {
        return error("执行失败（进程未启动或超时 " + (timeout / 1000) + "s）。"
            + "可减少数据量或拆分步骤后重试。");
      }

      StringBuilder sb = new StringBuilder();
      String output = result.output;
      if (output.length() > MAX_OUTPUT_CHARS) {
        sb.append(ToolOutputSpill.middleTruncate(output, MAX_OUTPUT_CHARS));
      } else {
        sb.append(output);
      }
      if (result.exitCode != 0) {
        sb.append("\n[exit code: ").append(result.exitCode).append(']');
        return ToolResult.of("", getName(), sb.toString().trim(), true);
      }
      String content = sb.toString().trim();
      return ok(content.isEmpty() ? "（脚本执行成功，无输出。print() 的内容会显示在这里。）" : content);
    } catch (IOException e) {
      return error("执行失败: " + e.getMessage());
    } catch (RuntimeException e) {
      ExceptionUtils.restoreInterrupt(e);
      return error("执行异常: " + ExceptionUtils.describeException(e));
    }
  }

  /** 脚本写到临时位置。目录由注入方决定（context 的 home 下 acs/py-scratch）。 */
  private static File writeScript(String code, ToolContext context) throws IOException {
    File dir = new File(context.getHomePath(), "acs/py-scratch");
    if (!dir.isDirectory() && !dir.mkdirs()) {
      throw new IOException("无法创建脚本临时目录: " + dir);
    }
    File script = File.createTempFile("acs-py-", ".py", dir);
    Files.write(script.toPath(), code.getBytes(StandardCharsets.UTF_8));
    return script;
  }

  /** 供测试断言脚本名格式（不外露给模型）。 */
  static final Pattern SCRIPT_NAME = Pattern.compile("acs-py-\\d+\\.py");
}
