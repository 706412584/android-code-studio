package com.tom.rv2ide.templates

import android.app.Dialog
import android.content.Context
import android.content.res.AssetManager
import android.content.Intent
import android.net.Uri
import android.os.Bundle
import android.os.Environment as AndroidEnvironment
import android.util.Log
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import androidx.core.provider.DocumentsContractCompat
import androidx.databinding.DataBindingUtil
import androidx.fragment.app.FragmentActivity
import com.google.android.material.color.MaterialColors
import androidx.recyclerview.widget.GridLayoutManager
import androidx.recyclerview.widget.RecyclerView
import com.google.android.material.bottomsheet.BottomSheetDialog
import com.google.android.material.bottomsheet.BottomSheetDialogFragment
import com.google.android.material.card.MaterialCardView
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.transition.MaterialSharedAxis
import com.tom.androidcodestudio.project.manager.PackageHelper
import com.tom.androidcodestudio.project.manager.builder.LanguageType
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.FolderPickerActivity
import com.tom.rv2ide.activities.IDEConfigurations
import com.tom.rv2ide.databinding.DialogAtcWizardBinding
import com.tom.rv2ide.handlers.system.installer.SdkManagerInstaller
import com.tom.rv2ide.preferences.internal.BuildPreferences
import com.tom.rv2ide.services.builder.SlimBuildFiles
import com.tom.rv2ide.templates.android.Template
import com.tom.rv2ide.templates.android.TemplateOptions
import com.tom.rv2ide.templates.android.TemplateRegistry
import com.tom.rv2ide.templates.android.etc.NativeCpp.Check
import com.tom.rv2ide.templates.preferences.Options
import com.tom.rv2ide.templates.preferences.WizardPreferences
import com.tom.rv2ide.utils.Environment
import java.io.File
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

class AtcWizardDialog : BottomSheetDialogFragment() {

  private companion object {
    const val TAG = "AtcWizardDialog"
  }

  private var listener: AtcInterface.TemplateCreationListener? = null
  private var selectedTemplate: Template? = null
  private var _binding: DialogAtcWizardBinding? = null
  private val binding
    get() = _binding!!

  fun init(listener: AtcInterface.TemplateCreationListener?) {
    this.listener = listener
  }

  /**
   * 报告一次创建结果。
   *
   * <p><b>为什么需要兜底</b>：调用方可以完全不传 listener——实测
   * `MainActivity.kt:168` 就是 `AtcInterface().create(this)`（无 listener）。
   * 那样失败回调无处可去，用户看到的是「点创建 → 回到首页 → 什么都没发生」，
   * 完全不知道出了什么事（跨平台模板的「静默失败」报告就是这么来的）。
   *
   * <p>所以 listener 为 null 时兜底弹窗，不依赖调用方配合。
   * 成功时不提示——成功路径是「自动打开新项目」，本身已是反馈。
   */
  private fun notifyResult(success: Boolean, message: String, projectDir: File? = null) {
    val l = listener
    if (l != null) {
      if (projectDir != null) l.onTemplateCreated(success, message, projectDir)
      else l.onTemplateCreated(success, message)
      return
    }
    if (!success) {
      TemplateCreateFailure.show(context, message)
    }
  }

  override fun onCreateDialog(savedInstanceState: Bundle?): Dialog {
    val dialog = BottomSheetDialog(requireContext(), theme)
    val ctx = requireContext()

    _binding =
        DataBindingUtil.inflate(LayoutInflater.from(ctx), R.layout.dialog_atc_wizard, null, false)

    setupSwitches()
    setupInputs(ctx)
    setupTemplatesGrid(ctx)
    setupButtons(ctx)

    com.tom.rv2ide.services.AssistantOverlayService.suppressWhileShown(
        dialog, this, "atc-wizard")
    dialog.setContentView(binding.root)
    dialog.behavior.maxHeight = (resources.displayMetrics.heightPixels * 0.85f).toInt()
    dialog.behavior.skipCollapsed = true
    dialog.setOnShowListener {
      dialog.findViewById<View>(com.google.android.material.R.id.design_bottom_sheet)?.let { sheet ->
        sheet.layoutParams = sheet.layoutParams.apply {
          height = android.view.ViewGroup.LayoutParams.MATCH_PARENT
        }
      }
      dialog.behavior.state = com.google.android.material.bottomsheet.BottomSheetBehavior.STATE_EXPANDED
    }
    dialog.window?.setSoftInputMode(android.view.WindowManager.LayoutParams.SOFT_INPUT_ADJUST_RESIZE)
    return dialog
  }

  private fun setupSwitches() {
    with(binding) {
      useCMakeSwitch.visibility = View.GONE
      useCMakeSwitch.isChecked = Options.OPT_BUILD_SYSTEM_USE_CMAKE
      useKtsSwitch.isChecked = Options.OPT_USE_GRADLE_KTS

      useCMakeSwitch.setOnCheckedChangeListener { _, isChecked ->
        Options.OPT_BUILD_SYSTEM_USE_CMAKE = isChecked
        if (isChecked) validateAndSelectCMake()
      }

      useKtsSwitch.setOnCheckedChangeListener { _, isChecked ->
        Options.OPT_USE_GRADLE_KTS = isChecked
      }

      ndkVersionButton.visibility = View.GONE
      ndkVersionButton.setOnClickListener { showNdkVersionPicker(requireContext()) }
    }
  }

