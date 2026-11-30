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

import com.tom.rv2ide.models.ApkMetadata
import com.tom.rv2ide.utils.ApkSignature
import com.tom.rv2ide.utils.JSONUtility.gson
import java.io.File
import java.util.Properties

/**
 * 一次精简打包的结果：init script 写下的报告，加上据此列出的 APK。
 *
 * @property notice 报告附带的提示码（见 [NOTICE_DONTOBFUSCATE]），没有则为 `null`
 */
class SlimBuildReport
private constructor(
    val module: String,
    val variant: String,
    val mode: String,
    val apkDir: File,
    val mappingFile: File?,
    val notice: String?,
    val apks: List<Apk>,
) {

  class Apk(
      val file: File,
      val sizeBytes: Long,
      /** ABI 分包时这个 APK 对应的 ABI；单包或非 ABI 分包为空。 */
      val abis: List<String>,
      /** 是否属于「基础包 + 配置包」的拆分集（必须用 `adb install-multiple` 整组安装）。 */
      val partOfSplitSet: Boolean,
  )

  /** 能不能装、装哪一个。 */
  sealed interface InstallDecision {
    data class Install(val apk: Apk) : InstallDecision

    enum class Blocked : InstallDecision {
      /** 变体没有配置签名。 */
      UNSIGNED,
      /** 拆分 APK 集，单包安装器装不了。 */
      SPLIT_SET,
      /** 多个 APK 里没有匹配设备 ABI 的。 */
      NO_MATCHING_ABI,
      /** 多个 APK 都适用（没有 ABI 信息，或都匹配设备 ABI），无法判断装哪个。 */
      MULTIPLE_MATCH,
    }
  }

  /**
   * 现有安装器一次只装一个 APK：单包直接装；ABI 独立分包时取匹配设备 ABI 的那一个；其余
   * 情况说明原因并拒绝。没有 ABI 信息的包（比如按屏幕密度拆的）都算适用。
   */
  fun installDecision(deviceAbis: List<String>): InstallDecision {
    if (apks.any { it.partOfSplitSet }) {
      return InstallDecision.Blocked.SPLIT_SET
    }
    val candidates =
        if (apks.size == 1) {
          apks
        } else {
          apks.filter { apk -> apk.abis.isEmpty() || apk.abis.any { it in deviceAbis } }
        }
    return when (candidates.size) {
      0 -> InstallDecision.Blocked.NO_MATCHING_ABI
      1 -> {
        val apk = candidates.single()
        if (ApkSignature.isSigned(apk.file)) {
          InstallDecision.Install(apk)
        } else {
          InstallDecision.Blocked.UNSIGNED
        }
      }
      else -> InstallDecision.Blocked.MULTIPLE_MATCH
    }
  }

  companion object {

    /** 工程规则里已有 `-dontobfuscate`，混淆模式下产物实际不会混淆。 */
    const val NOTICE_DONTOBFUSCATE = "dontobfuscate"

    private const val METADATA_FILE = "output-metadata.json"
    private const val ELEMENT_MULTI = "MULTI"
    private const val FILTER_ABI = "ABI"

    /**
     * 读报告。文件缺失、请求号不符或内容不完整时返回 `null`——调用方先删掉旧报告再构建，
     * 所以请求号不符就意味着这次构建没有产出报告。
     */
    @JvmStatic
    fun parse(file: File, expectedRequestId: String): SlimBuildReport? {
      if (!file.isFile) {
        return null
      }
      return try {
        val props = Properties().also { props -> file.inputStream().use { props.load(it) } }
        if (props.getProperty("request") != expectedRequestId) {
          return null
        }
        val apkDir = File(props.getProperty("apkDir") ?: return null)
        val apks = listApks(apkDir)
        if (apks.isEmpty()) {
          return null
        }
        SlimBuildReport(
            module = props.getProperty("module").orEmpty(),
            variant = props.getProperty("variant").orEmpty(),
            mode = props.getProperty("mode").orEmpty(),
            apkDir = apkDir,
            mappingFile = props.getProperty("mapping")?.let(::File)?.takeIf { it.isFile },
            notice = props.getProperty("notice"),
            apks = apks,
        )
      } catch (e: Exception) {
        null
      }
    }

    /** 列出 [apkDir] 里的全部 APK：优先读 AGP 的 metadata，没有 metadata 就按文件名兜底。 */
    fun listApks(apkDir: File): List<Apk> {
      readMetadata(File(apkDir, METADATA_FILE)).takeIf { it.isNotEmpty() }?.let { return it }

      // 旧版 AGP 的 ABI 分包把每个 APK 连同 metadata 放在自己的子目录里。
      apkDir
          .listFiles()
          .orEmpty()
          .filter { it.isDirectory }
          .flatMap { readMetadata(File(it, METADATA_FILE)) }
          .takeIf { it.isNotEmpty() }
          ?.let { return it }

      return apkDir
          .listFiles()
          .orEmpty()
          .filter { it.isFile && it.name.endsWith(".apk") }
          .map { Apk(it, it.length(), emptyList(), partOfSplitSet = false) }
    }

    private fun readMetadata(file: File): List<Apk> {
      val dir = file.parentFile ?: return emptyList()
      return try {
        file.inputStream().use { input ->
          val metadata = gson.fromJson(input.reader(), ApkMetadata::class.java)
              ?: return@use emptyList()
          val splitSet = metadata.elementType == ELEMENT_MULTI
          metadata.elements.orEmpty().mapNotNull { element ->
            val name = element.outputFile ?: return@mapNotNull null
            if (!name.endsWith(".apk")) {
              return@mapNotNull null
            }
            val apk = File(dir, name)
            if (!apk.isFile) {
              return@mapNotNull null
            }
            Apk(
                file = apk,
                sizeBytes = apk.length(),
                abis = element.filters.orEmpty().mapNotNull { (it as? Map<*, *>)?.abi() },
                partOfSplitSet = splitSet || element.type == ELEMENT_MULTI,
            )
          }
        }
      } catch (e: Exception) {
        emptyList()
      }
    }

    private fun Map<*, *>.abi(): String? =
        if (get("filterType") == FILTER_ABI) get("value") as? String else null
  }
}
