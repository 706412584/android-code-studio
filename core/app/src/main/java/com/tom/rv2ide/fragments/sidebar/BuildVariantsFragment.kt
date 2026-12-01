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

package com.tom.rv2ide.fragments.sidebar

import android.content.Intent
import android.os.Bundle
import android.util.TypedValue
import android.view.View
import android.widget.LinearLayout
import android.widget.RadioButton
import android.widget.RadioGroup
import android.widget.TextView
import android.widget.Toast
import androidx.appcompat.app.AlertDialog
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import androidx.recyclerview.widget.DividerItemDecoration
import com.google.android.material.dialog.MaterialAlertDialogBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.activities.SigningManagerActivity
import com.tom.rv2ide.activities.editor.ProjectHandlerActivity
import com.tom.rv2ide.adapters.BuildVariantsAdapter
import com.tom.rv2ide.databinding.FragmentBuildVariantsBinding
import com.tom.rv2ide.fragments.EmptyStateFragment
import com.tom.rv2ide.services.builder.SigningStore
import com.tom.rv2ide.tooling.api.models.BuildVariantInfo
import com.tom.rv2ide.viewmodel.BuildVariantsViewModel
import com.tom.rv2ide.viewmodel.EditorViewModel
import com.tom.rv2ide.utils.GradleFileWriter
import com.tom.rv2ide.projects.IProjectManager
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext

/**
 * A fragment to show the list of Android modules and its build variants.
 *
 * @author Akash Yadav
 */
