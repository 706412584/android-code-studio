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
 *   along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.activities

import android.app.Activity
import android.content.Context
import android.content.Intent
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import android.util.Log
import android.view.View
import android.widget.LinearLayout
import android.widget.TextView
import androidx.core.content.FileProvider
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.progressindicator.LinearProgressIndicator
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.buildinfo.BuildInfo
import com.tom.rv2ide.contributors.GITHUB_RAW_API_REPO_BRANCH_URL
import com.tom.rv2ide.resources.R
import com.tom.rv2ide.utils.ReleaseAssets
import com.tom.rv2ide.utils.UpdateApkVerifier
import com.tom.rv2ide.utils.UpdateSources
import java.io.*
import java.net.HttpURLConnection
import java.net.URL
import kotlinx.coroutines.*

/** * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null */
class TomIDEUpdater(private val context: Context) {

  companion object {
    private const val TAG = "TomIDEUpdater"

    private const val SILENT_CHECK_BUDGET_MS = 8_000L
    private const val MANUAL_CHECK_BUDGET_MS = 30_000L
    private const val DOWNLOAD_BUDGET_MS = 30 * 60_000L

    private const val DOWNLOAD_NOTIFICATION_ID = 1001

    /** 偏好键：用户点「跳过此版本」后记下的 versionCode。 */
    private const val PREF_SKIPPED_VERSION = "updater_skipped_version_code"

    /**
     * 更新说明的最大显示高度（dp）。超出滚动。
     *
     * <p>发布说明几十行是常态，不限高会把弹窗顶满整屏（用户反馈）。
     * 280dp 约 12~15 行，够扫一眼要点，长内容滚动看。
     */
    private const val MAX_CHANGELOG_HEIGHT_DP = 280

    /**
     * 本地构建版本名的后缀（见 `settings.gradle.kts`）。
     *
     * <p>本地 `assembleDebug`/`assembleRelease` 的 versionCode 与 CI 发布包相同，但
     * 产物不兼容（资源路径未缩短、dex 切分不同、无 stable-ids）。版本名带此后缀让
     * 「这不是发布包」一眼可见。凡是要拿版本名去比对「发布版本」的地方（如拼
     * whatsnew 的 raw 地址）都要先剥掉它。
     */
    private const val LOCAL_BUILD_SUFFIX = "-local"

  }

  /** 每个候选都固定同一版本、架构与渠道，分卷失败后只回退到完整同渠道 APK。 */
  data class ArchVariant(
      val versionCode: Int,
      val versionName: String,
      val apkUrl: String,
      val sources: List<UpdateSources.Source>,
  )

  /**
   * 热更新补丁信息（`updater.json` 的可选 `patch` 块）。
   *
   * <p><b>[baseVersionCode] 是判定补丁能否应用的关键</b>：补丁是「上一版本 → 本版本」的
   * 增量，只能装在生成它时所用的那个版本上。SDK 的 `validatePatchFormat` 只校验包名、
   * **不校验 base 版本**，装了不匹配的补丁会静默注入错误 dex（补丁里的类替换掉当前版本
   * 的同名类，行为不可预期）。因此 [isPatchApplicable] 要求 `baseVersionCode == 当前安装版本`。
   *
   * <p>[versionCode] 是「装了这个补丁后达到的版本」，与整包版本同一坐标系。
   */
  data class PatchInfo(
      val versionCode: Int,
      val versionName: String,
      val baseVersionCode: Int,
      val patchUrl: String,
      val patchMd5: String?,
      val patchSha256: String?,
      val description: String?,
  )

  data class UpdateInfo(
      val baseVersionCode: Int,
      val baseVersionName: String,
      val variants: Map<String, ArchVariant>,
      val changelogUrl: String,
      val patch: PatchInfo?,
  )

  private var downloadJob: Job? = null
  private var progressDialog: androidx.appcompat.app.AlertDialog? = null
  private var progressIndicator: LinearProgressIndicator? = null
  private var progressText: TextView? = null