  private fun setupInputs(ctx: Context) {
    val lastSaveLocation = WizardPreferences.getLastSaveLocation(ctx)
    val suffix = kotlin.random.Random.nextInt(100_000, 1_000_000).toString()
    binding.projectNameInput.setText("MyProject$suffix")
    binding.appDisplayNameInput.setText("MyProject$suffix")
    binding.packageNameInput.setText("com.example.myapp$suffix")
    binding.saveLocationInput.setText(lastSaveLocation ?: Environment.PROJECTS_DIR.absolutePath)

    listOf(
        binding.projectNameInput,
        binding.appDisplayNameInput,
        binding.packageNameInput,
        binding.saveLocationInput,
    ).forEach { input -> input.addTextChangedListener(SimpleTextWatcher { validateInputs() }) }
    validateInputs()

    binding.saveLocationLayout.setEndIconOnClickListener {
      (activity as? FragmentActivity)?.let { act ->
        FolderPickerActivity.onFolderPicked = { uriStr ->
          val path = SafResolver.resolveToPath(ctx, uriStr)
          binding.saveLocationInput.setText(path)
          WizardPreferences.setLastSaveLocation(ctx, path)
        }
        act.startActivity(Intent(act, FolderPickerActivity::class.java))
      }
    }

    setupDropdowns(ctx)
  }

  private fun setupDropdowns(ctx: Context) {
    val languageItems = arrayOf(ctx.getString(R.string.kotlin), ctx.getString(R.string.java))
    binding.languageInput.apply {
      setSimpleItems(languageItems)
      setText(languageItems[0], false)
      setOnClickListener { showDropDown() }
    }

    val sdkValues = Sdk.values()
    val minSdkDisplay = sdkValues.map { it.displayName() }.toTypedArray()
    val defIdx = sdkValues.indexOfFirst { it.api == 21 }.coerceAtLeast(0)
    Options.OPT_MIN_SDK = sdkValues.getOrNull(defIdx)?.api ?: 21
    binding.minSdkInput.apply {
      setSimpleItems(minSdkDisplay)
      setText(minSdkDisplay[defIdx], false)
      setOnClickListener { showDropDown() }
      setOnItemClickListener { _, _, position, _ ->
        Options.OPT_MIN_SDK = sdkValues.getOrNull(position)?.api ?: 21
      }
    }

    setupCompileSdkDropdown(ctx)

    val nativeLangValues = arrayOf("C++", "C")
    binding.nativeLanguageInput.apply {
      setSimpleItems(nativeLangValues)
      setText(nativeLangValues[0], false)
      setOnClickListener { showDropDown() }
      setOnItemClickListener { _, _, position, _ ->
        Options.OPT_NATIVE_LANGUAGE = if (position == 1) "c" else "cpp"
      }
    }
  }

  /**
   * compileSdk 下拉：**只列设备已安装的 platforms**。
   *
   * <p><b>为什么只列已装的</b>：compileSdk 对应 `$ANDROID_HOME/platforms/android-NN/`
   * 里的 android.jar，选一个没装的会让构建直接报「找不到 platform」。
   * 想装新平台请用 设置 → 构建与运行 → SDK 管理器。
   *
   * <p><b>为什么是项目级而非全局</b>：compileSdk 决定「能用哪些 API」，
   * 写进项目的 build.gradle，不同项目可以不同——这与 build-tools（设备级工具链）
   * 是两类东西。后者放在 SDK 管理器里设默认（见 `SdkManagerActivity`）。
   *
   * <p>默认取 `PROJECTS_COMPILE_SDK_VERSION`（36）——模板长期行为；设备上恰好没装
   * 该平台时退到已装列表中的最高版本，而不是硬写一个用不了的。
   *
   * <p>设备上一个 platforms 都没有时隐藏下拉：列空列表会让用户以为「没得选」
   * 而不是「还没装」。
   */
  private fun setupCompileSdkDropdown(ctx: Context) {
    // 平台目录名形如 `android-36` 或 **`android-37.2`**（带 minor）。
    // 早先这里用 `toIntOrNull()` 解析，带 minor 的会被**静默丢掉**——
    // 用户明明装了 37 却看不到它。改为分别解析主/次版本。
    val installed =
        SdkManagerInstaller.installedPlatforms()
            .mapNotNull { parsePlatformDir(it) }
            .distinctBy { it.major to it.minor }
            .sortedWith(compareByDescending<PlatformSdk> { it.major }.thenByDescending { it.minor })
    if (installed.isEmpty()) {
      binding.compileSdkInputLayout.visibility = View.GONE
      Options.OPT_COMPILE_SDK = PROJECTS_COMPILE_SDK_VERSION
      Options.OPT_COMPILE_SDK_MINOR = null
      return
    }
    // 默认：模板值（36）在列表里就用它，否则用最高可用版本。
    val default =
        installed.firstOrNull { it.major == PROJECTS_COMPILE_SDK_VERSION && it.minor == null }
            ?: installed.first()
    setCompileSdk(default)
    val labels = installed.map { it.label() }.toTypedArray()
    binding.compileSdkInput.apply {
      setSimpleItems(labels)
      setText(labels[installed.indexOf(default)], false)
      setOnClickListener { showDropDown() }
      setOnItemClickListener { _, _, position, _ -> setCompileSdk(installed[position]) }
    }
  }

