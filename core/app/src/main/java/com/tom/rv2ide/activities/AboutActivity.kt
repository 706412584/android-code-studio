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
package com.tom.rv2ide.activities

import android.content.Context
import android.content.Intent
import android.content.res.ColorStateList
import android.os.Bundle
import android.text.SpannableStringBuilder
import android.text.style.ForegroundColorSpan
import android.view.View
import androidx.annotation.ColorInt
import androidx.annotation.DrawableRes
import androidx.annotation.StringRes
import androidx.core.content.ContextCompat
import androidx.core.graphics.Insets
import androidx.core.view.updatePaddingRelative
import androidx.core.view.updateLayoutParams
import com.blankj.utilcode.util.ClipboardUtils
import com.blankj.utilcode.util.SizeUtils
import com.tom.rv2ide.BuildConfig
import com.tom.rv2ide.R
import com.tom.rv2ide.adapters.SimpleIconTitleDescriptionAdapter
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.app.EdgeToEdgeIDEActivity
import com.tom.rv2ide.app.configuration.IDEBuildConfigProvider
import com.tom.rv2ide.buildinfo.BuildInfo
import com.tom.rv2ide.databinding.ActivityAboutBinding
import com.tom.rv2ide.models.IconTitleDescriptionItem
import com.tom.rv2ide.models.SimpleIconTitleDescriptionItem
import com.tom.rv2ide.utils.BuildInfoUtils
import com.tom.rv2ide.utils.flashSuccess
import com.tom.rv2ide.utils.resolveAttr

class AboutActivity : EdgeToEdgeIDEActivity() {

  private var _binding: ActivityAboutBinding? = null
  private val binding: ActivityAboutBinding
    get() = checkNotNull(_binding) { "Activity has been destroyed" }

  override fun bindLayout(): View {
    _binding = ActivityAboutBinding.inflate(layoutInflater)
    return _binding!!.root
  }

  companion object {

    private var id = 0
    private val ACTION_WEBSITE = id++
    private val ACTION_EMAIL = id++
    private val ACTION_TG_CHANNEL = id++
    private val ACTION_TG_GROUP = id++
    private val ACTION_CONTRIBUTE = id++
    private val ACTION_CONTRIBUTORS = id++
    // private val ACTION_QQ_GROUP = id++
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)

    binding.apply {
      setSupportActionBar(toolbar)
      supportActionBar!!.setDisplayHomeAsUpEnabled(true)
      supportActionBar!!.setTitle(R.string.about)
      toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }

      aboutHeader.apply {
        ideVersion.text = createVersionText()
        ideVersion.isClickable = true
        ideVersion.isFocusable = true
        ideVersion.setBackgroundResource(R.drawable.bg_ripple)
        ideVersion.setOnClickListener {
          ClipboardUtils.copyText(BuildInfoUtils.getBuildInfoHeader())
          flashSuccess(R.string.copied)
        }
      }

      socials.apply {
        sectionTitle.setText(R.string.title_socials)
        sectionItems.adapter = AboutSocialItemsAdapter(createSocialItems(), ::handleActionClick)
      }

