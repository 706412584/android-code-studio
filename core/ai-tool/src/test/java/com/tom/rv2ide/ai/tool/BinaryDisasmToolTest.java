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
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.File;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import org.json.JSONObject;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

/**
 * 内置引擎路径下 {@code binary_disasm} 的命令拼装、名字解析与结果整理。
 *
 * <p>夹具是 {@link ElfFixture} 拼出来的小 ELF：导出函数 {@code JNI_OnLoad} @ 0x100e8（8 字节）、
 * {@code Java_com_example_Native_init} @ 0x100f0，局部函数 {@code helper} @ 0x10108，
 * 导入 {@code __android_log_print}，{@code .rodata} 从 0x10128 起是 "Build ready"。
 * 代码段只有 64 字节，所以 {@code auto} 深度在这里就是全量分析。
 */
class BinaryDisasmToolTest {

  private static final String MARK = "ACS_SECTION_9d41";
  private static final List<String> FIXED_ARGS = Arrays.asList(
      "-N", "-e", "scr.color=0", "-e", "asm.bytes=false", "-e", "asm.lines=false", "-q");

  @TempDir Path temp;
  private Path lib;
  private FakeEngine engine;
  private BinaryDisasmTool tool;

  /** 记录每次调用的完整参数，并返回预设结果。 */
  private static final class FakeEngine implements NativeToolRunner {
    final List<List<String>> calls = new ArrayList<>();
    int preparations;
    boolean prepared = true;
    boolean available = true;
    boolean decompiler = true;
    String reason = "测试 r2 起不来";
    ShellRequest.ShellResult next = ok("");

    @Override
    public String displayName() {
      return "测试 r2";
    }

    @Override
    public boolean prepare(ToolContext context) {
      preparations++;
      return prepared;
    }

    @Override
    public boolean isAvailable() {
      return available;
    }

    @Override
    public String unavailableReason() {
      return available ? "" : reason;
    }

    @Override
    public boolean isDecompilerAvailable() {
      return available && decompiler;
    }

    @Override
    public ShellRequest.ShellResult run(List<String> args, String cwd, long timeoutMs,
        ShellRequest.CancellationSignal cancel) {
      calls.add(new ArrayList<>(args));
      return next;
    }

    /** 参数是 [r2 选项..., -c, 命令, 路径]：取 -c 后面那一个。 */
    String command() {
      List<String> last = calls.get(calls.size() - 1);
      return last.get(last.indexOf("-c") + 1);
    }

    List<String> args() {
      return calls.get(calls.size() - 1);
    }
  }

  @BeforeEach
  void setUp() throws IOException {
    // 文件名带空格和引号：路径是作为独立参数传的，不该需要任何转义。
    lib = Files.write(temp.resolve("lib foo's.so"), new ElfFixture(true, true).build());
    engine = new FakeEngine();
    tool = new BinaryDisasmTool(null, engine);
  }

  private ToolResult call(JSONObject input) {
    return tool.execute(input.put("file_path", lib.getFileName().toString()), context());
  }

  private ToolContext context() {
    return ToolContext.builder().homePath(temp.toString()).build();
  }

  private String canonicalPath() throws IOException {
    return FileToolPathPolicy.resolve(context(), lib.getFileName().toString()).getAbsolutePath();
  }

  private static String functionLine(long address, long size, String name) {
    return String.format(Locale.ROOT, "  0x%x %6d %s", address, size, name);
  }

  // ---- functions ----

  @Test
  void functionsLightComesFromTheSymbolTableWithoutStartingR2() throws Exception {
    ToolResult r = call(new JSONObject().put("action", "functions").put("depth", "light"));
    assertFalse(r.isError(), r.getContent());
    assertTrue(r.getContent().contains(functionLine(0x100e8L, 8, "JNI_OnLoad")), r.getContent());
    assertTrue(r.getContent().contains(
        functionLine(0x100f0L, 20, "Java_com_example_Native_init")), r.getContent());
    assertTrue(r.getContent().contains(functionLine(0x10108L, 8, "helper")),
        "没被完全 strip 的库，.symtab 里的局部函数也带名字，同样列出来");
    assertTrue(r.getContent().contains("depth=deep"), "说明怎么找到没有符号的函数");
    assertFalse(r.getContent().contains("__android_log_print"), "导入项不是本库的函数");
    assertEquals(0, engine.calls.size(), "有符号表时轻量深度不应启动 r2");
  }

