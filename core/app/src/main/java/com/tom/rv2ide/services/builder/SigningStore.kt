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

import com.google.gson.GsonBuilder
import com.tom.rv2ide.R
import com.tom.rv2ide.utils.Environment
import java.io.File
import java.io.IOException
import java.io.OutputStream
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import java.util.Properties

/**
 * 签名管理器里的一个密钥库条目。
 *
 * @property id 稳定的唯一标识，同时是密钥库文件名的主干
 * @property file 密钥库文件，位于 [SigningStore.dir] 下
 * @property storeType 实际加载成功的 [java.security.KeyStore] 类型
 * @property storePassword 明文保存在应用私有目录（见 [SigningStore]）
 * @property keyPassword 私钥密码；PKCS#12 下与 [storePassword] 相同
 */
data class SigningKey(
    val id: String,
    val name: String,
    val file: File,
    val storeType: String,
    val storePassword: String,
    val alias: String,
    val keyPassword: String,
)

/** 全部密钥库，以及用户选择「应用」的那一个（全局签名）。 */
data class SigningLibrary(val keys: List<SigningKey>, val activeId: String?) {
  val active: SigningKey?
    get() = keys.firstOrNull { it.id == activeId }
}

/**
 * 签名管理器的落盘：密钥库目录下一份 `signing.json`（全部条目和全局签名）、一份 `projects.json`
 * （各工程单独指定的签名），外加每个密钥库一份给 Gradle 读的属性文件。
 *
 * **密码是明文**，和工程里 `key.properties` 的做法一样，只在应用私有目录里。签名必须无人值守地
 * 跟随每次构建，所以不做每次输入；用 Android Keystore 加密只是把明文换成密文，目录一旦被
 * 备份还原到别的设备又解不开，反而更容易把发布密钥锁死。
 *
 * 属性文件的路径经 `-Pacs.signing.config` 传给构建（见 `assets/acs-signing/acs-signing.init.gradle`）。
 * 密码只经文件传递，不出现在命令行里。
 */
class SigningStore(val dir: File) {

  companion object {
    /** 传给 Gradle 的属性名，值为这次构建要用的那份属性文件的绝对路径。 */
    const val PROPERTY = "acs.signing.config"

    /** 工程单独指定「不签名」时存的值；没有条目就是跟随全局。 */
    const val PROJECT_NONE = "none"

    private const val LIBRARY_FILE = "signing.json"
    private const val PROJECTS_FILE = "projects.json"
    private const val KEY_PREFIX = "key-"
    private const val PROPERTIES_SUFFIX = ".properties"

    /** 与 AGP 的 `debug.keystore` 放在一起：`$HOME/.android/`。 */
    @JvmStatic
    fun default(): SigningStore = SigningStore(File(Environment.HOME, ".android/signing"))
  }

  private val libraryFile: File
    get() = File(dir, LIBRARY_FILE)

  private val projectsFile: File
    get() = File(dir, PROJECTS_FILE)

  private fun keyFile(id: String): File = File(dir, "$KEY_PREFIX$id$PROPERTIES_SUFFIX")

  /** 读全部条目；文件不存在或损坏时按「还没有任何签名」处理。 */
  fun load(): SigningLibrary {
    val stored =
        runCatching {
              libraryFile.takeIf { it.isFile }?.readText()?.let { gson.fromJson(it, LibraryJson::class.java) }
            }
            .getOrNull()
    val keys =
        stored?.keys.orEmpty().mapNotNull { entry ->
          val id = entry.id ?: return@mapNotNull null
          SigningKey(
              id = id,
              name = entry.name?.takeIf { it.isNotBlank() } ?: id,
              file = File(dir, entry.file ?: "$id.p12"),
              storeType = entry.storeType ?: KeystoreInspector.PKCS12,
              storePassword = entry.storePassword ?: "",
              alias = entry.alias ?: return@mapNotNull null,
              keyPassword = entry.keyPassword ?: entry.storePassword ?: "",
          )
        }
    val activeId = stored?.activeId?.takeIf { id -> keys.any { it.id == id } }
    val library = SigningLibrary(keys, activeId)
    // 旧版本只导出过「全局当前签名」那一份 active-signing.properties。升级后第一次用到签名时
    // 补出每个密钥库的属性文件——否则 buildArguments 找不到文件，签名会悄悄失效。
    if (keys.any { it.file.isFile && !keyFile(it.id).isFile }) {
      runCatching { save(library) }
    }
    return library
  }