class BuildVariantsFragment :
    EmptyStateFragment<FragmentBuildVariantsBinding>(FragmentBuildVariantsBinding::inflate) {

  private val variantsViewModel by
      viewModels<BuildVariantsViewModel>(ownerProducer = { requireActivity() })

  private val editorViewModel by viewModels<EditorViewModel>(ownerProducer = { requireActivity() })

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    variantsViewModel._buildVariants.observe(viewLifecycleOwner) {
      populateRecyclerView()
      updateButtonStates(variantsViewModel.updatedBuildVariants)
    }

    variantsViewModel._updatedBuildVariants.observe(viewLifecycleOwner) { updatedVariants ->
      updateButtonStates(updatedVariants)
    }

    editorViewModel._isBuildInProgress.observe(viewLifecycleOwner) {
      updateButtonStates(variantsViewModel.updatedBuildVariants)
    }

    editorViewModel._isInitializing.observe(viewLifecycleOwner) {
      updateButtonStates(variantsViewModel.updatedBuildVariants)
    }

    binding.apply.setOnClickListener { 
        val activity = activity as? ProjectHandlerActivity ?: return@setOnClickListener
        val projectManager = IProjectManager.getInstance()
        val projectDir = projectManager.projectDir
        
        variantsViewModel.updatedBuildVariants.values.forEach { variantInfo ->
            val moduleDir = File(projectDir, variantInfo.projectPath.replace(":", File.separator))
            GradleFileWriter.updateModuleBuildGradle(
                moduleDir,
                variantInfo.versionName,
                variantInfo.versionCode,
                variantInfo.minSdk,
                variantInfo.targetSdk,
                variantInfo.compileSdk
            )
        }
        
        activity.initializeProject()
    }

    binding.discard.setOnClickListener {
      variantsViewModel.resetUpdatedSelections()
      populateRecyclerView()
    }

    binding.variantsList.addItemDecoration(
        DividerItemDecoration(requireContext(), DividerItemDecoration.VERTICAL)
    )

    binding.projectSigning.setOnClickListener { showProjectSigningDialog() }
    renderProjectSigning()

    populateRecyclerView()
  }

  // ---- 工程签名 ----

  private val signingStore: SigningStore
    get() = SigningStore.default()

  private fun currentProjectDir(): File? = IProjectManager.getInstance().projectDir

  /** 「工程签名」行的摘要：跟随全局时顺带写出全局当前用的是哪个，省得用户切去设置页确认。 */
  private fun renderProjectSigning() {
    val project = currentProjectDir() ?: return
    val library = signingStore.load()
    val choice = signingStore.projectChoice(project)
    val context = binding.root.context
    binding.projectSigningSummary.text =
        when (choice) {
          SigningStore.PROJECT_NONE -> context.getString(R.string.signing_project_none)
          null ->
              context.getString(
                  R.string.signing_project_inherit_format,
                  library.active?.name ?: context.getString(R.string.signing_project_global_none),
              )
          else ->
              library.keys.firstOrNull { it.id == choice }?.name
                  ?: context.getString(R.string.signing_project_inherit_format, context.getString(R.string.signing_project_global_none))
        }
  }

  /**
   * 单选：跟随全局 / 各个密钥库 / 不签名。选了立即生效，不走下面的「应用」——它只影响之后的构建，
   * 不需要重新初始化工程。
   */
  private fun showProjectSigningDialog() {
    val project = currentProjectDir() ?: return
    val context = requireContext()
    val library = signingStore.load()
    val choice = signingStore.projectChoice(project)
    val noGlobal = context.getString(R.string.signing_project_global_none)

    val labels = mutableListOf<String>()
    val choices = mutableListOf<String?>()
    labels += context.getString(R.string.signing_project_inherit_option_format, library.active?.name ?: noGlobal)
    choices += null
    for (key in library.keys) {
      labels += context.getString(R.string.signing_project_key_option_format, key.name, key.alias)
      choices += key.id
    }
    labels += context.getString(R.string.signing_project_none_option)
    choices += SigningStore.PROJECT_NONE

    // Material 的 AlertDialog 里 setMessage 与 setSingleChoiceItems 共用同一块内容区：
    // 同时设置时列表不显示（黑鲨实机确认，只剩说明和按钮）。这里用自定义视图把
    // 说明和单选项一起放进去；选中即生效，和「应用」无关。
    val density = context.resources.displayMetrics.density
    val content =
        LinearLayout(context).apply {
          orientation = LinearLayout.VERTICAL
          setPadding(0, 0, 0, (4 * density).toInt())
        }
    content.addView(
        TextView(context).apply {
          setText(R.string.signing_project_hint)
          setTextSize(TypedValue.COMPLEX_UNIT_SP, 13f)
          val attrs = context.obtainStyledAttributes(intArrayOf(android.R.attr.textColorSecondary))
          setTextColor(attrs.getColor(0, 0xFF666666.toInt()))
          attrs.recycle()
          setPadding(0, 0, 0, (12 * density).toInt())
        })

    lateinit var dialog: AlertDialog
    val group = RadioGroup(context).apply { orientation = LinearLayout.VERTICAL }
    labels.forEachIndexed { index, label ->
      group.addView(
          RadioButton(context).apply {
            id = View.generateViewId()
            text = label
            setOnClickListener {
              dialog.dismiss()
              setProjectSigning(choices[index])
            }
          })
    }
    val checkedIndex = choices.indexOf(choice).coerceAtLeast(0)
    (group.getChildAt(checkedIndex) as? RadioButton)?.isChecked = true
    content.addView(group)

    dialog =
        MaterialAlertDialogBuilder(context)
            .setTitle(R.string.signing_project_choose_title)
            .setView(content)
            .setNeutralButton(R.string.signing_project_manage) { _, _ ->
              startActivity(Intent(context, SigningManagerActivity::class.java))
            }
            .setNegativeButton(android.R.string.cancel, null)
            .show()
  }

  private fun setProjectSigning(choice: String?) {
    val project = currentProjectDir() ?: return
    viewLifecycleOwner.lifecycleScope.launch {
      val result = withContext(Dispatchers.IO) { runCatching { signingStore.setProjectChoice(project, choice) } }
      result
          .onSuccess { renderProjectSigning() }
          .onFailure { error ->
            Toast.makeText(
                    requireContext(),
                    requireContext().getString(R.string.signing_save_failed, error.message ?: ""),
                    Toast.LENGTH_LONG,
                )
                .show()
          }
    }
  }

  private fun updateButtonStates(updatedVariants: MutableMap<String, BuildVariantInfo>?) {
    _binding?.apply {
      val isBuilding = editorViewModel.let { it.isBuildInProgress || it.isInitializing }
      val isEnabled = updatedVariants?.isNotEmpty() == true && !isBuilding

      apply.isEnabled = isEnabled
      discard.isEnabled = isEnabled
    }
  }

  private fun populateRecyclerView() {
    _binding?.variantsList?.apply {
      this.adapter =
          BuildVariantsAdapter(variantsViewModel, variantsViewModel.buildVariants.values.toList())
      checkIsEmpty()
    }
  }
  
  /** 从签名管理页回来时全局签名可能变了，「跟随全局」的摘要要跟着更新。 */
  override fun onResume() {
    super.onResume()
    if (_binding != null) {
      renderProjectSigning()
    }
  }

  override fun onDestroy() {
    super.onDestroy()
    com.tom.rv2ide.utils.EditorSidebarActions.removeFragmentFromCache("ide.editor.sidebar.buildVariants")
  }
  
  private fun checkIsEmpty() {
    emptyStateViewModel.isEmpty.value = _binding?.variantsList?.adapter?.itemCount == 0
  }
}