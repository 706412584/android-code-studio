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

package com.tom.rv2ide.services.builder

import android.content.res.AssetManager
import java.io.File
import java.io.InputStream

/**
 * 精简打包随 APK 发布的三个文件（`assets/acs-slim/`）。
 *
 * 应用内构建与模板导出共用同一份：init script 是精简打包的唯一实现，不在两处各写一遍。
 */
object SlimBuildFiles {

  const val ASSET_DIR = "acs-slim"
  const val INIT_SCRIPT = "acs-slim.init.gradle"
  const val SHRINK_RULES = "acs-slim-shrink.pro"
  const val PROJECT_RULES = "acs-slim-rules.pro"

  /** 模板导出时每个文件在工程里的相对路径（init script 缺省到 `<工程根>/gradle` 找规则）。 */
  @JvmField
  val EXPORT_PATHS: Map<String, String> =
      linkedMapOf(
          INIT_SCRIPT to "gradle/$INIT_SCRIPT",
          SHRINK_RULES to "gradle/$SHRINK_RULES",
          PROJECT_RULES to PROJECT_RULES,
      )

  /** 从 APK 资产读取 [name] 并写到 [target]。 */
  fun fromAssets(assets: AssetManager, name: String, target: File) =
      copy(name, target) { assets.open("$ASSET_DIR/$name") }

  /** 用 [open] 读取 [name] 的内容并写到 [target]。 */
  fun copy(name: String, target: File, open: (String) -> InputStream) {
    val content = open(name).use { it.readBytes() }
    target.parentFile?.mkdirs()
    target.writeBytes(content)
  }
}