  /** 把选择写入全局 Options（主版本 + minor 一起，二者必须成对）。 */
  private fun setCompileSdk(sdk: PlatformSdk) {
    Options.OPT_COMPILE_SDK = sdk.major
    Options.OPT_COMPILE_SDK_MINOR = sdk.minor
  }

  private fun setupTemplatesGrid(ctx: Context) {
    val templates = TemplateRegistry.getAllTemplates()
    val configuration = ctx.resources.configuration
    val columns = ((configuration.screenWidthDp / configuration.fontScale - 32) / 168).toInt()
    binding.templatesGrid.layoutManager = GridLayoutManager(ctx, columns.coerceIn(1, 3))
    binding.templatesGrid.adapter =
        TemplateAdapter(ctx, templates) { template ->
          selectedTemplate = template
          template.configureOptions()

          if (template.javaClass.simpleName == "NativeCpp") {
            validateNativeTemplate(ctx)
          } else {
            proceedToOptionsPage(ctx)
          }
        }
  }

  private fun setupButtons(ctx: Context) {
    binding.backButton.setOnClickListener {
      binding.root.post {
        SheetTransitions.slide(
            binding.wizardContainer,
            binding.pageOptions,
            binding.pageTemplates,
            MaterialSharedAxis.X,
            false,
        )
        binding.backButton.visibility = View.GONE
        binding.createButton.visibility = View.GONE
        binding.wizardActions.visibility = View.GONE
      }
    }

    binding.createButton.setOnClickListener { createProject(ctx) }
  }

  /**
   * 校验 CMake 可用性并让用户选版本。
   *
   * <p>在后台线程做校验：`validateCMakeVersion` 会**真的执行** `cmake --version`
   * 并最多等 10 秒，而本方法由 `setOnCheckedChangeListener` 在 UI 线程触发。
   * 设备上每个版本都要 fork 一次进程，多个版本串行下来主线程会明显卡住。
   */
  private fun validateAndSelectCMake() {
    val cmakeVersions = Check.getAllCMakeVersions()
    if (cmakeVersions.isEmpty()) {
      showAlert(
          "CMake Not Found",
          "No CMake installation found. Please install CMake from IDE Settings.",
      ) {
        startActivity(Intent(requireContext(), IDEConfigurations::class.java))
      }
      binding.useCMakeSwitch.isChecked = false
      return
    }

    val ctx = requireContext()
    CoroutineScope(Dispatchers.IO).launch {
      // 每个版本只校验一次，结果缓存下来。
      //
      // 不缓存的话，下面的版本列表（N 次）与 defaultIndex 的 indexOfFirst（再来 N 次）
      // 会把同一批二进制重复 fork 一遍；用户点某项时还会再校验一次。
      // 每项 10 秒超时，最坏情况是 UI 冻结几十秒。
      val runnable =
          cmakeVersions.associateWith { Check.validateCMakeVersion(it) != null }
      withContext(Dispatchers.Main) {
        showCMakeVersionPicker(ctx, cmakeVersions, runnable)
      }
    }
  }

  private fun validateNativeTemplate(ctx: Context) {
    val progressDialog =
        showProgress("Checking NDK...", "Please wait while we validate your NDK installation.")

    CoroutineScope(Dispatchers.IO).launch {
      // 实机排查「装了却提示未安装」：把 SDK/NDK 路径与每个目录的完整性打进日志。
      com.tom.rv2ide.utils.NdkUtils.logState()
      val installed = Check.getAllNdkVersions()
      val hasNdk = installed.isNotEmpty()
      val highestNdk = installed.firstOrNull()
      val isValid = highestNdk?.let { Check.validateNdkVersion(it) } ?: false

      // CMake 也一并校验。
      //
      // **必须在这里拦住**：模板生成的 build.gradle 写的是
      // `version = Options.OPT_CMAKE_VERSION ?: getHighestRunnableCMakeVersion()`，
      // 两者都为 null 时 writer 干脆不写 `version` 这一行，AGP 于是自动挑
      // 「已注册的最高版本」——而那个版本很可能是跑不起来的 x86-64（见
      // NativeChecks.getHighestRunnableCMakeVersion 的说明）。结果是用户拿到一个
      // 必然构建失败的项目，且错误信息（not executable: 64-bit ELF file）
      // 看起来像 NDK/SDK 版本冲突，排查方向被完全带偏。
      //
      // 只有在确实要用 CMake 时才校验；ndk-build 路径不涉及 CMake。
      val cmakeOk =
          !Options.OPT_BUILD_SYSTEM_USE_CMAKE ||
              Options.OPT_CMAKE_VERSION != null ||
              Check.getHighestRunnableCMakeVersion() != null

      android.util.Log.i(
          "ACSNdk",
          "native template: ndk=$highestNdk valid=$isValid useCmake=" +
              "${Options.OPT_BUILD_SYSTEM_USE_CMAKE} selectedCmake=" +
              "${Options.OPT_CMAKE_VERSION} cmakeOk=$cmakeOk")

      withContext(Dispatchers.Main) {
        progressDialog.dismiss()

        when {
          !hasNdk -> showNdkError(ctx, getString(R.string.error_ndk_not_found_or_incompatible))
          !isValid -> showNdkError(ctx, getString(R.string.error_ndk_incomplete, highestNdk))
          !cmakeOk -> showCmakeError(ctx)
          else -> {
            Options.OPT_SELECTED_NDK_VERSION = highestNdk
            proceedToOptionsPage(ctx)
          }
        }
      }
    }
  }