      misc.apply {
        sectionTitle.setText(R.string.title_misc)
        sectionItems.adapter = AboutSocialItemsAdapter(createMiscItems(), ::handleActionClick)
      }
    }
  }

  override fun onApplySystemBarInsets(insets: Insets) {
    binding.toolbar.apply {
      val horizontalPadding = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm)
      setPadding(horizontalPadding + insets.left, paddingTop,
          horizontalPadding + insets.right, paddingBottom)
    }
    binding.scrollView.apply {
      setPadding(insets.left, paddingTop, insets.right, paddingBottom)
    }
  }

  private fun handleActionClick(action: SimpleIconTitleDescriptionItem) {
    when (action.id) {
      ACTION_WEBSITE -> app.openWebsite()
      ACTION_EMAIL -> app.emailUs()
      ACTION_TG_GROUP -> app.openTelegramGroup()
      ACTION_TG_CHANNEL -> app.openTelegramChannel()
      ACTION_CONTRIBUTE -> app.openUrl(BaseApplication.CONTRIBUTOR_GUIDE_URL)
      ACTION_CONTRIBUTORS -> startActivity(Intent(this, ContributorsActivity::class.java))
    /*ACTION_QQ_GROUP -> {
      ClipboardUtils.copyText(BaseApplication.QQ_GROUP_NUMBER)
      flashSuccess(R.string.copied)
    }*/
    }
  }

  private fun createSocialItems(): List<IconTitleDescriptionItem> {
    return mutableListOf<IconTitleDescriptionItem>().apply {
      add(
          createSimpleIconTextItem(
              this@AboutActivity,
              ACTION_WEBSITE,
              R.drawable.ic_website,
              R.string.about_option_website,
              BuildInfo.PROJECT_SITE,
          )
      )
      add(
          createSimpleIconTextItem(
              this@AboutActivity,
              ACTION_EMAIL,
              R.drawable.ic_email,
              R.string.about_option_email,
              BaseApplication.EMAIL,
          )
      )
      add(
          createSimpleIconTextItem(
              this@AboutActivity,
              ACTION_TG_GROUP,
              R.drawable.ic_telegram,
              R.string.discussions_on_telegram,
              BaseApplication.TELEGRAM_GROUP_URL,
          )
      )
      add(
          createSimpleIconTextItem(
              this@AboutActivity,
              ACTION_TG_CHANNEL,
              R.drawable.ic_telegram,
              R.string.official_tg_channel,
              BaseApplication.TELEGRAM_CHANNEL_URL,
          )
      )
      // add the qq item
      /*
      add(
        createSimpleIconTextItem(
          this@AboutActivity,
          ACTION_QQ_GROUP,
          R.drawable.ic_qq,
          R.string.discussions_on_qq,
          BaseApplication.QQ_GROUP_NUMBER
        )
      )*/
    }
  }

  private fun createMiscItems(): List<IconTitleDescriptionItem> {
    return mutableListOf<IconTitleDescriptionItem>().apply {
      add(
          SimpleIconTitleDescriptionItem.create(
              this@AboutActivity,
              ACTION_CONTRIBUTE,
              R.drawable.ic_code,
              R.string.title_contribute,
              R.string.summary_contribute,
          )
      )
      add(
          SimpleIconTitleDescriptionItem.create(
              this@AboutActivity,
              ACTION_CONTRIBUTORS,
              R.drawable.ic_heart_outline,
              R.string.title_contributors,
              R.string.summary_contributors,
          )
      )
    }
  }

  private fun createSimpleIconTextItem(
      context: Context,
      id: Int,
      @DrawableRes icon: Int,
      @StringRes title: Int,
      description: CharSequence,
  ): SimpleIconTitleDescriptionItem {
    return SimpleIconTitleDescriptionItem(
        id,
        ContextCompat.getDrawable(context, icon),
        ContextCompat.getString(context, title),
        description,
    )
  }

  /**
   * Create the version name string that should be displayed to the user.
   *
   * Format of the version name string is :
   *
   * `v[version-name]-[variant] ([build-type]/[[UN]OFFICIAL])`
   */
  @Suppress("KDocUnresolvedReference")
  private fun createVersionText(): CharSequence {
    val builder = SpannableStringBuilder()
    builder.append("v")
    builder.append(BuildInfo.VERSION_NAME_SIMPLE)
    builder.append("-")
    builder.append(IDEBuildConfigProvider.getInstance().cpuAbiName)
    // 热更新补丁：补丁是 DEX 注入，**不改** APK 的 versionCode/versionName——
    // BuildInfo.VERSION_NAME_SIMPLE 是基线包编译时写死的版本名，补丁应用后仍显示基线
    // （实测：应用 r25 补丁后关于页仍显示 r24，被误认为「更新没生效」）。
    // 有补丁时一并显示补丁版本，让用户能确认「实际跑的是哪版代码」。
    val patchVersion = appliedPatchVersionName()
    if (!patchVersion.isNullOrBlank()) {
      builder.append(" +补丁")
      builder.append(patchVersion)
    }
    builder.append(" ")

    val colorPositive = ContextCompat.getColor(this, R.color.color_success)
    val colorNegative = ContextCompat.getColor(this, R.color.color_error)

    appendBuildType(builder, colorPositive, colorNegative)

    return builder
  }

  /**
   * 已应用热更新补丁的版本名（如 `1.0.0+gh.r25`）；未应用补丁时返回 null。
   *
   * <p>读 SDK 的 `appliedPatchInfo.patchVersion`（持久化在 `patch_storage_prefs`），
   * 而不是 `getPatchedVersionCode()`——后者只在内存维护，重启后从 prefs 恢复拿不到值。
   * 与 {@code TomIDEUpdater.appliedPatchVersion} 同一数据源。
   */
  private fun appliedPatchVersionName(): String? {
    return try {
      val helper = com.orange.update.HotUpdateHelper.getInstance(this)
      if (helper.hasAppliedPatch()) helper.appliedPatchInfo?.patchVersion else null
    } catch (e: Throwable) {
      // SDK 未初始化或读取失败时按「无补丁」处理，不影响关于页其余内容。
      null
    }
  }

  private fun appendBuildType(
      builder: SpannableStringBuilder,
      @ColorInt colorPositive: Int,
      @ColorInt colorNegative: Int,
  ) {
    @Suppress("KotlinConstantConditions")
    var color =
        if (BuildConfig.BUILD_TYPE != "release") {
          colorNegative
        } else {
          colorPositive
        }

    builder.append("(")
    appendForegroundSpan(builder, BuildConfig.BUILD_TYPE, color)

    val isOfficialBuild = BuildInfoUtils.isOfficialBuild(this)

    color =
        if (isOfficialBuild) {
          colorPositive
        } else {
          colorNegative
        }

    builder.append("/")
    appendForegroundSpan(builder, BuildInfoUtils.getBuildType(this).lowercase(), color)

    builder.append(")")
  }

  private fun appendForegroundSpan(
      builder: SpannableStringBuilder,
      text: CharSequence,
      color: Int,
  ) {
    builder.append(
        text,
        ForegroundColorSpan(color),
        SpannableStringBuilder.SPAN_EXCLUSIVE_EXCLUSIVE,
    )
  }

  override fun onDestroy() {
    super.onDestroy()
    _binding = null
  }

  class AboutSocialItemsAdapter(
      items: List<IconTitleDescriptionItem>,
      private val onClickListener: (SimpleIconTitleDescriptionItem) -> Unit,
  ) : SimpleIconTitleDescriptionAdapter(items) {

    override fun onBindViewHolder(holder: ViewHolder, position: Int) {
      super.onBindViewHolder(holder, position)
      val binding = holder.binding
      val item = getItem(position) as SimpleIconTitleDescriptionItem
      val dp8 = SizeUtils.dp2px(8f)
      binding.icon.updatePaddingRelative(dp8, dp8, dp8, dp8)
      binding.icon.imageTintList = ColorStateList.valueOf(binding.root.context.resolveAttr(R.attr.colorPrimary))
      binding.root.minimumHeight = SizeUtils.dp2px(60f)
      binding.title.updateLayoutParams<androidx.constraintlayout.widget.ConstraintLayout.LayoutParams> {
        marginStart = SizeUtils.dp2px(12f)
      }
      binding.title.maxLines = Int.MAX_VALUE
      binding.title.setTextAppearance(R.style.acs_ui_text_settings_body)
      binding.description.maxLines = Int.MAX_VALUE
      binding.description.setTextAppearance(R.style.acs_ui_text_settings_caption)

      binding.root.isClickable = true
      binding.root.isFocusable = true
      binding.root.setBackgroundResource(R.drawable.bg_ripple)
      binding.root.setOnClickListener { onClickListener(item) }
    }
  }
}
