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

import java.io.File
import java.io.IOException
import java.util.concurrent.TimeUnit

/** 跑 JDK 工具（keytool）的结果：退出码 + 合并后的输出。 */
class ToolResult(val exitCode: Int, val output: String) {
  val isOk: Boolean
    get() = exitCode == 0
}

/**
 * 跑 JDK 自带的命令行工具。密码一律走环境变量（`-storepass:env` 这类写法），不进命令行：
 * 命令行参数在 `/proc/<pid>/cmdline` 里谁都读得到，环境变量只有同 uid 能看。
 *
 * 输出统一读完后才等退出；工具卡住时到上限就杀掉，按失败返回。
 */
internal object JdkToolRunner {

  private const val TIMEOUT_SECONDS = 60L

  fun run(tool: File, environment: Map<String, String>, arguments: List<String>): ToolResult =
      try {
        val process =
            ProcessBuilder(listOf(tool.absolutePath) + arguments)
                .apply {
                  this.environment().putAll(environment)
                  redirectErrorStream(true)
                }
                .start()
        val output = StringBuilder()
        process.inputStream.bufferedReader().forEachLine { output.append(it).append('\n') }
        if (process.waitFor(TIMEOUT_SECONDS, TimeUnit.SECONDS)) {
          ToolResult(process.exitValue(), output.toString())
        } else {
          process.destroyForcibly()
          ToolResult(-1, "tool did not finish within ${TIMEOUT_SECONDS}s")
        }
      } catch (e: IOException) {
        ToolResult(-1, e.message ?: e.toString())
      }
}
