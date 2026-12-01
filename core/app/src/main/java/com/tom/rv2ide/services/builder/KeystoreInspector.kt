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
import java.io.IOException
import java.security.GeneralSecurityException
import java.security.KeyStore
import java.security.KeyStoreException
import java.security.MessageDigest
import java.security.cert.X509Certificate

/** 证书指纹，冒号分隔的大写十六进制，与 keytool / apksigner 的输出格式一致。 */
data class CertificateFingerprints(val sha1: String, val sha256: String)

/**
 * 在进程内读密钥库：打开、列出能签名的条目、校验私钥密码、取证书指纹。
 *
 * 只对签名管理器自己产出的 PKCS#12 有把握。导入别人的密钥库时先试这里，读不了再走
 * [KeystoreImporter]（keytool）：Android 的加密提供者随版本不同，读得了 JKS 与新的
 * PKCS#12 加密算法与否没有保证，而构建用的 JDK 一定读得了自己那套工具产出的格式。
 */
object KeystoreInspector {

  const val PKCS12 = "PKCS12"
  const val JKS = "JKS"
  const val BKS = "BKS"

  /** 生成时可选的全部格式，顺序即界面顺序；PKCS#12 是默认。 */
  val FORMATS = listOf(PKCS12, JKS, BKS)

  /** JKS 文件头。桌面 JDK 的 PKCS#12 实现能透明读 JKS，不看文件头就会把它报成 PKCS#12。 */
  private val JKS_MAGIC = byteArrayOf(0xFE.toByte(), 0xED.toByte(), 0xFE.toByte(), 0xED.toByte())

  /**
   * 依次尝试的类型。Android 运行时不一定带 JKS，所以每种类型单独容错；
   * PKCS#12 排第一，免得 JDK 自带的 JKS 实现（它也能透明读 PKCS#12）把类型报错。
   */
  private val PROBE_ORDER = listOf(PKCS12, JKS, BKS)

  /** 打开后的密钥库。 */
  class Loaded internal constructor(val type: String, private val keyStore: KeyStore) {

    /** 含私钥的条目；纯证书条目签不了包，不列出。 */
    val aliases: List<String> =
        keyStore.aliases().asSequence().filter { keyStore.isKeyEntry(it) }.toList()

    fun certificate(alias: String): X509Certificate =
        keyStore.getCertificate(alias) as? X509Certificate
            ?: throw SigningException(R.string.signing_error_certificate_missing, alias)

    /** 能用 [keyPassword] 取到私钥才算通过；取不到不区分原因，交给调用方再问一次密码。 */
    fun canUseKey(alias: String, keyPassword: CharArray): Boolean =
        try {
          keyStore.getKey(alias, keyPassword) != null
        } catch (e: GeneralSecurityException) {
          false
        }
  }

  /**
   * 打开密钥库。密码错误、文件不是密钥库、类型都不支持时抛 [SigningException]——这几种情况
   * 在 API 上都是同一个 IOException，无法可靠区分，所以合并成一条提示。
   */
  fun load(file: File, storePassword: CharArray, storeType: String? = null): Loaded {
    if (!file.isFile) {
      throw SigningException(R.string.signing_error_file_missing, file.name)
    }
    val candidates = (listOfNotNull(storeType) + PROBE_ORDER).distinct()
    for (type in candidates) {
      // BKS 在部分运行时里只有系统裁剪版 BC 认识；应用自带完整版 bcprov（SSH 用），
      // 系统提供者读不了时再用它试一次。
      val providers =
          if (type.equals(BKS, ignoreCase = true)) {
            listOf<Pair<String, java.security.Provider?>>(type to null, type to bcProvider())
          } else {
            listOf(type to null)
          }
      for ((candidate, provider) in providers) {
        try {
          val keyStore =
              if (provider == null) {
                KeyStore.getInstance(candidate)
              } else {
                KeyStore.getInstance(candidate, provider)
              }
          file.inputStream().use { keyStore.load(it, storePassword) }
          return Loaded(actualType(file, candidate), keyStore)
        } catch (e: KeyStoreException) {
          // 当前运行时没有这种类型，换下一种。
        } catch (e: IOException) {
          // 密码错误，或文件不是这种格式：换下一种再试。
        } catch (e: GeneralSecurityException) {
          // 同上。
        }
      }
    }
    throw SigningException(R.string.signing_error_password_or_format)
  }

  fun fingerprints(certificate: X509Certificate): CertificateFingerprints {
    val encoded = certificate.encoded
    return CertificateFingerprints(
        sha1 = hex(MessageDigest.getInstance("SHA-1").digest(encoded)),
        sha256 = hex(MessageDigest.getInstance("SHA-256").digest(encoded)),
    )
  }

  fun hex(bytes: ByteArray): String = bytes.joinToString(":") { "%02X".format(it) }

  private fun bcProvider(): java.security.Provider =
      org.bouncycastle.jce.provider.BouncyCastleProvider()

  private fun actualType(file: File, loadedAs: String): String {
    if (loadedAs != PKCS12) {
      return loadedAs
    }
    val header = ByteArray(JKS_MAGIC.size)
    val read = file.inputStream().use { it.read(header) }
    return if (read == JKS_MAGIC.size && header.contentEquals(JKS_MAGIC)) "JKS" else loadedAs
  }
}