  /**
   * 没有可运行的 CMake 时的提示。
   *
   * <p>把「装了但架构不对」的版本号列出来。实测 Android SDK 官方仓库的 CMake
   * **只有 x86-64**，arm64 设备上装了也跑不了；只说「未找到 CMake」会让用户
   * 以为自己没装，于是反复重装同一个跑不起来的版本。
   */
  private fun showCmakeError(ctx: Context) {
    val broken = Check.getBrokenCMakeVersions()
    val detail =
        if (broken.isEmpty()) {
          "No CMake installation found."
        } else {
          "已安装的 CMake（${broken.joinToString(", ")}）无法在本设备运行——" +
              "架构不匹配。Android SDK 官方仓库的 CMake 只有 x86-64 构建，" +
              "arm64 设备需要安装本应用提供的 arm64 版本。"
        }
    showAlert(getString(R.string.native_cmake_error_title), detail) {
      startActivity(Intent(ctx, IDEConfigurations::class.java))
    }
  }

  private fun showNdkError(ctx: Context, message: String) {
    showAlert(getString(R.string.native_error_title), message) {
      startActivity(Intent(ctx, IDEConfigurations::class.java))
    }
  }

  private fun proceedToOptionsPage(ctx: Context) {
    binding.root.post {
      // 返回重选模板时保留输入，只重算目录状态。
      validateInputs()

      // Quick Develop 只生成 Java 源码，把语言下拉锁到 Java。
      // 不锁的话，下拉默认是 Kotlin，用户不动它就会显示「Kotlin」，
      // 而 createProject 里又强制 Java——UI 显示值与实际生成值不一致。
      val isQuickDevelop = selectedTemplate?.javaClass?.simpleName == "QuickDevelop"
      // React Native / Flutter 的 Android 壳全部是 Kotlin（RN 生态与 Flutter
      // 的 MainActivity 均如此），同理锁到 Kotlin 保证 UI 与实际一致。
      val isKotlinOnly =
          selectedTemplate?.javaClass?.simpleName in setOf("ReactNative", "Flutter")
      binding.languageInput.isEnabled = !(isQuickDevelop || isKotlinOnly)
      if (isQuickDevelop) {
        binding.languageInput.setText(ctx.getString(R.string.java), false)
      } else if (isKotlinOnly) {
        binding.languageInput.setText(ctx.getString(R.string.kotlin), false)
      }

      val isNative = Options.OPT_IS_NATIVE_CPP
      binding.useCMakeSwitch.visibility = if (isNative) View.VISIBLE else View.GONE
      binding.nativeLanguageInputLayout.visibility = if (isNative) View.VISIBLE else View.GONE
      binding.ndkVersionButton.visibility = if (isNative) View.VISIBLE else View.GONE
      binding.ndkVersionButton.text = "NDK: ${Options.OPT_SELECTED_NDK_VERSION ?: "Auto"}"

      SheetTransitions.slide(
          binding.wizardContainer,
          binding.pageTemplates,
          binding.pageOptions,
          MaterialSharedAxis.X,
          true,
      )
      binding.backButton.visibility = View.VISIBLE
      binding.createButton.visibility = View.VISIBLE
      binding.wizardActions.visibility = View.VISIBLE
      binding.wizardScroll.scrollTo(0, 0)
    }
  }

