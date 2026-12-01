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
import java.io.IOException
import java.security.KeyStore
import java.security.PrivateKey
import org.bouncycastle.jce.provider.BouncyCastleProvider

/**
 * 在进程内把密钥库重编码成另一种格式（PKCS#12 ↔ BKS）。
 *
 * 用于两件事：
 * 1. **生成 BKS**：keytool 能生成 PKCS#12，但不带 BouncyCastle 的 JDK 不认 BKS
 *    （真机实测 `keytool -storetype BKS` 报 `KeyStoreException: BKS not found`）；
 *    应用本身依赖完整版 bcprov（SSH 的 X25519 需要），可以直接写 BKS。
 * 2. **构建签名**：Gradle 的 JDK 同样不认 BKS，所以 BKS 条目会同时保留一份 PKCS#12
 *    副本（`<id>.build.p12`）交给 AGP；副本丢失时也能从 BKS 重新生成。
 *
 * 证书链与私钥原样搬过去，只有容器格式变化。
 */
object KeystoreConverter {

  private val provider = BouncyCastleProvider()

  /**
   * 把 [source]（[sourceType] 格式）里的 [alias] 重编码进 [target]（[targetType] 格式）。
   *
   * @throws IOException 源文件不存在、别名/私钥/证书链缺失或写出失败
   */
  fun convert(
      source: File,
      sourceType: String,
      target: File,
      targetType: String,
      storePassword: CharArray,
      alias: String,
      keyPassword: CharArray,
  ) {
    if (!source.isFile) {
      throw IOException("找不到密钥库：${source.absolutePath}")
    }
    val src = KeyStore.getInstance(sourceType, provider)
    try {
      source.inputStream().use { src.load(it, storePassword) }
    } catch (e: Exception) {
      throw IOException("读取 ${source.name} 失败：${e.message}", e)
    }
    val key =
        src.getKey(alias, keyPassword) as? PrivateKey
            ?: throw IOException("密钥库 ${source.name} 里没有别名 $alias 的私钥")
    val chain =
        src.getCertificateChain(alias)
            ?: throw IOException("密钥库 ${source.name} 里没有别名 $alias 的证书链")

    val dst = KeyStore.getInstance(targetType, provider)
    dst.load(null, null)
    dst.setKeyEntry(alias, key, keyPassword, chain)
    target.parentFile?.mkdirs()
    try {
      target.outputStream().use { dst.store(it, storePassword) }
    } catch (e: Exception) {
      target.delete()
      throw IOException("写出 ${target.name} 失败：${e.message}", e)
    }
  }
}
