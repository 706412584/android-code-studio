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

import com.tom.rv2ide.R
import java.io.File
import java.security.cert.CertificateFactory
import java.security.cert.X509Certificate

/**
 * 用 JDK 自带的 `keytool` 读别人的密钥库并转成 PKCS#12。
 *
 * [KeystoreInspector] 在进程内读不了时走这里：构建用的 JDK 一定认得自己那套工具产出的格式，
 * 转出来的 PKCS#12 之后在哪个运行时里都打得开。密码同样只经环境变量传递。
 */
object KeystoreImporter {

  const val STORE_PASSWORD_ENV = "ACS_IMPORT_STORE_PASSWORD"
  const val KEY_PASSWORD_ENV = "ACS_IMPORT_KEY_PASSWORD"
  const val NEW_PASSWORD_ENV = "ACS_IMPORT_NEW_PASSWORD"

  /** keytool 的提示按系统语言本地化；要解析它的输出，先把语言钉成英文。 */
  private val ENGLISH = listOf("-J-Duser.language=en", "-J-Duser.country=US")

  private val ALIAS_LINE = Regex("^Alias name:\\s*(\\S.+)$")
  private val ENTRY_TYPE_LINE = Regex("^Entry type:\\s*(\\S+)")
  private const val PRIVATE_KEY_ENTRY = "PrivateKeyEntry"
  private const val PEM_BEGIN = "-----BEGIN CERTIFICATE-----"
  private const val PEM_END = "-----END CERTIFICATE-----"

  /**
   * 列出能用来签名的条目（带私钥的）。密码错误或格式读不了时抛 [SigningException]。
   * 读不出来的原因在退出码上分不开，统一按「密码或格式」报。
   */
  fun listAliases(
      keytool: File,
      environment: Map<String, String>,
      source: File,
      storePassword: CharArray,
  ): List<String> {
    val arguments =
        ENGLISH +
            listOf(
                "-list", "-v",
                "-keystore", source.absolutePath,
                "-storepass:env", STORE_PASSWORD_ENV,
            )
    val result =
        JdkToolRunner.run(keytool, environment + (STORE_PASSWORD_ENV to String(storePassword)), arguments)
    if (!result.isOk) {
      throw SigningException(R.string.signing_error_password_or_format)
    }
    return privateKeyEntries(result.output)
  }

  /**
   * 取出 [alias] 的证书，同样是进程内读不了密钥库时的退路：让 keytool 导成 PEM，再解析证书。
   * 输出里只认 PEM 那一段（JKS 一类的库会先在输出里打一段提示）；失败按 [describeFailure] 归类。
   */
  fun exportCertificate(
      keytool: File,
      environment: Map<String, String>,
      source: File,
      storePassword: CharArray,
      alias: String,
  ): X509Certificate {
    val arguments =
        ENGLISH +
            listOf(
                "-exportcert", "-rfc",
                "-keystore", source.absolutePath,
                "-storepass:env", STORE_PASSWORD_ENV,
                "-alias", alias,
            )
    val result =
        JdkToolRunner.run(keytool, environment + (STORE_PASSWORD_ENV to String(storePassword)), arguments)
    if (!result.isOk) {
      throw describeFailure(result)
    }
    val begin = result.output.indexOf(PEM_BEGIN)
    val end = result.output.indexOf(PEM_END, begin.coerceAtLeast(0))
    if (begin < 0 || end < 0) {
      throw SigningException(R.string.signing_error_certificate_missing, alias)
    }
    val pem = result.output.substring(begin, end + PEM_END.length)
    return CertificateFactory.getInstance("X.509").generateCertificate(pem.byteInputStream()) as X509Certificate
  }

  /**
   * 把 [source] 里的 [alias] 这一条转存成新的 PKCS#12 密钥库 [target]，库密码与私钥密码
   * 统一成 [password]。密钥密码不对时失败，并清掉写了一半的文件。
   */
  fun convert(
      keytool: File,
      environment: Map<String, String>,
      source: File,
      storePassword: CharArray,
      alias: String,
      keyPassword: CharArray,
      target: File,
      password: CharArray,
  ): ToolResult {
    target.parentFile?.mkdirs()
    val secrets =
        mapOf(
            STORE_PASSWORD_ENV to String(storePassword),
            KEY_PASSWORD_ENV to String(keyPassword),
            NEW_PASSWORD_ENV to String(password),
        )
    val arguments =
        ENGLISH +
            listOf(
                "-importkeystore",
                "-srckeystore", source.absolutePath,
                "-srcstorepass:env", STORE_PASSWORD_ENV,
                "-srcalias", alias,
                "-srckeypass:env", KEY_PASSWORD_ENV,
                "-destkeystore", target.absolutePath,
                "-deststoretype", KeystoreInspector.PKCS12,
                "-deststorepass:env", NEW_PASSWORD_ENV,
                "-destkeypass:env", NEW_PASSWORD_ENV,
                "-destalias", alias,
                "-noprompt",
            )
    val result = JdkToolRunner.run(keytool, environment + secrets, arguments)
    if (!result.isOk) {
      target.delete()
    }
    return result
  }

  /** 把 keytool 的失败归成用户看得懂的两类；其余原因把输出截短后原样带回。 */
  fun describeFailure(result: ToolResult): SigningException {
    val output = result.output
    return when {
      // JKS 的私钥密码不对是这一句；PKCS#12 的库密码不对也落在这里。
      output.contains("Password verification failed") || output.contains("Cannot recover key") ->
          SigningException(R.string.signing_error_key_password)
      output.contains("password was incorrect") ||
          output.contains("password incorrect") ||
          output.contains("Keystore was tampered with") ->
          SigningException(R.string.signing_error_password_or_format)
      else -> SigningException(R.string.signing_error_tool_failed, result.exitCode, output.trim().take(600))
    }
  }

  /**
   * 从 `keytool -list -v` 的输出里取私钥条目。每个条目依次写出
   * `Alias name: x` 与 `Entry type: PrivateKeyEntry`，只认配对出现的那一组。
   */
  internal fun privateKeyEntries(output: String): List<String> {
    val aliases = mutableListOf<String>()
    var pending: String? = null
    for (line in output.lineSequence()) {
      val alias = ALIAS_LINE.find(line)?.groupValues?.get(1)
      if (alias != null) {
        pending = alias.trim()
        continue
      }
      val type = ENTRY_TYPE_LINE.find(line)?.groupValues?.get(1)
      if (type != null && pending != null) {
        if (type == PRIVATE_KEY_ENTRY) {
          aliases += pending
        }
        pending = null
      }
    }
    return aliases
  }
}
