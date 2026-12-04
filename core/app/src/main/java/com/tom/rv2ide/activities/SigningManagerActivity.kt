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

package com.tom.rv2ide.activities

import android.net.Uri
import android.os.Bundle
import android.provider.OpenableColumns
import android.text.InputType
import android.util.TypedValue
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.activity.result.contract.ActivityResultContracts
import androidx.appcompat.app.AlertDialog
import androidx.appcompat.widget.PopupMenu
import androidx.core.view.ViewCompat
import androidx.core.view.isVisible
import androidx.lifecycle.lifecycleScope
import com.google.android.material.color.MaterialColors
import com.google.android.material.button.MaterialButton
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.google.android.material.textfield.TextInputLayout
import com.tom.rv2ide.R
import com.tom.rv2ide.app.EdgeToEdgeIDEActivity
import com.tom.rv2ide.databinding.ActivitySigningManagerBinding
import com.tom.rv2ide.databinding.SigningManagerCardBinding
import com.tom.rv2ide.preferences.clampDialogScrollHeight
import com.tom.rv2ide.preferences.dialogEditTextField
import com.tom.rv2ide.preferences.dialogFieldColumn
import com.tom.rv2ide.preferences.dpToPx
import com.tom.rv2ide.services.AssistantOverlayService
import com.tom.rv2ide.services.builder.CertificateFingerprints
import com.tom.rv2ide.services.builder.KeystoreGenerator
import com.tom.rv2ide.services.builder.KeystoreImporter
import com.tom.rv2ide.services.builder.KeystoreInspector
import com.tom.rv2ide.services.builder.SigningException
import com.tom.rv2ide.services.builder.SigningKey
import com.tom.rv2ide.services.builder.SigningLibrary
import com.tom.rv2ide.services.builder.SigningManager
import com.tom.rv2ide.services.builder.SigningStore
import com.tom.rv2ide.utils.IntentUtils
import com.termux.shared.interact.ShareUtils
import java.io.File
import java.io.IOException
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * **签名管理器**：一处生成、导入、查看与应用签名。
 *
 * <p>此前 release 构建产出的是未签名包：工程没配 signingConfig，系统装不上，IDE 只回一句
 * 「安装失败」。这里把密钥库收进一个地方，用户选一个「应用」，之后的 release 构建就带着签名
 * （怎么套进构建见 `assets/acs-signing/acs-signing.init.gradle`），不用改工程的 build.gradle。
 *
 * <p>界面只负责收集参数：生成、导入、落盘在 [SigningManager]，读密钥库在 [KeystoreInspector]。
 */
class SigningManagerActivity : EdgeToEdgeIDEActivity() {

  private var _binding: ActivitySigningManagerBinding? = null
  private val binding: ActivitySigningManagerBinding
    get() = checkNotNull(_binding) { "Activity has been destroyed" }

  private val store = SigningStore.default()

  private var library: SigningLibrary = SigningLibrary(emptyList(), null)

  /** 导入对话框还开着时的输入框：文件选择器返回后要把选中的路径填回去。 */
  private var importNameField: TextInputLayout? = null
  private var importPathField: TextInputLayout? = null

  /** 文件选择器选中后复制出来的副本（内容可能是 content://，读不出真实路径）。 */
  private var pickedKeystore: File? = null

  /** 导入进行到一半时已经打开的密钥库：选别名、问密钥密码期间一直留着。 */
  private var pendingImport: PendingImport? = null

  private class PendingImport(val name: String, val source: SigningManager.OpenSource) {
    fun forgetPassword() = source.forgetPassword()
  }

  private val pickKeystore =
      registerForActivityResult(ActivityResultContracts.OpenDocument()) { uri ->
        if (uri != null) {
          onKeystorePicked(uri)
        }
      }

  override fun bindLayout(): View {
    _binding = ActivitySigningManagerBinding.inflate(layoutInflater)
    return _binding!!.root
  }

