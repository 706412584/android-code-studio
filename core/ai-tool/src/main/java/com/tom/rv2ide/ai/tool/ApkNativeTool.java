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

import com.tom.rv2ide.ai.tool.api.ToolCategory;
import com.tom.rv2ide.ai.tool.api.ToolDisplayCategory;
import com.tom.rv2ide.ai.tool.api.ToolNames;
import com.tom.rv2ide.ai.tool.api.ToolResult;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.io.InterruptedIOException;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Enumeration;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.zip.ZipEntry;
import java.util.zip.ZipFile;
import org.json.JSONObject;

/**
 * 原生符号 xref（库级）：跨 APK 内 lib/ 下所有 .so，判断某符号被哪些库
 * **导出（定义）**、被哪些库**导入（引用）**。
 *
 * <p>与 {@link NativeSymbolsTool} 共用纯 Java ELF 解析器。本工具只报告符号在库里的
 * 定义或未定义状态，不推断调用关系。
 */
public final class ApkNativeTool extends BaseTool {

  private static final int DEFAULT_LIMIT = 60;
  private static final int MAX_LIMIT = 200;
  private static final int MAX_LIBRARIES = 256;
  private static final long MAX_SCAN_BYTES = 128L * 1024 * 1024;
  private static final int MAX_LIST_CHARS = 5 * 1024;

  @Override
  public String getName() {
    return ToolNames.APK_NATIVE;
  }