  /**
   * 某个工程单独指定的签名：一个密钥库的 id、[PROJECT_NONE]（不签名），或 null（没有单独指定，跟随全局）。
   * 指定的密钥库已经不在管理器里时也返回 null。
   */
  fun projectChoice(project: File): String? {
    val choice = readProjects()[projectKey(project)] ?: return null
    return if (choice == PROJECT_NONE || load().keys.any { it.id == choice }) choice else null
  }

  /**
   * 设置某个工程单独用的签名：密钥库 id、[PROJECT_NONE]，或 null（跟随全局）。
   * 选了密钥库但管理器里没有它时抛 [SigningException]。
   */
  fun setProjectChoice(project: File, choice: String?) {
    ensureDirectory()
    val projects = readProjects()
    val key = projectKey(project)
    if (choice == null) {
      projects.remove(key)
    } else {
      if (choice != PROJECT_NONE && load().keys.none { it.id == choice }) {
        throw SigningException(R.string.signing_error_key_missing, choice)
      }
      projects[key] = choice
    }
    writeProjects(projects)
  }

  /**
   * 写回全部条目，并同步给 Gradle 读的属性文件：每个密钥库一份（全局签名和各工程单独指定的签名
   * 都指向其中一份）。文件都先写临时文件再改名，构建不会读到写了一半的内容。
   *
   * 文件已经不在了的密钥库不导出，否则每次构建都会卡在解析一个不存在的密钥库上。
   */
  fun save(library: SigningLibrary) {
    ensureDirectory()
    val json =
        LibraryJson().apply {
          keys =
              library.keys.map { key ->
                KeyJson().apply {
                  id = key.id
                  name = key.name
                  file = key.file.name
                  storeType = key.storeType
                  storePassword = key.storePassword
                  alias = key.alias
                  keyPassword = key.keyPassword
                }
              }
          activeId = library.activeId
        }
    writeAtomically(libraryFile) { it.write(gson.toJson(json).toByteArray()) }

    val exported =
        library.keys
            .mapNotNull { key ->
              // BKS 条目给 Gradle 用同密钥的 PKCS#12 副本（Gradle 的 JDK 不认 BKS）；
              // 副本丢了会在这里重建，重建失败就不导出，免得构建卡在一个读不了的库上。
              val buildFile =
                  runCatching { SigningManager.buildStoreFile(key) }.getOrNull()
                      ?: return@mapNotNull null
              if (!buildFile.isFile) {
                return@mapNotNull null
              }
              val properties = Properties()
              properties.setProperty("storeFile", buildFile.absolutePath)
              properties.setProperty("storePassword", key.storePassword)
              properties.setProperty("keyAlias", key.alias)
              properties.setProperty("keyPassword", key.keyPassword)
              properties.setProperty("storeType", SigningManager.buildStoreType(key))
              writeAtomically(keyFile(key.id)) { properties.store(it, null) }
              key.id
            }
            .toSet()
    // 被删掉的、或者密钥库文件已经没了的条目：属性文件一并清掉。
    dir.listFiles { file -> file.name.startsWith(KEY_PREFIX) && file.name.endsWith(PROPERTIES_SUFFIX) }
        ?.forEach { stale ->
          if (stale.name.removePrefix(KEY_PREFIX).removeSuffix(PROPERTIES_SUFFIX) !in exported) {
            stale.delete()
          }
        }

    // 指定了已删除密钥库的工程退回跟随全局，不留一条永远用不上的记录。
    val ids = library.keys.map { it.id }.toSet()
    // BKS 的 PKCS#12 构建副本：条目没了就把孤儿文件删掉。
    dir.listFiles { file -> file.name.endsWith(".build.p12") }?.forEach { stale ->
      if (stale.name.removeSuffix(".build.p12") !in ids) {
        stale.delete()
      }
    }
    val projects = readProjects()
    if (projects.values.any { it != PROJECT_NONE && it !in ids }) {
      projects.entries.removeIf { it.value != PROJECT_NONE && it.value !in ids }
      writeProjects(projects)
    }
  }