  /**
   * 启动时的静默检查。
   *
   * @param onNoUpdate 没有可用更新（或检查失败）时回调；用于「等更新弹窗处理完
   *     再打开上次项目」的启动时序。有更新时不回调——由弹窗按钮决定后续动作。
   *
   * <p><b>为什么需要这个回调</b>：MainActivity 的 onCreate 会立刻
   * {@code openLastProject()} 跳到 EditorActivity，而本方法是异步网络请求，
   * 弹窗要等它返回后才显示——那时 MainActivity 已被覆盖，弹窗挂在不可见的
   * Activity 上，用户永远看不到「有新版本」（实测：r13 → 清单 1035 时静默无提示）。
   */
  fun checkForUpdates(onNoUpdate: (() -> Unit)? = null) {
    CoroutineScope(Dispatchers.IO).launch {
      try {
        val updateInfo = fetchUpdateInfo(SILENT_CHECK_BUDGET_MS)

        // 已应用补丁的版本达到清单目标时，两个分支都不再提示：
        // - 补丁分支：见 isPatchApplicable 的「尚未应用」检查；
        // - 整包分支：APK versionCode 不会因 DEX 注入而变（仍是旧值），
        //   isUpdateAvailable 会误判「有新版本」——实测用户打完 r07 补丁后
        //   重启，整包「可用更新」弹窗照常出现（版本号对比的固有局限）。
        // 用户实际跑的已是目标版本代码，这里直接返回。
        val appliedVersion = appliedPatchVersion()
        if (appliedVersion != null && appliedVersion >= updateInfo.baseVersionName) {
          Log.d(TAG, "已应用补丁 $appliedVersion ≥ 清单目标 ${updateInfo.baseVersionName}，无需提示")
          notifyNoUpdate(onNoUpdate)
          return@launch
        }

        // 补丁优先：热更新是小体积增量，能打补丁就不必让用户下 150MB 整包。
        // 但补丁只对**生成它时所用的那个版本**有效，所以 isPatchApplicable 要求
        // 补丁的 baseVersionCode == 当前安装版本。不满足就落回整包分支——
        // 否则落后多个版本的用户会被反复推一个 base 不匹配的补丁，永远装不上也升不了级。
        val patch = updateInfo.patch
        if (patch != null && isPatchApplicable(patch)) {
          // 拉 changelog 给用户看更新内容（与整包弹窗同源；失败时返回占位文案不阻塞）。
          val changelog = fetchChangelog(updateInfo.changelogUrl, 2_000L)
          withContext(Dispatchers.Main) { showPatchDialog(patch, changelog) }
          return@launch
        }

        if (isUpdateAvailable(updateInfo)) {
          val changelog = fetchChangelog(updateInfo.changelogUrl, 2_000L)
          withContext(Dispatchers.Main) { showUpdateDialog(updateInfo, changelog, onNoUpdate) }
        } else {
          notifyNoUpdate(onNoUpdate)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Error checking for updates", e)
        notifyNoUpdate(onNoUpdate)
      }
    }
  }

  /** 只执行一次的 Runnable：弹窗按钮与 dismiss 监听会重复触发同一个回调。 */
  private class OnceRunnable(private val action: (() -> Unit)?) {
    private val fired = java.util.concurrent.atomic.AtomicBoolean(false)

    fun run() {
      if (action != null && fired.compareAndSet(false, true)) {
        action.invoke()
      }
    }
  }

  /** 在主线程回调「无需等待更新弹窗」。 */
  private fun notifyNoUpdate(onNoUpdate: (() -> Unit)?) {
    if (onNoUpdate == null) {
      return
    }
    CoroutineScope(Dispatchers.Main).launch { onNoUpdate() }
  }

  /**
   * 手动检查更新（设置页入口）。
   *
   * <p>与启动时的 [checkForUpdates] 的区别：那个是静默的——没有更新就不打扰用户。
   * 手动点击**必须有反馈**，否则「点了没反应」会被当成功能坏了。因此在
   * 「已是最新 / 检查失败」两种情况下各弹一个短提示；有更新时复用 [checkForUpdates]
   * 的弹窗路径。提示用 Toast 而不是对话框，避免与更新弹窗叠在一起。
   */
  fun checkForUpdatesManually() {
    CoroutineScope(Dispatchers.IO).launch {
      try {
        val updateInfo = fetchUpdateInfo(MANUAL_CHECK_BUDGET_MS)
        val appliedVersion = appliedPatchVersion()
        if (appliedVersion != null && appliedVersion >= updateInfo.baseVersionName) {
          showToastOnMain(R.string.updater_no_updates_available)
        } else if (isUpdateAvailable(updateInfo)) {
          val changelog = fetchChangelog(updateInfo.changelogUrl)
          withContext(Dispatchers.Main) { showUpdateDialog(updateInfo, changelog) }
        } else {
          showToastOnMain(R.string.updater_no_updates_available)
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Error checking for updates", e)
        showUpdateFailure(context.getString(R.string.updater_check_failed), e)
      }
    }
  }

  private suspend fun showUpdateFailure(title: String, error: Exception) {
    withContext(Dispatchers.Main) {
      MaterialAlertDialogBuilder(context)
          .setTitle(title)
          .setMessage(error.message ?: title)
          .setPositiveButton(android.R.string.ok, null)
          .show()
    }
  }

  private suspend fun showToastOnMain(resId: Int) {
    withContext(Dispatchers.Main) {
      android.widget.Toast.makeText(context, context.getString(resId), android.widget.Toast.LENGTH_SHORT)
          .show()
    }
  }

  /**
   * 显示「本版更新内容」（设置 → 关于 → 变更日志）。
   *
   * <p>**在应用内渲染，不跳转浏览器**。此前该入口用 `Intent.ACTION_VIEW` 打开
   * GitHub Release 页——国内设备常挂代理，一跳就白屏/超时，用户看不到任何内容。
   *
   * <p>内容来源与更新弹窗**同一份**：清单里的 `changelog`（当前版本对应的
   * whatsnew markdown 的 raw 地址）。正文用 [buildInfoDialogView] 渲染（同样的
   * 限高滚动），markdown 转纯文本复用 [parseMarkdownToPlainText]。
   *
   * <p>先拉清单拿到 changelog 地址，再拉正文——两步都在 IO 线程，失败时用
   * 占位文案而非弹错误框（离线时用户点了也只是看不到内容，不该被判成出错）。
   */
  fun showChangelogDialog() {
    CoroutineScope(Dispatchers.IO).launch {
      val updateInfo = try {
        fetchUpdateInfo()
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, "Error fetching update info for changelog", e)
        null
      }

      // 清单拿不到就直接拉「当前版本」的 whatsnew（比更新清单更贴近本版内容）。
      val changelog =
          if (updateInfo != null) {
            fetchChangelog(updateInfo.changelogUrl)
          } else {
            fetchChangelog(currentVersionChangelogUrl())
          }

      val header =
          context.getString(R.string.updater_current_version, BuildInfo.VERSION_NAME_SIMPLE)
      withContext(Dispatchers.Main) {
        MaterialAlertDialogBuilder(context)
            .setTitle(context.getString(R.string.pref_changelog))
            .setView(buildInfoDialogView(header, changelog, null))
            .setPositiveButton(android.R.string.ok, null)
            .setCancelable(true)
            .show()
      }
    }
  }

  /**
   * 当前安装版本对应的 whatsnew markdown raw 地址。
   *
   * <p>用 `BuildInfo.REPO_OWNER/REPO_NAME` 拼（而非硬编码），与 updater.json 的
   * changelog 字段同源（都是 `whatsnew/<versionName>.md`）。版本名去掉可能的 `v`
   * 前缀——文件名是 `1.0.0+gh.r18.md` 这种，不带 v。
   */
  private fun currentVersionChangelogUrl(): String {
    var version = BuildInfo.VERSION_NAME_SIMPLE
    if (version.startsWith('v')) {
      version = version.substring(1)
    }
    // 本地构建的版本名带 `-local` 后缀（见 settings.gradle.kts），而 whatsnew 文件名
    // 只有发布版本（`1.0.0+gh.r23.md`）——不去掉后缀会 404。
    version = version.removeSuffix(LOCAL_BUILD_SUFFIX)
    return "$GITHUB_RAW_API_REPO_BRANCH_URL/whatsnew/$version.md"
  }

  /**
   * 已应用补丁的版本名（如 `1.0.0+gh.r07`）；未应用补丁时返回 null。
   *
   * <p>用版本名而不是 versionCode：SDK 的 `getPatchedVersionCode()` 只在内存维护，
   * 重启后从 prefs 恢复拿不到值（实测）；`appliedPatchInfo.patchVersion` 是持久化的。
   */
  private fun appliedPatchVersion(): String? {
    val helper = com.orange.update.HotUpdateHelper.getInstance(context)
    return if (helper.hasAppliedPatch()) helper.appliedPatchInfo?.patchVersion else null
  }

  /**
   * 补丁是否适用于当前安装。
   *
   * <p>条件缺一不可：
   * 1. **当前包不是调试构建**：本地 `assembleDebug` 的包与 CI release 包
   *    versionCode 相同（都从 `PROJECT_CONFIG_KT_BASE_VERSION_CODE` 推导），但两者
   *    **构建产物不兼容**——debug 包资源路径不缩短（`res/drawable/x.xml`）、dex 切分
   *    不同（实测 36 vs 19 个），且本地构建**不注入 aapt2 --stable-ids**。CI 产出的
   *    补丁带的是 release 版 `resources.arsc`（缩短名），打到 debug 包上会让资源表
   *    指向不存在的文件（实测：`0x7f070090` → `res/hq.xml` 而包里是
   *    `res/drawable/abc_vector_test.xml`）→ 启动即 `Resources$NotFoundException`，
   *    且在 `CrashHandlerActivity` 里再崩 → 无限重启。故调试构建一律走整包更新。
   * 2. **base 版本匹配**：`patch.baseVersionCode == 当前 versionCode`。补丁是「上一版本 →
   *    本版本」的增量，base 不匹配时装上去会静默注入错误 dex（SDK 不校验这项）。
   * 3. **补丁版本更高**：`patch.versionCode > 当前 versionCode`，否则说明已经打过这个补丁。
   * 4. **该补丁尚未应用**：热更新是 DEX 注入，**不改 APK 的 versionCode**——已应用补丁的
   *    用户 APK 仍是旧 versionCode，条件 1/2 依然成立，不做此检查每次启动都会重复弹窗
   *    （实测：应用 r07 补丁并重启后，重启即再次弹出「发现热更新补丁」）。
   *
   * <p>清单未声明 `baseVersionCode`（旧清单）时判为不适用，落回整包更新——宁可多下整包，
   * 也不要赌一个 base 未知的补丁。
   */
  private fun isPatchApplicable(patch: PatchInfo): Boolean {
    if (patch.versionCode <= 0 || patch.baseVersionCode <= 0) return false

    // 条件 1：调试构建不接受补丁（见 KDoc 里的实机事故复盘）。
    // `FLAG_DEBUGGABLE` 是 CI release 包与本地 debug 包最直接、零成本的区分点：
    // CI 的发布包恒为非调试，任何 `assembleDebug` 产物恒为调试。
    if (isDebuggableBuild()) {
      Log.w(TAG, "当前为调试构建，不使用热更新补丁（资源布局与 CI release 包不兼容），改走整包更新")
      return false
    }

    val current =
        try {
          context.packageManager.getPackageInfo(context.packageName, 0).versionCode
        } catch (e: PackageManager.NameNotFoundException) {
          return false
        }
    if (patch.versionCode == skippedVersionCode()) return false

    // 已应用过补丁：按**版本名**比对（SDK 的 PatchInfo.patchVersion 就是补丁声明的
    // patchVersion，落盘在 patch_storage_prefs.xml）。
    //
    // 不能用 getPatchedVersionCode()：SDK 只在内存中维护它，重启后从 prefs 恢复时
    // 拿不到值（实测重启后返回空 → 判定失效 → 重复弹窗）；而 patchVersion 是持久化的。
    val applied = com.orange.update.HotUpdateHelper.getInstance(context)
    if (applied.hasAppliedPatch()) {
      val appliedVersion = applied.appliedPatchInfo?.patchVersion
      if (!appliedVersion.isNullOrBlank() && appliedVersion == patch.versionName) {
        Log.d(TAG, "补丁 ${patch.versionName} 已应用（appliedPatchInfo），跳过提示")
        return false
      }
    }

    return patch.baseVersionCode == current && patch.versionCode > current
  }

  /**
   * 当前安装包是否为调试构建（manifest 里 `android:debuggable="true"`）。
   *
   * <p>用 `ApplicationInfo.FLAG_DEBUGGABLE` 而不是 `BuildConfig.DEBUG`：前者读的是
   * **已安装 APK 自己声明的标志**，与「这个包是谁构建的」严格对应；而 `BuildConfig.DEBUG`
   * 是本进程编译期的常量，评估的仍是同一份代码，无法捕捉「用 debug 模式打出但装了
   * release 包」这类错配。热更新判定的关注点正是「装的是什么包」。
   */
  private fun isDebuggableBuild(): Boolean {
    return try {
      val info =
          context.packageManager.getApplicationInfo(
              context.packageName,
              0,
          )
      (info.flags and android.content.pm.ApplicationInfo.FLAG_DEBUGGABLE) != 0
    } catch (e: PackageManager.NameNotFoundException) {
      // 读不到就保守当作调试构建——宁可让这类异常环境走整包更新，也不要冒险装补丁。
      true
    }
  }

  /**
   * 构建「信息头 + 限高可滚动更新内容 + 可选脚注」的对话框视图。
   *
   * <p>更新内容（changelog）长度不可控——一个版本的发布说明几十行是常态，
   * 直接 setMessage 会把弹窗顶得非常高、在窄屏上盖满整屏（用户反馈）。
   * 这里把正文限高 [MAX_CHANGELOG_HEIGHT_DP]，超出部分滚动查看。
   */
  private fun buildInfoDialogView(header: String, changelog: String, footer: String?): View {
    val density = context.resources.displayMetrics.density
    val hPad = (24 * density).toInt()
    val layout =
        LinearLayout(context).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(hPad, (16 * density).toInt(), hPad, 0)
        }

    layout.addView(
        TextView(context).apply {
          text = header
          textSize = 14f
        }
    )

    if (changelog.isNotBlank()) {
      val changelogView =
          TextView(context).apply {
            text = changelog
            textSize = 14f
            setPadding(0, (12 * density).toInt(), 0, 0)
          }
      // 用匿名子类在 onMeasure 里限高：ScrollView 的 maxHeight 无现成 API，
      // 布局参数只能给固定值（会撑不满短内容），AT_MOST 才是「内容短则贴合、
      // 内容长则封顶」的正确语义。
      val scroll =
          object : android.widget.ScrollView(context) {
            override fun onMeasure(widthMeasureSpec: Int, heightMeasureSpec: Int) {
              val maxHeight = (MAX_CHANGELOG_HEIGHT_DP * resources.displayMetrics.density).toInt()
              super.onMeasure(
                  widthMeasureSpec,
                  View.MeasureSpec.makeMeasureSpec(maxHeight, View.MeasureSpec.AT_MOST),
              )
            }
          }
      scroll.addView(changelogView)
      layout.addView(scroll)
    }

    if (!footer.isNullOrBlank()) {
      layout.addView(
          TextView(context).apply {
            text = footer
            textSize = 14f
            setPadding(0, (12 * density).toInt(), 0, 0)
          }
      )
    }
    return layout
  }

