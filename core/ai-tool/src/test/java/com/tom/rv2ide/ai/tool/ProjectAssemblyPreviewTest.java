/*
 * This file is part of AndroidCodeStudio.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.tom.rv2ide.ai.tool;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InterruptedIOException;
import java.io.RandomAccessFile;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.TimeUnit;
import java.util.stream.Stream;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.api.io.TempDir;

class ProjectAssemblyPreviewTest {
  private static final String SOURCE = "int add(int a, int b) { return a + b; }\n";

  @TempDir Path temp;

  private Path workspace;
  private Path source;
  private Path prefix;
  private Path cache;

  @BeforeEach
  void setUp() throws IOException {
    workspace = Files.createDirectory(temp.resolve("project"));
    source = Files.writeString(workspace.resolve("计算 sample.c"), SOURCE);
    cache = Files.createDirectory(temp.resolve("cache"));
    prefix = Files.createDirectory(temp.resolve("installed"));
    Path bin = Files.createDirectory(prefix.resolve("bin"));
    for (String name : List.of("clang", "objdump")) {
      var tool = Files.writeString(bin.resolve(name), "test").toFile();
      if (!tool.canExecute()) {
        assertTrue(tool.setExecutable(true));
      }
    }
  }

  @Test
  void snapshotsSourceAndShowsOnlyTheSelectedFunction() throws Exception {
    byte[] object = relocatable();
    List<List<String>> calls = new ArrayList<>();
    var service = service(builder -> {
      var cmd = List.copyOf(builder.command());
      calls.add(cmd);
      Path working = builder.directory().toPath();
      assertEquals(cache, working.getParent());
      assertFalse(cmd.contains(source.toString()));
      assertFalse(builder.environment().containsKey("LD_PRELOAD"));
      if (calls.size() == 1) {
        assertEquals(working.resolve("source.txt"), builder.redirectInput().file().toPath());
        assertEquals(SOURCE, Files.readString(builder.redirectInput().file().toPath()));
        assertEquals("-", cmd.get(cmd.size() - 1));
        assertTrue(cmd.contains("--target=aarch64-linux-android26"));
        assertTrue(cmd.containsAll(List.of("--no-default-config", "-nostdinc", "-fno-modules",
            "-fno-gnu-inline-asm", "-fno-ms-extensions", "-fno-asm-blocks")));
        int overlay = cmd.indexOf("-ivfsoverlay");
        assertTrue(overlay > 0);
        var rules = new org.json.JSONObject(Files.readString(working.resolve(cmd.get(overlay + 1))));
        assertEquals("redirect-only", rules.getString("redirecting-with"));
        assertEquals(0, rules.getJSONArray("roots").length());
        return new StubProcess(object, "", 0);
      }
      assertFalse(Files.exists(working.resolve("source.txt")));
      assertEquals(ProcessBuilder.Redirect.PIPE, builder.redirectInput());
      assertEquals(List.of("-d", "--dwarf=no-follow-links", "--section=.text", "--disassemble=helper",
          "--", "preview.o"), cmd.subList(1, cmd.size()));
      return new StubProcess(text("0000000000000020 <helper>:\n  20:\td65f03c0\tret\n"), "", 0);
    });
    try (var preview = service.compile(workspace.toFile(), source.toFile(), null)) {
      assertEquals(List.of("helper", "JNI_OnLoad"), preview.getFunctionNames());
      assertThrows(IOException.class, () -> preview.disassemble(-1, null));
      assertEquals(1, calls.size());
      var result = preview.disassemble(0, null);
      assertTrue(result.contains("ret"));
      assertFalse(result.contains("JNI_OnLoad"));
    }
    assertEquals(2, calls.size());
    assertCacheEmpty();
  }

  @Test
  void rejectsOutsideFilesPrecompiledInputAndOversizedSourcesBeforeStarting() throws Exception {
    var service = service(builder -> { throw new AssertionError(builder.command()); });
    var outside = Files.writeString(temp.resolve("outside.c"), SOURCE).toFile();
    assertThrows(IOException.class, () -> service.compile(workspace.toFile(), outside, null));
    var obj = Files.write(workspace.resolve("object.o"), relocatable()).toFile();
    assertThrows(IOException.class, () -> service.compile(workspace.toFile(), obj, null));
    Files.write(source, relocatable());
    assertThrows(IOException.class, () -> service.compile(workspace.toFile(), source.toFile(), null));
    try (var file = new RandomAccessFile(source.toFile(), "rw")) {
      file.setLength(ProjectAssemblyPreview.MAX_SOURCE_BYTES + 1L);
    }
    assertThrows(IOException.class, () -> service.compile(workspace.toFile(), source.toFile(), null));
    assertCacheEmpty();
  }

  @Test
  void rejectsNonArm64AndReportsCompilerFailureAndCleansUp() throws Exception {
    byte[] wrongArch = relocatable();
    ByteBuffer.wrap(wrongArch).order(ByteOrder.LITTLE_ENDIAN).putShort(18, (short) 62);
    var wrong = service(builder -> new StubProcess(wrongArch, "", 0));
    assertTrue(assertThrows(IOException.class,
        () -> wrong.compile(workspace.toFile(), source.toFile(), null)).getMessage().contains("ARM64"));
    assertCacheEmpty();
    var failed = service(builder -> new StubProcess(new byte[0], "sample error", 1));
    assertTrue(assertThrows(IOException.class,
        () -> failed.compile(workspace.toFile(), source.toFile(), null)).getMessage().contains("sample error"));
    assertCacheEmpty();
  }

  @Test
  void reservesOneSlotUntilCloseAndRejectsEmptyDisassembly() throws Exception {
    byte[] object = relocatable();
    var service = service(builder -> builder.command().get(0).endsWith("clang")
        ? new StubProcess(object, "", 0) : new StubProcess(text("<helper>:"), "", 0));
    try (var preview = service.compile(workspace.toFile(), source.toFile(), null)) {
      var busy = assertThrows(IOException.class,
          () -> service.compile(workspace.toFile(), source.toFile(), null));
      assertTrue(busy.getMessage().contains("已有汇编预览"));
      assertThrows(IOException.class, () -> preview.disassemble(0, null));
    }
    try (var preview = service.compile(workspace.toFile(), source.toFile(), null)) {
      assertFalse(preview.getFunctionNames().isEmpty());
    }
    assertCacheEmpty();
  }

  @Test
  void cancelsRunningCompilerAndReleasesScratchDirectory() throws Exception {
    var running = new StubProcess(new byte[0], "", null);
    var started = new java.util.concurrent.atomic.AtomicBoolean();
    var service = service(builder -> {
      started.set(true);
      return running;
    });
    assertThrows(InterruptedIOException.class,
        () -> service.compile(workspace.toFile(), source.toFile(), started::get));
    assertFalse(running.isAlive());
    assertCacheEmpty();
  }

  @Test
  void terminatesProcessesOnDeadlineAndOutputLimit() {
    var stalled = new StubProcess(new byte[0], "", null);
    var timeout = assertThrows(IOException.class, () -> ProjectAssemblyPreview.collect(
        stalled, "clang", 16, System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(30), null));
    assertTrue(timeout.getMessage().contains("超时"));
    assertFalse(stalled.isAlive());

    var oversized = new StubProcess(new byte[17], "", null);
    var limit = assertThrows(IOException.class, () -> ProjectAssemblyPreview.collect(
        oversized, "clang", 16, System.nanoTime() + TimeUnit.SECONDS.toNanos(2), null));
    assertTrue(limit.getMessage().contains("输出超过"));
    assertFalse(oversized.isAlive());
  }

  private ProjectAssemblyPreview service(ProjectAssemblyPreview.ProcessStarter starter) {
    return new ProjectAssemblyPreview(prefix.toFile(), cache.toFile(), FileInputStream::new, starter);
  }

  private void assertCacheEmpty() throws IOException {
    try (Stream<Path> children = Files.list(cache)) {
      assertEquals(0, children.count());
    }
  }

  // 复用已有测试数据，只保留单元测试需要的 ET_REL 布局和区段相对符号值。
  private static byte[] relocatable() {
    byte[] data = new ElfFixture(true, true).build();
    var elf = ElfFile.parse(data);
    var buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN);
    buf.putShort(0x10, (short) ElfFile.ET_REL);
    buf.putLong(0x18, 0);
    buf.putLong(0x20, 0);
    buf.putShort(0x38, (short) 0);
    var symbols = elf.section(".symtab");
    long textAddress = elf.section(".text").addr;
    for (int i : List.of(2, 4)) {
      int value = (int) (symbols.offset + symbols.entsize * i + 8);
      buf.putLong(value, buf.getLong(value) - textAddress);
    }
    return data;
  }

  private static byte[] text(String value) {
    return value.getBytes(StandardCharsets.UTF_8);
  }

  private static final class StubProcess extends Process {
    private final ByteArrayInputStream stdout;
    private final ByteArrayInputStream stderr;
    private Integer code;

    StubProcess(byte[] stdout, String stderr, Integer code) {
      this.stdout = new ByteArrayInputStream(stdout);
      this.stderr = new ByteArrayInputStream(text(stderr));
      this.code = code;
    }

    @Override public ByteArrayOutputStream getOutputStream() { return new ByteArrayOutputStream(); }
    @Override public ByteArrayInputStream getInputStream() { return stdout; }
    @Override public ByteArrayInputStream getErrorStream() { return stderr; }
    @Override public int waitFor() { return exitValue(); }
    @Override public int exitValue() {
      if (code == null) {
        throw new IllegalThreadStateException();
      }
      return code;
    }
    @Override public void destroy() { code = -1; }
  }
}
