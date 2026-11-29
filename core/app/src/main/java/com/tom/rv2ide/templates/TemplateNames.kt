package com.tom.rv2ide.templates

object TemplateNames {
  private val gson = com.google.gson.GsonBuilder().disableHtmlEscaping().create()
  private val directoryPattern = Regex("\\p{L}[\\p{L}\\p{M}\\p{Nd}_]*")
  private val asciiPattern = Regex("[a-zA-Z][a-zA-Z0-9_]*")

  @JvmStatic
  fun isValidDirectoryName(name: String): Boolean =
      directoryPattern.matches(name) && name.toByteArray(Charsets.UTF_8).size <= 255

  @JvmStatic
  fun isValidDisplayName(name: String): Boolean =
      name.isNotBlank() && name.codePoints().allMatch {
        (it in 0x20..0xD7FF || it in 0xE000..0xFFFD || it in 0x10000..0x10FFFF) &&
            it != 0x2028 && it != 0x2029 && !Character.isISOControl(it)
      }

  // 仅供组件名、分发名等内部标识使用，不能拿来创建或重命名工程目录。
  @JvmStatic
  fun asciiIdentifier(name: String): String {
    if (asciiPattern.matches(name)) return name
    val ascii = name.replace(Regex("[^a-zA-Z0-9_]"), "_").trim('_')
    return when {
      ascii.isEmpty() -> "App"
      ascii[0] in '0'..'9' -> "App_$ascii"
      else -> ascii
    }
  }

  @JvmStatic
  fun jsonString(value: String): String = gson.toJson(value)

  @JvmStatic
  fun xmlText(value: String): String =
      value.replace("&", "&amp;").replace("<", "&lt;").replace(">", "&gt;")
          .replace("\"", "&quot;").replace("'", "&apos;")

  // 先保护 Android 资源字面量，再编码 XML；外层引号保留空白并防止 @/? 被当作引用。
  @JvmStatic
  fun androidString(value: String): String =
      "\"" + xmlText(value.replace("\\", "\\\\").replace("\"", "\\\"")) + "\""

  @JvmStatic
  fun appNameXml(displayName: String): String =
      "<resources><string name=\"app_name\" formatted=\"false\">${androidString(displayName)}</string></resources>\n"
}
