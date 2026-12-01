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

package com.tom.rv2ide.utils

import android.app.Activity
import com.tom.rv2ide.R
import java.io.File
import java.io.RandomAccessFile
import java.util.zip.ZipFile

/**
 * 判断 APK 是否带有签名。
 *
 * 精简打包沿用的是变体自己的签名配置：没有配置签名的 release 变体会产出未签名包，系统
 * 安装器装不上。AGP 的公开 API 不暴露变体的签名状态（9.2.0 与 8.13.0 都没有），所以直接
 * 看文件本身。
 */
object ApkSignature {

  private const val EOCD_SIGNATURE = 0x06054b50L
  private const val EOCD_MIN_SIZE = 22
  private const val EOCD_MAX_COMMENT = 0xffff
  private const val EOCD_CENTRAL_DIR_OFFSET = 16
  private const val EOCD_COMMENT_LENGTH = 20

  private val SIGNING_BLOCK_MAGIC = "APK Sig Block 42".toByteArray(Charsets.US_ASCII)
  private val V1_SIGNATURE_ENTRY =
      Regex("META-INF/[^/]+\\.(RSA|DSA|EC)", RegexOption.IGNORE_CASE)

  /** v1 签名：`META-INF` 下的签名块文件。 */
  @JvmStatic
  fun hasV1Signature(apk: File): Boolean =
      try {
        ZipFile(apk).use { zip ->
          zip.entries().asSequence().any { V1_SIGNATURE_ENTRY.matches(it.name) }
        }
      } catch (e: Exception) {
        false
      }

  /**
   * v2 及以上签名：中央目录之前紧挨着的 APK Signing Block，它以 16 字节魔数结尾。
   * 不需要解析整段签名块，只看魔数即可判断「有没有」。
   */
  @JvmStatic
  fun hasSigningBlock(apk: File): Boolean =
      try {
        RandomAccessFile(apk, "r").use { raf ->
          val eocdOffset = findEocd(raf) ?: return@use false
          raf.seek(eocdOffset + EOCD_CENTRAL_DIR_OFFSET)
          val centralDirOffset = readInt(raf)
          if (centralDirOffset < SIGNING_BLOCK_MAGIC.size) {
            return@use false
          }
          raf.seek(centralDirOffset - SIGNING_BLOCK_MAGIC.size)
          val magic = ByteArray(SIGNING_BLOCK_MAGIC.size)
          raf.readFully(magic)
          magic.contentEquals(SIGNING_BLOCK_MAGIC)
        }
      } catch (e: Exception) {
        false
      }

  @JvmStatic
  fun isSigned(apk: File): Boolean = apk.isFile && (hasSigningBlock(apk) || hasV1Signature(apk))

  /**
   * 装之前先看有没有签名；没有就提示原因并返回 `false`，调用方不要再拉起安装器。
   *
   * 系统安装器对未签名的包只会回一句「安装失败」，用户看不出该去配签名。
   */
  @JvmStatic
  fun ensureInstallable(activity: Activity, apk: File): Boolean {
    if (isSigned(apk)) {
      return true
    }
    activity.flashError(activity.getString(R.string.signing_apk_unsigned_install_blocked))
    return false
  }

  /** 从文件尾向前找 EOCD（末尾可能带注释，最长 64KB）；找不到返回 `null`。 */
  private fun findEocd(raf: RandomAccessFile): Long? {
    val fileLength = raf.length()
    val maxComment = minOf(EOCD_MAX_COMMENT.toLong(), maxOf(fileLength - EOCD_MIN_SIZE, 0))
    val tailSize = (EOCD_MIN_SIZE + maxComment).toInt()
    if (tailSize < EOCD_MIN_SIZE) {
      return null
    }
    val tail = ByteArray(tailSize)
    raf.seek(fileLength - tailSize)
    raf.readFully(tail)

    // 注释里也可能出现 EOCD 的签名，所以要求「注释长度」字段能对上文件尾。
    for (offset in tailSize - EOCD_MIN_SIZE downTo 0) {
      if (readInt(tail, offset) == EOCD_SIGNATURE) {
        val commentLength = readShort(tail, offset + EOCD_COMMENT_LENGTH)
        if (offset + EOCD_MIN_SIZE + commentLength == tailSize) {
          return fileLength - tailSize + offset
        }
      }
    }
    return null
  }

  private fun readInt(raf: RandomAccessFile): Long {
    val bytes = ByteArray(4)
    raf.readFully(bytes)
    return readInt(bytes, 0)
  }

  private fun readInt(bytes: ByteArray, offset: Int): Long =
      (bytes[offset].toLong() and 0xff) or
          ((bytes[offset + 1].toLong() and 0xff) shl 8) or
          ((bytes[offset + 2].toLong() and 0xff) shl 16) or
          ((bytes[offset + 3].toLong() and 0xff) shl 24)

  private fun readShort(bytes: ByteArray, offset: Int): Int =
      (bytes[offset].toInt() and 0xff) or ((bytes[offset + 1].toInt() and 0xff) shl 8)
}