  /**
   * [project] 这次构建该用的签名配置文件：`-Pacs.signing.config=<属性文件>`，不需要签名时为空。
   *
   * 顺序是：工程单独指定的优先（指定了密钥库就用它，选了「不签名」就不传）；没有单独指定的
   * 跟随全局「当前签名」；全局也没应用时不传，工程自己的 build.gradle 里配了什么就是什么。
   *
   * 开了配置缓存的工程不用额外处理：脚本在配置期读这份文件，Gradle 把它的内容记作配置缓存的
   * 输入，换了签名（文件内容变了）会自动重新配置（Gradle 8.13 与 9.6 实测）。
   */
  fun buildArguments(project: File?): List<String> {
    val library = load()
    val choice = project?.let { projectChoice(it) }
    val key =
        when (choice) {
          PROJECT_NONE -> null
          null -> library.active
          else -> library.keys.first { it.id == choice }
        }?.takeIf { it.file.isFile }
        ?: return emptyList()
    // BKS 会在这里确保 PKCS#12 构建副本存在；没有可用副本时按未签名处理。
    if (runCatching { SigningManager.buildStoreFile(key) }.getOrNull()?.isFile != true) {
      return emptyList()
    }
    val file = keyFile(key.id)
    return if (file.isFile) {
      listOf("-P$PROPERTY=${file.absolutePath}")
    } else {
      emptyList()
    }
  }

  private fun ensureDirectory() {
    if (!dir.isDirectory && !dir.mkdirs()) {
      throw IOException("Cannot create signing directory: $dir")
    }
  }

  /** 工程按目录的规范路径识别：同一个目录经 `/sdcard` 和 `/storage/emulated/0` 打开都算同一个工程。 */
  private fun projectKey(project: File): String =
      runCatching { project.canonicalFile.path }.getOrDefault(project.absolutePath)

  private fun readProjects(): MutableMap<String, String> {
    val stored =
        runCatching {
              projectsFile.takeIf { it.isFile }?.readText()?.let { gson.fromJson(it, ProjectsJson::class.java) }
            }
            .getOrNull()
    return stored?.choices?.toMutableMap() ?: LinkedHashMap()
  }

  private fun writeProjects(projects: Map<String, String>) {
    val json = ProjectsJson().apply { choices = projects }
    writeAtomically(projectsFile) { it.write(gson.toJson(json).toByteArray()) }
  }

  private fun writeAtomically(target: File, writer: (OutputStream) -> Unit) {
    val temporary = File(dir, "${target.name}.tmp")
    try {
      temporary.outputStream().use(writer)
      // 同目录内改名是原子的：构建要么读到旧文件、要么读到新文件，不会碰上文件不存在的空档。
      Files.move(
          temporary.toPath(),
          target.toPath(),
          StandardCopyOption.REPLACE_EXISTING,
          StandardCopyOption.ATOMIC_MOVE,
      )
    } finally {
      Files.deleteIfExists(temporary.toPath())
    }
  }

  // Gson 的数据类：字段可空并保留无参构造，不走 Unsafe 分配。

  private class LibraryJson {
    var keys: List<KeyJson>? = null
    var activeId: String? = null
  }

  private class KeyJson {
    var id: String? = null
    var name: String? = null
    var file: String? = null
    var storeType: String? = null
    var storePassword: String? = null
    var alias: String? = null
    var keyPassword: String? = null
  }

  private class ProjectsJson {
    var choices: Map<String, String>? = null
  }
}

private val gson = GsonBuilder().setPrettyPrinting().create()