  override fun onCreate(savedInstanceState: Bundle?) {
    super.onCreate(savedInstanceState)
    AssistantOverlayService.suppressWhileStarted(this, "signing-manager")
    binding.toolbar.setNavigationOnClickListener { onBackPressedDispatcher.onBackPressed() }
    binding.generateButton.setOnClickListener { showGenerateDialog() }
    binding.importButton.setOnClickListener { showImportDialog() }
    binding.currentCard.environmentBackground(R.attr.colorSurfaceContainerLow, 16f)
    binding.backupWarning.environmentBackground(R.attr.colorTertiaryContainer, 12f)
    binding.scopeBody.isVisible = savedInstanceState?.getBoolean(STATE_SCOPE) ?: false
    binding.scopeHeader.setOnClickListener {
      binding.scopeBody.isVisible = !binding.scopeBody.isVisible
      updateScopeState()
    }
    updateScopeState()
    refresh()
  }

  private fun updateScopeState() {
    binding.scopeChevron.setImageResource(
        if (binding.scopeBody.isVisible) R.drawable.ic_chevron_down else R.drawable.ic_chevron_right)
    ViewCompat.setStateDescription(binding.scopeHeader, getString(
        if (binding.scopeBody.isVisible) R.string.build_env_expanded else R.string.build_env_collapsed))
  }

  private fun refresh() {
    library = store.load()
    val active = library.active
    binding.currentContainer.removeAllViews()
    binding.currentEmpty.isVisible = active == null
    binding.currentDetails.isVisible = active != null
    if (active != null) {
      addKeyRow(binding.currentContainer, active, true)
      binding.currentDetailsButton.setOnClickListener { showDetails(active) }
    }
    val others = library.keys.filterNot { it.id == library.activeId }
    binding.otherCount.text = resources.getQuantityString(R.plurals.signing_ui_key_count,
        others.size, others.size)
    binding.emptyText.isVisible = others.isEmpty()
    binding.emptyText.setText(if (library.keys.isEmpty()) R.string.signing_empty
        else R.string.signing_ui_no_other)
    binding.signingContainer.removeAllViews()
    for ((index, key) in others.withIndex()) {
      if (index > 0) binding.signingContainer.addEnvironmentDivider()
      addKeyRow(binding.signingContainer, key, false)
    }
  }

  private fun addKeyRow(container: LinearLayout, key: SigningKey, current: Boolean) {
    val row = SigningManagerCardBinding.inflate(layoutInflater, container, false)
    row.signingTitle.text = key.name
    row.signingSummary.text = getString(R.string.signing_summary_format, key.alias, key.storeType)
    row.signingIcon.environmentBackground(
        if (current) R.attr.colorPrimaryContainer else R.attr.colorSurfaceContainerLow)
    row.signingStatus.isVisible = current
    if (current) {
      val success = MaterialColors.getColor(row.root, R.attr.colorSuccess)
      row.signingStatus.setTextColor(success)
      row.signingStatus.background = android.graphics.drawable.GradientDrawable().apply {
        setColor(MaterialColors.layer(MaterialColors.getColor(row.root, R.attr.colorSurface), success, .12f))
        cornerRadius = 4f * resources.displayMetrics.density
      }
    }
    row.signingApplyButton.isVisible = !current
    row.signingApplyButton.contentDescription = getString(R.string.build_env_use_item, key.name)
    row.signingApplyButton.setOnClickListener { apply(key.id) }
    row.signingMore.contentDescription = getString(R.string.build_env_more_actions, key.name)
    row.signingMore.setOnClickListener { showKeyMenu(key, it) }
    container.addView(row.root)
  }

  private fun showKeyMenu(key: SigningKey, anchor: View) {
    PopupMenu(this, anchor).apply {
      menu.add(R.string.signing_ui_details).setOnMenuItemClickListener {
        showDetails(key)
        true
      }
      menu.add(R.string.signing_share_action).setOnMenuItemClickListener {
        IntentUtils.shareFile(this@SigningManagerActivity, key.file, "application/octet-stream")
        true
      }
      menu.add(R.string.build_env_view_path).setOnMenuItemClickListener {
        showPath(key)
        true
      }
      if (key.id == library.activeId) {
        menu.add(R.string.signing_unapply_action).setOnMenuItemClickListener {
          apply(null)
          true
        }
      }
      menu.add(R.string.signing_delete_action).setOnMenuItemClickListener {
        confirmDelete(key)
        true
      }
    }.show()
  }

