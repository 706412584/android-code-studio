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
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.json.JSONArray;
import org.json.JSONException;
import org.json.JSONObject;

/**
 * 原生二进制分析：纯 Java 元数据/字符串优先，代码分析走内置 r2（可由 app 注入
 * {@link NativeToolRunner}），外部 Termux r2 作为兜底。
 *
 * <p>动作：
 * <ul>
 *   <li>info / sections / segments / symbols / needed / strings：纯 Java，无需 r2</li>
 *   <li>functions / disasm / xrefs / decompile / pseudo_c：需要 r2（内置或外部）</li>
 *   <li>afl / pdf / iz / iI：旧动作别名</li>
 * </ul>
 *
 * <p><b>命令按真机耗时设计</b>（r2 6.2.6，黑鲨 Android 10）：
 * <ul>
 *   <li>全量分析 {@code aaa} 约 10 ms/函数：2.6 MiB 的库 57 秒，4.1 MiB 的库 84 秒，
 *       稍大的库必然撞上超时，所以默认不做。</li>
 *   <li>看单个函数只需要 {@code af}（只分析这一个函数）：{@code s 地址;af;pdf} 与
 *       {@code s 地址;af;pdg} 都在 1 秒内，结果与先做全量分析基本一致。</li>
 *   <li>引用关系用 {@code aar;aav}：4 MiB 的库约 6 秒，调用引用与直接字符串引用
 *       和全量分析结果相同；经指针表或重定位的间接引用两者都找不到。</li>
 *   <li>代码段不超过 {@link #DEEP_CODE_LIMIT} 时全量分析只要几秒，{@code auto} 深度直接用它。</li>
 * </ul>
 *
 * <p><b>名字在 Java 侧解析成地址</b>：r2 不会把裸符号名补成 {@code sym.名字}，
 * {@code fcn.xxxx} 也只在那一次分析过的进程里存在；找不到时 r2 的退出码仍是 0，
 * 只是退回地址 0 并输出 entry0 的内容。所以这里用 ELF 符号表把名字换成数值地址，
 * 换不到就明确报错，并把 stderr 里的 {@code ERROR:} 行一律当作失败。
 *
 * <p><b>内置引擎是可选组件</b>：它不随 APK 打包，第一次有人调用需要 r2 的动作时才由运行器
 * 下载并解压（{@link NativeToolRunner#prepare}），下载期间通过工具上下文报告进度。
 * 装不上就照常回退外部 r2。
 */
public final class BinaryDisasmTool extends BaseTool {

  private static final long TIMEOUT_MS = 180_000L;
  private static final int MAX_OUTPUT_CHARS = 16 * 1024;
  private static final int MAX_LIST = 300;
  private static final int MAX_STRING_HITS = 5;
  /** 代码段不超过这个体积时，auto 深度直接做全量分析（约 10 ms/函数，最坏十秒上下）。 */
  static final long DEEP_CODE_LIMIT = 256L * 1024;
  /** 符号数不超过这个值时，查引用前先跑 {@code aa}：约 4 ms/符号，再多就负担不起。 */
  static final int PLT_NAMING_SYMBOL_LIMIT = 2000;

  /** 符号名与 r2 标志名允许的字符。刻意不含 @ : ; | > ~ ——它们是 r2 的命令修饰符。 */
  static final String NAME_PATTERN = "[a-zA-Z0-9_.$]+";
  /** r2 给分析出来的（无符号）函数起的名字，地址就是名字里的十六进制。 */
  private static final Pattern DISCOVERED_FUNCTION = Pattern.compile("fcn\\.([0-9a-fA-F]+)");
  /** 带 r2 自己的前缀的名字原样交给 r2，不查符号表。 */
  private static final String[] R2_FLAG_PREFIXES = {
      "sym.", "str.", "sub.", "loc.", "reloc.", "section.", "segment.", "method."
  };
  /** 分隔同一次调用里几段 JSON 输出。不能含 @（r2 的修饰符/迭代符）。 */
  private static final String SECTION_MARKER = "ACS_SECTION_9d41";
  /** 每次 r2 调用固定的参数：不读 rc、不着色、不画控制流线、不显示机器码（给模型看，省一半篇幅）。 */
  private static final String[] R2_ARGS = {
      "-N", "-e", "scr.color=0", "-e", "asm.bytes=false", "-e", "asm.lines=false", "-q"
  };

  private static final int STT_IFUNC = 10;

  private final ShellBackendRegistry registry;
  private final NativeToolRunner engine;

  public BinaryDisasmTool(ShellBackendRegistry registry) {
    this(registry, null);
  }

  public BinaryDisasmTool(ShellBackendRegistry registry, NativeToolRunner engine) {
    this.registry = registry;
    this.engine = engine;
  }

