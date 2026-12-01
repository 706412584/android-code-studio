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
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.io.IOException
import java.util.concurrent.atomic.AtomicInteger

/**
 * 签名管理器的操作入口：生成、导入、移除、应用。界面只负责收集参数，文件与落盘都在这里。
 *
 * [generate] / [openSource] / [import] 默认用当前 JDK 的 keytool 和它的运行环境；单测里
 * 传宿主机的，这样这几条路径不碰 [Environment] 就能在 JVM 上跑通。
 */
object SigningManager {

  private val counter = AtomicInteger()

  /** 当前 JDK 自带的 keytool；没有就生成不了（JDK 的包一般都带）。 */
  fun keytool(): File? = File(Environment.JAVA_HOME, "bin/keytool").takeIf { it.isFile }

  /** 跑 JDK 工具所需的环境，与 SDK 管理器跑 sdkmanager 时给的一致。 */
  fun toolEnvironment(): Map<String, String> =
      mapOf(
          "HOME" to Environment.HOME.absolutePath,
          "PREFIX" to Environment.PREFIX.absolutePath,
          "JAVA_HOME" to Environment.JAVA_HOME.absolutePath,
          "PATH" to listOfNotNull(Environment.BIN_DIR.absolutePath, "/system/bin").joinToString(":"),
          "LD_LIBRARY_PATH" to Environment.LIB_DIR.absolutePath,
          "TMPDIR" to Environment.TMP_DIR.absolutePath,
      )

  /**
   * 生成一个新的密钥库。之前没有应用任何签名时，新生成的这个直接成为当前签名——
   * 用户来生成密钥就是为了给 release 签名，再让他找一遍「应用」按钮没有意义。
   *
   * @param keytool 默认取当前 JDK 里的
   * @param environment 运行 keytool 所需的环境，默认见 [toolEnvironment]
   */
  fun generate(
      store: SigningStore,
      name: String,
      request: KeystoreGenerator.Request,
      keytool: File = keytool() ?: throw SigningException(R.string.signing_error_keytool_missing),
      environment: Map<String, String> = toolEnvironment(),
  ): SigningLibrary {
    val id = newId()
    val storeType = normalizeStoreType(request.storeType)
    val extension =
        when (storeType) {
          KeystoreInspector.JKS -> "jks"
          KeystoreInspector.BKS -> "bks"
          else -> "p12"
        }
    val target = File(store.dir, "$id.$extension")
    // BKS 不能在 Gradle 的 JDK 里打开：同密钥再留一份 PKCS#12 给构建用。
    val buildTarget =
        if (storeType == KeystoreInspector.BKS) File(store.dir, "$id.build.p12") else null
    val result = KeystoreGenerator.generate(keytool, environment, target, request, buildTarget)
    if (!result.isOk) {
      throw toolFailure(result)
    }
    val key =
        SigningKey(
            id = id,
            name = name,
            file = target,
            storeType = storeType,
            storePassword = request.password,
            alias = request.alias,
            keyPassword = request.password,
        )
    return add(store, key)
  }

  /** 生成/导入统一用的格式名：大小写无关，未知值按 PKCS#12。 */
  fun normalizeStoreType(type: String?): String =
      when (type?.trim()?.uppercase()) {
        KeystoreInspector.JKS -> KeystoreInspector.JKS
        KeystoreInspector.BKS -> KeystoreInspector.BKS
        else -> KeystoreInspector.PKCS12
      }

  /**
   * 构建实际读取的密钥库：BKS 条目返回同目录的 PKCS#12 副本（Gradle 的 JDK 不认 BKS）。
   *
   * <p>副本丢失（例如只把 `.bks` 备份到别的设备）时用应用内的 BouncyCastle 从 BKS 重建。
   *
   * @throws IOException 重建失败
   */
  fun buildStoreFile(key: SigningKey): File {
    if (key.storeType != KeystoreInspector.BKS) {
      return key.file
    }
    val twin = File(key.file.parentFile, "${key.id}.build.p12")
    if (!twin.isFile) {
      KeystoreConverter.convert(
          key.file,
          KeystoreInspector.BKS,
          twin,
          KeystoreInspector.PKCS12,
          key.storePassword.toCharArray(),
          key.alias,
          key.keyPassword.toCharArray(),
      )
    }
    return twin
  }

  /** 构建实际使用的 storeType：BKS 会用 PKCS#12 副本。 */
  fun buildStoreType(key: SigningKey): String =
      if (key.storeType == KeystoreInspector.BKS) KeystoreInspector.PKCS12 else key.storeType

