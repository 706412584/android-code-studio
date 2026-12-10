/*
 *  This file is part of AndroidIDE.
 *
 *  AndroidIDE is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  AndroidIDE is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.app

import android.content.Context
import android.content.SharedPreferences
import android.os.Handler
import android.os.Looper
import android.widget.Toast
import java.io.File
import java.io.FileOutputStream

/**
 * 「迁移数据导出」：把用户数据打包到共享存储，供新版 AndroidIDE-ACS（dev.acs.ide）
 * 的 LegacyMigrator 在首启时读取（约定位置 `/sdcard/AndroidIDE-legacy-export/`）。
 *
 * <p><b>为什么走共享存储</b>：新版包（不同 UID）在 Android 10+ 读不到本应用
 * `Android/data` 私有目录，SAF 又没有「主动递交给另一应用」的通道；共享存储上的
 * 约定目录是两包之间唯一无需用户搬文件的通路。
 *
 * <p><b>导出内容</b>（与新版迁移器白名单一致）：
 * <ul>
 *   <li>`ai/` 整目录：会话 JSONL、providers.json（含 API key）、长期记忆、
 *       skills、attachments、diffs。新版会话里引用的工程路径两包通用
 *       （`/storage/emulated/0/AndroidIDEProjects` 共用）。</li>
 *   <li>偏好白名单：AI 工具开关/权限/提示词模板/用量统计、git/ssh/cloud 凭据、
 *       文件浏览器、atc 向导；主偏好（`com.tom.rv2ide_preferences`）归一为
 *       `main_preferences.xml` 供新版映射到自己的包名。</li>
 * </ul>
 *
 * <p><b>不导出</b>：Termux rootfs（新版前缀不同，必须重装）、SDK、终端会话状态——
 * 装这些属于新版首次向导的事。
 *
 * <p><b>安全</b>：导出目录在共享存储（untrusted-app 可读区），包含 API key 与
 * 凭据——导出完成提示里明确告知「迁移后可删除该目录」；新版吸走数据不删源，
 * 由用户自行清理。
 *
 * @author 2026-12-10 为 android-acs 迁移链路而加
 */
object LegacyExport {

  /** 共享存储上的约定目录（与新版 LegacyMigrator.findExport 对齐，勿单独改）。 */
  const val EXPORT_DIR = "AndroidIDE-legacy-export"

  /** 主偏好文件名（导出端归一；新版映射到其包名）。 */
  private const val MAIN_PREFS_OUT = "main_preferences.xml"

  /** 偏好白名单：文件名不带包名前缀、两版同名的。 */
  private val PREFS_WHITELIST =
      listOf(
          "ai_agent_tools",
          "ai_permissions",
          "ai_prompt_templates",
          "ai_usage_stats",
          "ai_preferences",
          "file_browser_prefs",
          "git_credentials",
          "ssh_profiles",
          "cloud_build_credentials",
          "atc_wizard_prefs",
      )

  private val mainHandler = Handler(Looper.getMainLooper())

  /** 入口（后台线程执行拷贝，结果回主线程 Toast）。 */
  fun export(context: Context) {
    val appContext = context.applicationContext
    Toast.makeText(appContext, "正在导出迁移数据…", Toast.LENGTH_SHORT).show()
    Thread(
            {
              val result = runCatching { doExport(appContext) }
              mainHandler.post {
                result
                    .onSuccess { (aiFiles, prefFiles) ->
                      Toast.makeText(
                              appContext,
                              "导出完成：$aiFiles 个 AI 文件、$prefFiles 个偏好文件。\n" +
                                  "位置：/sdcard/$EXPORT_DIR\n安装新版 AndroidIDE-ACS 后首次启动会自动读取；迁移完成确认无误后可删除该目录。",
                              Toast.LENGTH_LONG)
                          .show()
                    }
                    .onFailure { e ->
                      Toast.makeText(
                              appContext, "导出失败：${e.message}（存储空间/权限）", Toast.LENGTH_LONG)
                          .show()
                    }
              }
            },
            "legacy-export")
        .start()
  }

  /** @return (ai 文件数, 偏好文件数) */
  private fun doExport(context: Context): Pair<Int, Int> {
    val root = sharedRoot(context) ?: throw IllegalStateException("共享存储不可用")
    val out = File(root, EXPORT_DIR)
    out.deleteRecursively() // 重复导出按全新为准，避免残留旧文件
    val aiOut = File(out, "ai").apply { mkdirs() }
    val prefsOut = File(out, "prefs").apply { mkdirs() }

    // 1. AI 数据整目录
    val aiSrc = File(context.filesDir, "ai")
    val aiCount = if (aiSrc.isDirectory) copyTree(aiSrc, aiOut) else 0

    // 2. 偏好白名单
    val prefsDir = File(context.filesDir.parentFile, "shared_prefs")
    var prefCount = 0
    for (name in PREFS_WHITELIST) {
      val src = File(prefsDir, "$name.xml")
      if (src.isFile) {
        src.copyTo(File(prefsOut, "$name.xml"), overwrite = true)
        prefCount++
      }
    }
    // 主偏好归一（新版按 main_preferences.xml 识别）
    val main = File(prefsDir, "${context.packageName}_preferences.xml")
    if (main.isFile) {
      main.copyTo(File(prefsOut, MAIN_PREFS_OUT), overwrite = true)
      prefCount++
    }
    return aiCount to prefCount
  }

  private fun sharedRoot(context: Context): File? =
      context.getExternalFilesDir(null)?.parentFile?.parentFile?.parentFile?.parentFile

  /** 递归拷贝。@return 拷贝的文件数 */
  private fun copyTree(src: File, dst: File): Int {
    if (src.isFile) {
      src.copyTo(dst, overwrite = true)
      return 1
    }
    if (!src.isDirectory) return 0
    dst.mkdirs()
    var n = 0
    src.listFiles()?.forEach { n += copyTree(it, File(dst, it.name)) }
    return n
  }
}
