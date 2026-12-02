/*
 *  This file is part of AndroidCodeStudio.
 *
 *  AndroidCodeStudio is free software: you can redistribute it and/or modify
 *  it under the terms of the GNU General Public License as published by
 *  the Free Software Foundation, either version 3 of the License, or
 *  (at your option) any later version.
 *
 *  This program is distributed in the hope that it will be useful,
 *  but WITHOUT ANY WARRANTY; without even the implied warranty of
 *  MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 *  GNU General Public License for more details.
 *
 *  You should have received a copy of the GNU General Public License
 *  along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.preferences

import android.content.Context
import android.graphics.Typeface
import android.text.InputType
import android.view.Gravity
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import com.google.android.material.textfield.TextInputEditText
import com.google.android.material.textfield.TextInputLayout

/**
 * 弹窗里的表单字段：`TextInputLayout`（OutlinedBox + 浮动标签）+ `TextInputEditText`。
 *
 * <p><b>为什么统一到这个</b>：AI 设置里多处弹窗直接用裸 `android.widget.EditText` 加一行
 * 独立标签，观感与仓库其它表单不一致，且输入后标签不浮动、看不出哪个框已填、没有错误态。
 * 这里一次封装，各处复用——取 `?attr/textInputOutlinedStyle` 构造，与 Material 的
 * OutlinedBox 规范一致。
 *
 * <p>不用手搓 padding：Material 组件自带正确的内边距与最小高度，硬编码像素只会在
 * 不同密度/字号下错位。
 */

/** 单行输入字段，返回其 `TextInputLayout`（取文本用 `layout.editText`）。 */
internal fun dialogEditTextField(
    context: Context,
    labelText: CharSequence,
    initialText: String? = null,
    inputType: Int = InputType.TYPE_CLASS_TEXT,
    helperText: CharSequence? = null,
): TextInputLayout {
  // 用主题里的 OutlinedBox 样式构造（第三个参数传 attr），而不是造完再改
  // boxBackgroundMode：后者只换背景形状，轮廓描边、内边距等由 style 决定，
  // 与 XML 里用 `Widget.Material3.TextInputLayout.OutlinedBox` 的表单观感不一致。
  val layout =
      TextInputLayout(
          android.view.ContextThemeWrapper(context, com.tom.rv2ide.R.style.acs_ui_input_theme),
          null,
          com.google.android.material.R.attr.textInputOutlinedStyle,
      )
          .apply {
            hint = labelText
            if (helperText != null) this.helperText = helperText
          }
  val field =
      TextInputEditText(layout.context).apply {
        this.inputType = inputType
        setText(initialText ?: "")
        isSingleLine = true
      }
  layout.addView(field)
  return layout
}

/**
 * 多行输入字段（提示词、规则、Agent prompt 等）。
 *
 * @param monospace 是否等宽字体（提示词/代码类文本用等宽更易读）
 * @param minLines 最小行数
 */
internal fun dialogMultilineField(
    context: Context,
    labelText: CharSequence,
    initialText: String? = null,
    monospace: Boolean = false,
    minLines: Int = 6,
    helperText: CharSequence? = null,
): TextInputLayout {
  // 用主题里的 OutlinedBox 样式构造（第三个参数传 attr），而不是造完再改
  // boxBackgroundMode：后者只换背景形状，轮廓描边、内边距等由 style 决定，
  // 与 XML 里用 `Widget.Material3.TextInputLayout.OutlinedBox` 的表单观感不一致。
  val layout =
      TextInputLayout(
          android.view.ContextThemeWrapper(context, com.tom.rv2ide.R.style.acs_ui_input_theme),
          null,
          com.google.android.material.R.attr.textInputOutlinedStyle,
      )
          .apply {
            hint = labelText
            if (helperText != null) this.helperText = helperText
          }
  val field =
      TextInputEditText(layout.context).apply {
        inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_FLAG_MULTI_LINE
        gravity = Gravity.TOP or Gravity.START
        this.minLines = minLines
        if (monospace) typeface = Typeface.MONOSPACE
        setHorizontallyScrolling(false)
        setText(initialText ?: "")
      }
  layout.addView(field)
  return layout
}

/**
 * 把若干字段纵向排进一个**可滚动**容器（弹窗内容用），并按 Material 弹窗的内容留白。
 *
 * <p>可滚动是必须的：多行字段会把弹窗撑高，长内容会把底部按钮挤出窗口
 * （配合仓库既有的 `clampDialogScrollHeight` 限高）。左右 24dp 是 Material 弹窗的
 * 内容边距——用一层 `FrameLayout` 给 padding，而不是给 ScrollView 自身设 padding
 * （后者在内容超高时会被裁掉两侧）。
 */