  /**
   * 提示有热更新补丁可用。
   *
   * <p>更新内容来自清单的 `changelog`（与整包弹窗同一来源）——**不在清单里塞
   * description**：changelog 是每个版本发布时都有的 markdown 文件，而 description
   * 要靠发布脚本手动填，实测两个字段不同步时用户只看到一句「新版本可用」，
   * 完全不知道更新了什么（用户反馈）。
   *
   * <p>changelog 拉取失败（离线/文件缺失）不阻塞弹窗——补丁本身仍可下载应用，
   * 只是没有说明文字。
   */
  private fun showPatchDialog(patch: PatchInfo, changelog: String) {
    val header = context.getString(R.string.updater_new_version_available, patch.versionName)
    // changelog 拉不到时退回清单的 description（可为空），都没有则只有头部与脚注。
    val body = changelog.ifBlank { patch.description ?: "" }
    val footer = "热更新：下载后无需重装 APK，重启应用即可生效。"

    MaterialAlertDialogBuilder(context)
        .setTitle("发现热更新补丁")
        .setView(buildInfoDialogView(header, body, footer))
        .setPositiveButton("下载并应用") { _, _ -> applyPatch(patch) }
        .setNegativeButton(context.getString(R.string.updater_skip_version)) { _, _ ->
          rememberSkippedVersion(patch.versionCode)
        }
        .setCancelable(true)
        .show()
  }

