/*
 * This file is part of AndroidCodeStudio.
 * SPDX-License-Identifier: GPL-3.0-or-later
 */

package com.tom.rv2ide.ai.tool;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.regex.Pattern;

/** IDE 手动预览：只接收本项目的源文件，不接收已编译的输入，也不运行生成的对象。 */
public final class ProjectAssemblyPreview {
  static final int MAX_SOURCE_BYTES = 512 * 1024;
  private static final int MAX_OBJECT_BYTES = 8 * 1024 * 1024;
  private static final int MAX_TEXT_BYTES = 64 * 1024;
  private static final int MAX_FUNCTIONS = 256;
  private static final int EM_AARCH64 = 183;
  private static final String VFS_CONFIG = "preview-vfs.json";
  private static final Pattern SYMBOL_NAME = Pattern.compile("[a-zA-Z0-9_.$]{1,256}");
  private static final Pattern INSTRUCTION = Pattern.compile("(?m)^[ \\t]*[0-9a-f]+:[ \\t]+[0-9a-f]{8}[ \\t]+\\S");
  private static final AtomicBoolean BUSY = new AtomicBoolean();

  private final File prefix;
  private final File cache;
  private final SourceOpener sourceOpener;
  private final ProcessStarter starter;

  /** prefix 和 cache 均位于 App 私有目录；源码由宿主安全打开。 */
  public ProjectAssemblyPreview(File prefix, File cache, SourceOpener sourceOpener) {
    this(prefix, cache, sourceOpener, ProcessBuilder::start);
  }

  ProjectAssemblyPreview(File prefix, File cache, SourceOpener sourceOpener, ProcessStarter starter) {
    this.prefix = prefix;
    this.cache = cache;
    this.sourceOpener = sourceOpener;
    this.starter = starter;
  }

  @FunctionalInterface
  public interface SourceOpener {
    /** 验证打开的描述符仍指向已授权路径上的普通文件。 */
    FileInputStream open(File authorizedSource) throws IOException;
  }

  @FunctionalInterface
  interface ProcessStarter {
    Process start(ProcessBuilder builder) throws IOException;
  }

  public static boolean isSourceName(String name) {
    return language(name) != null;
  }

  private static String language(String name) {
    int dot = name.lastIndexOf('.');
    if (dot < 0) {
      return null;
    }
    if (name.endsWith(".C")) {
      return "c++";
    }
    switch (name.substring(dot + 1).toLowerCase(Locale.ROOT)) {
      case "c": return "c";
      case "cc": case "cpp": case "cxx": return "c++";
      default: return null;
    }
  }