internal fun dialogFieldColumn(
    context: Context,
    vararg children: android.view.View,
): com.tom.rv2ide.ui.BoundedScrollView {
  val column =
      LinearLayout(context).apply {
        orientation = LinearLayout.VERTICAL
      }
  val gap = dpToPx(context, 8)
  children.forEach { child ->
    column.addView(
        child,
        LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT,
                ViewGroup.LayoutParams.WRAP_CONTENT,
            )
            .apply { if (column.childCount > 0) topMargin = gap },
    )
  }

  val padded =
      FrameLayout(context).apply {
        setPadding(dpToPx(context, 24), dpToPx(context, 8), dpToPx(context, 24), 0)
        addView(column, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
      }

  return com.tom.rv2ide.ui.BoundedScrollView(context).apply {
    addView(padded, ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT)
  }
}

internal fun dpToPx(context: Context, value: Int): Int =
    (value * context.resources.displayMetrics.density).toInt()

/**
 * 根据键盘上方的可用窗口高度限制内容，优先保留输入区及原生按钮栏。
 *
 * @param fraction 初始高度上限占屏幕高度的比例；列表类内容可传大一些（如 0.62），
 *   纯表单保持默认的 45% 即可。
 * @param bottomReserve 自定义固定底栏的高度回调。弹窗自带固定操作栏（不是原生
 *   buttonPanel）时必须在可用高度里扣掉它，否则键盘弹出后底部按钮会被挤出窗口。
 */
internal fun clampDialogScrollHeight(
    dialog: android.app.Dialog,
    scroll: com.tom.rv2ide.ui.BoundedScrollView,
    context: Context,
    fraction: Float = 0.45f,
    bottomReserve: (() -> Int)? = null,
) {
  val window = dialog.window ?: return
  window.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
  val decor = window.decorView
  val visible = android.graphics.Rect()
  val screenLimit = (context.resources.displayMetrics.heightPixels * fraction).toInt()
  var topPanel: android.view.View? = null
  var buttonPanel: android.view.View? = null
  val margin = dpToPx(context, 16)
  var titleHeight = 0
  var wasCompact = false
  scroll.setMaxHeightPx(screenLimit)
  val listener = android.view.ViewTreeObserver.OnGlobalLayoutListener {
    if (scroll.width > 0 && decor.height > 0) {
      decor.getWindowVisibleDisplayFrame(visible)
      val available = visible.height()
      if (available > 0) {
        if (topPanel == null) {
          topPanel = dialog.findViewById(androidx.appcompat.R.id.topPanel)
        }
        if (buttonPanel == null) {
          buttonPanel = dialog.findViewById(androidx.appcompat.R.id.buttonPanel)
        }
        if (topPanel != null && topPanel.height > 0) titleHeight = topPanel.height
        val buttonHeight = buttonPanel?.height ?: 0
        val reserved = bottomReserve?.invoke() ?: 0
        val contentHeight = scroll.getChildAt(0)?.height ?: screenLimit
        val desiredHeight = minOf(screenLimit, contentHeight)
        // decor 包含全屏遮罩，不能用它估算对话框 chrome。极小横屏下收起标题，
        // 给输入与原生按钮留出空间；不收起标题会导致三者无法同时可见。
        val hideTitle = titleHeight > 0 &&
            titleHeight + buttonHeight + desiredHeight + margin > available
        topPanel?.visibility = if (hideTitle) android.view.View.GONE else android.view.View.VISIBLE
        if (hideTitle && !wasCompact) {
          // 已经有输入框拿着焦点时不能滚到底：fullScroll 会把焦点交给下面的输入框，用户点中的那个框
          // 反而失焦，敲的字落到别的框里。这时交给系统——键盘弹出后它自己会把拿焦点的框滚进视野。
          scroll.post {
            if (scroll.findFocus() == null) scroll.fullScroll(android.view.View.FOCUS_DOWN)
          }
        }
        wasCompact = hideTitle
        val chrome = (if (hideTitle) 0 else titleHeight) + buttonHeight + reserved
        scroll.setMaxHeightPx(
            minOf(screenLimit, available - chrome - margin).coerceAtLeast(1))
      }
    }
  }
  scroll.addOnAttachStateChangeListener(object : android.view.View.OnAttachStateChangeListener {
    override fun onViewAttachedToWindow(view: android.view.View) {
      decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
      scroll.post { listener.onGlobalLayout() }
    }
    override fun onViewDetachedFromWindow(view: android.view.View) {
      if (decor.viewTreeObserver.isAlive) decor.viewTreeObserver.removeOnGlobalLayoutListener(listener)
    }
  })
  if (scroll.isAttachedToWindow) {
    decor.viewTreeObserver.addOnGlobalLayoutListener(listener)
    scroll.post { listener.onGlobalLayout() }
  }
}