  private fun showPath(key: SigningKey) {
    MaterialAlertDialogBuilder(this)
        .setTitle(key.name)
        .setMessage(key.file.absolutePath)
        .setPositiveButton(R.string.file_browser_action_copy_path) { _, _ ->
          ShareUtils.copyTextToClipboard(this, "signing-keystore-path", key.file.absolutePath, null)
          toast(getString(R.string.signing_path_copied))
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  override fun onSaveInstanceState(outState: Bundle) {
    super.onSaveInstanceState(outState)
    outState.putBoolean(STATE_SCOPE, binding.scopeBody.isVisible)
  }

  // ---- 应用 / 取消应用 ----

  private fun apply(id: String?) {
    library = SigningManager.apply(store, library, id)
    refresh()
    val name = id?.let { target -> library.keys.firstOrNull { it.id == target }?.name }
    toast(
        if (id == null || name == null) {
          getString(R.string.signing_unapplied_ok)
        } else {
          getString(R.string.signing_applied_ok, name)
        })
  }

  // ---- 生成 ----

  private fun showGenerateDialog() {
    val passwordType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD
    val name = dialogEditTextField(this, getString(R.string.signing_field_name))
    val alias = dialogEditTextField(this, getString(R.string.signing_field_alias))
    val password =
        dialogEditTextField(
            this,
            getString(R.string.signing_field_password),
            inputType = passwordType,
            helperText = getString(R.string.signing_password_helper),
        )
    val confirmation =
        dialogEditTextField(
            this,
            getString(R.string.signing_field_password_confirm),
            inputType = passwordType,
        )
    val validity =
        dialogEditTextField(
            this,
            getString(R.string.signing_field_validity),
            initialText = DEFAULT_VALIDITY_YEARS.toString(),
            inputType = InputType.TYPE_CLASS_NUMBER,
        )
    val commonName = dialogEditTextField(this, getString(R.string.signing_field_cn))
    val organization = dialogEditTextField(this, getString(R.string.signing_field_org))
    val country = dialogEditTextField(this, getString(R.string.signing_field_country))

    // 格式：PKCS#12 / JKS / BKS。BKS 需要应用内的 BouncyCastle 转换，且构建时用 PKCS#12 副本。
    val formatTypes = KeystoreInspector.FORMATS
    val formatGroup =
        RadioGroup(this).apply { orientation = LinearLayout.VERTICAL }
    formatTypes.forEachIndexed { index, type ->
      formatGroup.addView(
          RadioButton(this).apply {
            id = View.generateViewId()
            text = getString(formatLabel(type))
            isChecked = index == 0
          })
    }
    val formatTitle =
        TextView(this).apply {
          setText(R.string.signing_field_format)
          setTextAppearance(com.google.android.material.R.style.TextAppearance_Material3_LabelLarge)
        }
    val bksHint =
        TextView(this).apply {
          setText(R.string.signing_format_bks_hint)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 12f)
          visibility = View.GONE
        }
    formatGroup.setOnCheckedChangeListener { group, checkedId ->
      val index =
          (0 until group.childCount).firstOrNull { group.getChildAt(it).id == checkedId } ?: 0
      bksHint.visibility =
          if (formatTypes[index] == KeystoreInspector.BKS) View.VISIBLE else View.GONE
    }

    val scroll =
        dialogFieldColumn(
            this,
            name,
            alias,
            formatTitle,
            formatGroup,
            bksHint,
            password,
            confirmation,
            validity,
            commonName,
            organization,
            country,
        )
    val dialog =
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.signing_generate_title)
            .setView(scroll)
            // 先用 null 占位，改成手动校验：校验不过时对话框不能关。
            .setPositiveButton(R.string.signing_generate_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val checkedIndex =
            (0 until formatGroup.childCount)
                .firstOrNull { formatGroup.getChildAt(it).id == formatGroup.checkedRadioButtonId }
                ?: 0
        val request =
            buildGenerateRequest(
                name,
                alias,
                password,
                confirmation,
                validity,
                commonName,
                organization,
                country,
                formatTypes[checkedIndex],
            )
        if (request != null) {
          val keyName = name.text().trim()
          dialog.dismiss()
          generate(keyName, request)
        }
      }
    }
    clampDialogScrollHeight(dialog, scroll, this)
    dialog.show()
  }

  /** 校验并组装请求；有不合法的输入时提示原因并返回 null。 */
  private fun buildGenerateRequest(
      name: TextInputLayout,
      alias: TextInputLayout,
      password: TextInputLayout,
      confirmation: TextInputLayout,
      validity: TextInputLayout,
      commonName: TextInputLayout,
      organization: TextInputLayout,
      country: TextInputLayout,
      storeType: String,
  ): KeystoreGenerator.Request? {
    val keyName = name.text().trim()
    val aliasText = alias.text().trim()
    val passwordText = password.text()
    val countryText = country.text().trim()
    val years = validity.text().trim().toIntOrNull() ?: 0
    val subject =
        mapOf(
            "CN" to commonName.text().trim(),
            "O" to organization.text().trim(),
            "C" to countryText.uppercase(Locale.ROOT),
        )
    return when {
      keyName.isEmpty() || aliasText.isEmpty() || subject["CN"]!!.isEmpty() ->
          reject(R.string.signing_error_required_fields)
      !ALIAS.matches(aliasText) -> reject(R.string.signing_error_alias_invalid)
      library.keys.any { it.name.equals(keyName, ignoreCase = true) } ->
          reject(R.string.signing_error_name_exists, keyName)
      passwordText.length < MIN_PASSWORD_LENGTH -> reject(R.string.signing_error_password_short)
      passwordText != confirmation.text() -> reject(R.string.signing_error_password_mismatch)
      years < 1 -> reject(R.string.signing_error_validity)
      countryText.isNotEmpty() && !COUNTRY.matches(countryText) ->
          reject(R.string.signing_error_country)
      else ->
          KeystoreGenerator.Request(
              alias = aliasText,
              password = passwordText,
              validityYears = years,
              subject = subject,
              storeType = storeType,
          )
    }
  }

  private fun formatLabel(type: String): Int =
      when (type) {
        KeystoreInspector.JKS -> R.string.signing_format_jks
        KeystoreInspector.BKS -> R.string.signing_format_bks
        else -> R.string.signing_format_p12
      }

  private fun generate(name: String, request: KeystoreGenerator.Request) {
    val wasIdle = library.activeId == null
    lifecycleScope.launch {
      val result = io { SigningManager.generate(store, name, request) }
      result.onSuccess { next ->
        library = next
        refresh()
        // 之前没有应用任何签名时，新生成的这个已经是当前签名（见 SigningManager.generate）。
        toast(
            if (wasIdle) getString(R.string.signing_applied_ok, name)
            else getString(R.string.signing_generated_ok, name))
      }.onFailure { toast(getString(R.string.signing_generate_failed, describe(it))) }
    }
  }

  // ---- 导入 ----

  private fun showImportDialog() {
    val name = dialogEditTextField(this, getString(R.string.signing_field_name))
    val path = dialogEditTextField(this, getString(R.string.signing_field_path))
    val password =
        dialogEditTextField(
            this,
            getString(R.string.signing_field_password),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
    // 「浏览」放在路径框旁边：密钥库常在下载目录或别的应用里，手敲路径不现实。
    val browse =
        MaterialButton(this).apply {
          setText(R.string.signing_browse_action)
          setOnClickListener { pickKeystore.launch(arrayOf("*/*")) }
        }
    val pathRow =
        LinearLayout(this).apply {
          orientation = LinearLayout.HORIZONTAL
          gravity = Gravity.BOTTOM
          addView(
              path,
              LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f),
          )
          addView(
              browse,
              LinearLayout.LayoutParams(
                  ViewGroup.LayoutParams.WRAP_CONTENT,
                  ViewGroup.LayoutParams.WRAP_CONTENT,
              ).apply { marginStart = dpToPx(this@SigningManagerActivity, 8) },
          )
        }

    val scroll = dialogFieldColumn(this, name, pathRow, password)
    val dialog =
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.signing_import_title)
            .setView(scroll)
            .setPositiveButton(R.string.signing_import_action, null)
            .setNegativeButton(android.R.string.cancel, null)
            .create()
    importNameField = name
    importPathField = path
    dialog.setOnDismissListener {
      importNameField = null
      importPathField = null
    }
    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val file = path.text().trim().ifEmpty { null }?.let(::File) ?: pickedKeystore
        if (file == null || !file.isFile) {
          toast(getString(R.string.signing_error_file_not_found, path.text().trim()))
          return@setOnClickListener
        }
        val keyName = name.text().trim().ifEmpty { file.nameWithoutExtension }
        if (library.keys.any { it.name.equals(keyName, ignoreCase = true) }) {
          toast(getString(R.string.signing_error_name_exists, keyName))
          return@setOnClickListener
        }
        val secret = password.text().toCharArray()
        dialog.dismiss()
        startImport(keyName, file, secret)
      }
    }
    clampDialogScrollHeight(dialog, scroll, this)
    dialog.show()
  }

  private fun onKeystorePicked(uri: Uri) {
    if (importPathField == null) {
      // 对话框在文件选择器打开期间被关掉了：什么都不用填。
      return
    }
    val target = File(cacheDir, "signing-import-${System.currentTimeMillis()}")
    try {
      contentResolver.openInputStream(uri)?.use { input ->
        target.outputStream().use { input.copyTo(it) }
      } ?: throw IOException("Cannot open $uri")
    } catch (e: Exception) {
      toast(getString(R.string.signing_error_file_not_found, displayName(uri)))
      return
    }
    pickedKeystore?.delete()
    pickedKeystore = target
    importPathField?.editText?.setText(target.absolutePath)
    if (importNameField.text().isBlank()) {
      importNameField?.editText?.setText(displayName(uri).substringBeforeLast('.'))
    }
  }

  private fun startImport(name: String, file: File, storePassword: CharArray) {
    lifecycleScope.launch {
      val opened = io { SigningManager.openSource(file, storePassword) }
      opened.onSuccess { source ->
        when (source.aliases.size) {
          0 -> {
            source.forgetPassword()
            toast(getString(R.string.signing_error_no_keys))
          }
          1 -> chooseKey(PendingImport(name, source), source.aliases.single())
          else -> chooseAlias(PendingImport(name, source))
        }
      }.onFailure {
        storePassword.fill('\u0000')
        toast(getString(R.string.signing_import_failed, describe(it)))
      }
    }
  }

  private fun chooseAlias(pending: PendingImport) {
    pendingImport = pending
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.signing_choose_alias_title)
        .setItems(pending.source.aliases.toTypedArray()) { _, which ->
          chooseKey(pending, pending.source.aliases[which])
        }
        .setNegativeButton(android.R.string.cancel) { _, _ -> abandonImport() }
        .setOnCancelListener { abandonImport() }
        .show()
  }

  /** 先按「密钥密码 = 密钥库密码」试；不行再问一次。 */
  private fun chooseKey(pending: PendingImport, alias: String) {
    pendingImport = pending
    val storePassword = pending.source.storePassword
    if (pending.source.canUseKey(alias, storePassword)) {
      finishImport(pending, alias, storePassword.copyOf())
      return
    }
    askKeyPassword(pending, alias)
  }

  private fun askKeyPassword(pending: PendingImport, alias: String) {
    pendingImport = pending
    val keyPassword =
        dialogEditTextField(
            this,
            getString(R.string.signing_field_password),
            inputType = InputType.TYPE_CLASS_TEXT or InputType.TYPE_TEXT_VARIATION_PASSWORD,
        )
    val scroll = dialogFieldColumn(this, keyPassword)
    val dialog =
        MaterialAlertDialogBuilder(this)
            .setTitle(R.string.signing_key_password_title)
            .setMessage(getString(R.string.signing_key_password_message, alias))
            .setView(scroll)
            .setPositiveButton(android.R.string.ok, null)
            .setNegativeButton(android.R.string.cancel) { _, _ -> abandonImport() }
            .setOnCancelListener { abandonImport() }
            .create()
    dialog.setOnShowListener {
      dialog.getButton(AlertDialog.BUTTON_POSITIVE).setOnClickListener {
        val typed = keyPassword.text().toCharArray()
        if (pending.source.canUseKey(alias, typed)) {
          dialog.dismiss()
          finishImport(pending, alias, typed)
        } else {
          typed.fill('\u0000')
          keyPassword.error = getString(R.string.signing_error_key_password)
        }
      }
    }
    clampDialogScrollHeight(dialog, scroll, this)
    dialog.show()
  }

  private fun finishImport(pending: PendingImport, alias: String, keyPassword: CharArray) {
    pendingImport = null
    lifecycleScope.launch {
      val result =
          io {
            SigningManager.import(
                store,
                SigningManager.ImportRequest(pending.name, pending.source, alias, keyPassword),
            )
          }
      keyPassword.fill('\u0000')
      result.onSuccess { next ->
        pending.forgetPassword()
        library = next
        refresh()
        toast(getString(R.string.signing_import_ok, pending.name))
        // 文件选择器复制出来的临时文件用不上了。
        if (pending.source.file == pickedKeystore) {
          pickedKeystore?.delete()
          pickedKeystore = null
        }
      }.onFailure { failure ->
        // IDE 进程读不了的密钥库要等 keytool 转换时才校验密钥密码；不对就回到这里再问一次。
        // 重试还要用密钥库密码，所以这条路上先不清它。
        if (failure is SigningException && failure.messageRes == R.string.signing_error_key_password) {
          askKeyPassword(pending, alias)
        } else {
          pending.forgetPassword()
          toast(getString(R.string.signing_import_failed, describe(failure)))
        }
      }
    }
  }

  private fun abandonImport() {
    pendingImport?.forgetPassword()
    pendingImport = null
  }

  // ---- 详情 / 删除 ----

  private fun showDetails(key: SigningKey) {
    lifecycleScope.launch {
      val described =
          io {
            val password = key.storePassword.toCharArray()
            // Android 自带的 PKCS#12 实现不一定认得 keytool 产出的加密算法；进程内读不了就让 keytool 导出证书。
            val certificate =
                try {
                  runCatching {
                        KeystoreInspector.load(key.file, password, key.storeType).certificate(key.alias)
                      }
                      .getOrElse { failure ->
                        KeystoreImporter.exportCertificate(
                            SigningManager.keytool() ?: throw failure,
                            SigningManager.toolEnvironment(),
                            key.file,
                            password,
                            key.alias,
                        )
                      }
                } finally {
                  password.fill('\u0000')
                }
            Triple(key.storeType, certificate, KeystoreInspector.fingerprints(certificate))
          }
      described.onSuccess { (type, certificate, fingerprints) ->
        showDetailsDialog(key, type, certificate, fingerprints)
      }.onFailure { toast(getString(R.string.signing_detail_unavailable, describe(it))) }
    }
  }

  private fun showDetailsDialog(
      key: SigningKey,
      type: String,
      certificate: X509Certificate,
      fingerprints: CertificateFingerprints,
  ) {
    val dateFormat = SimpleDateFormat("yyyy-MM-dd", Locale.getDefault())
    val validity =
        getString(
            R.string.signing_detail_validity_format,
            dateFormat.format(Date(certificate.notBefore.time)),
            dateFormat.format(Date(certificate.notAfter.time)),
        )
    val lines =
        listOf(
            R.string.signing_detail_alias to key.alias,
            R.string.signing_detail_type to type,
            R.string.signing_detail_owner to certificate.subjectX500Principal.name,
            R.string.signing_detail_validity to validity,
            R.string.signing_detail_sha1 to fingerprints.sha1,
            R.string.signing_detail_sha256 to fingerprints.sha256,
            R.string.signing_detail_path to key.file.absolutePath,
        )
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.signing_details_title)
        .setMessage(
            lines.joinToString("\n") {
              getString(R.string.signing_detail_line_format, getString(it.first), it.second)
            })
        // 密码只在这里给人看：AI 助手生成的密钥库用的是随机密码，用户要备份到别处用时从这里取。
        .setNeutralButton(R.string.signing_detail_show_password) { _, _ -> showPassword(key) }
        .setPositiveButton(android.R.string.ok, null)
        .show()
  }

  private fun showPassword(key: SigningKey) {
    val message = buildString {
      append(getString(R.string.signing_password_format, key.storePassword))
      if (key.keyPassword != key.storePassword) {
        append('\n')
        append(getString(R.string.signing_key_password_format, key.keyPassword))
      }
      append("\n\n")
      append(getString(R.string.signing_password_hint))
    }
    MaterialAlertDialogBuilder(this)
        .setTitle(R.string.signing_password_title)
        .setMessage(message)
        .setPositiveButton(R.string.signing_copy_action) { _, _ ->
          ShareUtils.copyTextToClipboard(this, "signing-keystore-password", key.storePassword, null)
          toast(getString(R.string.signing_password_copied))
        }
        .setNegativeButton(android.R.string.ok, null)
        .show()
  }

  private fun confirmDelete(key: SigningKey) {
    MaterialAlertDialogBuilder(this)
        .setTitle(getString(R.string.signing_delete_confirm_title, key.name))
        .setMessage(R.string.signing_delete_confirm_message)
        .setPositiveButton(R.string.signing_delete_action) { _, _ ->
          lifecycleScope.launch {
            // 先落盘再删文件：顺序反过来的话，中途失败会留下一条指向空文件的记录。
            val next = io { SigningManager.remove(store, library, key.id) }
            next.onSuccess {
              library = it
              refresh()
              toast(getString(R.string.signing_removed_ok, key.name))
            }.onFailure { toast(getString(R.string.signing_remove_failed, describe(it))) }
          }
        }
        .setNegativeButton(android.R.string.cancel, null)
        .show()
  }

  // ---- 小工具 ----

  private suspend fun <T> io(block: () -> T): Result<T> =
      withContext(Dispatchers.IO) { runCatching(block) }

  /** [SigningException] 带的是字符串资源，到这里才按当前语言取文案。 */
  private fun describe(failure: Throwable): String =
      (failure as? SigningException)?.let { getString(it.messageRes, *it.args) }
          ?: failure.message
          ?: ""

  private fun reject(message: Int, vararg args: String): Nothing? {
    toast(getString(message, *args))
    return null
  }

  private fun toast(text: String) = Toast.makeText(this, text, Toast.LENGTH_LONG).show()

  private fun TextInputLayout?.text(): String = this?.editText?.text?.toString().orEmpty()

  private fun displayName(uri: Uri): String =
      contentResolver
          .query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)
          ?.use { cursor -> if (cursor.moveToFirst()) cursor.getString(0) else null }
          ?.takeIf { it.isNotBlank() }
          ?: uri.lastPathSegment
          ?: "keystore"

  override fun onDestroy() {
    abandonImport()
    pickedKeystore?.delete()
    pickedKeystore = null
    super.onDestroy()
    _binding = null
  }

  companion object {
    private const val STATE_SCOPE = "signing_scope_expanded"

    /** 与 Android Studio 新建密钥库的默认值一致。 */
    private const val DEFAULT_VALIDITY_YEARS = 25
    private const val MIN_PASSWORD_LENGTH = 6

    private val ALIAS = Regex("[A-Za-z0-9_-]+")
    private val COUNTRY = Regex("[A-Za-z]{2}")
  }
}