  /** 下载补丁并交给 [HotUpdateManager] 应用。 */
  private fun applyPatch(patch: PatchInfo) {
    showProgressDialog()
    CoroutineScope(Dispatchers.IO).launch {
      com.tom.rv2ide.hotupdate.HotUpdateManager.downloadAndApply(
          context,
          patch.patchUrl,
          patch.patchSha256,
          patch.baseVersionCode,
          // 阶段进度回调（下载字节进度 / 校验 / 应用百分比）→ 更新进度对话框。
          // 没有它时进度条从 0% 直接跳到成功——用户不知道在下载还是卡住了（用户反馈）。
          onStage = { fraction, message ->
            CoroutineScope(Dispatchers.Main).launch {
              updateProgress((fraction * 100).toInt().coerceIn(0, 100), message)
            }
          },
      ) { ok, detail ->
        CoroutineScope(Dispatchers.Main).launch {
          hideProgressDialog()
          if (ok) {
            MaterialAlertDialogBuilder(context)
                .setTitle("热更新已应用")
                .setMessage("补丁版本：$detail\n\n重启应用后生效。")
                .setPositiveButton("立即重启") { _, _ -> restartApp() }
                .setNegativeButton("稍后", null)
                .setCancelable(false)
                .show()
          } else {
            MaterialAlertDialogBuilder(context)
                .setTitle("热更新失败")
                .setMessage(detail)
                .setPositiveButton("确定", null)
                .show()
          }
        }
      }
    }
  }

