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

package com.tom.rv2ide.handlers.system

import android.content.Context
import android.graphics.Color
import android.text.SpannableString
import android.text.style.ForegroundColorSpan
import android.view.View
import android.widget.Toast
import androidx.lifecycle.LifecycleCoroutineScope
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.customizablecardview.CustomizableCardView
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.IDEConfigurations
import com.tom.rv2ide.activities.IdeConfigurations.*
import com.tom.rv2ide.fragments.sidebar.utils.showErrorDialog
import com.tom.rv2ide.handlers.IConfigHandler
import com.tom.rv2ide.handlers.system.installer.CMakeOptionalInstaller
import com.tom.rv2ide.handlers.system.installer.IPackageInstaller
import com.tom.rv2ide.ideconfigurations.utils.IDEUtils
import com.tom.rv2ide.managers.PreferenceManager
import com.tom.rv2ide.utils.Environment
import com.tom.rv2ide.utils.GeneralFileUtils
import com.tom.rv2ide.utils.flashError
import com.tom.rv2ide.utils.flashProgress
import com.tom.rv2ide.utils.flashSuccess
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/** * @author Mohammed-baqer-null @ https://github.com/Mohammed-baqer-null */
class ICMake(
    private val context: Context,
    private val prefManager: PreferenceManager,
    private val lifecycleScope: LifecycleCoroutineScope,
    private val isDarkTheme: Boolean,
) : IConfigHandler {

  override val handlerName: String = "CMake"
  override val cardHolderId: Int = R.id.cmakeCardHolder
  override val removeButtonId: Int = R.id.cmake_remove_btn
  override val reinstallButtonId: Int = R.id.cmake_reinstall_btn

  private val CMAKE_DIR = File(Environment.HOME, "android-sdk/cmake")
  private val ACS_DIR = File(Environment.HOME, "acs")

  @Deprecated(
      "This native interface is deprecated and will be removed in a future version. ",
      level = DeprecationLevel.WARNING,
  )
  private external fun processCmakeInstall(version: String, arch: String, filename: String)

  override fun updateStatus() {

    val activity = context as? IDEConfigurations
    val cardHolder = activity?.findViewById<CustomizableCardView>(R.id.cmakeCardHolder)

    val listedVersions = GeneralFileUtils.listDirsInDirectory(CMAKE_DIR)
    val availableVersions = listedVersions.map { it.name }.sorted()

    val statusText: String
    val color: Int
    val removeBtn = (context as? android.app.Activity)?.findViewById<View>(removeButtonId)

    when {
      availableVersions.isEmpty() -> {
        statusText = context.getString(R.string.cfg_not_installed)
        color = Color.RED
        removeBtn?.visibility = View.GONE
      }
      availableVersions.size == 1 -> {
        statusText = "${availableVersions.first()}"
        color = if (isDarkTheme) Color.GREEN else Color.rgb(0, 75, 0)
        removeBtn?.visibility = View.VISIBLE
      }
      availableVersions.size == 2 -> {
        statusText = "${availableVersions.joinToString(" & ")}"
        color = if (isDarkTheme) Color.GREEN else Color.rgb(0, 75, 0)
        removeBtn?.visibility = View.VISIBLE
      }
      else -> {
        statusText =
            context.getString(
                R.string.cfg_version_range,
                availableVersions.first(),
                availableVersions.last(),
                availableVersions.size,
            )
        color = if (isDarkTheme) Color.GREEN else Color.rgb(0, 75, 0)
        removeBtn?.visibility = View.VISIBLE
      }
    }

    val fullText = context.getString(R.string.cfg_installed_cmake_version, statusText)
    val spannableString = SpannableString(fullText)

    val startIndex = fullText.indexOf(statusText)
    if (startIndex != -1) {
      val endIndex = startIndex + statusText.length
      spannableString.setSpan(
          ForegroundColorSpan(color),
          startIndex,
          endIndex,
          SpannableString.SPAN_EXCLUSIVE_EXCLUSIVE,
      )
    }

    cardHolder?.setCardSummary(spannableString)
  }

  override fun onRemoveClick() {
    val listedVersions = GeneralFileUtils.listDirsInDirectory(CMAKE_DIR)
    val availableVersions = listedVersions.map { it.name }.sorted()

    when {
      availableVersions.isEmpty() -> {
        Toast.makeText(context, context.getString(R.string.cfg_no_cmake_to_remove), Toast.LENGTH_SHORT).show()
      }
      availableVersions.size == 1 -> {
        removeCmakeVersion(availableVersions.first())
      }
      else -> {
        showVersionSelectionDialog(
            title = context.getString(R.string.cfg_select_cmake_to_remove),
            versions = availableVersions,
            onVersionSelected = { selectedVersion -> removeCmakeVersion(selectedVersion) },
        )
      }
    }
  }

  override fun onReinstallClick() {
    // Get the version from the dropdown in IDEConfigurations
    val activity = context as? IDEConfigurations
    val cmakeDropdown =
        activity?.findViewById<android.widget.AutoCompleteTextView>(R.id.cmake_dropdown)
    val selection = cmakeDropdown?.text?.toString()?.trim()
    val optional = CMakeOptionalInstaller.VERSION
    if (selection == context.getString(R.string.cfg_cmake_optional_version, optional)) {
      installOptionalVersion(optional)
    } else if (selection != null && selection.matches(Regex("""\d+\.\d+\.\d+"""))) {
      initializeAcs("android-cmake", selection)
    } else {
      flashError(R.string.cfg_select_cmake_first)
    }
  }

  private fun installOptionalVersion(version: String) {
    MaterialAlertDialogBuilder(context)
        .setTitle(context.getString(R.string.acs_install_title))
        .setMessage(context.getString(R.string.cfg_cmake_optional_install, version))
        .setPositiveButton(R.string.btn_proceed_str) { _, _ ->
          flashProgress(configure = {
            message(context.getString(R.string.cfg_downloading_version, "CMake $version"))
          }) { progress ->
            lifecycleScope.launch {
              var lastOutput = ""
              val installed = try {
                CMakeOptionalInstaller.install(context) { lastOutput = it }
              } finally {
                progress.dismiss()
              }
              if (installed) {
                flashSuccess(R.string.cfg_install_complete)
                updateStatus()
              } else {
                flashError(context.getString(R.string.cfg_install_failed, lastOutput))
              }
            }
          }
        }
        .setNegativeButton(R.string.cancel, null)
        .show()
  }

  override fun initialize() {
    // Initialize CMake if needed
  }

  override fun cleanup() {
    // Cleanup CMake resources if needed
  }

  private fun removeCmakeVersion(version: String) {
    val utils = IDEUtils()
    MaterialAlertDialogBuilder(context)
        .setTitle(R.string.cfg_remove_cmake)
        .setMessage(context.getString(R.string.cfg_remove_cmake_message, version))
        .setPositiveButton(R.string.cfg_remove) { _, _ ->
          lifecycleScope.launch {
            val removed = if (CMakeOptionalInstaller.isManaged(version)) {
              CMakeOptionalInstaller.uninstall()
            } else {
              withContext(Dispatchers.IO) { utils.deleteCMake(context, version) }
            }
            val message = if (removed) R.string.cfg_cmake_removed else R.string.cfg_cmake_remove_failed
            Toast.makeText(context, context.getString(message, version), Toast.LENGTH_SHORT).show()
            if (removed) updateStatus()
          }
        }
        .setNegativeButton(R.string.cancel) { dialog, _ -> dialog.dismiss() }
        .create()
        .show()
  }

  private fun showVersionSelectionDialog(
      title: String,
      versions: List<String>,
      onVersionSelected: (String) -> Unit,
  ) {
    MaterialAlertDialogBuilder(context)
        .setTitle(title)
        .setItems(versions.toTypedArray()) { dialog, which ->
          val selectedVersion = versions[which]
          onVersionSelected(selectedVersion)
          dialog.dismiss()
        }
        .setNegativeButton(R.string.cancel) { dialog, _ -> dialog.dismiss() }
        .create()
        .show()
  }

  private fun initializeAcs(packageId: String, version: String) {
    showErrorDialog(
        ctx = context,
        title = context.getString(R.string.acs_install_title),
        message = context.getString(R.string.acs_ask_install_message, version),
        negativeBtnTitle = context.getString(R.string.btn_proceed_str),
        onNegativeClick = {
          val cpuArch = getCpuArchitecture()
          if (!listOf("armeabi-v7a", "arm64-v8a", "x86_64").contains(cpuArch)) {
            flashError(context.getString(R.string.cfg_unsupported_arch, cpuArch))
            return@showErrorDialog
          }

          val architecture: AcsCommandInterface.Architecture =
              when (cpuArch) {
                "armeabi-v7a" -> AcsCommandInterface.Architecture.ARM_V7A
                "arm64-v8a" -> AcsCommandInterface.Architecture.ARM64_V8A
                "x86_64" -> AcsCommandInterface.Architecture.X86_64
                else -> throw IllegalStateException("This should never happen")
              }

          flashProgress(configure = { message(context.getString(R.string.cfg_getting_package_info)) }) { infoFlashbar ->
            lifecycleScope.launch(Dispatchers.Main) {
              try {
                val filenameResult =
                    withContext(Dispatchers.IO) {
                      AcsCommandInterface.getPackageField(
                          manifestUrl = AcsProvider.getManifestUrl,
                          architecture = architecture,
                          packageId = packageId,
                          field = AcsCommandInterface.ManifestField.FILENAME,
                          version = version,
                      )
                    }

                infoFlashbar.dismiss()

                if (!filenameResult.success) {
                  flashError(context.getString(R.string.cfg_get_filename_failed, filenameResult.errorOutput))
                  return@launch
                }

                val filename = filenameResult.output.trim()
                if (filename.isEmpty()) {
                  flashError(R.string.cfg_empty_filename)
                  return@launch
                }

                flashProgress(configure = { message(context.getString(R.string.cfg_downloading_version, version)) }) { downloadFlashbar
                  ->
                  lifecycleScope.launch(Dispatchers.IO) {
                    try {
                      val downloadResult =
                          AcsProvider.acsRunner(
                              packageId = packageId,
                              artifactVersion = version,
                              arch = architecture,
                          )

                      withContext(Dispatchers.Main) {
                        downloadFlashbar.dismiss()

                        if (downloadResult.output.contains("successfully", ignoreCase = true)) {
                          val successFlash = flashSuccess(context.getString(R.string.cfg_download_success))

                          lifecycleScope.launch(Dispatchers.IO) {
                            delay(1000)
                            withContext(Dispatchers.Main) { successFlash?.dismiss() }

                            withContext(Dispatchers.Main) {
                              flashProgress(configure = { message(context.getString(R.string.cfg_extracting_version, version)) }) {
                                  extractFlashbar ->
                                lifecycleScope.launch(Dispatchers.IO) {
                                  try {
                                    val installer = IPackageInstaller()
                                    val archiveFile = File(ACS_DIR, filename)

                                    // Extract directly to CMAKE_DIR
                                    installer.extractXzArchive(
                                        archiveFile.absolutePath,
                                        CMAKE_DIR.absolutePath,
                                    )

                                    withContext(Dispatchers.Main) {
                                      extractFlashbar.dismiss()
                                      flashSuccess(R.string.cfg_install_complete)
                                      updateStatus()
                                    }
                                  } catch (e: Exception) {
                                    withContext(Dispatchers.Main) {
                                      extractFlashbar.dismiss()
                                      flashError(context.getString(R.string.cfg_install_failed, e.message))
                                      android.util.Log.e("ICMake", "Extraction error", e)
                                    }
                                  }
                                }
                              }
                            }
                          }
                        } else {
                          showErrorDialog(
                              ctx = context,
                              title = context.getString(R.string.cfg_download_failed_title),
                              message =
                                  context.getString(
                                      R.string.cfg_package_verify_failed,
                                      downloadResult.output,
                                      downloadResult.errorOutput,
                                  ),
                              negativeBtnTitle = context.getString(R.string.common_ok),
                          )
                        }
                      }
                    } catch (e: Exception) {
                      withContext(Dispatchers.Main) {
                        downloadFlashbar.dismiss()
                        flashError(context.getString(R.string.cfg_download_failed, e.message))
                        e.printStackTrace()
                      }
                    }
                  }
                }
              } catch (e: Exception) {
                infoFlashbar.dismiss()
                flashError(context.getString(R.string.cfg_get_package_info_failed, e.message))
                e.printStackTrace()
              }
            }
          }
        },
    )
  }

  private fun getInstalledCMakeVersions(): List<String> {
    return GeneralFileUtils.listDirsInDirectory(CMAKE_DIR).map { it.name }.sorted()
  }

  private fun getCMakeVersion(): String {
    val versions = getInstalledCMakeVersions()
    return versions.lastOrNull() ?: "3.31.6"
  }
}
