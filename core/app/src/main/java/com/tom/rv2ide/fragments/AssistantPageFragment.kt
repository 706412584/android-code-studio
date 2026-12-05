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

package com.tom.rv2ide.fragments

import android.os.Bundle
import android.view.LayoutInflater
import android.view.View
import android.view.ViewGroup
import androidx.fragment.app.Fragment
import androidx.fragment.app.viewModels
import androidx.lifecycle.lifecycleScope
import com.tom.rv2ide.R
import com.tom.rv2ide.artificial.agent.FloatingAssistantView
import com.tom.rv2ide.artificial.agent.host.ActivityHost
import com.tom.rv2ide.preferences.internal.GeneralPreferences
import com.tom.rv2ide.services.AssistantOverlayService
import com.tom.rv2ide.viewmodel.MainViewModel
import java.io.File

/** 主页内联助手：复用共享会话，仅在当前页面可见时接管回调。 */
class AssistantPageFragment : Fragment() {

  private val viewModel by viewModels<MainViewModel>(ownerProducer = { requireActivity() })
  private var assistant: FloatingAssistantView? = null
  private var overlaySuppression: String? = null

  override fun onCreateView(
      inflater: LayoutInflater,
      container: ViewGroup?,
      savedInstanceState: Bundle?,
  ): View = inflater.inflate(R.layout.fragment_assistant_page, container, false)

  override fun onViewCreated(view: View, savedInstanceState: Bundle?) {
    super.onViewCreated(view, savedInstanceState)
    viewModel.currentScreen.observe(viewLifecycleOwner) {
      if (isResumed) syncVisibility()
    }
  }

  override fun onResume() {
    super.onResume()
    syncVisibility()
  }

  private fun syncVisibility() {
    if (viewModel.currentScreen.value != MainViewModel.SCREEN_AI) {
      closePage()
      return
    }
    if (overlaySuppression == null) {
      AssistantOverlayService.collapsePanel()
      overlaySuppression = AssistantOverlayService.acquireUiSuppression("main-assistant-page")
    }
    // 容器常驻但主页不可见时不创建助手，避免启动时抢走其他宿主的会话回调。
    val panel = assistant ?: FloatingAssistantView(
        ActivityHost(requireContext(), viewLifecycleOwner.lifecycleScope, requireView() as ViewGroup),
        FloatingAssistantView.Mode.INLINE,
        viewModel.assistantOrchestrator,
    ).also {
      it.onCollapseToHome = {
        viewModel.setScreen(MainViewModel.SCREEN_MAIN, back = true)
      }
      it.attach()
      it.setWorkspace(currentWorkspace())
      it.workspaceProvider = { currentWorkspace() }
      assistant = it
    }
    panel.open()
  }

  fun dismissConversationPanel(): Boolean = assistant?.dismissConversationPanel() == true

  private fun closePage() {
    assistant?.let { if (it.isOpen) it.close() }
    AssistantOverlayService.releaseUiSuppression(overlaySuppression)
    overlaySuppression = null
  }

  override fun onPause() {
    closePage()
    super.onPause()
  }

  override fun onDestroyView() {
    closePage()
    assistant?.dispose()
    assistant = null
    super.onDestroyView()
  }

  private fun currentWorkspace(): File? {
    val path = GeneralPreferences.lastOpenedProject
    if (path.isEmpty() || path == GeneralPreferences.NO_OPENED_PROJECT) return null
    return File(path).takeIf { it.isDirectory }
  }
}
