/*
 * This file is part of AndroidCodeStudio.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.tom.rv2ide.ai.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicInteger;
import org.json.JSONObject;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class BinaryDiagnosticsTest {

  @TempDir Path workspace;

  private final NativeSymbolsTool symbols = new NativeSymbolsTool();

  @Test
  void readsArm64MetadataWithoutShell() throws Exception {
    Files.write(workspace.resolve("sample.so"), new ElfFixture(true, true).build());

    String header = success(symbols, args("sample.so").put("action", "header"));
    assertTrue(header.contains("ELF64") && header.contains("aarch64"), header);
    assertTrue(header.contains("ET_DYN") && header.contains("RUNPATH: $ORIGIN/../lib"), header);
    String sections = success(symbols, args("sample.so").put("action", "sections"));
    assertTrue(sections.contains(".rodata") && sections.contains(".dynsym"), sections);
    String segments = success(symbols, args("sample.so").put("action", "segments"));
    assertTrue(segments.contains("LOAD") && segments.contains("DYNAMIC"), segments);
    String listing = success(symbols, args("sample.so"));
    assertTrue(listing.contains("JNI_OnLoad") && listing.contains("__android_log_print"), listing);
    String needed = success(symbols, args("sample.so").put("action", "needed"));
    assertTrue(needed.contains("libc.so") && needed.contains("libm.so"), needed);
    assertTrue(needed.contains("SONAME: libfoo.so"), needed);
  }

  @Test
  void readsDependenciesFromSectionlessElf32AndElf64() throws Exception {
    for (boolean is64 : new boolean[] {false, true}) {
      Files.write(workspace.resolve("sectionless.so"),
          new ElfFixture(is64, false, is64 ? ElfFixture.EM_AARCH64 : 40).build());
      String header = success(symbols, args("sectionless.so").put("action", "header"));
      assertTrue(header.contains(is64 ? "ELF64" : "ELF32"), header);
      assertTrue(header.contains("sections=0"), header);
      String needed = success(symbols, args("sectionless.so").put("action", "needed"));
      assertTrue(needed.contains("动态表: 已解析") && needed.contains("DT_NEEDED (2)"), needed);
      assertTrue(needed.contains("libc.so") && needed.contains("libm.so"), needed);
    }
  }

  @Test
  void refusesTruncatedSectionTableButRecognizesElfMagic() throws Exception {
    byte[] data = new ElfFixture(true, true).build();
    byte[] truncated = Arrays.copyOf(data, data.length - 1);
    assertNull(ElfFile.parse(truncated));
    Files.write(workspace.resolve("truncated.so"), truncated);
    assertTrue(symbols.execute(args("truncated.so"), context()).isError());
    assertTrue(success(new FileTypeTool(), args("truncated.so")).contains("类型: ELF"));
  }

  @Test
  void identifiesRenamedElfAndLargeFilesFromHeader() throws Exception {
    Path sample = Files.write(workspace.resolve("sample.sh"), new ElfFixture(true, true).build());
    try (RandomAccessFile file = new RandomAccessFile(sample.toFile(), "rw")) {
      file.setLength(ElfFile.MAX_FILE_BYTES + 1L);
    }
    String content = success(new FileTypeTool(), args("sample.sh"));
    assertTrue(content.contains("类型: ELF") && content.contains("aarch64"), content);
    assertTrue(content.contains(".sh 与内容不一致"), content);
    assertFalse(content.contains("sections=0"), content);
    for (BaseTool tool : new BaseTool[] {symbols, new BinaryStringsTool()}) {
      ToolResult result = tool.execute(args("sample.sh"), context());
      assertTrue(result.isError() && result.getContent().contains("读取上限"), result.getContent());
    }
  }

  @Test
  void usesMagicTableForNonElfContent() throws Exception {
    Files.write(workspace.resolve("report.bin"), "%PDF-1.4\n".getBytes(StandardCharsets.US_ASCII));
    assertTrue(success(new FileTypeTool(), args("report.bin")).contains("application/pdf"));
  }

  @Test
  void stringsUsesCharacterCountAndReportsSectionOffset() throws Exception {
    byte[] data = new ElfFixture(true, true).build();
    Files.write(workspace.resolve("sample.so"), data);
    int offset = (int) ElfFile.parseLayout(data).section(".rodata").offset
        + ElfFixture.UTF8_OFFSET_IN_RODATA;
    JSONObject request = args("sample.so").put("section", ".rodata").put("min_length", 4);
    BinaryStringsTool tool = new BinaryStringsTool();
    String content = success(tool, request);
    assertTrue(content.contains("file=0x" + Integer.toHexString(offset)
        + " [.rodata] utf8 \"构建完成\""), content);
    assertTrue(content.contains("Build ready"), content);
    assertFalse(content.contains("JNI_OnLoad"), content);
    assertFalse(success(tool, request.put("min_length", 5)).contains("构建完成"));
  }

  @Test
  void stringsDoesNotScanOtherSectionsWhenRequestedSectionIsMissing() throws Exception {
    Files.write(workspace.resolve("sample.so"), new ElfFixture(true, true).build());
    BinaryStringsTool tool = new BinaryStringsTool();
    ToolResult result = tool.execute(args("sample.so").put("section", ".rod"), context());
    assertTrue(result.isError() && result.getContent().contains("未找到可扫描"), result.getContent());
    assertFalse(result.getContent().contains("Build ready"), result.getContent());
    assertTrue(tool.execute(args("sample.so").put("encoding", "invalid"), context()).isError());
  }

  @Test
  void stringsDecodesBothUtf16ByteOrders() throws Exception {
    String text = "资源加载\uD83D\uDE80";
    for (String encoding : new String[] {"utf16le", "utf16be"}) {
      byte[] body = text.getBytes(encoding.equals("utf16le")
          ? StandardCharsets.UTF_16LE : StandardCharsets.UTF_16BE);
      Files.write(workspace.resolve("text.bin"), Arrays.copyOf(body, body.length + 2));
      String content = success(new BinaryStringsTool(), args("text.bin").put("encoding", encoding));
      assertTrue(content.contains("file=0x0 " + encoding + " \"" + text + "\""), content);
    }
  }

  @Test
  void stringsBoundsPreviewAndChecksCancellationDuringScan() throws Exception {
    byte[] data = new byte[32 * 1024];
    Arrays.fill(data, (byte) 'A');
    Files.write(workspace.resolve("text.bin"), data);
    String content = success(new BinaryStringsTool(), args("text.bin"));
    assertTrue(content.contains("A…\""), content);
    assertTrue(content.length() < 1024, content);
    BinaryStrings.Options options = new BinaryStrings.Options();
    options.encodings("ascii");
    options.minLength = 4;
    options.maxResults = 10;
    AtomicInteger checks = new AtomicInteger();
    assertThrows(InterruptedIOException.class,
        () -> BinaryStrings.scan(data, null, options, () -> checks.incrementAndGet() > 1));
    assertEquals(2, checks.get());
  }

  @Test
  void enforcesWorkspaceBoundaryAndCancellation() throws Exception {
    Files.write(workspace.resolve("sample.so"), new ElfFixture(true, true).build());
    Path restricted = Files.createDirectory(workspace.resolve("restricted"));
    ToolContext other = ToolContext.builder().homePath(restricted.toString()).build();
    ToolContext cancelled = ToolContext.builder().homePath(workspace.toString())
        .cancellation(() -> true).build();
    for (BaseTool tool : new BaseTool[] {symbols, new FileTypeTool(), new BinaryStringsTool()}) {
      assertTrue(tool.execute(args("../sample.so"), other).isError(), tool.getName());
      ToolResult result = tool.execute(args("sample.so"), cancelled);
      assertTrue(result.isError() && result.getContent().contains("操作已取消"), result.getContent());
    }
  }

  @Test
  void bigEndianIsRecognizedButNotParsed() throws Exception {
    byte[] header = new byte[64];
    byte[] ident = {0x7f, 'E', 'L', 'F', 2, 2, 1};
    System.arraycopy(ident, 0, header, 0, ident.length);
    header[0x17] = 1; // e_version
    header[0x35] = 64; // e_ehsize
    Files.write(workspace.resolve("big-endian.elf"), header);
    JSONObject request = args("big-endian.elf").put("action", "header");
    ToolResult result = symbols.execute(request, context());
    assertTrue(result.isError() && result.getContent().contains("不支持大端"), result.getContent());
    assertTrue(success(new FileTypeTool(), request).contains("类型: ELF"));
  }

  @Test
  void sizedReadRejectsMismatchedAndOversizedInputs() {
    byte[] bytes = {1, 2};
    assertThrows(IOException.class,
        () -> ParseUtil.readSized(new ByteArrayInputStream(bytes), 1, 4, null));
    assertThrows(IOException.class,
        () -> ParseUtil.readSized(new ByteArrayInputStream(bytes), 3, 4, null));
    assertThrows(IOException.class,
        () -> ParseUtil.readSized(new ByteArrayInputStream(bytes), 5, 4, null));
  }

  private ToolContext context() {
    return ToolContext.builder().homePath(workspace.toString()).build();
  }

  private String success(BaseTool tool, JSONObject request) {
    ToolResult result = tool.execute(request, context());
    assertFalse(result.isError(), result.getContent());
    return result.getContent();
  }

  private static JSONObject args(String file) throws Exception {
    return new JSONObject().put("file_path", file);
  }
}
