/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidCodeStudio is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.templates

import com.tom.rv2ide.services.builder.SlimBuildFiles
import java.io.File
import java.io.InputStream

/**
 * 把精简打包配置写进新建的工程，让它离开 ACS 后也能用命令行精简打包。
 *
 * 只写三个文件，不改生成的 `build.gradle`：debug 构建照旧不优化，只有显式带上
 * `-I gradle/acs-slim.init.gradle` 的那一次构建才会启用 R8。
 */
object SlimTemplateExport {

  @JvmStatic
  fun write(projectDir: File, open: (String) -> InputStream) {
    for ((name, path) in SlimBuildFiles.EXPORT_PATHS) {
      SlimBuildFiles.copy(name, File(projectDir, path), open)
    }
  }
}
