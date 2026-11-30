/*
 * This file is part of AndroidCodeStudio.
 *
 * AndroidCodeStudio is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * AndroidCodeStudio is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General Public License
 * along with AndroidCodeStudio.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.artificial.agent.tool.u2;

import android.content.Context;
import com.tom.rv2ide.utils.ReleaseAssets;
import java.io.File;
import java.io.IOException;

/**
 * 把 u2.jar 放到设备外部私有目录，供 Shizuku 启动的 server 加载。
 *
 * <p>jar 不随 APK 打包，而是作为可选组件在第一次要用时下载（{@link ReleaseAssets#U2_JAR}），
 * 按钉死的 sha256 校验后才落位，所以需要联网。
 *
 * <p><b>为什么必须是 externalFilesDir 而不是 filesDir</b>：Shizuku 启动的进程
 * （shell uid 2000 / root）读不到 app 内部私有目录（{@code /data/data/<pkg>/files/}
 * 是 {@code drwx------}）；而外部私有目录 {@code /sdcard/Android/data/<pkg>/files/}
 * 的读取权限由挂载层 + 进程组集（{@code sdcard_rw}）决定，adb 启动的 shell 进程
 * 实测可读（黑鲨实测，2026-10-12）。
 *
 * <p><b>为什么不做 chmod</b>：{@code /sdcard}（sdcardfs）上 chmod 完全无效——
 * 实测 {@code chmod 777} 后 stat 仍是 {@code 660}；权限由挂载层控制。
 *
 * <p>对账策略：文件存在且 sha256 匹配即复用，否则重新下载。sha256 而不是大小/时间戳——
 * jar 更新后必须让设备侧加载新版本，静默用旧版本会让「升级了却没生效」难以排查。
 */
final class U2JarInstaller {

  private U2JarInstaller() {}

  /**
   * 确保 jar 已在目标位置。
   *
   * @return 目标文件；失败返回 null（原因由调用方结合 {@link #lastError()} 报告）
   */
  static File install(Context context) {
    File base = context.getExternalFilesDir(null);
    if (base == null) {
      // 存储未挂载（USB 挂载到 PC 等）——明确失败，而不是退回读不到的 filesDir。
      lastError = "外部存储不可用（getExternalFilesDir 为 null）";
      return null;
    }
    File jar = new File(new File(base, "u2"), ReleaseAssets.U2_JAR.fileName);
    try {
      return ReleaseAssets.ensure(ReleaseAssets.U2_JAR, jar, null, null);
    } catch (IOException | RuntimeException e) {
      lastError = "下载 " + ReleaseAssets.U2_JAR.fileName + " 失败（首次使用界面自动化需要联网）："
          + e.getMessage();
      return null;
    }
  }

  /** 最近一次 install 失败的原因；成功时为空串。 */
  private static volatile String lastError = "";

  static String lastError() {
    return lastError;
  }
}
