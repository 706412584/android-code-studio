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

import com.tom.rv2ide.preferences.internal.BuildPreferences
import java.io.File
import java.util.concurrent.atomic.AtomicInteger

/**
 * 一次精简打包请求：要执行的任务，以及**只对这一次构建生效**的 Gradle 参数。
 *
 * 精简打包靠 init script 按次启用 R8（见 `assets/acs-slim/acs-slim.init.gradle`），不改
 * 工程文件，也不往连接级的构建参数里写任何东西——所以普通调试构建的参数完全不变。
 *
 * @property workDir 存放 init script 与报告的目录
 * @property projectCacheDir 精简构建专用的 Gradle 项目缓存目录
 */
class SlimBuildRequest
private constructor(
    val module: String,
    val variant: String,
    val mode: String,
    val requestId: String,
    val tasks: List<String>,
    val arguments: List<String>,
    val reportFile: File,
) {

  companion object {

    const val MODE_SHRINK = BuildPreferences.SLIM_MODE_SHRINK
    const val MODE_OBFUSCATE = BuildPreferences.SLIM_MODE_OBFUSCATE
    const val REPORT_TASK = "acsSlimReport"

    private val counter = AtomicInteger()

    /**
     * @param assembleTask 目标变体的装配任务，如 `:app:assembleDebug`
     * @param workDir 已释放好 [SlimBuildFiles.INIT_SCRIPT] 与 [SlimBuildFiles.SHRINK_RULES]
     *   的目录
     */
    @JvmStatic
    @JvmOverloads
    fun create(
        module: String,
        variant: String,
        mode: String,
        assembleTask: String,
        workDir: File,
        projectCacheDir: File,
        requestId: String = newRequestId(),
    ): SlimBuildRequest {
      require(mode == MODE_SHRINK || mode == MODE_OBFUSCATE) { "Unknown slim mode: $mode" }
      val report = File(workDir, "report-$requestId.properties")
      val arguments =
          listOf(
              // 每次请求的属性都不同，留着配置缓存只会在设备上堆垃圾。
              "--no-configuration-cache",
              // 精简构建与普通构建的任务路径相同，共用项目缓存会互相顶掉执行记录，
              // 下一次普通构建就得重跑资源合并、打包等任务。
              "--project-cache-dir",
              projectCacheDir.absolutePath,
              "--init-script",
              File(workDir, SlimBuildFiles.INIT_SCRIPT).absolutePath,
              "-Pacs.slim.home=${workDir.absolutePath}",
              "-Pacs.slim.module=$module",
              "-Pacs.slim.variant=$variant",
              "-Pacs.slim.mode=$mode",
              "-Pacs.slim.report=${report.absolutePath}",
              "-Pacs.slim.request=$requestId",
          )
      return SlimBuildRequest(
          module = module,
          variant = variant,
          mode = mode,
          requestId = requestId,
          tasks = listOf(assembleTask, "$module:$REPORT_TASK"),
          arguments = arguments,
          reportFile = report,
      )
    }

    private fun newRequestId(): String =
        "${System.currentTimeMillis().toString(36)}-${counter.incrementAndGet()}"
  }
}
