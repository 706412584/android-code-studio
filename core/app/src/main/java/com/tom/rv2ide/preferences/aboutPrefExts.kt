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
 *   along with AndroidIDE.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.preferences

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import android.net.Uri
import android.widget.Toast
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.activities.AboutActivity
import com.tom.rv2ide.activities.TomIDEUpdater
import com.tom.rv2ide.resources.R

private const val KEY_CHANGELOG = "idepref_changelog"
private const val KEY_ABOUT = "idepref_about"
private const val KEY_CHECK_UPDATE = "idepref_check_update"
private const val KEY_JOIN_GROUP = "idepref_join_group"

private const val QQ_PACKAGE = "com.tencent.mobileqq"
private const val QQ_GROUP_NUMBER = "1136080872"
private const val QQ_GROUP_LINK =
    "https://qun.qq.com/universal-share/share?ac=1&authKey=YULq9FAnYCNgkwc8RPlQnX6A75BKQJpNJ57e92lvEZE8WBbRaFeFOvLRoxXbKplw&busi_data=eyJncm91cENvZGUiOiIxMTM2MDgwODcyIiwidG9rZW4iOiJMTGViZlUwd2ZCU1cwLzlRYWRWdCtYR0FyU2J2eHp5NTluOHZPaGpuRUpScFRzTGpwYkhVanIzUTk5UGF1alEzIiwidWluIjoiNzA2NDEyNTg0In0%3D&data=Las2pOxjrAMX6G_7AsN2w3RiePtIe0gBdyk9QhMhlw1vqrYBHLRWhEvR6W00SVyAdJsY5OnzbhSIWX3aDh4b3Q&svctype=4&tempid=h5_group_info"

val changelog =
    SimpleClickablePreference(
        key = KEY_CHANGELOG,
        title = R.string.pref_changelog,
        summary = R.string.idepref_changelog_summary,
        icon = R.drawable.ic_history,
    ) {
      // 应用内弹窗展示本版更新内容（不跳转浏览器——国内设备常挂代理，一跳就白屏）。
      TomIDEUpdater(it.context).showChangelogDialog()
      true
    }

/**
 * 手动「检查更新」。
 *
 * <p>此前检查更新只在启动时静默执行（`MainActivity.onCreate`），设置里没有入口——
 * 用户想主动确认是否有新版时无从下手（用户报的「没有检查更新选项」）。
 */
val checkUpdate =
    SimpleClickablePreference(
        key = KEY_CHECK_UPDATE,
        title = R.string.pref_check_update,
        summary = R.string.idepref_check_update_summary,
        icon = com.tom.rv2ide.R.drawable.ic_update,
    ) { preference ->
      TomIDEUpdater(preference.context).checkForUpdatesManually()
      true
    }

/** 「加入交流群」：装了 QQ 直接拉起群卡片，否则弹窗给复制群号/浏览器打开的指引。 */
val joinGroup =
    SimpleClickablePreference(
        key = KEY_JOIN_GROUP,
        title = R.string.idepref_join_group_title,
        summary = R.string.idepref_join_group_summary,
        icon = R.drawable.ic_qq,
    ) { preference ->
      openQqGroup(preference.context)
      true
    }
val about =
    SimpleClickablePreference(
        key = KEY_ABOUT,
        title = R.string.idepref_about_title,
        summary = R.string.idepref_about_summary,
        icon = R.drawable.ic_info,
    ) {
      it.context.startActivity(Intent(it.context, AboutActivity::class.java))
      true
    }

/**
 * 打开 QQ 交流群。
 *
 * <p>优先用 QQ 的群卡片 scheme 直接打开群资料页，其次用 QQ 打开官方邀请链接；
 * QQ 未安装或两个入口都不可用时，弹窗给出加群指引（复制群号 / 浏览器打开），
 * 避免点击后毫无反应。
 */
private fun openQqGroup(context: Context) {
  val qqInstalled = isQqInstalled(context)
  if (qqInstalled) {
    val direct =
        Intent(
                Intent.ACTION_VIEW,
                Uri.parse(
                    "mqqapi://card/show_pslcard?src_type=internal&version=1&uin=$QQ_GROUP_NUMBER&card_type=group&source=qrcode"))
            .setPackage(QQ_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (tryStartActivity(context, direct)) {
      return
    }

    val invite =
        Intent(Intent.ACTION_VIEW, Uri.parse(QQ_GROUP_LINK))
            .setPackage(QQ_PACKAGE)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
    if (tryStartActivity(context, invite)) {
      return
    }
  }

  showJoinGroupGuide(context, qqInstalled)
}

private fun isQqInstalled(context: Context): Boolean {
  return try {
    context.packageManager.getPackageInfo(QQ_PACKAGE, 0)
    true
  } catch (e: Exception) {
    false
  }
}

private fun tryStartActivity(context: Context, intent: Intent): Boolean {
  return try {
    context.startActivity(intent)
    true
  } catch (e: Exception) {
    // QQ 未注册对应入口（ActivityNotFoundException）或权限受限（SecurityException）。
    false
  }
}

/** QQ 不可用时的加群指引：可复制群号，也可用浏览器打开邀请链接。 */
private fun showJoinGroupGuide(context: Context, qqInstalled: Boolean) {
  val message =
      if (qqInstalled) R.string.idepref_join_group_open_failed else R.string.idepref_join_group_no_qq
  MaterialAlertDialogBuilder(context)
      .setTitle(R.string.idepref_join_group_title)
      .setMessage(context.getString(message, QQ_GROUP_NUMBER))
      .setPositiveButton(R.string.idepref_join_group_copy_number) { _, _ ->
        val clipboard = context.getSystemService(Context.CLIPBOARD_SERVICE) as? ClipboardManager
        clipboard?.setPrimaryClip(
            ClipData.newPlainText(
                context.getString(R.string.idepref_join_group_title), QQ_GROUP_NUMBER))
        Toast.makeText(context, R.string.idepref_join_group_copied, Toast.LENGTH_SHORT).show()
      }
      .setNeutralButton(R.string.idepref_join_group_open_browser) { _, _ ->
        val intent =
            Intent(Intent.ACTION_VIEW, Uri.parse(QQ_GROUP_LINK))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        if (!tryStartActivity(context, intent)) {
          Toast.makeText(context, R.string.idepref_join_group_no_browser, Toast.LENGTH_SHORT).show()
        }
      }
      .setNegativeButton(android.R.string.cancel, null)
      .show()
}