  @Override
  public String getDescription() {
    return "离线读取工作区 APK 内的 ELF 符号。xref 按 symbol 查询包含该定义或未定义符号的库；"
        + "symbols 列出指定 lib/ 下的 .so 符号。xref 最多检查 256 个库、累计读取 128 MiB，"
        + "超过上限时明确标记结果不完整。不分析函数调用关系。";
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
  public JSONObject getParameters() throws org.json.JSONException {
    return new JSONObject()
        .put("type", "object")
        .put(
            "properties",
            new JSONObject()
                .put("apk_path", new JSONObject().put("type", "string").put("description", "APK 文件路径"))
                .put("action", new JSONObject().put("type", "string").put("description", "xref（默认）/ symbols"))
                .put("symbol", new JSONObject().put("type", "string").put("description", "action=xref 的符号名"))
                .put("lib", new JSONObject().put("type", "string").put("description", "action=symbols 的包内 .so 路径"))
                .put("limit", new JSONObject().put("type", "integer").put("description", "每类最多输出多少条，默认 60，最大 200")))
        .put("required", new org.json.JSONArray().put("apk_path"));
  }

  @Override
  public ToolResult execute(JSONObject input, ToolContext context) {
    String apkPath = input.optString("apk_path", "").trim();
    if (apkPath.isEmpty()) {
      return error("apk_path 不能为空");
    }
    String action = input.optString("action", "xref").trim().toLowerCase(Locale.ROOT);
    int requestedLimit = input.optInt("limit", DEFAULT_LIMIT);
    int limit = requestedLimit <= 0 ? DEFAULT_LIMIT : Math.min(requestedLimit, MAX_LIMIT);
    try {
      File file = FileToolPathPolicy.resolve(context, apkPath);
      if (!file.isFile()) {
        return error("APK 文件不存在：" + apkPath);
      }
      ToolContext.CancellationSignal cancellation = context.getCancellation();
      ParseUtil.checkCancelled(cancellation);
      try (ZipFile zip = new ZipFile(file)) {
        if (zip.size() > ArchiveTool.MAX_ENTRIES) {
          return error("APK 条目超过读取上限（" + ArchiveTool.MAX_ENTRIES + "）");
        }
        switch (action) {
          case "symbols":
            String lib = input.optString("lib", "").trim();
            if (!isSo(lib)) {
              return error("action=symbols 需要 lib/ 下的 .so 路径");
            }
            return symbols(zip, lib, limit, cancellation);
          case "xref":
            String symbol = input.optString("symbol", "").trim();
            if (symbol.isEmpty() || symbol.length() > 1024) {
              return error("action=xref 需要 1–1024 字符的 symbol");
            }
            return xref(zip, symbol, limit, cancellation);
          default:
            return error("action 只能是 xref 或 symbols。");
        }
      }
    } catch (IOException e) {
      return error("读取 APK 失败：" + e.getMessage());
    }
  }

  private ToolResult xref(ZipFile zip, String symbol, int limit,
      ToolContext.CancellationSignal cancellation) throws IOException {
    List<String> defines = new ArrayList<>();
    List<String> imports = new ArrayList<>();
    int incomplete = 0;
    int examined = 0;
    long bytesLeft = MAX_SCAN_BYTES;
    boolean limited = false;
    Enumeration<? extends ZipEntry> entries = zip.entries();
    while (entries.hasMoreElements()) {
      ParseUtil.checkCancelled(cancellation);
      ZipEntry entry = entries.nextElement();
      if (entry.isDirectory() || !isSo(entry.getName())) {
        continue;
      }
      if (examined++ >= MAX_LIBRARIES) {
        limited = true;
        break;
      }
      long size = entry.getSize();
      if (size < 0 || size > ElfFile.MAX_FILE_BYTES) {
        incomplete++;
        continue;
      }
      if (size > bytesLeft) {
        limited = true;
        break;
      }
      bytesLeft -= size;
      ElfSymbols.Result result = readSymbols(zip, entry, cancellation);
      if (result == null || result.incomplete) {
        incomplete++;
      }
      if (result != null) {
        if (result.defined.contains(symbol)) {
          defines.add(entry.getName());
        }
        if (result.undefined.contains(symbol)) {
          imports.add(entry.getName());
        }
      }
    }
    ParseUtil.checkCancelled(cancellation);
    StringBuilder sb = new StringBuilder();
    sb.append("符号 \"").append(symbol).append("\" 的库级 xref：\n");
    sb.append("导出（定义）它的库 (").append(defines.size()).append("):\n");
    appendCapped(sb, defines, limit);
    sb.append("导入（引用）它的库 (").append(imports.size()).append("):\n");
    appendCapped(sb, imports, limit);
    if (defines.isEmpty() && imports.isEmpty()) {
      sb.append("（未在已读取的符号表中找到该符号；C++ 符号名可能已修饰。）\n");
    }
    if (incomplete > 0) {
      sb.append(incomplete).append(" 个库未能完整读取，结果可能不全。\n");
    }
    if (limited) {
      sb.append("已达到库数量或累计读取上限，结果不完整。\n");
    }
    return ok(sb.toString());
  }

  private ToolResult symbols(ZipFile zip, String lib, int limit,
      ToolContext.CancellationSignal cancellation) throws IOException {
    ZipEntry entry = zip.getEntry(lib);
    if (entry == null || entry.isDirectory()) {
      return error("包内没有该文件：" + lib);
    }
    ElfSymbols.Result result = readSymbols(zip, entry, cancellation);
    ParseUtil.checkCancelled(cancellation);
    if (result == null) {
      return error(lib + " 的 ELF 符号表不可读取（格式不受支持、文件损坏或超过大小上限）。");
    }
    StringBuilder sb = new StringBuilder();
    sb.append(lib).append("\n导出/定义 (").append(result.defined.size()).append("):\n");
    appendCapped(sb, result.defined, limit);
    sb.append("导入/未定义 (").append(result.undefined.size()).append("):\n");
    appendCapped(sb, result.undefined, limit);
    if (result.incomplete) {
      sb.append("符号解析不完整：部分条目损坏或超过读取上限。\n");
    }
    return ok(sb.toString());
  }

  private static ElfSymbols.Result readSymbols(ZipFile zip, ZipEntry entry,
      ToolContext.CancellationSignal cancellation) throws InterruptedIOException {
    try (InputStream in = zip.getInputStream(entry)) {
      return in == null ? null
          : ElfSymbols.read(ParseUtil.readSized(in, entry.getSize(), ElfFile.MAX_FILE_BYTES, cancellation));
    } catch (InterruptedIOException e) {
      throw e;
    } catch (IOException ignored) {
      return null;
    }
  }

  private static boolean isSo(String name) {
    String lower = name.toLowerCase(Locale.ROOT);
    return lower.startsWith("lib/") && lower.endsWith(".so");
  }

  private static void appendCapped(StringBuilder sb, Collection<String> items, int limit) {
    if (items.isEmpty()) {
      sb.append("  （无）\n");
      return;
    }
    int start = sb.length();
    int shown = 0;
    for (String item : items) {
      if (shown >= limit || sb.length() - start + item.length() + 3 > MAX_LIST_CHARS) {
        sb.append("  … 还有 ").append(items.size() - shown).append(" 个\n");
        break;
      }
      sb.append("  ").append(item).append('\n');
      shown++;
    }
  }

  /** 便于将来扩展的最小占位：是否有任何符号集合包含给定名字。 */
  @SuppressWarnings("unused")
  private static boolean contains(Set<String> set, String name) {
    return set != null && set.contains(name);
  }
}
