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

import java.util.HashSet;
import java.util.Set;

/**
 * 最小 ELF 符号表读取器：解析 .so 的 .dynsym / .symtab，分出「定义」与「未定义（导入）」符号。
 *
 * <p>用于 native 符号的图书馆级 xref：给定符号名，判断哪些 .so **导出**它、哪些 .so
 * **引用/导入**它。真正的函数级调用点（谁调用了谁）需要反汇编，非本类职责。
 *
 * <p>解析核心已抽到 {@link ElfFile}；本类保留原有 API，避免 apk_native 等调用方改动。
 */
final class ElfSymbols {

  static final class Result {
    final Set<String> defined = new HashSet<>();
    final Set<String> undefined = new HashSet<>();
    final boolean incomplete;

    Result(boolean incomplete) {
      this.incomplete = incomplete;
    }
  }

  private ElfSymbols() {}

  /** 解析 ELF 的符号；无法读取区段表时返回 null。 */
  static Result read(byte[] d) {
    ElfFile elf = ElfFile.parse(d);
    if (elf == null || elf.sections.isEmpty()) {
      return null;
    }
    Result result = new Result(elf.symbolsLimited);
    for (ElfFile.Symbol symbol : elf.symbols) {
      if (symbol.name.isEmpty()) {
        continue;
      }
      if (symbol.defined()) {
        result.defined.add(symbol.name);
      } else {
        result.undefined.add(symbol.name);
      }
    }
    return result;
  }
}