  /**
   * 重启应用。
   *
   * <p>补丁的 DEX 注入发生在 `Application.attachBaseContext`，只有新进程才会加载它，
   * 因此必须真正重启进程而不是回到某个 Activity。
   *
   * <p>先启动再杀进程：用 `killProcess` 而不是 `System.exit(0)`——后者会走 Runtime 的
   * 关闭钩子，在 Android 上可能拖住甚至挂死主线程；`killProcess` 直接终止进程，
   * 与用户从最近任务划掉应用等价。
   */
  private fun restartApp() {
    val intent = context.packageManager.getLaunchIntentForPackage(context.packageName)
    if (intent != null) {
      intent.addFlags(Intent.FLAG_ACTIVITY_CLEAR_TOP or Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
    }
    android.os.Process.killProcess(android.os.Process.myPid())
  }

  private suspend fun fetchUpdateInfo(budgetMs: Long = MANUAL_CHECK_BUDGET_MS): UpdateInfo =
      withContext(Dispatchers.IO) {
        val job = currentCoroutineContext()[Job]!!
        val failures = mutableListOf<String>()
        ReleaseAssets.Request({ !job.isActive }, budgetMs).use { request ->
          for (url in UpdateSources.manifestCandidates(BuildConfig.CN_MIRROR)) {
            try {
              request.check()
              val text = request.readText(url, 256 * 1024)
              val info = parseUpdateInfo(text, url != UpdateSources.CN_MANIFEST)
              if (getVariantForCurrentArchitecture(info) == null) {
                throw IOException("清单没有设备支持的更新架构")
              }
              Log.d(TAG, "更新清单读取成功：${URL(url).host}，版本 ${info.baseVersionName}")
              return@withContext info
            } catch (e: IOException) {
              job.ensureActive()
              failures += "${URL(url).host}：${e.message}"
              Log.w(TAG, "更新清单候选失败：${URL(url).host}", e)
            }
          }
        }
        throw IOException("更新检查失败，已尝试：\n${failures.joinToString("\n")}")
      }

  private fun parseUpdateInfo(jsonString: String, fromGithub: Boolean): UpdateInfo {
    val manifest = UpdateSources.parse(jsonString, BuildConfig.CN_MIRROR, fromGithub)
    return UpdateInfo(
        baseVersionCode = manifest.versionCode,
        baseVersionName = manifest.versionName,
        variants = manifest.variants.mapValues { (abi, target) ->
          ArchVariant(target.versionCode, target.versionName,
              UpdateSources.githubApk(target.versionName, abi, BuildConfig.CN_MIRROR), target.sources)
        },
        changelogUrl = manifest.changelogs.first(),
        patch = null,
    )
  }

  /**
   * 取更新日志正文（已转纯文本）。
   *
   * <p><b>两道防线，针对 GitHub raw 在国内实测 50% 返回 503</b>：
   *
   * 1. **本地优先**：`assets/whatsnew/<文件名>.md` 由构建时打包（见
   *    `core/app/build.gradle.kts` 的 copyWhatsnewToAssets）。命中的场景是
   *    「设置 → 变更日志」看当前版本，完全不走网络。
   * 2. **网络回退**：缺失的日志依次尝试同版本公开文件的候选源，共享时间预算。
   *
   * <p>全失败时返回占位文案（不抛异常）：弹窗仍可正常显示与下载，只是缺说明文字。
   */
  private suspend fun fetchChangelog(changelogUrl: String, budgetMs: Long = 8_000L): String {
    // 本地优先：URL 末段即文件名（`.../whatsnew/1.0.0+gh.r24.md`）。
    val fileName = changelogUrl.substringAfterLast('/').takeIf { it.endsWith(".md") }
    if (fileName != null) {
      val local = readBundledChangelog(fileName)
      if (local != null) {
        Log.d(TAG, "变更日志命中本地打包资源：$fileName")
        return parseMarkdownToPlainText(local)
      }
    }
    return withContext(Dispatchers.IO) {
      val job = currentCoroutineContext()[Job]!!
      val version = fileName?.removeSuffix(".md")
          ?: return@withContext context.getString(R.string.updater_changelog_failed)
      ReleaseAssets.Request({ !job.isActive }, budgetMs).use { request ->
        for (url in UpdateSources.changelogCandidates(version, BuildConfig.CN_MIRROR)) {
          try {
            val markdown = request.readText(url, 512 * 1024)
            if (markdown.trimStart().startsWith("<")) throw IOException("更新说明返回了网页")
            return@withContext parseMarkdownToPlainText(markdown)
          } catch (e: IOException) {
            job.ensureActive()
            Log.w(TAG, "变更日志候选失败：${URL(url).host}", e)
          }
        }
      }
      context.getString(R.string.updater_changelog_failed)
    }
  }

  /**
   * 读 APK 内打包的更新日志（`assets/whatsnew/<fileName>`）。
   *
   * @return 正文；没有这个文件时返回 null（交给网络分支）
   */
  private fun readBundledChangelog(fileName: String): String? {
    return try {
      context.assets.open("whatsnew/$fileName").bufferedReader().use { it.readText() }
    } catch (e: Exception) {
      null // 本地没有是常态（看的是更新版本的日志），静默回落网络
    }
  }

  private fun parseMarkdownToPlainText(markdown: String): String {
    var text = markdown

    // Remove code blocks
    text = text.replace(Regex("```[\\s\\S]*?```"), "")
    text = text.replace(Regex("`[^`]*`"), "")

    // Convert headers
    text = text.replace(Regex("^#{1,6}\\s*(.*)$", RegexOption.MULTILINE), "$1")

    // Convert bold and italic
    text = text.replace(Regex("\\*\\*\\*([^*]*)\\*\\*\\*"), "$1")
    text = text.replace(Regex("\\*\\*([^*]*)\\*\\*"), "$1")
    text = text.replace(Regex("\\*([^*]*)\\*"), "$1")
    text = text.replace(Regex("___([^_]*)___"), "$1")
    text = text.replace(Regex("__([^_]*)__"), "$1")
    text = text.replace(Regex("_([^_]*)_"), "$1")

    // Convert links
    text = text.replace(Regex("\\[([^\\]]*)\\]\\([^\\)]*\\)"), "$1")

    // Convert lists
    text = text.replace(Regex("^[-*+]\\s+", RegexOption.MULTILINE), "• ")
    text = text.replace(Regex("^\\d+\\.\\s+", RegexOption.MULTILINE), "• ")

    // Clean up extra whitespace
    text = text.replace(Regex("\\n\\s*\\n"), "\n\n")
    text = text.trim()

    return text
  }

  /** 用户已选择跳过的版本号；未跳过时返回 -1。 */
  private fun skippedVersionCode(): Int =
      context
          .getSharedPreferences("com.tom.rv2ide_preferences", Context.MODE_PRIVATE)
          .getInt(PREF_SKIPPED_VERSION, -1)

  /** 记下「跳过此版本」。 */
  private fun rememberSkippedVersion(versionCode: Int) {
    context
        .getSharedPreferences("com.tom.rv2ide_preferences", Context.MODE_PRIVATE)
        .edit()
        .putInt(PREF_SKIPPED_VERSION, versionCode)
        .apply()
  }

  private fun isUpdateAvailable(updateInfo: UpdateInfo): Boolean {
    return try {
      val currentVersionCode =
          context.packageManager.getPackageInfo(context.packageName, 0).versionCode

      val currentArch = getDeviceArchitecture()
      val availableVariant = getVariantForCurrentArchitecture(updateInfo)

      if (availableVariant != null) {
        Log.d(
            TAG,
            context.getString(
                R.string.updater_version_check_log,
                currentVersionCode,
                availableVariant.versionCode,
                currentArch,
            ),
        )
        // 用户点过「跳过此版本」就不再提示同一个版本——否则每次启动都弹同一个窗，
        // 用户只能反复点「稍后」，弹窗就变成了噪声。
        if (availableVariant.versionCode == skippedVersionCode()) {
          Log.d(TAG, "Skipping version ${availableVariant.versionCode} (user skipped it)")
          return false
        }
        availableVariant.versionCode > currentVersionCode
      } else {
        Log.w(TAG, context.getString(R.string.updater_no_compatible_variant, currentArch))
        false
      }
    } catch (e: PackageManager.NameNotFoundException) {
      Log.e(TAG, context.getString(R.string.updater_package_not_found), e)
      false
    }
  }

  private fun getDeviceArchitecture(): String {
    val supportedAbis =
        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.LOLLIPOP) {
          Build.SUPPORTED_ABIS
        } else {
          @Suppress("DEPRECATION")
          arrayOf(Build.CPU_ABI, Build.CPU_ABI2).filterNotNull().toTypedArray()
        }

    Log.d(TAG, context.getString(R.string.updater_supported_abis, supportedAbis.contentToString()))

    // Prioritize 64-bit architecture
    for (abi in supportedAbis) {
      when (abi) {
        "arm64-v8a" -> return "arm64-v8a"
        "x86_64" -> return "x86_64"
      }
    }

    // Fallback to 32-bit architectures
    for (abi in supportedAbis) {
      when (abi) {
        "armeabi-v7a",
        "armeabi" -> return "armeabi-v7a"
        "x86" -> return "x86"
      }
    }

    // Default fallback
    Log.w(TAG, context.getString(R.string.updater_unknown_arch_fallback))
    return "armeabi-v7a"
  }

