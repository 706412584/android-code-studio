/*
 * This file is part of AndroidCodeStudio.
 *
 * This program is free software: you can redistribute it and/or modify
 * it under the terms of the GNU General Public License as published by
 * the Free Software Foundation, either version 3 of the License, or
 * (at your option) any later version.
 *
 * This program is distributed in the hope that it will be useful,
 * but WITHOUT ANY WARRANTY; without even the implied warranty of
 * MERCHANTABILITY or FITNESS FOR A PARTICULAR PURPOSE.  See the
 * GNU General Public License for more details.
 *
 * You should have received a copy of the GNU General General Public License
 * along with this program.  If not, see <https://www.gnu.org/licenses/>.
 */

package com.tom.rv2ide.templates.android

import android.content.Context
import com.tom.rv2ide.templates.AtcInterface
import java.io.File
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

/**
 * ESP32 单片机固件模板：纯 C 工程（main.c + README + 分区表）。
 *
 * <p><b>为什么不是 Gradle 工程</b>：ESP32 固件是 xtensa 裸机 C，
 * 与 Android 构建体系零交集。生成的工程是「源码 + 构建说明 + 烧录
 * 指引」——编译走 espressif 工具链（后续 proot 链路），烧录用
 * ACS 的 AI 助手（mcu_flash / mcu_backup / mcu_serial 工具族，
 * 协议纯 Java 实现已实机验证）。
 *
 * <p><b>main.c 的内容</b>：Arduino-ESP32 风格的 blink（管脚 2 是
 * 绝大多数 ESP32 开发板的板载 LED）——但走 ESP-IDF 的 app_main
 * 入口（与出厂固件一致），注释里给 AI 助手的引导词。
 */
class McuEsp32Template : Template {
  override val displayName = "ESP32 固件"
  override val description =
      "ESP32 单片机 C 固件工程（blink 起步）。编译需 espressif 工具链，" +
          "烧录/备份/串口由 AI 助手的 mcu_* 工具完成——手机直连开发板，无需 PC"
  override val templateType = Template.TemplateType.OTHER

  override suspend fun create(
      context: Context,
      listener: AtcInterface.TemplateCreationListener?,
      options: TemplateOptions,
  ) = withContext(Dispatchers.IO) {
    try {
      val projectDir = File(options.saveLocation, options.projectName)
      if (!projectDir.isDirectory && !projectDir.mkdirs()) {
        listener?.onTemplateCreated(false, "无法创建目录: $projectDir", null)
        return@withContext
      }
      // main.c —— app_main 入口（ESP-IDF 语义，与出厂固件一致）
      File(projectDir, "main").mkdirs()
      File(projectDir, "main/main.c").writeText(MAIN_C)
      // 分区表：与 Arduino 出厂布局一致（4MB 标准）
      File(projectDir, "partitions.csv").writeText(PARTITIONS)
      // README：烧录引导（AI 助手工作流）
      File(projectDir, "README.md").writeText(readme(options.projectName))
      listener?.onTemplateCreated(true, "ESP32 固件工程已创建", projectDir)
    } catch (e: Exception) {
      listener?.onTemplateCreated(false, "创建失败: ${e.message}", null)
    }
  }

  private fun readme(project: String) =
      """
      # $project — ESP32 固件

      手机直连开发板即可烧录（OTG 线），无需 PC。

      ## 烧录（AI 助手）

      打开 AI 助手（小栈），说：

      > 帮我把这个 ESP32 工程烧到板子上

      助手会自动：编译（需 espressif 工具链）→ `mcu_backup` 备份出厂固件 →
      `mcu_flash` 烧录 → `mcu_serial` 读启动日志。

      ## 首次烧录前

      出厂固件会被覆盖且不可恢复——**先备份**：

      > 用 mcu_backup 备份这块板，chip 按板子型号（esp32s3 / esp32），
      > size_bytes 4194304

      ## 文件

      - `main/main.c` — blink（板载 LED，管脚 2）
      - `partitions.csv` — 4MB 标准分区表（nvs/otadata/app0/app1/spiffs）
      """.trimIndent() + "\n"

  companion object {
    private val MAIN_C =
        """
        #include "freertos/FreeRTOS.h"
        #include "freertos/task.h"
        #include "driver/gpio.h"

        /* 绝大多数 ESP32 开发板的板载 LED。不是 2 就改这里（看板子丝印）。 */
        #define BLINK_GPIO 2

        void app_main(void) {
            gpio_reset_pin(BLINK_GPIO);
            gpio_set_direction(BLINK_GPIO, GPIO_MODE_OUTPUT);
            int level = 0;
            while (1) {
                /* 翻转 LED：裸寄存器级的最小示例，编译产物几百字节 */
                gpio_set_level(BLINK_GPIO, level);
                level = !level;
                vTaskDelay(500 / portTICK_PERIOD_MS);
            }
        }
        """.trimIndent() + "\n"

    private val PARTITIONS =
        """
        # Name,   Type, SubType, Offset,  Size,    Flags
        nvs,      data, nvs,     0x9000,  0x5000,
        otadata,  data, ota,     0xe000,  0x2000,
        app0,     app,  ota_0,   0x10000, 0x140000,
        app1,     app,  ota_1,   0x150000,0x140000,
        spiffs,   data, spiffs,  0x290000,0x170000,
        """.trimIndent() + "\n"
  }
}