  private fun createProject(ctx: Context) {
    if (!validateInputs()) return
    val proj = binding.projectNameInput.text.toString()
    val displayName = binding.appDisplayNameInput.text.toString()
    val pkg = binding.packageNameInput.text.toString()

    var lang =
        if (binding.languageInput.text?.toString()?.lowercase()?.startsWith("java") == true)
            LanguageType.JAVA
        else LanguageType.KOTLIN

    val sdkApi = Options.OPT_MIN_SDK ?: 21
    val savePath = binding.saveLocationInput.text.toString()
    val projectDir = File(savePath, proj)

    if (
        Options.OPT_IS_NATIVE_GAME_ACTIVITY == true &&
            WizardPreferences.getLastSaveLocation(ctx) != Environment.AT_ACSHOME_PROJECTS.toString()
    ) {
      requireAcsHomeProjectsDir()
      return
    }

    if (selectedTemplate == null) return
    val created = try {
      projectDir.mkdirs()
    } catch (_: SecurityException) {
      false
    }
    if (!created) {
      validateInputs()
      if (!projectDir.exists()) {
        binding.projectNameLayout.error = getString(R.string.atc_directory_create_failed)
      }
      return
    }

    WizardPreferences.setLastSaveLocation(ctx, savePath)
    WizardPreferences.addRecentProject(ctx, projectDir.absolutePath)

    selectedTemplate?.let { t ->
      if (t.javaClass.simpleName.contains("Compose", ignoreCase = true)) {
        lang = LanguageType.KOTLIN
      } else if (t.javaClass.simpleName in setOf("ReactNative", "Flutter")) {
        // React Native / Flutter 的 Android 壳源码（MainActivity 等）都是
        // Kotlin，无论下拉显示什么都按 Kotlin 建。
        lang = LanguageType.KOTLIN
      } else if (t.javaClass.simpleName == "QuickDevelop") {
        // Quick Develop 的组件封装只生成 Java 源码，无论下拉显示什么都按 Java 建。
        lang = LanguageType.JAVA
      }

      // 传**包装 listener**而不是原始 listener：模板内部用的是 `listener?.xxx`，
      // 原始 listener 为 null 时回调直接消失（失败静默）。包装后始终非 null，
      // 结果一律经 notifyResult 走「转发 or 自弹 Flashbar」的判定。
      val bridge =
          object : AtcInterface.TemplateCreationListener {
            override fun onTemplateSelected(templateName: String) {
              listener?.onTemplateSelected(templateName)
            }

            override fun onCreationCancelled() {
              listener?.onCreationCancelled()
            }

            override fun onTemplateCreated(success: Boolean, message: String) {
              notifyResult(success, message)
            }

            override fun onTemplateCreated(
                success: Boolean,
                message: String,
                projectDir: File?,
            ) {
              // 先完成 wrapper 换源再打开项目，避免初始化抢在改写前使用原地址。
              if (success && projectDir != null) {
                // 精简打包配置与 wrapper 换源都做完才打开项目。
                // 对话框在开始创建时就 dismiss 了，回调到达时 fragment 已经脱离、
                // context 为 null，所以 AssetManager 要在点击时先取好。
                val assets = ctx.assets
                CoroutineScope(Dispatchers.IO).launch {
                  exportSlimConfig(projectDir, assets)
                  withContext(Dispatchers.Main) {
                    applyGradleMirror(projectDir) { notifyResult(success, message, projectDir) }
                  }
                }
              } else {
                notifyResult(success, message, projectDir)
              }
            }
          }

      CoroutineScope(Dispatchers.Main).launch {
        try {
          t.create(
              ctx,
              bridge,
              TemplateOptions(
                  proj, pkg, lang, sdkApi, Options.OPT_USE_GRADLE_KTS, File(savePath), displayName),
          )
        } catch (e: Exception) {
          notifyResult(false, "Error: ${e.message}")
        }
      }
    } ?: listener?.onCreationCancelled()

    dismiss()
  }

  /**
   * 按设置为原生 Android 模板导出精简打包配置。失败只记日志：工程已经建好，不该因为一个
   * 可选配置把创建判成失败。
   */
  private fun exportSlimConfig(projectDir: File, assets: AssetManager) {
    if (!BuildPreferences.slimTemplateExport || selectedTemplate?.isCrossPlatform != false) {
      return
    }
    try {
      SlimTemplateExport.write(projectDir) { name ->
        assets.open("${SlimBuildFiles.ASSET_DIR}/$name")
      }
      Log.i(TAG, "已为 ${projectDir.name} 导出精简打包配置")
    } catch (e: Exception) {
      Log.w(TAG, "导出精简打包配置失败：${projectDir.name}", e)
    }
  }

  /** 后台换源结束后才回调打开项目；探测或改写失败也照常回调。 */
  private fun applyGradleMirror(projectDir: File, onComplete: () -> Unit) {
    // 用户显式选的优先；没选过用默认（国内镜像）。
    // 注意默认值不是硬编码限制——pickReachable 会预检并依次试其它候选。
    val preferred =
        BuildPreferences.gradleMirrorId.takeIf { it.isNotBlank() } ?: GradleMirror.defaultMirrorId()
    CoroutineScope(Dispatchers.IO).launch {
      try {
        // 从工程当前 wrapper 里读出 Gradle 版本，据此探测（不同版本可用性可能不同）。
        val version =
            GradleMirror.readGradleVersion(projectDir)
                ?: run {
                  Log.d(TAG, "工程里读不到 Gradle 版本，跳过镜像改写：${projectDir.name}")
                  return@launch
                }
        val mirror =
            GradleMirror.pickReachable(version, preferred)
                ?: run {
                  Log.w(TAG, "所有 Gradle 镜像都不可达，保持模板原有 distributionUrl")
                  return@launch
                }
        GradleMirror.rewriteWrapper(projectDir, mirror)
        Log.i(TAG, "已为 ${projectDir.name} 选用 Gradle 镜像：${mirror.label}")
      } finally {
        withContext(Dispatchers.Main) { onComplete() }
      }
    }
  }

