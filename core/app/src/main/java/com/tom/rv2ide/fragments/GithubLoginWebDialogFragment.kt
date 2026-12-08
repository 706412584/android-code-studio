/*
 * This file is part of AndroidCodeStudio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.fragments

import android.annotation.SuppressLint
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.view.WindowManager
import android.webkit.CookieManager
import android.webkit.WebChromeClient
import android.webkit.WebResourceError
import android.webkit.WebResourceRequest
import android.webkit.WebView
import android.webkit.WebViewClient
import android.widget.LinearLayout
import androidx.core.view.WindowInsetsCompat
import androidx.fragment.app.DialogFragment
import com.tom.rv2ide.R
import com.tom.rv2ide.cloudbuild.GitHubActionsClient
import com.tom.rv2ide.databinding.DialogGithubLoginWebBinding
import com.tom.rv2ide.utils.doOnApplyWindowInsets
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashSuccess

/**
 * GitHub Device Flow 登录的内置浏览器页：全屏 WebView 加载
 * `verificationUri?user_code=…`（GitHub 官方支持 query 预填验证码），
 * 用户在应用内完成登录与授权——不再复制链接跳系统浏览器。
 *
 * <p><b>职责边界（纯展示层）</b>：本类零协程、零网络。设备码申请与
 * token 轮询都宿主在 {@link CloudBuildDialogFragment}（外层）——这样
 * 本弹窗销毁重建（旋转）不影响轮询，token 到手后由外层通过
 * {@code parentFragmentManager.findFragmentByTag(TAG)} 找到并 dismiss。
 *
 * <p><b>保底路径</b>：顶栏常驻「用浏览器打开」——无浏览器 ROM 与
 * GitHub 拒 WebView 两种情形下的退路；Device Flow 允许任意浏览器授权，
 * 外层轮询照样能拿到 token。
 *
 * <p><b>传参</b>：DialogFragment 重建走无参构造，DeviceCodeResponse
 * 是 Java DTO 不能直接进 Bundle——拆成四个原始值放 arguments。
 */
class GithubLoginWebDialogFragment : DialogFragment() {

  companion object {
    const val TAG = "github_login_web"

    private const val ARG_DEVICE_CODE = "device_code"
    private const val ARG_USER_CODE = "user_code"
    private const val ARG_VERIFICATION_URI = "verification_uri"

    fun newInstance(
        device: GitHubActionsClient.DeviceCodeResponse
    ): GithubLoginWebDialogFragment =
        GithubLoginWebDialogFragment().apply {
          arguments =
              Bundle().apply {
                putString(ARG_DEVICE_CODE, device.deviceCode)
                putString(ARG_USER_CODE, device.userCode)
                putString(ARG_VERIFICATION_URI, device.verificationUri)
              }
        }
  }

  private var _binding: DialogGithubLoginWebBinding? = null
  private val binding get() = _binding!!

  /** 外层在 WebView 被 dismiss（用户取消）时取消轮询协程的钩子。 */
  var onDismissAction: (() -> Unit)? = null

  private lateinit var verificationUri: String
  private lateinit var userCode: String

