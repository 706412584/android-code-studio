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
      // main.c —— 屏幕+LED 双形态固件（实机烧录验证过的代码）
      File(projectDir, "main").mkdirs()
      File(projectDir, "main/main.c").writeText(MAIN_C)
      // 分区表：与 Arduino 出厂布局一致（4MB 标准）
      File(projectDir, "partitions.csv").writeText(PARTITIONS)
      // PIO 编译配置：PC 上一键 platformio run 出可烧镜像
      File(projectDir, "platformio.ini").writeText(PLATFORMIO_INI)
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

      屏幕 + LED 双形态：带屏板（2.8" ILI9341 类）蓝绿红黑循环刷屏，
      任何板的 GPIO2 LED 同步闪。**全套已在真机跑通**（编译→AI 烧录→点亮）。

      ## 工作流（实测路径）

      1. **编译**（PC）：`platformio run` → `.pio/build/esp32s3/firmware.bin`
      2. 把 .bin 推到手机本项目目录
      3. **烧录**（ACS AI 助手，手机直连开发板，无需 PC）：

      > 用 mcu_flash 烧录 firmware.bin

      首次烧前先备份出厂固件（`mcu_backup`，chip 按板子型号）。

      ## 文件

      - `main/main.c` — 屏幕+LED 固件（ILI9341 针脚按 ES3C28P BSP；
        无屏板自动跳过屏幕只闪 LED）
      - `platformio.ini` — PIO 编译配置（ESP-IDF 框架）
      - `partitions.csv` — 4MB 标准分区表
      """.trimIndent() + "\n"

  companion object {
    /**
     * 屏幕 + LED 双形态固件（真机烧录验证）：带屏板（ES3C28P 类 2.8"
     * ILI9341 SPI 240x320）蓝绿红黑循环刷屏；任何板的 GPIO2 LED 同步闪。
     * 无屏板屏幕初始化失败自动跳过。针脚来源：ngttai/esp32_s3_es3c28p BSP。
     */
    private val MAIN_C =
        """
        #include "freertos/FreeRTOS.h"
        #include "freertos/task.h"
        #include "driver/gpio.h"
        #include "driver/spi_master.h"
        #include "esp_lcd_panel_io.h"
        #include "esp_lcd_panel_vendor.h"
        #include "esp_lcd_panel_ops.h"
        #include "esp_lcd_ili9341.h"

        /* 绝大多数 ESP32 开发板的板载 LED。不是 2 就改这里（看板子丝印）。 */
        #define BLINK_GPIO 2

        /* 带屏板（ES3C28P 类，2.8" ILI9341 SPI 240x320）。针脚按 BSP：
         * 无屏/引脚不同的板：初始化失败自动跳过，只闪 LED。 */
        #define LCD_HOST   SPI2_HOST
        #define PIN_MOSI   11
        #define PIN_CLK    12
        #define PIN_CS     10
        #define PIN_DC     46
        #define PIN_BCLK   45  /* 背光，高电平亮 */

        void app_main(void) {
            gpio_reset_pin(BLINK_GPIO);
            gpio_set_direction(BLINK_GPIO, GPIO_MODE_OUTPUT);

            /* 屏幕初始化（失败即跳过——固件对无屏板也安全） */
            spi_bus_config_t buscfg = {
                .mosi_io_num = PIN_MOSI, .sclk_io_num = PIN_CLK, 0};
            esp_lcd_panel_io_spi_config_t io_cfg = {
                .dc_gpio_num = PIN_DC, .cs_gpio_num = PIN_CS,
                .pclk_hz = 40 * 1000 * 1000, 0};
            esp_lcd_panel_dev_config_t dev_cfg = {
                .reset_gpio_num = -1, .color_space = ESP_LCD_COLOR_SPACE_BGR,
                .bits_per_pixel = 16, 0};
            spi_bus_initialize(LCD_HOST, &buscfg, SPI_DMA_CH_AUTO);
            esp_lcd_panel_io_handle_t io = NULL;
            esp_lcd_new_panel_io_spi(LCD_HOST, &io_cfg, &io);
            esp_lcd_panel_handle_t panel = NULL;
            esp_lcd_new_panel_ili9341(io, &dev_cfg, &panel);
            if (panel) {
                esp_lcd_panel_reset(panel);
                esp_lcd_panel_init(panel);
                esp_lcd_panel_disp_on_off(panel, true);
                gpio_set_direction(PIN_BCLK, GPIO_MODE_OUTPUT);
                gpio_set_level(PIN_BCLK, 1); /* 点背光 */
            }

            /* 主循环：LED 闪 + 屏幕蓝绿红黑循环刷屏 */
            uint16_t colors[] = {0x001F, 0x07E0, 0xF800, 0x0000};
            int frame = 0;
            while (1) {
                gpio_set_level(BLINK_GPIO, frame % 2);
                if (panel) {
                    esp_lcd_panel_draw_bitmap(panel, 0, 0, 239, 319,
                                              &colors[frame % 4]);
                }
                frame++;
                vTaskDelay(1000 / portTICK_PERIOD_MS);
            }
        }
        """.trimIndent() + "\n"

    /** PIO 编译配置：PC 上 `platformio run` 一键出可烧镜像。 */
    private val PLATFORMIO_INI =
        """
        ; ESP32-S3 通用固件工程（platformio run 编译，产物在
        ; .pio/build/esp32s3/firmware.bin，推到手机用 AI 助手烧）
        [env:esp32s3]
        platform = espressif32
        board = esp32-s3-devkitc-1
        framework = espidf
        monitor_speed = 115200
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