  /** 预览占用一个运行槽位；调用者必须在选函数或取消后关闭它。 */
  public Preview compile(File project, File selected, ToolContext.CancellationSignal cancel)
      throws IOException {
    ParseUtil.checkCancelled(cancel);
    if (!BUSY.compareAndSet(false, true)) {
      throw new IOException("已有汇编预览在进行，请先关闭它。");
    }
    Path work = null;
    try {
      File source = FileToolPathPolicy.resolve(project.getPath(), selected.getAbsolutePath());
      String lang = language(source.getName());
      if (lang == null || !isSourceName(selected.getName())) {
        throw new IOException("请选择当前项目中的 C/C++ 源文件。");
      }
      byte[] input;
      try (FileInputStream stream = sourceOpener.open(source)) {
        input = ParseUtil.readSized(stream, stream.getChannel().size(), MAX_SOURCE_BYTES, cancel);
      }
      if (ElfFile.hasMagic(input)) {
        throw new IOException("仅支持源码，不接受 ELF 或其他预编译对象。");
      }
      for (byte b : input) {
        if (b == 0) {
          throw new IOException("选中文件含二进制内容，不是受支持的源码文本。");
        }
      }
      File clang = installedTool("clang");
      File objdump = installedTool("objdump");
      work = Files.createTempDirectory(cache.toPath(), "acs-assembly-").toAbsolutePath();
      Path snapshot = work.resolve("source.txt");
      Files.write(snapshot, input, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      // 源码只从 stdin 进入；前端不查头文件，集成汇编器也不接收源码提供的内联汇编。
      Files.write(work.resolve(VFS_CONFIG),
          "{\"version\":0,\"redirecting-with\":\"redirect-only\",\"roots\":[]}"
              .getBytes(StandardCharsets.US_ASCII),
          StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      byte[] image = run(clang, work, Arrays.asList("--no-default-config",
          "--target=aarch64-linux-android26", "-x", lang, "-g", "-O0", "-fno-lto",
          "-fintegrated-as", "-fintegrated-cc1", "-fno-color-diagnostics", "-fno-crash-diagnostics",
          "-nostdinc", "-fno-modules", "-fno-gnu-inline-asm", "-fno-ms-extensions", "-fno-asm-blocks",
          "-ivfsoverlay", VFS_CONFIG, "-c", "-o", "-", "-"),
          snapshot, MAX_OBJECT_BYTES, 15_000, cancel);
      Files.delete(snapshot);
      ElfFile elf = ElfFile.parse(image);
      if (elf == null || !elf.is64 || elf.type != ElfFile.ET_REL || elf.machine != EM_AARCH64
          || !elf.segments.isEmpty()) {
        throw new IOException("Clang 没有生成有效的小端 ARM64 调试对象。");
      }
      List<ElfFile.Symbol> functions = functions(elf, image);
      Files.write(work.resolve("preview.o"), image, StandardOpenOption.CREATE_NEW, StandardOpenOption.WRITE);
      ParseUtil.checkCancelled(cancel);
      return new Preview(work, objdump, elf, functions);
    } catch (IOException | RuntimeException | Error e) {
      try {
        clean(work);
      } catch (IOException cleanup) {
        e.addSuppressed(cleanup);
      } finally {
        BUSY.set(false);
      }
      throw e;
    }
  }

  private static List<ElfFile.Symbol> functions(ElfFile elf, byte[] image) throws IOException {
    List<ElfFile.Symbol> functions = new ArrayList<>();
    Set<String> seen = new HashSet<>();
    for (ElfFile.Symbol symbol : elf.functionSymbols(true)) {
      ElfFile.Section section = elf.sectionAt(symbol.shndx);
      if (!".symtab".equals(symbol.table) || section == null || !section.executable()
          || !ElfFile.inFile(image, section.offset, section.size) || symbol.value < 0
          || symbol.value > section.size || symbol.size <= 0 || symbol.size > section.size - symbol.value
          || !SYMBOL_NAME.matcher(symbol.name).matches() || !SYMBOL_NAME.matcher(section.name).matches()) {
        continue;
      }
      if (!seen.add(symbol.name) || functions.size() >= MAX_FUNCTIONS) {
        throw new IOException("函数名称不唯一或超过 " + MAX_FUNCTIONS + " 个，无法列出可预览函数。");
      }
      functions.add(symbol);
    }
    if (functions.isEmpty()) {
      throw new IOException("没有找到带符号且包含指令的函数。");
    }
    return functions;
  }

  public final class Preview implements AutoCloseable {
    private final Path work;
    private final File objdump;
    private final ElfFile elf;
    private final List<ElfFile.Symbol> functions;
    private boolean closed;

    private Preview(Path work, File objdump, ElfFile elf, List<ElfFile.Symbol> functions) {
      this.work = work;
      this.objdump = objdump;
      this.elf = elf;
      this.functions = functions;
    }

    public List<String> getFunctionNames() {
      List<String> names = new ArrayList<>(functions.size());
      for (ElfFile.Symbol function : functions) {
        names.add(function.name);
      }
      return Collections.unmodifiableList(names);
    }

    public synchronized String disassemble(int index, ToolContext.CancellationSignal cancel)
        throws IOException {
      if (closed || index < 0 || index >= functions.size()) {
        throw new IOException("预览已关闭或未选中有效函数。");
      }
      ElfFile.Symbol symbol = functions.get(index);
      byte[] out = run(objdump, work, Arrays.asList("-d", "--dwarf=no-follow-links",
          "--section=" + elf.sectionAt(symbol.shndx).name, "--disassemble=" + symbol.name,
          "--", "preview.o"), null, MAX_TEXT_BYTES, 5_000, cancel);
      String text = new String(out, StandardCharsets.UTF_8);
      int start = text.indexOf("<" + symbol.name + ">:");
      if (start < 0 || !INSTRUCTION.matcher(text.substring(start)).find()) {
        throw new IOException("objdump 未返回所选函数的 ARM64 指令。");
      }
      return text.trim();
    }

    @Override
    public synchronized void close() throws IOException {
      if (!closed) {
        closed = true;
        try {
          clean(work);
        } finally {
          BUSY.set(false);
        }
      }
    }
  }

  private File installedTool(String name) throws IOException {
    File tool = new File(new File(prefix, "bin"), name).getAbsoluteFile();
    if (!FileToolPathPolicy.isInside(prefix.getCanonicalFile(), tool.getCanonicalFile())
        || !tool.isFile() || !tool.canExecute()) {
      throw new IOException("内置终端中的 " + name + " 不可用，请检查已安装的本地工具链。");
    }
    return tool;
  }

  private byte[] run(File tool, Path work, List<String> args, Path input, int maxOutput,
      int timeoutMs, ToolContext.CancellationSignal cancel) throws IOException {
    ParseUtil.checkCancelled(cancel);
    long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(timeoutMs);
    List<String> argv = new ArrayList<>(args.size() + 1);
    argv.add(tool.getPath());
    argv.addAll(args);
    ProcessBuilder builder = new ProcessBuilder(argv).directory(work.toFile());
    if (input != null) {
      builder.redirectInput(input.toFile());
    }
    Map<String, String> env = builder.environment();
    env.clear();
    env.put("PATH", new File(prefix, "bin").getAbsolutePath() + File.pathSeparator + "/system/bin");
    env.put("LD_LIBRARY_PATH", new File(prefix, "lib").getAbsolutePath());
    env.put("HOME", work.toString());
    env.put("TMPDIR", work.toString());
    env.put("LC_ALL", "C");
    return collect(starter.start(builder), tool.getName(), maxOutput, deadline, cancel);
  }

  static byte[] collect(Process process, String tool, int maxOutput, long deadline,
      ToolContext.CancellationSignal cancel) throws IOException {
    Capture out = new Capture(process.getInputStream(), maxOutput);
    Capture err = new Capture(process.getErrorStream(), MAX_TEXT_BYTES);
    try {
      process.getOutputStream().close();
      out.start();
      err.start();
      while (!process.waitFor(checkRun(tool, deadline, cancel, out, err), TimeUnit.MILLISECONDS)) {
        // 等待时定期检查取消、超时与输出上限。
      }
      while (out.isAlive() || err.isAlive()) {
        (out.isAlive() ? out : err).join(checkRun(tool, deadline, cancel, out, err));
      }
      checkRun(tool, deadline, cancel, out, err);
      if (process.exitValue() != 0) {
        String diagnostics = ReverseToolSupport.truncate(
            new String(err.bytes.toByteArray(), StandardCharsets.UTF_8).trim(), 8192);
        throw new IOException(tool + " 退出码 " + process.exitValue()
            + (diagnostics.isEmpty() ? "" : "\n" + diagnostics));
      }
      return out.bytes.toByteArray();
    } catch (InterruptedException e) {
      Thread.currentThread().interrupt();
      throw new InterruptedIOException("操作已取消");
    } finally {
      if (process.isAlive()) {
        process.destroyForcibly();
        try {
          process.waitFor(500, TimeUnit.MILLISECONDS);
        } catch (InterruptedException e) {
          Thread.currentThread().interrupt();
        }
      }
    }
  }

  private static long checkRun(String tool, long deadline, ToolContext.CancellationSignal cancel,
      Capture out, Capture err) throws IOException {
    ParseUtil.checkCancelled(cancel);
    IOException failure = out.failure == null ? err.failure : out.failure;
    if (failure != null) {
      throw failure;
    }
    long remaining = deadline - System.nanoTime();
    if (remaining <= 0) {
      throw new IOException(tool + " 执行超时。");
    }
    return Math.min(50, Math.max(1, TimeUnit.NANOSECONDS.toMillis(remaining)));
  }

  private static final class Capture extends Thread {
    private final InputStream input;
    private final int limit;
    private final ByteArrayOutputStream bytes = new ByteArrayOutputStream();
    private volatile IOException failure;

    Capture(InputStream input, int limit) {
      super("assembly-preview-output");
      this.input = input;
      this.limit = limit;
      setDaemon(true);
    }

    @Override
    public void run() {
      try (InputStream stream = input) {
        byte[] buffer = new byte[8192];
        int n;
        while ((n = stream.read(buffer)) != -1) {
          if (n > limit - bytes.size()) {
            throw new IOException("本地工具输出超过 " + limit + " 字节上限。");
          }
          bytes.write(buffer, 0, n);
        }
      } catch (IOException e) {
        failure = e;
      }
    }
  }

  private static void clean(Path work) throws IOException {
    if (work == null) {
      return;
    }
    try (DirectoryStream<Path> files = Files.newDirectoryStream(work)) {
      for (Path file : files) {
        Files.deleteIfExists(file);
      }
    }
    Files.delete(work);
  }
}
