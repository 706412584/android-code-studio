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

package com.tom.rv2ide.artificial.agent

import android.content.Context
import com.tom.rv2ide.R
import com.tom.rv2ide.ai.tool.SigningPort
import com.tom.rv2ide.ai.tool.SigningPort.Failure
import com.tom.rv2ide.ai.tool.SigningPort.GenerateRequest
import com.tom.rv2ide.ai.tool.SigningPort.Key
import com.tom.rv2ide.ai.tool.SigningPort.Library
import com.tom.rv2ide.ai.tool.SigningPort.Outcome
import com.tom.rv2ide.app.BaseApplication
import com.tom.rv2ide.services.builder.KeystoreGenerator
import com.tom.rv2ide.services.builder.KeystoreImporter
import com.tom.rv2ide.services.builder.KeystoreInspector
import com.tom.rv2ide.services.builder.SigningException
import com.tom.rv2ide.services.builder.SigningKey
import com.tom.rv2ide.services.builder.SigningManager
import com.tom.rv2ide.services.builder.SigningStore
import java.io.File
import java.security.SecureRandom
import java.security.cert.X509Certificate
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import org.slf4j.LoggerFactory

/**
 * [SigningPort] 的 app 层实现：把签名管理器的查看、生成、应用接到 AI 工具层。
 *
 * **密码在这里生成，也到这里为止**：[generate] 用 [SecureRandom] 随机出密码交给 [SigningManager] 保存，
 * 不返回给调用方。工具参数、工具结果、对话记录里都不会出现发布密钥的密码；用户要备份到别处用时，
 * 在签名管理界面的「详情」里查看。
 *
 * **复用同一条路径**：这里不做任何签名管理器界面之外的事，生成与应用都走 [SigningManager]，
 * 两边的规则（名称不能重复、第一个生成的自动成为当前签名、工程单独指定优先）天然一致。
 */
class AndroidSigningPort : SigningPort {

  private val context: Context
    get() = BaseApplication.getBaseInstance()

  private val store: SigningStore
    get() = SigningStore.default()

  override fun list(projectPath: String?): Library {
    val library = store.load()
    val project = projectPath?.takeIf { it.isNotEmpty() }?.let(::File)
    val choice =
        when (val chosen = project?.let { store.projectChoice(it) }) {
          null -> Library.INHERIT
          SigningStore.PROJECT_NONE -> Library.NONE
          else -> chosen
        }
    return Library(library.keys.map { describe(it) }, library.activeId.orEmpty(), projectPath.orEmpty(), choice)
  }

  override fun generate(request: GenerateRequest): Outcome =
      guarded {
        val library = store.load()
        val name = request.name.trim()
        if (library.keys.any { it.name.equals(name, ignoreCase = true) }) {
          throw failure(context.getString(R.string.signing_error_name_exists, name))
        }
        val subject = buildMap {
          put("CN", request.commonName.trim().ifEmpty { name })
          request.organization.trim().takeIf { it.isNotEmpty() }?.let { put("O", it) }
          request.country.trim().takeIf { it.isNotEmpty() }?.let { put("C", it) }
        }
        val wasIdle = library.activeId == null
        val next =
            SigningManager.generate(
                store,
                name,
                KeystoreGenerator.Request(
                    request.alias,
                    randomPassword(),
                    request.validityYears,
                    subject,
                    SigningManager.normalizeStoreType(request.storeType),
                ),
            )
        log.info("Generated signing keystore \"{}\" for the assistant", name)
        Outcome.generated(describe(next.keys.last()), wasIdle)
      }

  override fun apply(keyId: String?, projectPath: String?): Outcome =
      guarded {
        val project = projectPath?.takeIf { it.isNotEmpty() }?.let(::File)
        val id = keyId.orEmpty()
        if (id.isEmpty()) {
          if (project != null) {
            store.setProjectChoice(project, null)
          } else {
            SigningManager.apply(store, store.load(), null)
          }
          Outcome.unapplied(project != null)
        } else {
          val library = store.load()
          val key =
              library.keys.firstOrNull { it.id == id }
                  ?: throw failure(context.getString(R.string.signing_error_key_missing, id))
          if (project != null) {
            store.setProjectChoice(project, id)
          } else {
            SigningManager.apply(store, library, id)
          }
          Outcome.applied(describe(key), project != null)
        }
      }