  @Override
  public String getName() {
    return ToolNames.BINARY_DISASM;
  }

  @Override
  public String getDescription() {
    return "原生二进制分析（ELF/.so 等）。纯 Java（无需 r2）：info=文件类型+ELF头，"
        + "sections/segments/symbols/needed，strings=提取 ASCII/UTF-8/UTF-16 字符串。"
        + "需要 r2：functions=函数清单（默认列符号表，秒出；depth=deep 才做全量函数发现），"
        + "disasm=反汇编一个函数（function 或 address+count，约 1 秒），"
        + "xrefs=谁引用了某函数/字符串/地址，"
        + "decompile=Ghidra 反编译成 C（function 或 address，约 1 秒），pseudo_c=r2 自带伪 C（质量较低）。"
        + "depth=auto|light|deep 控制 functions/xrefs 的分析深度：代码段小时 auto 即全量，"
        + "大库请保持默认或按函数名查看。旧别名 afl/pdf/iz/iI 仍可用。"
        + "内置 r2 首次使用时自动下载（约 10 MiB，需要联网），不可用时回退外部 Termux r2。";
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
  public JSONObject getParameters() throws JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put("file_path", new JSONObject().put("type", "string").put("description", "二进制文件路径"))
                .put(
                    "action",
                    new JSONObject()
                        .put("type", "string")
                        .put("description",
                            "info（默认）/ sections / segments / symbols / needed / strings / "
                                + "functions / disasm / xrefs / decompile / pseudo_c / afl / pdf / iz / iI"))
                .put("function", new JSONObject().put("type", "string").put("description",
                    "函数名（disasm/decompile/pseudo_c/pdf）。可以是符号表里的名字（如 Java_com_x_Foo）、"
                        + "functions 输出里的 fcn.00001234，或 r2 标志名（sym.xxx / sym.imp.xxx）"))
                .put("address", new JSONObject().put("type", "string").put("description",
                    "十六进制地址，如 0x1e910（disasm/decompile/pseudo_c 可与 function 二选一；disasm 需配 count）"))
                .put("target", new JSONObject().put("type", "string").put("description",
                    "xrefs 的目标：函数/符号名、字符串内容或 0x 地址"))
                .put("count", new JSONObject().put("type", "integer").put("description",
                    "按 address 反汇编的指令条数，默认 120，最大 5000"))
                .put("depth", new JSONObject().put("type", "string").put("description",
                    "functions/xrefs 的分析深度：auto（默认，代码段小时全量、否则轻量）/ light（只做引用分析，"
                        + "函数只列符号）/ deep（全量分析，大库可能数分钟）"))
                .put("encoding", new JSONObject().put("type", "string").put("description",
                    "strings 编码：all/ascii/utf8/utf16le/utf16be"))
                .put("min_length", new JSONObject().put("type", "integer").put("description",
                    "strings 最短长度，默认 4"))
                .put("section", new JSONObject().put("type", "string").put("description",
                    "strings 限定区段，如 .rodata"))
                .put("limit", new JSONObject().put("type", "integer").put("description",
                    "strings 结果上限，默认 200")))
        .put("required", new JSONArray().put("file_path"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    String filePath = input.optString("file_path", "").trim();
    if (filePath.isEmpty()) {
      return error("file_path 不能为空");
    }
    String action = input.optString("action", "info").trim().toLowerCase(Locale.ROOT);
    switch (action) {
      case "info":
        return wrap(new FileTypeTool().execute(input, context));
      case "sections":
      case "segments":
      case "symbols":
      case "needed":
        try {
          JSONObject copy = new JSONObject(input.toString());
          copy.put("action", action);
          return wrap(new NativeSymbolsTool().execute(copy, context));
        } catch (JSONException e) {
          return error("参数错误：" + e.getMessage());
        }
      case "strings":
        return wrap(new BinaryStringsTool().execute(input, context));
      // 需要 r2 的动作：先解析路径、确认是普通文件并读出 ELF 元数据，再分派。
      case "functions":
      case "afl":
      case "disasm":
      case "pdf":
      case "xrefs":
      case "decompile":
      case "pseudo_c":
      case "iz":
      case "iI": {
        Session session;
        try {
          session = open(filePath, context);
        } catch (IOException e) {
          return error(e.getMessage());
        }
        switch (action) {
          case "functions":
          case "afl":
            return functions(session, depth(input), context);
          case "disasm":
          case "pdf":
            return disasm(input, session, context);
          case "xrefs":
            return xrefs(input, session, depth(input), context);
          case "decompile":
            return decompile(input, session, context, false);
          case "pseudo_c":
            return decompile(input, session, context, true);
          default:
            return legacy(action, session, context);
        }
      }
      default:
        return error("未知 action：" + action
            + "。可用：info/sections/segments/symbols/needed/strings/functions/disasm/xrefs/decompile/pseudo_c/afl/pdf/iz/iI");
    }
  }

  private ToolResult wrap(ToolResult result) {
    return result.isError() ? error(result.getContent()) : ok(result.getContent());
  }

  // ---- r2 动作 ----

  private ToolResult functions(Session session, String depth, ToolContext context) {
    if (!isKnownDepth(depth)) {
      return error(DEPTH_MESSAGE);
    }
    boolean deep = isDeep(depth, session.elf);
    if (!deep) {
      List<String> lines = symbolLines(session.elf);
      if (!lines.isEmpty()) {
        return ok(functionList("函数（来自 ELF 符号表）", lines)
            + "没有符号的函数（被 strip 掉的内部函数）不在其中；需要时用 depth=deep 做全量函数发现，大库可能耗时数分钟。\n");
      }
    }
    R2Outcome run = runR2((deep ? "aaa;" : "aap;") + "aflj", session, context);
    if (run.error != null) {
      List<String> lines = symbolLines(session.elf);
      return lines.isEmpty()
          ? error(run.error)
          : ok("r2 不可用，以下只是 ELF 符号表里的函数，不是函数发现：\n"
              + functionList("函数（来自 ELF 符号表）", lines) + "r2 报错：" + run.error + "\n");
    }
    JSONArray array = extractJsonArray(run.output);
    if (array == null) {
      return ok("r2 functions 输出（未解析为 JSON）：\n"
          + ReverseToolSupport.truncate(run.output, MAX_OUTPUT_CHARS) + run.notes);
    }
    return ok(functionList(deep ? "函数（全量分析）" : "函数（按序言特征发现）", r2FunctionLines(array))
        + run.notes);
  }

  private ToolResult disasm(JSONObject input, Session session, ToolContext context) {
    String function = input.optString("function", "").trim();
    String address = input.optString("address", "").trim();
    int count = clamp(input.optInt("count", 120), 1, 5000);
    if (function.isEmpty() == address.isEmpty()) {
      return error("disasm 需要 function 或 address 二选一。");
    }
    if (!address.isEmpty() && !isAddress(address)) {
      return error(ADDRESS_MESSAGE);
    }
    String command;
    if (function.isEmpty()) {
      command = "pd " + count + " @ " + address;
    } else {
      Target target = resolve(function, session.elf);
      if (target.problem != null) {
        return error(target.problem);
      }
      if (!target.found) {
        return error(notFound(function));
      }
      command = "s " + target.seek + ";af;pdf";
    }
    R2Outcome run = runR2(command, session, context);
    return run.error != null
        ? error(run.error)
        : ok(ReverseToolSupport.truncate(run.output, MAX_OUTPUT_CHARS) + run.notes);
  }

  private ToolResult xrefs(JSONObject input, Session session, String depth, ToolContext context) {
    String target = input.optString("target", "").trim();
    if (target.isEmpty()) {
      return error("xrefs 需要 target（函数名/符号名、字符串内容或 0x 地址）。");
    }
    if (!isKnownDepth(depth)) {
      return error(DEPTH_MESSAGE);
    }
    boolean deep = isDeep(depth, session.elf);
    // aa 让 r2 给本地 PLT 跳板起名（sym.plt.xxx）并让引用带上所在函数；约 4 ms/符号，
    // 符号太多的大库负担得起的时间有限，那时只做引用分析。
    boolean pltNamed = !deep && session.elf != null
        && session.elf.symbols.size() <= PLT_NAMING_SYMBOL_LIMIT;
    String analysis = deep ? "aaa;" : (pltNamed ? "aa;" : "") + "aar;aav;";
    if (isAddress(target)) {
      return xrefsFor(analysis + "axtj @ " + target, target, session, context);
    }
    if (target.matches(NAME_PATTERN)) {
      Target resolved = resolve(target, session.elf);
      if (resolved.found) {
        if (!resolved.definedFunction) {
          return xrefsFor(analysis + "axtj @ " + resolved.seek, target, session, context);
        }
        // 导出函数在库内可能经 PLT 跳板调用（老工具链的默认行为），那种引用指向跳板而不是函数体。
        // 跳板标志 sym.plt.xxx 不一定存在；用 @@ 形式查询，不存在时 r2 静默跳过。
        R2Outcome run = runR2(analysis + "axtj @ " + resolved.seek + ";?e " + SECTION_MARKER
            + ";axtj @@ sym.plt." + resolved.symbolName, session, context);
        if (run.error != null) {
          return error(run.error);
        }
        String[] sections = run.output.split(Pattern.quote(SECTION_MARKER));
        String direct = xrefsBody(section(sections, 0));
        String viaPlt = xrefsBody(section(sections, 1));
        StringBuilder report = new StringBuilder("目标 ").append(target).append("（函数体 ")
            .append(resolved.seek).append("）：\n")
            .append(direct.isEmpty() ? "  （无直接引用）\n" : direct);
        if (!viaPlt.isEmpty()) {
          report.append("经 PLT 跳板 sym.plt.").append(resolved.symbolName).append("：\n").append(viaPlt);
        } else if (!pltNamed) {
          report.append("（符号过多，未做 PLT 跳板分析：库内对导出函数的调用若经 PLT 跳板，这里看不到。）\n");
        }
        return ok(report.append(run.notes).toString());
      }
    }
    return stringXrefs(analysis, target, session, context);
  }

  private ToolResult xrefsFor(String command, String display, Session session, ToolContext context) {
    R2Outcome run = runR2(command, session, context);
    if (run.error != null) {
      return error(run.error);
    }
    String body = xrefsBody(run.output);
    return ok("目标 " + display + "：\n" + (body.isEmpty() ? "  （无代码引用）\n" : body) + run.notes);
  }

  private ToolResult stringXrefs(String analysis, String text, Session session, ToolContext context) {
    for (int i = 0; i < text.length(); i++) {
      if (Character.isISOControl(text.charAt(i))) {
        return error("target 含控制字符，无法按字符串搜索。");
      }
    }
    if (session.elf == null || session.data == null) {
      return error("按字符串找引用只支持能读入内存的 ELF 文件；其它格式请先用 binary_strings 取地址，再按 0x 地址查询。");
    }
    List<Long> hits = stringAddresses(session.data, session.elf, text);
    if (hits.isEmpty()) {
      return ok("文件里没有找到字符串 \"" + text + "\"；可用 binary_strings 确认内容与编码。");
    }
    StringBuilder command = new StringBuilder(analysis);
    for (Long hit : hits) {
      command.append("axtj @ 0x").append(Long.toHexString(hit)).append(";?e ").append(SECTION_MARKER).append(';');
    }
    R2Outcome run = runR2(command.toString(), session, context);
    if (run.error != null) {
      return error(run.error);
    }
    String[] sections = run.output.split(Pattern.quote(SECTION_MARKER));
    StringBuilder report = new StringBuilder();
    for (int i = 0; i < hits.size(); i++) {
      String body = xrefsBody(section(sections, i));
      if (!body.isEmpty()) {
        report.append("字符串 \"").append(text).append("\" @ 0x").append(Long.toHexString(hits.get(i))).append("：\n")
            .append(body);
      }
    }
    if (report.length() == 0) {
      report.append("字符串 \"").append(text).append("\" 出现 ").append(hits.size()).append(" 处，但没有代码引用它")
          .append(analysis.contains("aaa") ? "" : "（经指针表或重定位的间接引用需要 depth=deep 才可能找到）")
          .append("。\n");
    }
    if (hits.size() == MAX_STRING_HITS) {
      report.append("（最多检查前 ").append(MAX_STRING_HITS).append(" 处匹配，可能不全）\n");
    }
    return ok(report.append(run.notes).toString());
  }

  private ToolResult decompile(JSONObject input, Session session, ToolContext context, boolean pseudoC) {
    String action = pseudoC ? "pseudo_c" : "decompile";
    String function = input.optString("function", "").trim();
    String address = input.optString("address", "").trim();
    if (function.isEmpty() == address.isEmpty()) {
      return error(action + " 需要 function 或 address 二选一。");
    }
    if (!address.isEmpty() && !isAddress(address)) {
      return error(ADDRESS_MESSAGE);
    }
    String label = address;
    if (!function.isEmpty()) {
      Target target = resolve(function, session.elf);
      if (target.problem != null) {
        return error(target.problem);
      }
      if (!target.found) {
        return error(notFound(function));
      }
      label = target.seek;
    }
    if (!pseudoC && decompilerMissing()) {
      return error(decompilerHint(null));
    }
    R2Outcome run = runR2("s " + label + ";af;" + (pseudoC ? "pdc" : "pdgj"), session, context);
    if (run.error != null) {
      // 根本没有可用的 r2 时，原因已经写清楚了，不必再套一层「反编译失败、检查插件」的提示。
      boolean explained = pseudoC || run.runtimeMissing;
      return error(explained ? run.error : run.error + "\n" + decompilerHint(run.error));
    }
    String head = "目标 " + label + "。";
    if (pseudoC) {
      return ok(head + "r2 伪 C（pdc，非 Ghidra；质量有限，仅供定位控制流，以 disasm 为准）：\n"
          + ReverseToolSupport.truncate(run.output, MAX_OUTPUT_CHARS) + run.notes);
    }
    String code = decompiledCode(run.output);
    if (code == null) {
      return error(decompilerHint(run.notes.isEmpty() ? "r2ghidra 没有返回伪代码。" : run.notes));
    }
    return ok(head + "Ghidra 反编译的近似 C（变量名与类型是反推的，以 disasm 为准）：\n"
        + ReverseToolSupport.truncate(code, MAX_OUTPUT_CHARS) + run.notes);
  }

  /** 运行时已经明确没有反编译插件时不必再启动一次 r2。 */
  private boolean decompilerMissing() {
    return engine != null && engine.isAvailable() && !engine.isDecompilerAvailable();
  }

  private String decompilerHint(String cause) {
    if (decompilerMissing()) {
      return "当前运行时没有可用的 r2ghidra 反编译插件（内置引擎的插件没装好，或用的是不带插件的外部 r2）。"
          + "可改用 pseudo_c（r2 自带伪 C，质量较低），或用 disasm + xrefs 做结构化分析。";
    }
    return (engine != null && engine.isAvailable() ? engine.displayName() : "外部 r2")
        + " 未能完成反编译。原因：" + cause
        + "\n提示安装 r2ghidra 说明插件没装好；目标地址不是函数起点时也会没有结果，可先 disasm 确认。"
        + "也可改用 pseudo_c（r2 自带伪 C，质量较低）。";
  }

  private ToolResult legacy(String action, Session session, ToolContext context) {
    R2Outcome run = runR2(action, session, context);
    if (run.error != null) {
      return error(run.error);
    }
    if (run.output.trim().isEmpty()) {
      return ok("r2 " + action + " 无输出。可能文件无法识别或该动作无结果：" + session.file.getPath());
    }
    return ok(ReverseToolSupport.truncate(run.output, MAX_OUTPUT_CHARS) + run.notes);
  }

  // ---- 目标与名字解析 ----

  /** 一次 r2 动作的目标：解析后的文件、读入的内容（过大则为 null）与 ELF 元数据（非 ELF 则为 null）。 */
  private static final class Session {
    final File file;
    final byte[] data;
    final ElfFile elf;

    Session(File file, byte[] data, ElfFile elf) {
      this.file = file;
      this.data = data;
      this.elf = elf;
    }
  }

  /** 名字解析的结果；{@code seek} 是能直接放进 {@code s <seek>;} 的表达式。 */
  private static final class Target {
    static final Target MISSING = new Target(null, false, false, null, null);

    final String seek;
    final boolean found;
    /** ELF 里定义的函数：xrefs 需要再查一遍它的 PLT 跳板。 */
    final boolean definedFunction;
    /** 非空表示这个名字不能当函数用（例如它是数据符号）。 */
    final String problem;
    /** 定义它的符号名（去掉 sym. 前缀），用于拼 sym.plt.xxx。 */
    final String symbolName;

    Target(String seek, boolean found, boolean definedFunction, String problem, String symbolName) {
      this.seek = seek;
      this.found = found;
      this.definedFunction = definedFunction;
      this.problem = problem;
      this.symbolName = symbolName;
    }
  }

  private Session open(String filePath, ToolContext context) throws IOException {
    File file = FileToolPathPolicy.resolve(context, filePath);
    if (!file.isFile()) {
      throw new IOException("文件不存在或不是普通文件：" + filePath);
    }
    ToolContext.CancellationSignal cancel = context == null ? null : context.getCancellation();
    byte[] data;
    try {
      data = ParseUtil.readFile(file, ElfFile.MAX_FILE_BYTES, cancel);
    } catch (InterruptedIOException e) {
      throw e;
    } catch (IOException e) {
      // 读不进内存（过大等）：没有符号表可用，照常交给 r2 按路径分析。
      return new Session(file, null, null);
    }
    return new Session(file, data, ElfFile.hasMagic(data) ? ElfFile.parse(data) : null);
  }

  private static Target resolve(String name, ElfFile elf) {
    Matcher discovered = DISCOVERED_FUNCTION.matcher(name);
    if (discovered.matches()) {
      return new Target("0x" + discovered.group(1), true, false, null, null);
    }
    if (!name.matches(NAME_PATTERN)) {
      return new Target(null, false, false,
          "名字含非法字符，只允许字母、数字和 _ . $；带特殊字符的符号请改用 address 指定地址。", null);
    }
    if (elf != null) {
      String bare = name.startsWith("sym.") ? name.substring(4) : name;
      ElfFile.Symbol symbol = findSymbol(elf, bare);
      if (symbol != null) {
        if (!symbol.defined()) {
          return new Target("sym.imp." + bare, true, false, null, null);
        }
        boolean code = symbol.function() || (symbol.info & 0xf) == STT_IFUNC;
        return new Target("0x" + Long.toHexString(symbol.value), true, code,
            code ? null : name + " 在符号表里不是函数（" + elf.symbolTypeName(symbol.info)
                + "），不能当函数查看；要查谁引用它请用 xrefs。",
            bare);
      }
    }
    return isR2Flag(name) ? new Target(name, true, false, null, null) : Target.MISSING;
  }

  /** 同名符号优先取「已定义的函数」，否则取第一个（例如只有导入项）。 */
  private static ElfFile.Symbol findSymbol(ElfFile elf, String name) {
    ElfFile.Symbol fallback = null;
    for (ElfFile.Symbol symbol : elf.symbols) {
      if (symbol.name.equals(name)) {
        if (symbol.defined() && (symbol.function() || (symbol.info & 0xf) == STT_IFUNC)) {
          return symbol;
        }
        if (fallback == null) {
          fallback = symbol;
        }
      }
    }
    return fallback;
  }

  private static boolean isR2Flag(String name) {
    for (String prefix : R2_FLAG_PREFIXES) {
      if (name.startsWith(prefix)) {
        return true;
      }
    }
    return false;
  }

  private static String notFound(String name) {
    return "找不到「" + name + "」：它不在 ELF 符号表里，也不是 r2 的标志名。"
        + "可用 functions 列出函数（无符号的函数形如 fcn.00001234），或改用 address 指定十六进制地址。";
  }

  // ---- 输出整理 ----

  private static List<String> symbolLines(ElfFile elf) {
    Map<String, ElfFile.Symbol> unique = new LinkedHashMap<>();
    if (elf != null) {
      for (ElfFile.Symbol symbol : elf.functionSymbols(true)) {
        unique.putIfAbsent(symbol.name, symbol);
      }
    }
    List<ElfFile.Symbol> symbols = new ArrayList<>(unique.values());
    symbols.sort(Comparator.comparingLong(symbol -> symbol.value));
    List<String> lines = new ArrayList<>(symbols.size());
    for (ElfFile.Symbol symbol : symbols) {
      lines.add(String.format(Locale.ROOT, "  0x%x %6d %s", symbol.value, symbol.size, symbol.name));
    }
    return lines;
  }

  /** {@code aflj} 的每一项：地址在 {@code addr} 字段（不是 offset）。 */
  private static List<String> r2FunctionLines(JSONArray array) {
    List<String> lines = new ArrayList<>();
    for (int i = 0; i < array.length(); i++) {
      JSONObject item = array.optJSONObject(i);
      String name = item == null ? "" : field(item, "name");
      if (name.isEmpty()) {
        continue;
      }
      lines.add(String.format(Locale.ROOT, "  0x%x %6d %s",
          item.optLong("addr", 0), item.optLong("size", 0), name));
    }
    return lines;
  }

  private static String functionList(String title, List<String> lines) {
    StringBuilder sb = new StringBuilder(title).append("，共 ").append(lines.size()).append(" 个：\n");
    for (int i = 0; i < lines.size() && i < MAX_LIST; i++) {
      sb.append(lines.get(i)).append('\n');
    }
    if (lines.size() > MAX_LIST) {
      sb.append("  ... 省略 ").append(lines.size() - MAX_LIST).append(" 个\n");
    }
    return sb.toString();
  }

  /** 一段 axtj 输出（找不到 JSON 时原样返回）；没有引用时返回空串。 */
  private static String xrefsBody(String output) {
    String text = output == null ? "" : output.trim();
    if (text.isEmpty()) {
      return "";
    }
    JSONArray array = extractJsonArray(text);
    if (array == null) {
      return "  " + ReverseToolSupport.truncate(text, MAX_OUTPUT_CHARS) + "\n";
    }
    StringBuilder sb = new StringBuilder();
    for (int i = 0; i < array.length() && i < MAX_LIST; i++) {
      JSONObject item = array.optJSONObject(i);
      if (item == null) {
        continue;
      }
      // 优先用分析出的函数名；没做过函数分析时 r2 给「最近符号+偏移」。
      String where = field(item, "fcn_name", "name");
      sb.append(String.format(Locale.ROOT, "  0x%-8x %-5s %s",
          item.optLong("from", 0), field(item, "type"), where));
      String opcode = field(item, "opcode");
      if (!opcode.isEmpty()) {
        sb.append("    [").append(opcode).append(']');
      }
      sb.append('\n');
    }
    if (sb.length() == 0) {
      return "";
    }
    if (array.length() > MAX_LIST) {
      sb.append("  ... 省略 ").append(array.length() - MAX_LIST).append(" 条\n");
    }
    return sb.toString();
  }

  private static String section(String[] sections, int index) {
    return sections.length > index ? sections[index] : "";
  }

  private static String field(JSONObject item, String... keys) {
    for (String key : keys) {
      if (!item.isNull(key)) {
        String value = item.optString(key, "");
        if (!value.isEmpty()) {
          return value;
        }
      }
    }
    return "";
  }

  /** {@code pdgj} 输出 {@code {"code": "...", "annotations": [...]}}；只取代码本身。 */
  static String decompiledCode(String output) {
    if (output == null) {
      return null;
    }
    int brace = output.indexOf('{');
    if (brace < 0) {
      return null;
    }
    try {
      String code = new JSONObject(output.substring(brace)).optString("code", "");
      return code.trim().isEmpty() ? null : code;
    } catch (JSONException e) {
      return null;
    }
  }

  /**
   * r2 把分析进度刷在 stderr。成功时只留 WARN/ERROR 行（附在结果末尾）；
   * 失败时去掉 INFO/HINT 进度行、保留其余内容——包括运行器自己写的「内存超限」「已取消」。
   */
  static String diagnostics(String stderr, boolean warningsOnly) {
    if (stderr == null || stderr.isEmpty()) {
      return "";
    }
    Set<String> kept = new LinkedHashSet<>();
    for (String line : stderr.split("\n")) {
      String trimmed = line.trim();
      boolean progress = trimmed.startsWith("INFO:") || trimmed.startsWith("HINT:");
      boolean warning = trimmed.startsWith("WARN:") || trimmed.startsWith("ERROR:");
      if (warningsOnly ? warning : !trimmed.isEmpty() && !progress) {
        kept.add(trimmed);
      }
    }
    return ReverseToolSupport.truncate(String.join("\n", kept), 2000);
  }

  /** 在 ELF 的可装载内容里找字符串出现的位置（UTF-8 与 UTF-16LE），换算成虚拟地址。 */
  static List<Long> stringAddresses(byte[] data, ElfFile elf, String text) {
    List<Long> result = new ArrayList<>();
    for (byte[] needle : new byte[][] {
        text.getBytes(StandardCharsets.UTF_8), text.getBytes(StandardCharsets.UTF_16LE)}) {
      for (ElfFile.Segment segment : elf.segments) {
        if (segment.type != ElfFile.PT_LOAD || !ElfFile.inFile(data, segment.offset, segment.filesz)) {
          continue;
        }
        int from = (int) segment.offset;
        int to = (int) (segment.offset + segment.filesz);
        for (int at = indexOf(data, needle, from, to);
            at >= 0 && result.size() < MAX_STRING_HITS;
            at = indexOf(data, needle, at + 1, to)) {
          long vaddr = segment.vaddr + (at - segment.offset);
          if (!result.contains(vaddr)) {
            result.add(vaddr);
          }
        }
      }
    }
    return result;
  }

  private static int indexOf(byte[] data, byte[] needle, int from, int to) {
    int last = to - needle.length;
    for (int at = from; at <= last; at++) {
      if (data[at] != needle[0]) {
        continue;
      }
      int i = 1;
      while (i < needle.length && data[at + i] == needle[i]) {
        i++;
      }
      if (i == needle.length) {
        return at;
      }
    }
    return -1;
  }

  /** 代码段的字节数；没有区段表时退回可执行 LOAD 段。 */
  static long codeBytes(ElfFile elf) {
    long bytes = 0;
    for (ElfFile.Section section : elf.sections) {
      if (section.executable()) {
        bytes += section.size;
      }
    }
    if (bytes == 0) {
      for (ElfFile.Segment segment : elf.segments) {
        if (segment.type == ElfFile.PT_LOAD && (segment.flags & 1) != 0) {
          bytes += segment.filesz;
        }
      }
    }
    return bytes;
  }

  private static boolean isDeep(String depth, ElfFile elf) {
    return "deep".equals(depth)
        || ("auto".equals(depth) && elf != null && codeBytes(elf) <= DEEP_CODE_LIMIT);
  }

  private static boolean isKnownDepth(String depth) {
    return "auto".equals(depth) || "light".equals(depth) || "deep".equals(depth);
  }

  private static String depth(JSONObject input) {
    String depth = input.optString("depth", "auto").trim().toLowerCase(Locale.ROOT);
    return depth.isEmpty() ? "auto" : depth;
  }

  // ---- r2 执行 ----

  private static final class R2Outcome {
    final String output;
    /** 非空表示失败。 */
    final String error;
    /** 成功时 r2 的 WARN 行，附在结果末尾。 */
    final String notes;

    /** 失败是因为根本没有可用的 r2（内置的没装上、外部也没有），不是 r2 自己报的错。 */
    final boolean runtimeMissing;

    R2Outcome(String output, String error, String notes) {
      this(output, error, notes, false);
    }

    R2Outcome(String output, String error, String notes, boolean runtimeMissing) {
      this.output = output == null ? "" : output;
      this.error = error;
      this.notes = notes == null || notes.isEmpty() ? "" : "\n[r2 警告]\n" + notes + "\n";
      this.runtimeMissing = runtimeMissing;
    }

    /** 根本没有可用的 r2：消息本身已经说明了原因和替代方案。 */
    static R2Outcome unavailable(String message) {
      return new R2Outcome(null, message, "", true);
    }
  }

  private R2Outcome runR2(String command, Session session, ToolContext context) {
    String cwd = context == null ? "" : context.getHomePath();
    ToolContext.CancellationSignal runCancel = context == null ? null : context.getCancellation();
    ShellRequest.CancellationSignal cancel = runCancel == null ? null : runCancel::isCancelled;
    String path = session.file.getAbsolutePath();
    // 引擎是可选组件：先用这次调用的取消信号把它装好，再看能不能用。装不上就照常回退。
    if (engine != null && engine.prepare(context) && engine.isAvailable()) {
      List<String> args = new ArrayList<>(R2_ARGS.length + 3);
      Collections.addAll(args, R2_ARGS);
      args.add("-c");
      args.add(command);
      // 路径是绝对路径，不会以 - 开头。不要加 "--"：r2 不把它当选项结束符，
      // 加了之后文件不会被加载（读出来全是 0xff，分析结果为空）。
      args.add(path);
      return outcome(engine.run(args, cwd, TIMEOUT_MS, cancel), engine.displayName());
    }

    if (registry == null) {
      return R2Outcome.unavailable(noR2Message());
    }
    ShellBackendRegistry.Resolution resolution = registry.forContext(context).resolveActive();
    if (!resolution.isUsable()) {
      return R2Outcome.unavailable(noR2Message() + "\n（没有可用的 shell 后端，无法回退外部 r2）");
    }
    ShellBackend backend = resolution.getBackend();
    String r2 = ReverseToolSupport.probeExecutable(backend, "r2", cwd);
    if (r2 == null) {
      r2 = ReverseToolSupport.probeExecutable(backend, "radare2", cwd);
    }
    if (r2 == null) {
      return R2Outcome.unavailable(noR2Message());
    }
    String shellCommand = ReverseToolSupport.quote(r2) + " " + String.join(" ", R2_ARGS)
        + " -c " + ReverseToolSupport.quote(command) + " " + ReverseToolSupport.quote(path);
    return outcome(ReverseToolSupport.run(backend, shellCommand, cwd, TIMEOUT_MS, cancel), "外部 r2");
  }

  private static R2Outcome failure(String message) {
    return new R2Outcome(null, message, "");
  }

  private static R2Outcome outcome(ShellRequest.ShellResult result, String runnerName) {
    if (result == null) {
      return failure(runnerName + " 没有返回结果。");
    }
    String out = result.getStdout();
    String warnings = diagnostics(result.getStderr(), true);
    if (result.isTimedOut()) {
      return failure(runnerName + " 分析超时（上限 " + TIMEOUT_MS / 1000 + " 秒），已终止。"
          + "可改用 depth=light，或按函数名/地址缩小范围。");
    }
    if (result.getExitCode() != 0) {
      String details = diagnostics(result.getStderr(), false);
      return failure(runnerName + " 执行失败：" + ReverseToolSupport.truncate(
          details.isEmpty() ? out.trim() : details + "\n" + out.trim(), 2000));
    }
    // r2 找不到地址时退出码仍是 0，只是退回地址 0 继续执行；ERROR 行是唯一的失败信号。
    if (warnings.startsWith("ERROR:")) {
      return failure(runnerName + " 未能完成：" + warnings);
    }
    return new R2Outcome(out, null, warnings);
  }

  private String noR2Message() {
    String reason = "";
    if (engine != null) {
      String why = engine.unavailableReason();
      reason = "（" + engine.displayName() + (why.isEmpty() ? "" : "：" + why) + "）";
    }
    return "内置 r2 引擎不可用" + reason + "，且未检测到外部 radare2。"
        + "纯 Java 能力仍可用：file_type / native_symbols / binary_strings"
        + "（以及 binary_disasm 的 info/strings/sections/segments/symbols/needed）；"
        + "反汇编/函数/xref/反编译需要 r2。";
  }

  private static JSONArray extractJsonArray(String output) {
    if (output == null || output.isEmpty()) {
      return null;
    }
    int start = output.indexOf('[');
    int end = output.lastIndexOf(']');
    if (start < 0 || end <= start) {
      return null;
    }
    try {
      return new JSONArray(output.substring(start, end + 1));
    } catch (JSONException e) {
      return null;
    }
  }

  private static boolean isAddress(String value) {
    return value != null && value.matches("0x[0-9a-fA-F]+");
  }

  private static int clamp(int value, int min, int max) {
    return Math.max(min, Math.min(max, value));
  }

  private static final String ADDRESS_MESSAGE = "address 需要 0x 开头的十六进制地址。";
  private static final String DEPTH_MESSAGE = "depth 只能是 auto / light / deep。";
}