  private fun requireAcsHomeProjectsDir() {
    showAlert(
        "Invalid Save Location",
        "Game projects must be saved in the Android Code Studio home directory to work correctly.",
        "Automatically switch",
    ) {
      binding.saveLocationInput.setText(Environment.AT_ACSHOME_PROJECTS.toString())
      WizardPreferences.setLastSaveLocation(
          requireContext(),
          Environment.AT_ACSHOME_PROJECTS.toString(),
      )
    }
  }

  private fun validateInputs(): Boolean {
    val projectName = binding.projectNameInput.text?.toString().orEmpty()
    val displayName = binding.appDisplayNameInput.text?.toString().orEmpty()
    val packageName = binding.packageNameInput.text?.toString().orEmpty()
    val saveLocation = binding.saveLocationInput.text?.toString().orEmpty()
    val validLocation = saveLocation.isNotBlank() && File(saveLocation).isAbsolute
    val directoryError = when {
      !TemplateNames.isValidDirectoryName(projectName) -> R.string.atc_invalid_directory_name
      validLocation && File(saveLocation, projectName).exists() -> R.string.atc_directory_exists
      else -> null
    }
    binding.projectNameLayout.error = directoryError?.let { getString(it) }
    binding.appDisplayNameLayout.error =
        if (TemplateNames.isValidDisplayName(displayName)) null
        else getString(R.string.atc_invalid_display_name)
    binding.packageNameLayout.error =
        if (PackageHelper.isValidPackageId(packageName)) null
        else getString(R.string.atc_invalid_package_name)
    binding.saveLocationLayout.error =
        if (validLocation) null else getString(R.string.atc_invalid_save_location)
    val valid = directoryError == null && binding.appDisplayNameLayout.error == null &&
        binding.packageNameLayout.error == null && validLocation
    binding.createButton.isEnabled = valid
    return valid
  }

  private fun showNdkVersionPicker(ctx: Context) {
    val versions = Check.getAllNdkVersions()
    if (versions.isEmpty()) {
      showAlert("No NDK Found", "No NDK versions are installed.")
      return
    }

    val versionLabels =
        versions.map { "$it ${if (Check.validateNdkVersion(it)) "✓" else "✗"}" }.toTypedArray()
    val currentIndex = versions.indexOf(Options.OPT_SELECTED_NDK_VERSION).coerceAtLeast(0)

    MaterialAlertDialogBuilder(ctx)
        .setTitle("Select NDK Version")
        .setSingleChoiceItems(versionLabels, currentIndex) { dialog, which ->
          val selectedVersion = versions[which]
          if (Check.validateNdkVersion(selectedVersion)) {
            Options.OPT_SELECTED_NDK_VERSION = selectedVersion
            binding.ndkVersionButton.text = "NDK: $selectedVersion"
            dialog.dismiss()
          } else {
            Toast.makeText(ctx, "Invalid NDK: $selectedVersion", Toast.LENGTH_SHORT).show()
          }
        }
        .setNegativeButton("Cancel", null)
        .show()
  }

  /**
   * 让用户挑一个 CMake 版本。
   *
   * <p>列表里标出每个版本**能否在本设备运行**（✓/✗）。这个标记不是装饰：Android SDK
   * 仓库里的 CMake 只有 x86-64 构建，设备是 arm64 时它们全都跑不起来——实测
   * `sdkmanager` 装的 3.22.1 与 3.31.6 都是 x86-64，只有 ACS 自己
   * `android-cmake` 仓库提供的 arm64 版本可用。不标出来的话，用户会挑一个版本号
   * 更高、看起来更新的版本，然后在构建时收到 `not executable: 64-bit ELF file`。
   *
   * <p>选中的版本写进 [Options.OPT_CMAKE_VERSION]，由模板生成到 build.gradle 的
   * `cmake { version '…' }`。跑不起来的版本直接拒绝，不写进项目。
   */
  private fun showCMakeVersionPicker(
      ctx: Context,
      versions: List<String>,
      runnable: Map<String, Boolean>,
  ) {
    val versionLabels =
        versions.map { "$it ${if (runnable[it] == true) "✓" else "✗"}" }.toTypedArray()

    // 默认落在第一个能跑的版本上，而不是永远第一项——第一项可能正是坏的那个。
    val defaultIndex = versions.indexOfFirst { runnable[it] == true }.coerceAtLeast(0)

    MaterialAlertDialogBuilder(ctx)
        .setTitle("Select CMake Version")
        .setSingleChoiceItems(versionLabels, defaultIndex) { dialog, which ->
          val selectedVersion = versions[which]
          if (runnable[selectedVersion] == true) {
            Options.OPT_CMAKE_VERSION = selectedVersion
            Toast.makeText(ctx, "CMake $selectedVersion selected", Toast.LENGTH_SHORT).show()
            dialog.dismiss()
          } else {
            // 不关闭对话框：用户可以就地改选一个能跑的，而不是退出去重来。
            Toast.makeText(
                    ctx,
                    "CMake $selectedVersion 无法在本设备运行（架构不匹配），请选带 ✓ 的版本",
                    Toast.LENGTH_LONG)
                .show()
          }
        }
        .setNegativeButton("Cancel") { _, _ -> binding.useCMakeSwitch.isChecked = false }
        .show()
  }