  /**
   * 拦截系统返回键：先 WebView goBack，无历史才关弹窗。
   *
   * <p><b>为什么不用 activity 的 OnBackPressedDispatcher</b>：实测（黑鲨 Android 10）
   * DialogFragment 场景下系统 back 先被 Dialog 自身消费（dismiss 弹窗），activity 级
   * callback 根本收不到——「FileBrowserDialogFragment 同款」在它那里成立是因为它
   * 需要的只是「back = 关闭」。这里必须在 Dialog 层面挂 KeyEvent 拦截。
   */
  private val backKeyListener =
      android.content.DialogInterface.OnKeyListener { _, keyCode, event ->
        if (keyCode == android.view.KeyEvent.KEYCODE_BACK &&
            event.action == android.view.KeyEvent.ACTION_UP) {
          handleBack()
          true
        } else {
          false
        }
      }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    // 真全屏样板：FileBrowserDialogFragment 同款（ translucent 主题 + onStart
    // 里 MATCH_PARENT×MATCH_PARENT），内容根用 colorSurface 背景即不透明。
    setStyle(STYLE_NORMAL, android.R.style.Theme_Translucent_NoTitleBar)
    val args = requireArguments()
    userCode = args.getString(ARG_USER_CODE)!!
    verificationUri =
        args.getString(ARG_VERIFICATION_URI)
            ?: "https://github.com/login/device"
  }

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View {
    _binding = DialogGithubLoginWebBinding.inflate(inflater, container, false)
    return binding.root
  }

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    // 状态栏 inset：顶栏与状态栏重叠会压住返回键（Theme_Translucent 不自动避让）。
    binding.loginToolbar.doOnApplyWindowInsets { _, insets, _, margins ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.statusBars())
      binding.loginToolbar.updateTopInset(bars.top + margins.top)
    }
    // 导航栏 inset：内容不被手势条盖住。
    binding.root.doOnApplyWindowInsets { _, insets, _, _ ->
      val bars = insets.getInsets(WindowInsetsCompat.Type.navigationBars())
      binding.root.setPadding(0, 0, 0, bars.bottom)
    }

    configureWebView(binding.loginWebView)
    binding.loginBack.setOnClickListener { handleBack() }
    binding.openExternal.setOnClickListener { openInExternalBrowser() }
    binding.errorRetry.setOnClickListener { retryAfterError() }
    // 验证码常驻显示：GitHub 登录跳转会丢 URL 里的 user_code 预填参数，用户
    // 回到激活页必须手输 8 位码——没有这个条用户无从得知码是什么（实测踩中）。
    binding.codeValue.text = userCode
    binding.codeCopy.setOnClickListener {
      val clipboard =
          requireContext()
              .getSystemService(android.content.Context.CLIPBOARD_SERVICE)
              as android.content.ClipboardManager
      clipboard.setPrimaryClip(
          android.content.ClipData.newPlainText("GitHub device code", userCode))
      flashSuccess(getString(R.string.cloud_build_login_code_copied))
    }
    dialog?.setOnKeyListener(backKeyListener)
    loadLoginPage()
    // onViewCreated 时 dialog/window 已就绪（view 已挂上）。
    dialog?.let {
      com.tom.rv2ide.services.AssistantOverlayService.suppressWhileShown(
          it, this, "cloud-login-web")
    }
  }

  override fun onStart() {
    super.onStart()
    dialog?.window?.apply {
      setLayout(
          ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
      // GitHub 登录表单有用户名/密码输入：键盘弹出时压缩布局而非盖住输入框
      // （AtcWizardDialog 同款）。
      setSoftInputMode(WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    }
  }

  override fun onDestroyView() {
    // BrowserTool 的释放序列：先 blank（停掉进行中的请求与 JS）再 destroy。
    binding.loginWebView.apply {
      loadUrl("about:blank")
      destroy()
    }
    _binding = null
    super.onDestroyView()
  }

  override fun onDismiss(dialog: android.content.DialogInterface) {
    super.onDismiss(dialog)
    onDismissAction?.invoke()
    onDismissAction = null
  }

  private fun handleBack() {
    if (binding.loginWebView.canGoBack()) {
      binding.loginWebView.goBack()
    } else {
      dismiss()
    }
  }

  @SuppressLint("SetJavaScriptEnabled")
  private fun configureWebView(web: WebView) {
    val settings = web.settings
    settings.javaScriptEnabled = true
    settings.domStorageEnabled = true
    // 关 file/content 访问：WebView 的 file:// 能读应用私有目录（凭据文件）。
    settings.allowFileAccess = false
    settings.allowContentAccess = false
    // 不设 UA（默认移动 UA）：桌面 UA 更接近自动化工具特征，反而易触发
    // GitHub 风控。GitHub 全 https，不放开混合内容；SSL 错误走默认阻断。
    CookieManager.getInstance().setAcceptCookie(true)
    CookieManager.getInstance().setAcceptThirdPartyCookies(web, true)

    web.webViewClient =
        object : WebViewClient() {
          override fun shouldOverrideUrlLoading(
              view: WebView,
              request: WebResourceRequest,
          ): Boolean {
            // 非 http(s) 跳转（intent://、market://）拦截丢弃——顶栏
            // 「用浏览器打开」才是受控的外跳出口。
            val scheme = request.url?.scheme
            return scheme != null &&
                !scheme.equals("http", ignoreCase = true) &&
                !scheme.equals("https", ignoreCase = true)
          }

          override fun onPageStarted(view: WebView, url: String, favicon: android.graphics.Bitmap?) {
            super.onPageStarted(view, url, favicon)
            binding.loginProgress.visibility = View.VISIBLE
            binding.errorPane.visibility = View.GONE
            binding.loginWebView.visibility = View.VISIBLE
          }

          override fun onPageFinished(view: WebView, url: String) {
            super.onPageFinished(view, url)
            binding.loginProgress.visibility = View.GONE
          }

          override fun onReceivedError(
              view: WebView,
              request: WebResourceRequest,
              error: WebResourceError,
          ) {
            super.onReceivedError(view, request, error)
            // 只处理主文档失败：子资源（CDN 图标等）挂掉不该挡整个授权页。
            if (request.isForMainFrame) {
              showError(error.description?.toString() ?: "")
            }
          }
        }
    web.webChromeClient =
        object : WebChromeClient() {
          // 无多窗口处理能力：拒绝新开窗口，防 GitHub「Open in app」类链接挂死。
          override fun onCreateWindow(
              view: WebView,
              isDialog: Boolean,
              isUserGesture: Boolean,
              resultMsg: android.os.Message,
          ): Boolean = false
        }
  }

  /** GitHub 官方 device 页支持 `?user_code=` 预填，用户进来直接确认授权。 */
  private fun buildStartUrl(): String =
      Uri.parse(verificationUri)
          .buildUpon()
          .appendQueryParameter("user_code", userCode)
          .build()
          .toString()

  private fun loadLoginPage() {
    binding.loginWebView.loadUrl(buildStartUrl())
  }

  private fun openInExternalBrowser() {
    try {
      startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(verificationUri)))
    } catch (t: Throwable) {
      // 没有浏览器可用：WebView 仍可继续（网络允许时页面本身就是授权页）。
      flashError(t.message ?: getString(R.string.cloud_build_login_open_browser))
    }
  }

  private fun showError(message: String) {
    binding.loginWebView.visibility = View.GONE
    binding.errorPane.visibility = View.VISIBLE
    binding.errorText.text = getString(R.string.cloud_build_login_page_error, message)
  }

  private fun retryAfterError() {
    // 只重载页面、不重新申请设备码——user_code 在过期前可反复打开该 URL。
    loadLoginPage()
  }

  /** 顶栏 inset 应用（doOnApplyWindowInsets 的初始 margin 叠加状态栏高度）。 */
  private fun LinearLayout.updateTopInset(top: Int) {
    setPadding(paddingLeft, top, paddingRight, paddingBottom)
  }
}
