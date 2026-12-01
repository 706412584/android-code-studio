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

import java.io.File

/**
 * 用 JDK 自带的 `keytool` 生成签名用的密钥库。
 *
 * 用 keytool 而不是自己拼 X.509：自签证书的生成在 Android 上只有隐藏的 BouncyCastle 类能做，
 * 而 keytool 产出的 PKCS#12 与桌面上的完全一致，构建用的 JDK（同一份 JDK 里的 `keytool`）
 * 以及 Android Studio 都能直接打开。
 */
object KeystoreGenerator {

  /** 密码经这个环境变量交给 keytool（`-storepass:env`），不出现在命令行里。 */
  const val PASSWORD_ENV = "ACS_KEYSTORE_PASSWORD"

  private val DN_PARTS = listOf("CN", "OU", "O", "L", "ST", "C")

  class Request(
      val alias: String,
      val password: String,
      val validityYears: Int,
      /** 证书主题的各个字段（CN / OU / O / L / ST / C），空的会被略过。 */
      val subject: Map<String, String>,
      /** 密钥库格式：PKCS#12（默认）/ JKS / BKS。BKS 需要应用内的 BouncyCastle 转换。 */
      val storeType: String = KeystoreInspector.PKCS12,
  ) {
    val distinguishedName: String
      get() =
          DN_PARTS
              .mapNotNull { part ->
                subject[part]?.trim()?.takeIf { it.isNotEmpty() }?.let { "$part=$it" }
              }
              .joinToString(",")
  }

  /**
   * 生成 [target]。失败时把 keytool 的输出原样带回，并清掉写了一半的文件。
   *
   * <p>PKCS#12 与 JKS 直接由 keytool 产出；BKS 先由 keytool 生成一份 PKCS#12
   * （[buildTarget]，BKS 条目留给 Gradle 用的构建副本），再用应用内的 BouncyCastle
   * 转成 BKS——JDK 自带的 keytool 不认识 BKS。
   *
   * @param environment 运行 keytool 所需的环境（PATH / LD_LIBRARY_PATH 等），密码会追加进去
   * @param buildTarget BKS 的 PKCS#12 副本；为空时放在目标旁边（由调用方决定是否保留）
   */
  fun generate(
      keytool: File,
      environment: Map<String, String>,
      target: File,
      request: Request,
      buildTarget: File? = null,
  ): ToolResult {
    val isBks = request.storeType.equals(KeystoreInspector.BKS, ignoreCase = true)
    val keytoolTarget =
        if (isBks) buildTarget ?: File(target.parentFile, target.name + ".p12") else target
    keytoolTarget.parentFile?.mkdirs()
    val arguments =
        listOf(
            "-genkeypair",
            "-keystore", keytoolTarget.absolutePath,
            "-storetype", if (isBks) KeystoreInspector.PKCS12 else request.storeType,
            "-alias", request.alias,
            "-keyalg", "RSA",
            "-keysize", "2048",
            "-validity", (request.validityYears * 365).toString(),
            "-dname", request.distinguishedName,
            "-storepass:env", PASSWORD_ENV,
            "-keypass:env", PASSWORD_ENV,
        )
    val result = JdkToolRunner.run(keytool, environment + (PASSWORD_ENV to request.password), arguments)
    if (!result.isOk) {
      target.delete()
      if (isBks) keytoolTarget.delete()
      return result
    }
    if (isBks) {
      try {
        KeystoreConverter.convert(
            keytoolTarget,
            KeystoreInspector.PKCS12,
            target,
            KeystoreInspector.BKS,
            request.password.toCharArray(),
            request.alias,
            request.password.toCharArray(),
        )
      } catch (e: Exception) {
        target.delete()
        keytoolTarget.delete()
        return ToolResult(-1, "转换为 BKS 失败：${e.message ?: e.toString()}")
      }
    }
    return result
  }
}