  private fun getVariantForCurrentArchitecture(updateInfo: UpdateInfo): ArchVariant? {
    val currentArch = getDeviceArchitecture()
    Log.d(TAG, context.getString(R.string.updater_device_arch, currentArch))
    Log.d(
        TAG,
        context.getString(R.string.updater_available_variants, updateInfo.variants.keys.toString()),
    )

    return Build.SUPPORTED_ABIS.firstNotNullOfOrNull { updateInfo.variants[it] }
  }

  private fun showUpdateDialog(
      updateInfo: UpdateInfo,
      changelog: String,
      onDismissed: (() -> Unit)? = null,
  ) {
    val currentArch = getDeviceArchitecture()
    val availableVariant = getVariantForCurrentArchitecture(updateInfo)

    // 按钮回调与 setOnDismissListener 都会触发：用一次性闸门保证
    // 「继续启动流程」只执行一次（否则会打开两次上次项目）。
    val notifyOnce = OnceRunnable(onDismissed)

    if (availableVariant == null) {
      notifyOnce.run()
      return
    }

    val availableArchs = updateInfo.variants.keys.joinToString(", ")

    val header =
        buildString {
          append(
              context.getString(
                  R.string.updater_new_version_available,
                  availableVariant.versionName,
              )
          )
          append("\n")
          append(context.getString(R.string.updater_current_architecture, currentArch))
          append("\n")
          append(
              context.getString(R.string.updater_target_version_code, availableVariant.versionCode)
          )
          append("\n")
          append(context.getString(R.string.updater_available_variants, availableArchs))
        }

    MaterialAlertDialogBuilder(context)
        .setTitle(context.getString(R.string.updater_update_available))
        // changelog 限高可滚动（同补丁弹窗）：发布说明几十行是常态，
        // setMessage 会把弹窗顶得非常高。
        .setView(buildInfoDialogView(header, changelog, null))
        .setPositiveButton(context.getString(R.string.updater_download)) { _, _ ->
          // 下载不需要等：用户已明确要看进度，直接进下载弹窗。
          notifyOnce.run()
          downloadAndInstall(availableVariant)
        }
        .setNeutralButton(context.getString(R.string.updater_view_in_browser)) { _, _ ->
          notifyOnce.run()
          openInBrowser(availableVariant.apkUrl)
        }
        // 「稍后」与「跳过此版本」的区别很重要：稍后下次启动还会弹，
        // 跳过则记下版本号不再提示，直到出现更新的版本。只给「稍后」时，
        // 用户面对同一个不想装的版本只能每次启动都点一遍，弹窗就成了噪声。
        .setNegativeButton(context.getString(R.string.updater_skip_version)) { _, _ ->
          rememberSkippedVersion(availableVariant.versionCode)
          notifyOnce.run()
        }
        .setOnDismissListener { notifyOnce.run() }
        .setCancelable(true)
        .show()
  }

