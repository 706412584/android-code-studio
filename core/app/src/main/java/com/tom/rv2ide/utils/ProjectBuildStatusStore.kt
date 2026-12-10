package com.tom.rv2ide.utils

import android.content.Context
import android.content.SharedPreferences
import com.tom.rv2ide.app.BaseApplication
import java.io.File

/**
 * 记录每个项目最近一次构建的结果，供主页「继续上次」的状态标签和最近项目的状态圆点使用。
 *
 * <p>只存结果与完成时间（不存日志）；键为项目目录的规范路径，与主页最近项目的去重口径一致。
 * 没有记录的项目返回 null，主页据此不显示状态（不显示假数据）。
 */
object ProjectBuildStatusStore {

  enum class Result {
    SUCCESS,
    FAILED,
  }

  data class Status(val result: Result, val timeMillis: Long)

  private const val PREFS_NAME = "acs_project_build_status"
  private const val VALUE_SUCCESS = "ok"
  private const val VALUE_FAILED = "fail"

  private fun prefs(): SharedPreferences =
      BaseApplication.getBaseInstance().getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE)

  private fun key(projectDir: File): String =
      runCatching { projectDir.canonicalPath }.getOrDefault(projectDir.absolutePath)

  /** 记录一次构建结果。在构建回调里调用，写入是异步的（apply）。 */
  fun record(projectDir: File, success: Boolean) {
    val value = if (success) VALUE_SUCCESS else VALUE_FAILED
    prefs().edit().putString(key(projectDir), "$value:${System.currentTimeMillis()}").apply()
  }

  /** 读取最近一次构建结果；没有记录或数据损坏时返回 null。 */
  fun get(projectDir: File): Status? {
    val raw = prefs().getString(key(projectDir), null) ?: return null
    val parts = raw.split(':', limit = 2)
    val result =
        when (parts[0]) {
          VALUE_SUCCESS -> Result.SUCCESS
          VALUE_FAILED -> Result.FAILED
          else -> return null
        }
    return Status(result, parts.getOrNull(1)?.toLongOrNull() ?: 0L)
  }
}