  /**
   * 一个待导入的密钥库：已经用 [storePassword] 打开过，[aliases] 是里面能用来签名的条目。
   * 密码用完由调用方 [forgetPassword]。
   */
  class OpenSource internal constructor(
      val file: File,
      val storePassword: CharArray,
      val aliases: List<String>,
      /** IDE 进程内打开的结果；为 null 表示这个文件 IDE 进程读不了，后面都交给 keytool。 */
      private val loaded: KeystoreInspector.Loaded?,
  ) {
    /** 源文件本身就是 PKCS#12：收进来时原样复制即可，不必过一遍 keytool。 */
    val isCopyable: Boolean
      get() = loaded?.type == KeystoreInspector.PKCS12

    /**
     * 能用 [keyPassword] 取到私钥才算通过。IDE 进程读不了的文件这里总是通过——
     * 密钥密码留到转换时由 keytool 校验。
     */
    fun canUseKey(alias: String, keyPassword: CharArray): Boolean =
        loaded?.canUseKey(alias, keyPassword) ?: true

    fun forgetPassword() = storePassword.fill('\u0000')
  }

  /**
   * 打开待导入的密钥库。先在进程内试（[KeystoreInspector]），读不了就用 keytool 列条目：
   * Android 的加密提供者随版本不同，读得了 JKS 与否没有保证，而构建用的 JDK 一定读得了。
   */
  fun openSource(
      file: File,
      storePassword: CharArray,
      keytool: File = keytool() ?: throw SigningException(R.string.signing_error_keytool_missing),
      environment: Map<String, String> = toolEnvironment(),
  ): OpenSource {
    if (!file.isFile) {
      throw SigningException(R.string.signing_error_file_missing, file.name)
    }
    val loaded = runCatching { KeystoreInspector.load(file, storePassword) }.getOrNull()
    val aliases =
        loaded?.aliases
            ?: KeystoreImporter.listAliases(keytool, environment, file, storePassword)
    return OpenSource(file, storePassword, aliases, loaded)
  }

  /** [source] 里已经选定、并且校验过能取出私钥的 [alias]。 */
  class ImportRequest(
      val name: String,
      val source: OpenSource,
      val alias: String,
      val keyPassword: CharArray,
  )

  /**
   * 把 [request] 选定的那条密钥收进签名管理器，统一成 PKCS#12 存在自己的目录里。
   *
   * 源文件本身就是 PKCS#12 时原样复制（字节不变）；其余的用 keytool 转成 PKCS#12，
   * 构建用的 JDK 才读得了。收进来的永远是副本：原文件之后被删、被改，都不影响签名管理器。
   */
  fun import(
      store: SigningStore,
      request: ImportRequest,
      keytool: File = keytool() ?: throw SigningException(R.string.signing_error_keytool_missing),
      environment: Map<String, String> = toolEnvironment(),
  ): SigningLibrary {
    val source = request.source
    if (request.alias !in source.aliases) {
      throw SigningException(R.string.signing_error_key_missing, request.alias)
    }
    if (!source.canUseKey(request.alias, request.keyPassword)) {
      throw SigningException(R.string.signing_error_key_password)
    }
    val id = newId()
    val target = File(store.dir, "$id.p12")
    val password = source.storePassword.copyOf()
    // 转存出来的密钥库，私钥密码与库密码统一；原样复制的保留原来的两个密码。
    val keyPassword = if (source.isCopyable) request.keyPassword.copyOf() else password
    if (source.isCopyable) {
      try {
        source.file.copyTo(target, overwrite = false)
      } catch (e: IOException) {
        target.delete()
        throw e
      }
    } else {
      val result =
          KeystoreImporter.convert(
              keytool,
              environment,
              source.file,
              source.storePassword,
              request.alias,
              request.keyPassword,
              target,
              password,
          )
      if (!result.isOk) {
        throw KeystoreImporter.describeFailure(result)
      }
    }
    val key =
        SigningKey(
            id = id,
            name = request.name,
            file = target,
            storeType = KeystoreInspector.PKCS12,
            storePassword = String(password),
            alias = request.alias,
            keyPassword = String(keyPassword),
        )
    return add(store, key)
  }

  /** 从管理器移除并删除密钥库文件；移除的是当前签名时一并取消应用。 */
  fun remove(store: SigningStore, library: SigningLibrary, id: String): SigningLibrary {
    val key = library.keys.firstOrNull { it.id == id } ?: return library
    val next =
        SigningLibrary(
            keys = library.keys.filterNot { it.id == id },
            activeId = library.activeId?.takeIf { it != id },
        )
    store.save(next)
    key.file.delete()
    // BKS 条目的 PKCS#12 构建副本也要删，不然留在目录里没人引用。
    if (key.storeType == KeystoreInspector.BKS) {
      File(key.file.parentFile, "${key.id}.build.p12").delete()
    }
    return next
  }

  /** 应用 / 取消应用（[id] 为 null）。 */
  fun apply(store: SigningStore, library: SigningLibrary, id: String?): SigningLibrary =
      library.copy(activeId = id).also { store.save(it) }

  private fun add(store: SigningStore, key: SigningKey): SigningLibrary {
    val library = store.load()
    val next = SigningLibrary(library.keys + key, library.activeId ?: key.id)
    store.save(next)
    return next
  }

  private fun toolFailure(result: ToolResult): SigningException =
      SigningException(R.string.signing_error_tool_failed, result.exitCode, result.output.trim().take(600))

  private fun newId(): String =
      "${System.currentTimeMillis().toString(36)}-${counter.incrementAndGet()}"
}
