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

package com.tom.rv2ide.experimental.assetstudio.m3icons

import android.content.Context
import com.tom.rv2ide.utils.ReleaseAssets
import java.io.File
import java.io.IOException
import java.io.InputStream

/**
 * Material 图标库，图标选择器的数据源。
 *
 * 图标库不随 APK 打包：第一次打开图标选择器时才下载（约 2.5 MiB，需要联网），按钉死的 sha256
 * 校验后放在应用数据目录，之后离线可用。
 */
object M3IconCatalog {

    private fun target(context: Context): File =
        File(context.filesDir, "m3icons/${ReleaseAssets.M3_ICONS.fileName}")

    /** 图标库是否已在本地。 */
    fun isInstalled(context: Context): Boolean = target(context).isFile

    /** 确保图标库已在本地；不在时下载。 */
    @Throws(IOException::class)
    fun ensureInstalled(context: Context): File =
        ReleaseAssets.ensure(ReleaseAssets.M3_ICONS, target(context), null, null)

    /** 打开图标库（zip）；不在时先下载。 */
    @Throws(IOException::class)
    fun open(context: Context): InputStream = ensureInstalled(context).inputStream()
}