  override fun resignMaterial(projectPath: String?): SigningPort.ResignMaterial =
      guarded {
        val library = store.load()
        val project = projectPath?.takeIf { it.isNotEmpty() }?.let(::File)
        val choice = project?.let { store.projectChoice(it) }
        if (choice == SigningStore.PROJECT_NONE) {
          throw failure(context.getString(R.string.signing_empty))
        }
        val key =
            when (choice) {
              null -> library.active
              else -> library.keys.firstOrNull { it.id == choice }
            } ?: throw failure(context.getString(R.string.signing_empty))
        // apksigner 跑在同一份 JDK 上：BKS 条目要换成 PKCS#12 构建副本，否则它读不了。
        val buildFile = SigningManager.buildStoreFile(key)
        if (!buildFile.isFile) {
          throw failure(context.getString(R.string.signing_error_file_missing, buildFile.absolutePath))
        }

        // 密码只写进应用私有目录的临时文件（apksigner 的 file: 参数），不经过接口返回值。
        val tempDir = File(store.dir, "tmp")
        val storePass = writeSecret(tempDir, "store", key.storePassword)
        val keyPass =
            if (key.keyPassword == key.storePassword) storePass
            else writeSecret(tempDir, "key", key.keyPassword)
        SigningPort.ResignMaterial(
            buildFile.absolutePath,
            key.alias,
            storePass.absolutePath,
            keyPass.absolutePath,
        )
      }

  /** 把密码写进只有本应用能读的临时文件；返回文件本身。 */
  private fun writeSecret(dir: File, prefix: String, secret: String): File {
    if (!dir.isDirectory && !dir.mkdirs()) {
      throw failure("无法创建临时目录：${dir.absolutePath}")
    }
    val file = File.createTempFile("$prefix-", ".pass", dir)
    file.writeText(secret)
    file.setReadable(false, false)
    file.setReadable(true, true)
    file.setWritable(false, false)
    file.setWritable(true, true)
    return file
  }

  /** 把密钥库条目连同证书信息交给工具层。证书读不到时指纹和有效期留空，不影响其余信息。 */
  private fun describe(key: SigningKey): Key {
    val certificate = runCatching { certificateOf(key) }.getOrNull()
    return Key(
        key.id,
        key.name,
        key.alias,
        key.storeType,
        certificate?.let { KeystoreInspector.fingerprints(it).sha1 }.orEmpty(),
        certificate?.let { DATE.format(Date(it.notAfter.time)) }.orEmpty(),
        key.file.absolutePath,
    )
  }

  /** 与签名管理界面的「详情」同一条路：先在进程内读，读不了让 keytool 导出证书。 */
  private fun certificateOf(key: SigningKey): X509Certificate {
    val password = key.storePassword.toCharArray()
    try {
      return runCatching {
            KeystoreInspector.load(key.file, password, key.storeType).certificate(key.alias)
          }
          .getOrElse { failure ->
            KeystoreImporter.exportCertificate(
                SigningManager.keytool() ?: throw failure,
                SigningManager.toolEnvironment(),
                key.file,
                password,
                key.alias,
            )
          }
    } finally {
      password.fill('\u0000')
    }
  }

  private inline fun <T> guarded(block: () -> T): T =
      try {
        block()
      } catch (e: SigningException) {
        throw Failure(context.getString(e.messageRes, *e.args))
      } catch (e: Exception) {
        log.warn("Signing operation requested by the assistant failed", e)
        throw Failure(e.message ?: e.toString())
      }

  private fun failure(message: String): Failure = Failure(message)

  /** 24 位、去掉了容易看混的字符（0/O、1/l/I）。 */
  private fun randomPassword(): String {
    val alphabet = "ABCDEFGHJKLMNPQRSTUVWXYZabcdefghijkmnopqrstuvwxyz23456789".toCharArray()
    val random = SecureRandom()
    return String(CharArray(PASSWORD_LENGTH) { alphabet[random.nextInt(alphabet.size)] })
  }

  private companion object {
    private val log = LoggerFactory.getLogger(AndroidSigningPort::class.java)
    private val DATE = SimpleDateFormat("yyyy-MM-dd", Locale.US)
    private const val PASSWORD_LENGTH = 24
  }
}