  private fun downloadAndInstall(variant: ArchVariant) {
    if (!hasInstallPermission()) {
      requestInstallPermission()
      return
    }
    if (downloadJob?.isActive == true) return
    showProgressDialog()
    downloadJob = CoroutineScope(Dispatchers.IO).launch {
      val job = currentCoroutineContext()[Job]!!
      var downloaded: File? = null
      var handedToInstaller = false
      try {
        ReleaseAssets.Request({ !job.isActive }, DOWNLOAD_BUDGET_MS).use { request ->
          downloaded = ReleaseAssets.downloadUpdate(
              variant.sources, File(context.filesDir, "updates"),
              { read, total ->
                CoroutineScope(Dispatchers.Main).launch {
                  if (job.isActive) {
                    val percent = if (total > 0) ((read * 100) / total).toInt().coerceIn(0, 100) else -1
                    updateProgress(percent, if (total > 0)
                        context.getString(R.string.updater_progress_format,
                            (read / (1024 * 1024)).toInt(), (total / (1024 * 1024)).toInt())
                        else "已下载 ${read / (1024 * 1024)} MB，正在接收并校验更新包…")
                  }
                }
              }, request,
              { file -> verifyUpdateApk(file, variant.versionCode) })
        }
        job.ensureActive()
        if (downloaded?.setReadOnly() != true) throw IOException("无法锁定已校验的更新包")
        withContext(Dispatchers.Main) {
          hideProgressDialog()
          installApk(downloaded!!)
          handedToInstaller = true
        }
      } catch (e: CancellationException) {
        throw e
      } catch (e: Exception) {
        Log.e(TAG, context.getString(R.string.updater_download_error), e)
        showUpdateFailure(context.getString(R.string.updater_download_error), e)
      } finally {
        if (!handedToInstaller) downloaded?.delete()
        withContext(NonCancellable + Dispatchers.Main) { hideProgressDialog() }
      }
    }
  }

