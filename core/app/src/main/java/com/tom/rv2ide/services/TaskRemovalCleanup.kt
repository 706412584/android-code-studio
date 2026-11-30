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

package com.tom.rv2ide.services

import android.app.Service
import androidx.core.app.NotificationManagerCompat

/**
 * 用户把 ACS 从最近任务里划掉时的统一收尾：摘掉前台通知、清空本应用全部通知并停止服务。
 *
 * <p><b>为什么需要</b>：服务默认 `stopWithTask=false`，划掉任务**不会**停止服务。
 * 悬浮助手（[AssistantOverlayService]）这类 `setOngoing(true)` 的前台服务会带着一条
 * 常驻通知无限期留在通知栏，但应用的任务其实已经不存在了——用户划掉的语义就是「关掉」。
 *
 * <p><b>顺序</b>：先 [Service.stopForeground] 再 [Service.stopSelf]。实测黑鲨 Android 10
 * 上只调 `stopSelf()` 时，前台通知会一直留到服务真正销毁才收（见
 * [AgentRunService] 停止分支的同类注释）。`cancelAll()` 顺带清掉非前台的一次性通知
 * （AI 运行完成、构建结果等）。
 *
 * <p>悬浮窗视图的摘除由 [AssistantOverlayService.onDestroy] 负责，`stopSelf()` 会触发它。
 */
internal fun Service.cleanupOnTaskRemoved() {
  try {
    stopForeground(Service.STOP_FOREGROUND_REMOVE)
  } catch (t: Throwable) {
    // 服务还没进入前台（启动即失败、被立即停止）时 stopForeground 可能抛异常；
    // 这种情况下通知本来就不存在，忽略即可。
  }
  try {
    NotificationManagerCompat.from(this).cancelAll()
  } catch (t: Throwable) {
    // 通知服务异常不能把任务移除路径搞崩。
  }
  stopSelf()
}