  @Test
  void functionsAutoAnalysesSmallFilesInFull() throws Exception {
    engine.next = ok("[]");
    call(new JSONObject().put("action", "functions"));
    assertEquals("aaa;aflj", engine.command(), "代码段很小时全量分析只要几秒，直接给完整的函数列表");
  }

  @Test
  void functionsDeepRunsFullAnalysisAndParsesJson() throws Exception {
    engine.next = ok("[{\"addr\":65768,\"name\":\"sym.JNI_OnLoad\",\"size\":8},"
        + "{\"addr\":65784,\"name\":\"fcn.000100f8\",\"size\":12}]");
    ToolResult r = call(new JSONObject().put("action", "functions").put("depth", "deep"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("aaa;aflj", engine.command());
    assertTrue(r.getContent().contains(functionLine(0x100e8L, 8, "sym.JNI_OnLoad")), r.getContent());
    assertTrue(r.getContent().contains(functionLine(0x100f8L, 12, "fcn.000100f8")), r.getContent());
  }

  @Test
  void functionsWithoutSymbolsFallBackToPreludeDiscovery() throws Exception {
    Files.write(lib, "not an elf".getBytes(StandardCharsets.UTF_8));
    engine.next = ok("[{\"addr\":4096,\"name\":\"fcn.00001000\",\"size\":16}]");
    ToolResult r = call(new JSONObject().put("action", "functions"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("aap;aflj", engine.command());
    assertTrue(r.getContent().contains(functionLine(0x1000L, 16, "fcn.00001000")), r.getContent());
  }

  @Test
  void functionsFallBackToSymbolsWhenTheEngineFails() throws Exception {
    engine.next = new ShellRequest.ShellResult(1, "", "cannot locate symbol", false, false);
    ToolResult r = call(new JSONObject().put("action", "functions").put("depth", "deep"));
    assertFalse(r.isError(), r.getContent());
    assertTrue(r.getContent().contains("不是函数发现"), r.getContent());
    assertTrue(r.getContent().contains("JNI_OnLoad"), r.getContent());
    assertTrue(r.getContent().contains("cannot locate symbol"), r.getContent());
  }

  @Test
  void unknownDepthIsRejectedBeforeRunningAnything() throws Exception {
    ToolResult r = call(new JSONObject().put("action", "xrefs").put("target", "JNI_OnLoad")
        .put("depth", "full"));
    assertTrue(r.isError());
    assertEquals(0, engine.calls.size());
  }

  // ---- 引擎按需安装 ----

  @Test
  void theEngineIsAskedToPrepareItselfBeforeTheFirstR2Command() throws Exception {
    engine.next = ok("[]");
    call(new JSONObject().put("action", "functions"));
    assertEquals(1, engine.preparations, "每次 r2 动作前问一次运行器是否就位");
    assertEquals(1, engine.calls.size());
  }

  @Test
  void anEngineThatCannotBePreparedIsNeverStartedAndItsReasonIsReported() throws Exception {
    engine.prepared = false;
    engine.available = false;
    engine.reason = "尚未安装，自动下载失败（HTTP 404）";
    ToolResult r = call(new JSONObject().put("action", "disasm").put("function", "JNI_OnLoad"));
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("尚未安装，自动下载失败（HTTP 404）"), r.getContent());
    assertEquals(0, engine.calls.size(), "没准备好就不该去启动它");
  }

  @Test
  void aMissingRuntimeIsReportedOnceWithoutBlamingTheDecompilerPlugin() throws Exception {
    engine.prepared = false;
    engine.available = false;
    engine.reason = "尚未安装，自动下载失败（HTTP 404）";
    ToolResult r = call(new JSONObject().put("action", "decompile").put("function", "JNI_OnLoad"));
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("自动下载失败（HTTP 404）"), r.getContent());
    assertFalse(r.getContent().contains("r2ghidra"), "插件不是问题所在，别把模型引去查插件：" + r.getContent());
    assertFalse(r.getContent().contains("外部 r2 未能完成反编译"), "根本没有外部 r2 参与：" + r.getContent());
    assertEquals(1, r.getContent().split("纯 Java 能力仍可用", -1).length - 1,
        "同一段说明不该重复两遍：" + r.getContent());
  }

  @Test
  void actionsThatDoNotNeedR2NeverPrepareTheEngine() throws Exception {
    call(new JSONObject().put("action", "info"));
    call(new JSONObject().put("action", "functions").put("depth", "light"));
    assertEquals(0, engine.preparations);
  }

  // ---- 名字解析与单函数动作 ----

  @Test
  void disasmResolvesABareSymbolNameToItsAddress() throws Exception {
    engine.next = ok("0x100e8      ret");
    ToolResult r = call(new JSONObject().put("action", "disasm").put("function", "JNI_OnLoad"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("s 0x100e8;af;pdf", engine.command());
    assertTrue(r.getContent().contains("ret"), r.getContent());
  }

  @Test
  void everyCallPassesFixedArgumentsAndTheAbsolutePathLast() throws Exception {
    engine.next = ok("x");
    call(new JSONObject().put("action", "disasm").put("address", "0x100e8"));
    List<String> args = engine.args();
    assertEquals(FIXED_ARGS, args.subList(0, FIXED_ARGS.size()));
    assertEquals("-c", args.get(args.size() - 3));
    assertEquals(canonicalPath(), args.get(args.size() - 1), "路径必须是绝对路径，且是最后一个参数");
    assertFalse(args.contains("--"), "r2 不认 \"--\"，加了文件不会被加载");
  }

  @Test
  void disasmAcceptsTheNamesFunctionsReportsForUnsymbolizedCode() throws Exception {
    engine.next = ok("x");
    call(new JSONObject().put("action", "disasm").put("function", "fcn.000100F8"));
    assertEquals("s 0x000100F8;af;pdf", engine.command(), "名字里的十六进制就是地址，原样使用");
  }

  @Test
  void disasmResolvesLocalAndImportedSymbols() throws Exception {
    engine.next = ok("x");
    call(new JSONObject().put("action", "disasm").put("function", "helper"));
    assertEquals("s 0x10108;af;pdf", engine.command(), "局部函数在 .symtab 里有地址");

    engine.next = ok("x");
    call(new JSONObject().put("action", "disasm").put("function", "__android_log_print"));
    assertEquals("s sym.imp.__android_log_print;af;pdf", engine.command(), "导入项只有 PLT 跳板");

    engine.next = ok("x");
    call(new JSONObject().put("action", "disasm").put("function", "sym.imp.__android_log_print"));
    assertEquals("s sym.imp.__android_log_print;af;pdf", engine.command(), "r2 标志名原样透传");
  }

  @Test
  void disasmByAddressIsLinearAndHonoursCount() throws Exception {
    engine.next = ok("x");
    call(new JSONObject().put("action", "disasm").put("address", "0x100e8").put("count", 5));
    assertEquals("pd 5 @ 0x100e8", engine.command());
  }

  @Test
  void unknownNamesAndCommandModifiersAreRejectedWithoutRunning() throws Exception {
    for (String name : new String[] {"nope", "a;b", "a@b", "a:b", "a b", "$(x)", "a|b"}) {
      ToolResult r = call(new JSONObject().put("action", "disasm").put("function", name));
      assertTrue(r.isError(), name);
      assertTrue(r.getContent().contains("找不到") || r.getContent().contains("非法字符"),
          name + ": " + r.getContent());
    }
    assertEquals(0, engine.calls.size());
  }

  @Test
  void dataSymbolsAreNotTreatedAsFunctions() throws Exception {
    ToolResult r = call(new JSONObject().put("action", "decompile").put("function", "foo.c"));
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("不是函数"), r.getContent());
    assertEquals(0, engine.calls.size());
  }

  @Test
  void functionAndAddressAreMutuallyExclusiveAndTheAddressMustBeHex() throws Exception {
    assertTrue(call(new JSONObject().put("action", "disasm")).isError(), "两个都没给");
    assertTrue(call(new JSONObject().put("action", "disasm").put("function", "JNI_OnLoad")
        .put("address", "0x100e8")).isError(), "两个都给了");
    assertTrue(call(new JSONObject().put("action", "disasm").put("address", "100e8")).isError());
    assertEquals(0, engine.calls.size());
  }

  // ---- 反编译 ----

  @Test
  void decompileExtractsTheCodeFieldAndDropsAnnotations() throws Exception {
    engine.next = ok("{\"code\":\"\\nuint32_t f(int a)\\n{\\n    return a + 1;\\n}\\n\","
        + "\"annotations\":[{\"start\":1,\"type\":\"datatype\"}]}");
    ToolResult r = call(new JSONObject().put("action", "decompile").put("function", "JNI_OnLoad"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("s 0x100e8;af;pdgj", engine.command());
    assertTrue(r.getContent().contains("return a + 1;"), r.getContent());
    assertFalse(r.getContent().contains("annotations"), r.getContent());
  }

  @Test
  void decompileIsShortCircuitedWhenTheRuntimeHasNoPlugin() throws Exception {
    engine.decompiler = false;
    ToolResult r = call(new JSONObject().put("action", "decompile").put("function", "JNI_OnLoad"));
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("没有可用的 r2ghidra"), r.getContent());
    assertTrue(r.getContent().contains("pseudo_c"), "应给出替代方案");
    assertEquals(0, engine.calls.size(), "明知没有插件就不必再启动 r2");
  }

  @Test
  void decompileReportsEmptyOutputAndThePluginMissingMessage() throws Exception {
    engine.next = ok("");
    ToolResult empty = call(new JSONObject().put("action", "decompile").put("address", "0x100e8"));
    assertTrue(empty.isError());
    assertTrue(empty.getContent().contains("未能完成反编译"), empty.getContent());

    engine.next = new ShellRequest.ShellResult(
        1, "You need to install the plugin with r2pm -ci r2ghidra", "INFO: Analyze imports", false, false);
    ToolResult missing = call(new JSONObject().put("action", "decompile").put("address", "0x100e8"));
    assertTrue(missing.isError());
    assertTrue(missing.getContent().contains("r2pm"), missing.getContent());
    assertFalse(missing.getContent().contains("INFO:"), "进度行不该淹没真正的报错");
    assertTrue(missing.getContent().contains("pseudo_c"), "应给出替代方案");
  }

  @Test
  void pseudoCDoesNotNeedThePlugin() throws Exception {
    engine.decompiler = false;
    engine.next = ok("void f(void) {");
    ToolResult r = call(new JSONObject().put("action", "pseudo_c").put("function", "JNI_OnLoad"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("s 0x100e8;af;pdc", engine.command());
    assertTrue(r.getContent().contains("非 Ghidra"), "标明这不是 Ghidra 的结果");
  }

  // ---- xrefs ----

  @Test
  void xrefsOfAnExportedFunctionQueriesTheBodyAndItsPltStub() throws Exception {
    engine.next = ok("[]\n" + MARK + "\n[{\"from\":43690,\"type\":\"CALL\","
        + "\"opcode\":\"bl sym.plt.JNI_OnLoad\",\"fcn_name\":\"sym.real_entry\"}]");
    ToolResult r = call(new JSONObject().put("action", "xrefs").put("target", "JNI_OnLoad")
        .put("depth", "light"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("aa;aar;aav;axtj @ 0x100e8;?e " + MARK + ";axtj @@ sym.plt.JNI_OnLoad",
        engine.command());
    assertTrue(r.getContent().contains("（函数体 0x100e8）"), r.getContent());
    assertTrue(r.getContent().contains("无直接引用"), r.getContent());
    assertTrue(r.getContent().contains("经 PLT 跳板 sym.plt.JNI_OnLoad"), r.getContent());
    assertTrue(r.getContent().contains("  0xaaaa     CALL  sym.real_entry    [bl sym.plt.JNI_OnLoad]"),
        r.getContent());
  }

  @Test
  void xrefsOfAnImportOrAnAddressQueryOneTarget() throws Exception {
    engine.next = ok("[]");
    call(new JSONObject().put("action", "xrefs").put("target", "__android_log_print")
        .put("depth", "light"));
    assertEquals("aa;aar;aav;axtj @ sym.imp.__android_log_print", engine.command());

    engine.next = ok("[]");
    ToolResult r = call(new JSONObject().put("action", "xrefs").put("target", "0x10128")
        .put("depth", "light"));
    assertEquals("aa;aar;aav;axtj @ 0x10128", engine.command());
    assertTrue(r.getContent().contains("（无代码引用）"), r.getContent());
  }

  @Test
  void xrefsOfAStringFindsItsAddressInJavaAndNeverPutsTheTextOnTheCommandLine() throws Exception {
    ToolResult absent = call(new JSONObject().put("action", "xrefs")
        .put("target", "Build; ready @ $(pwn)").put("depth", "light"));
    assertFalse(absent.isError(), absent.getContent());
    assertTrue(absent.getContent().contains("没有找到字符串"), absent.getContent());
    assertEquals(0, engine.calls.size(), "文件里没有这段文字就不必启动 r2");

    engine.next = ok("[]");
    call(new JSONObject().put("action", "xrefs").put("target", "Build ready").put("depth", "light"));
    assertEquals("aa;aar;aav;axtj @ 0x10128;?e " + MARK + ";", engine.command());
  }

  @Test
  void xrefsDeepUsesFullAnalysis() throws Exception {
    engine.next = ok("[{\"from\":65768,\"type\":\"CALL\"}]");
    ToolResult r = call(new JSONObject().put("action", "xrefs").put("target", "0x10128")
        .put("depth", "deep"));
    assertFalse(r.isError(), r.getContent());
    assertEquals("aaa;axtj @ 0x10128", engine.command());
    assertTrue(r.getContent().contains("  0x100e8    CALL  "), r.getContent());
  }

  // ---- 失败信号 ----

  @Test
  void errorLinesOnStderrFailTheCallEvenThoughRadareExitsZero() throws Exception {
    engine.next = new ShellRequest.ShellResult(0, "/ 16: entry0 ();\n  0x8910  bti c",
        "HINT: Relocs not applied\nINFO: Analyzing\nERROR: Cannot seek to unknown address 'x'\nINFO: more",
        false, false);
    ToolResult r = call(new JSONObject().put("action", "disasm").put("address", "0x100e8"));
    assertTrue(r.isError(), "r2 找不到地址时会退回地址 0 输出 entry0，不能当成功");
    assertTrue(r.getContent().contains("ERROR: Cannot seek to unknown address"), r.getContent());
    assertFalse(r.getContent().contains("entry0"), r.getContent());
  }

  @Test
  void warningsAreAttachedWithoutProgressNoise() throws Exception {
    engine.next = new ShellRequest.ShellResult(
        0, "[]", "INFO: a\nWARN: x\nWARN: x\nWARN: y\nHINT: h", false, false);
    ToolResult r = call(new JSONObject().put("action", "xrefs").put("target", "0x10128")
        .put("depth", "light"));
    assertFalse(r.isError(), r.getContent());
    assertTrue(r.getContent().contains("[r2 警告]\nWARN: x\nWARN: y"), r.getContent());
    assertFalse(r.getContent().contains("INFO"), r.getContent());
    assertFalse(r.getContent().contains("HINT"), r.getContent());
  }

  @Test
  void timeoutsAndMemoryKillsCarryTheRunnersMessage() throws Exception {
    engine.next = ShellRequest.ShellResult.timeout();
    ToolResult timeout = call(new JSONObject().put("action", "disasm").put("address", "0x100e8"));
    assertTrue(timeout.isError());
    assertTrue(timeout.getContent().contains("分析超时"), timeout.getContent());
    assertTrue(timeout.getContent().contains("depth=light"), "超时应提示更省的做法");

    engine.next = new ShellRequest.ShellResult(
        -1, "", "内存占用超过上限（512 MiB），已终止", false, false);
    ToolResult memory = call(new JSONObject().put("action", "disasm").put("address", "0x100e8"));
    assertTrue(memory.isError());
    assertTrue(memory.getContent().contains("内存占用超过上限"), memory.getContent());
  }

  @Test
  void unavailableEngineExplainsWhyAndPointsAtTheJavaOnlyTools() throws Exception {
    engine.available = false;
    ToolResult r = call(new JSONObject().put("action", "disasm").put("address", "0x100e8"));
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("测试 r2：测试 r2 起不来"), r.getContent());
    assertTrue(r.getContent().contains("binary_strings"), r.getContent());
    assertEquals(0, engine.calls.size());
  }

  @Test
  void missingFileIsReportedBeforeRadareSeesThePath() throws Exception {
    File absent = temp.resolve("absent.so").toFile();
    ToolResult r = tool.execute(new JSONObject().put("file_path", absent.getPath())
        .put("action", "disasm").put("address", "0x100e8"), context());
    assertTrue(r.isError());
    assertTrue(r.getContent().contains("文件不存在"), r.getContent());
    assertEquals(0, engine.calls.size());
  }

  // ---- 纯函数 ----

  @Test
  void diagnosticsDropsProgressLines() {
    String stderr = "INFO: a\n  WARN:  b \nWARN:  b\nERROR: c\nHINT: d\n内存超限\n";
    assertEquals("WARN:  b\nERROR: c", BinaryDisasmTool.diagnostics(stderr, true),
        "成功时只附上 WARN/ERROR");
    assertEquals("WARN:  b\nERROR: c\n内存超限", BinaryDisasmTool.diagnostics(stderr, false),
        "失败时保留运行器自己写的说明");
    assertEquals("", BinaryDisasmTool.diagnostics(null, true));
  }

  @Test
  void decompiledCodeNeedsAJsonObjectWithNonEmptyCode() {
    assertEquals("int f(void) {}", BinaryDisasmTool.decompiledCode(
        "{\"code\":\"int f(void) {}\",\"annotations\":[]}"));
    assertNull(BinaryDisasmTool.decompiledCode("You need to install the plugin"));
    assertNull(BinaryDisasmTool.decompiledCode("{\"code\":\"  \"}"));
    assertNull(BinaryDisasmTool.decompiledCode("{\"code\": truncated"));
  }

  @Test
  void stringAddressesCoverLoadedSegmentsInBothEncodings() throws Exception {
    byte[] data = Files.readAllBytes(lib);
    ElfFile elf = ElfFile.parse(data);
    assertEquals(Collections.singletonList(0x10128L), BinaryDisasmTool.stringAddresses(data, elf, "Build ready"));
    assertEquals(Collections.singletonList(0x10144L), BinaryDisasmTool.stringAddresses(data, elf, "资源加载"));
    assertEquals(Collections.emptyList(), BinaryDisasmTool.stringAddresses(data, elf, "malloc"),
        ".comment 与 .strtab 不在 LOAD 段里，不是程序运行时能读到的字符串");
    assertEquals(64L, BinaryDisasmTool.codeBytes(elf));
  }

  private static ShellRequest.ShellResult ok(String out) {
    return new ShellRequest.ShellResult(0, out, "", false, false);
  }
}
