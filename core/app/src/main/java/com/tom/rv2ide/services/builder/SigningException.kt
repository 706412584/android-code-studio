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

package com.tom.rv2ide.services.builder

import android.content.Context
import androidx.annotation.StringRes

/**
 * 签名管理器能预期的失败（密码错误、密钥库读不出来等）。
 *
 * 带的是字符串资源而不是拼好的文案：抛出它的逻辑都在后台线程里、与语言无关，
 * 文案由界面在显示时按当前语言取。
 */
class SigningException(@StringRes val messageRes: Int, vararg val args: Any) : Exception() {

  fun message(context: Context): String = context.getString(messageRes, *args)
}