  private fun showAlert(
      title: String,
      message: String,
      positiveText: String = "OK",
      onPositive: (() -> Unit)? = null,
  ) {
    MaterialAlertDialogBuilder(requireContext())
        .setTitle(title)
        .setMessage(message)
        .setPositiveButton(positiveText) { _, _ -> onPositive?.invoke() }
        .setNegativeButton("Cancel", null)
        .show()
  }

  private fun showProgress(title: String, message: String) =
      MaterialAlertDialogBuilder(requireContext())
          .setTitle(title)
          .setMessage(message)
          .setCancelable(false)
          .create()
          .apply { show() }

  override fun onDestroyView() {
    super.onDestroyView()
    _binding = null
  }
}

class TemplateAdapter(
    private val ctx: Context,
    private val templates: List<Template>,
    private val onTemplateClick: (Template) -> Unit,
) : RecyclerView.Adapter<TemplateVH>() {

  override fun onCreateViewHolder(parent: ViewGroup, viewType: Int): TemplateVH {
    val displayMetrics = ctx.resources.displayMetrics
    val screenWidthDp = displayMetrics.widthPixels / displayMetrics.density
    val spaceXs = ctx.resources.getDimensionPixelSize(R.dimen.acs_ui_space_xs)
    val spaceSm = ctx.resources.getDimensionPixelSize(R.dimen.acs_ui_space_sm)
    val spaceMd = ctx.resources.getDimensionPixelSize(R.dimen.acs_ui_space_md)
    val spaceLg = ctx.resources.getDimensionPixelSize(R.dimen.acs_ui_space_lg)
    val card =
        MaterialCardView(android.view.ContextThemeWrapper(ctx, R.style.acs_ui_card_theme)).apply {
          layoutParams =
              ViewGroup.MarginLayoutParams(
                      ViewGroup.LayoutParams.MATCH_PARENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply { setMargins(spaceSm, spaceSm, spaceSm, spaceSm) }
          isClickable = true
          isFocusable = true
        }

    val layout = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
    val title =
        TextView(ctx).apply {
          setTextAppearance(R.style.acs_ui_text_section)
          setPadding(spaceMd, spaceLg, spaceMd, spaceXs)
          gravity = android.view.Gravity.START
        }

    // 描述至少保留三行，大字号或长文案可继续展开，避免内容被截断。
    val description =
        TextView(ctx).apply {
          setTextAppearance(R.style.acs_ui_text_caption)
          setPadding(spaceMd, 0, spaceMd, spaceXs)
          gravity = android.view.Gravity.START
          minLines = 3
          visibility = android.view.View.GONE
        }

    val image =
        ImageView(ctx).apply {
          scaleType = ImageView.ScaleType.CENTER_INSIDE
          adjustViewBounds = true
          // 图片填满外层 FrameLayout；尺寸由 FrameLayout 统一约束（见下）。
          layoutParams =
              android.widget.FrameLayout.LayoutParams(
                  ViewGroup.LayoutParams.MATCH_PARENT,
                  ViewGroup.LayoutParams.MATCH_PARENT,
              )
        }

    // 「跨平台」徽章：叠在图标右上角（用户要求——不占独立一行，直接打在图上）。
    // FrameLayout 包一层做角标定位：这是 Android 上叠加视图的标准做法，
    // 比自绘或改图更轻（不用为每个跨平台模板重做预览图）。
    val crossPlatformBadge =
        TextView(ctx).apply {
          setTextAppearance(R.style.acs_ui_text_caption)
          text = ctx.getString(R.string.template_cross_platform_badge)
          setPadding(spaceSm, spaceXs, spaceSm, spaceXs)
          setTextColor(MaterialColors.getColor(this, com.google.android.material.R.attr.colorOnPrimaryContainer))
          setBackgroundResource(R.drawable.acs_ui_badge_background)
          visibility = android.view.View.GONE
          layoutParams =
              android.widget.FrameLayout.LayoutParams(
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                      ViewGroup.LayoutParams.WRAP_CONTENT,
                  )
                  .apply {
                    gravity = android.view.Gravity.TOP or android.view.Gravity.END
                    setMargins(0, spaceSm, spaceSm, 0)
                  }
        }

    val imageContainer =
        android.widget.FrameLayout(ctx).apply {
          if (screenWidthDp >= 600) {
            layoutParams =
                LinearLayout.LayoutParams(100.dp, 100.dp).apply {
                  gravity = android.view.Gravity.CENTER
                }
          } else {
            layoutParams =
                LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 112.dp)
                    .apply { setMargins(0, spaceSm, 0, spaceMd) }
          }
          addView(image)
          addView(crossPlatformBadge)
        }

    layout.addView(title)
    layout.addView(description)
    layout.addView(imageContainer)
    card.addView(layout)
    return TemplateVH(card, title, image, description, crossPlatformBadge)
  }

  override fun onBindViewHolder(holder: TemplateVH, position: Int) {
    val template = templates[position]
    holder.title.text = template.displayName
    holder.crossPlatformBadge.visibility =
        if (template.isCrossPlatform) android.view.View.VISIBLE else android.view.View.GONE

    val desc = template.description
    if (desc.isNotBlank()) {
      holder.description.text = desc
      holder.description.visibility = android.view.View.VISIBLE
    } else {
      holder.description.visibility = android.view.View.GONE
    }

    val resId =
        ctx.resources.getIdentifier(
            template.javaClass.simpleName.replace(Regex("([a-z])([A-Z])"), "$1_$2").lowercase(),
            "drawable",
            ctx.packageName,
        )
    holder.image.setImageResource(if (resId != 0) resId else android.R.drawable.ic_menu_gallery)
    holder.card.setOnClickListener { onTemplateClick(template) }
  }

  override fun getItemCount() = templates.size
}