  @Suppress("DEPRECATION")
  private fun verifyUpdateApk(apk: File, expectedVersion: Int) {
    val manager = context.packageManager
    val flags = if (Build.VERSION.SDK_INT >= 28) PackageManager.GET_SIGNING_CERTIFICATES
        else PackageManager.GET_SIGNATURES
    val installed = manager.getPackageInfo(context.packageName, flags)
    val signers = if (Build.VERSION.SDK_INT >= 28) installed.signingInfo?.apkContentsSigners
        else installed.signatures
    UpdateApkVerifier.verify(apk, Build.VERSION.SDK_INT, signers?.map { it.toByteArray() } ?: emptyList())
    val archive = manager.getPackageArchiveInfo(apk.absolutePath, 0)
        ?: throw IOException("无法读取已验签更新包的元数据")
    val installedVersion = if (Build.VERSION.SDK_INT >= 28) installed.longVersionCode
        else installed.versionCode.toLong()
    val archiveVersion = if (Build.VERSION.SDK_INT >= 28) archive.longVersionCode
        else archive.versionCode.toLong()
    UpdateApkVerifier.checkMetadata(context.packageName, installedVersion,
        archive.packageName, archiveVersion, expectedVersion.toLong())
  }

  private fun installApk(apkFile: File) {
    try {
      val intent = Intent(Intent.ACTION_VIEW)

      if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.N) {
        val apkUri =
            FileProvider.getUriForFile(context, "${context.packageName}.providers.fileprovider", apkFile)
        intent.setDataAndType(apkUri, "application/vnd.android.package-archive")
        intent.addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
      } else {
        intent.setDataAndType(Uri.fromFile(apkFile), "application/vnd.android.package-archive")
      }

      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
    } catch (e: Exception) {
      throw IOException(context.getString(R.string.updater_install_error), e)
    }
  }

  private fun hasInstallPermission(): Boolean {
    return if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      context.packageManager.canRequestPackageInstalls()
    } else {
      true
    }
  }

  private fun requestInstallPermission() {
    if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.O) {
      val intent = Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
      intent.data = Uri.parse("package:${context.packageName}")

      if (context is Activity) {
        context.startActivityForResult(intent, 1234)
      } else {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        context.startActivity(intent)
      }

    }
  }

  private fun showProgressDialog() {
    // 用主题的 TitleMedium/BodyMedium 与 M3 组件，不再手搓 18sp 字号和裸 px 边距——
    // 那套数值在其它密度/字号下比例会变。左右留白由 dialogFieldColumn 统一给。
    val titleText =
        TextView(context).apply {
          setText(R.string.updater_downloading_update)
          setTextAppearance(
              com.google.android.material.R.style.TextAppearance_Material3_TitleMedium)
        }

    val bar =
        LinearProgressIndicator(context).apply {
          isIndeterminate = false
          max = 100
          progress = 0
        }
    progressIndicator = bar

    val label =
        TextView(context).apply {
          setText(R.string.updater_preparing_download)
          setTextAppearance(
              com.google.android.material.R.style.TextAppearance_Material3_BodyMedium)
        }
    progressText = label

    progressDialog =
        MaterialAlertDialogBuilder(context)
            .setView(
                com.tom.rv2ide.preferences.dialogFieldColumn(
                    context, titleText, bar, label))
            .setNegativeButton(context.getString(R.string.updater_cancel)) { _, _ ->
              cancelDownload()
            }
            .setCancelable(false)
            .create()

    progressDialog?.show()
  }

  private fun updateProgress(progress: Int, text: String) {
    progressIndicator?.isIndeterminate = progress < 0
    if (progress >= 0) progressIndicator?.progress = progress
    progressText?.text = text
  }

  private fun hideProgressDialog() {
    progressDialog?.dismiss()
    progressDialog = null
    progressIndicator = null
    progressText = null
  }

  private fun openInBrowser(url: String) {
    try {
      val intent = Intent(Intent.ACTION_VIEW, Uri.parse(url))
      intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
      context.startActivity(intent)
    } catch (e: Exception) {
      Log.e(TAG, context.getString(R.string.updater_browser_error), e)
    }
  }

  fun cancelDownload() {
    downloadJob?.cancel()
    hideProgressDialog()
  }
}
