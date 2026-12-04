/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 */

package com.tom.rv2ide.activities

import android.graphics.Typeface
import android.graphics.drawable.GradientDrawable
import android.view.Gravity
import android.view.View
import android.view.ViewGroup.LayoutParams.MATCH_PARENT
import android.view.ViewGroup.LayoutParams.WRAP_CONTENT
import android.widget.LinearLayout
import androidx.annotation.AttrRes
import androidx.annotation.StringRes
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.core.widget.TextViewCompat
import androidx.lifecycle.LifecycleOwner
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.divider.MaterialDivider
import com.google.android.material.textview.MaterialTextView
import com.tom.rv2ide.R
import com.tom.rv2ide.databinding.LayoutBuildEnvironmentLogBinding
import com.tom.rv2ide.databinding.LayoutBuildEnvironmentVersionBinding
import kotlinx.coroutines.launch

internal fun LinearLayout.addEnvironmentSection(@StringRes title: Int, count: Int? = null) {
  val heading = LinearLayout(context).apply {
    orientation = LinearLayout.HORIZONTAL
    gravity = Gravity.CENTER_VERTICAL
    setPadding(0, resources.getDimensionPixelSize(R.dimen.acs_ui_space_lg), 0,
        resources.getDimensionPixelSize(R.dimen.acs_ui_space_xs))
  }
  heading.addView(MaterialTextView(context).apply {
    TextViewCompat.setTextAppearance(this, R.style.acs_ui_text_caption)
    setTextColor(MaterialColors.getColor(this, R.attr.colorPrimary))
    setTypeface(typeface, Typeface.BOLD)
    setText(title)
    ViewCompat.setAccessibilityHeading(this, true)
  }, LinearLayout.LayoutParams(0, WRAP_CONTENT, 1f))
  if (count != null) {
    heading.addView(MaterialTextView(context).apply {
      TextViewCompat.setTextAppearance(this, R.style.acs_ui_text_caption)
      text = resources.getQuantityString(R.plurals.build_env_version_count, count, count)
    })
  }
  addView(heading, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
}

internal fun LinearLayout.addEnvironmentDivider() {
  addView(MaterialDivider(context).apply {
    dividerColor = MaterialColors.getColor(this, R.attr.colorOutlineVariant)
    importantForAccessibility = View.IMPORTANT_FOR_ACCESSIBILITY_NO
  }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
}

internal fun LinearLayout.addEnvironmentHint(@StringRes message: Int) {
  addView(MaterialTextView(context).apply {
    TextViewCompat.setTextAppearance(this, R.style.acs_ui_text_caption)
    setText(message)
    val padding = resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm)
    setPadding(0, padding, 0, padding)
  }, LinearLayout.LayoutParams(MATCH_PARENT, WRAP_CONTENT))
}

internal fun View.environmentBackground(@AttrRes colorAttr: Int, radiusDp: Float = 8f) {
  background = GradientDrawable().apply {
    setColor(MaterialColors.getColor(this@environmentBackground, colorAttr))
    cornerRadius = radiusDp * resources.displayMetrics.density
  }
}

internal fun LayoutBuildEnvironmentVersionBinding.environmentBadge(text: String, current: Boolean = false) {
  versionBadge.text = text
  versionBadge.isVisible = true
  if (current) {
    val success = MaterialColors.getColor(root, R.attr.colorSuccess)
    versionBadge.setTextColor(success)
    versionBadge.background = GradientDrawable().apply {
      setColor(MaterialColors.layer(MaterialColors.getColor(root, R.attr.colorSurface), success, .12f))
      cornerRadius = 4f * root.resources.displayMetrics.density
    }
  } else {
    versionBadge.setTextColor(MaterialColors.getColor(root, R.attr.colorOnPrimaryContainer))
    versionBadge.environmentBackground(R.attr.colorPrimaryContainer, 4f)
  }
}

/** 两页共用日志结构，回调只提交到对应视图的生命周期，不保留已销毁页面。 */
internal class BuildEnvironmentLog(
    private val views: LayoutBuildEnvironmentLogBinding,
    private val owner: LifecycleOwner,
) {
  init {
    views.outputHeader.setOnClickListener { setExpanded(!views.outputScroll.isVisible) }
    setExpanded(false)
  }

  fun begin(title: String) {
    views.outputTitle.text = title
    views.outputTitle.setTextColor(MaterialColors.getColor(views.root, R.attr.colorOnSurfaceVariant))
    views.outputText.text = ""
    setExpanded(true)
  }

  fun end(title: String, success: Boolean) {
    views.outputTitle.text = title
    views.outputTitle.setTextColor(MaterialColors.getColor(views.root,
        if (success) R.attr.colorSuccess else R.attr.colorError))
    setExpanded(!success)
  }

  fun append(line: String) {
    owner.lifecycleScope.launch {
      views.outputText.append("$line\n")
      views.outputScroll.post { views.outputScroll.fullScroll(View.FOCUS_DOWN) }
    }
  }

  private fun setExpanded(expanded: Boolean) {
    views.outputScroll.isVisible = expanded
    views.outputToggleIcon.setImageResource(
        if (expanded) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
    ViewCompat.setStateDescription(views.outputHeader, views.root.context.getString(
        if (expanded) R.string.build_env_expanded else R.string.build_env_collapsed))
  }
}