class TemplateVH(
    val card: MaterialCardView,
    val title: TextView,
    val image: ImageView,
    val description: TextView,
    val crossPlatformBadge: TextView,
) : RecyclerView.ViewHolder(card)

class SimpleTextWatcher(private val afterChanged: (CharSequence?) -> Unit) :
    android.text.TextWatcher {
  override fun beforeTextChanged(s: CharSequence?, start: Int, count: Int, after: Int) {}

  override fun onTextChanged(s: CharSequence?, start: Int, before: Int, count: Int) {}

  override fun afterTextChanged(s: android.text.Editable?) = afterChanged(s)
}

private val Int.dp: Int
  get() = (this * android.content.res.Resources.getSystem().displayMetrics.density).toInt()

internal object SafResolver {
  private const val ANDROID_DOCS_AUTHORITY = "com.android.externalstorage.documents"
  private const val ANDROIDIDE_DOCS_AUTHORITY = "com.tom.rv2ide.documents"

  fun resolveToPath(context: Context, uriStr: String): String {
    return try {
      val uri = Uri.parse(uriStr)
      val docUri =
          DocumentsContractCompat.buildDocumentUriUsingTree(
              uri,
              DocumentsContractCompat.getTreeDocumentId(uri)!!,
          ) ?: return Environment.PROJECTS_DIR.absolutePath

      val docId =
          DocumentsContractCompat.getDocumentId(docUri)
              ?: return Environment.PROJECTS_DIR.absolutePath

      when (docUri.authority) {
        ANDROIDIDE_DOCS_AUTHORITY -> docId
        ANDROID_DOCS_AUTHORITY -> {
          val split = docId.split(':')
          if (split.size != 2) return Environment.PROJECTS_DIR.absolutePath

          if (split[0] == "primary") {
            File(AndroidEnvironment.getExternalStorageDirectory(), split[1]).absolutePath
          } else {
            "/storage/${split[0]}/${split[1]}"
          }
        }
        else -> Environment.PROJECTS_DIR.absolutePath
      }
    } catch (e: Exception) {
      e.printStackTrace()
      Environment.PROJECTS_DIR.absolutePath
    }
  }
}

/**
 * 一个已安装的 SDK 平台：主版本 + 可选次要版本。
 *
 * <p>从 API 36 起 Google 引入了次要版本（`android-36` / `android-36.1` / `android-37.2`），
 * 目录名因此可能带 `.N` 后缀——早先按 `toIntOrNull()` 解析会把带 minor 的**静默丢掉**，
 * 用户明明装了 37 却在向导里看不到。这个类型与 [parsePlatformDir] 就是为修那个问题引入的。
 */
data class PlatformSdk(val major: Int, val minor: Int?) {

  /** 下拉里显示的文案；复用 `Sdk` 枚举的 displayName 与「最低 SDK」保持一致。 */
  fun label(): String {
    val base =
        Sdk.values().firstOrNull { it.api == major }?.displayName()
            ?: "API $major: Android $major"
    // 带 minor 时补后缀，如 `API 37: Android 17 [37.2]`。
    return if (minor == null) base else "$base [$major.$minor]"
  }
}

/**
 * 解析平台目录名：`android-36` → (36, null)，**`android-37.2` → (37, 2)**。
 *
 * <p>抽成顶层函数以便 JVM 单测（[AtcWizardDialog] 是 Fragment，测不了）；
 * 解析规则本身是纯函数，且正是曾经出错的地方，值得钉住。
 *
 * @return 不认识的形态返回 null（调用方跳过），而不是当成 0 混进列表
 */
fun parsePlatformDir(dirName: String): PlatformSdk? {
  val ver = dirName.removePrefix("android-")
  val parts = ver.split('.')
  val major = parts.getOrNull(0)?.toIntOrNull() ?: return null
  // 只有 "37.2" 这种才带 minor；"36" 的第二个元素不存在 → null。
  val minor = parts.getOrNull(1)?.toIntOrNull()
  return PlatformSdk(major, minor)
}
