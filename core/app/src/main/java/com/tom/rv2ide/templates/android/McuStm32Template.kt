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
 * STM32 单片机固件模板：纯 C 工程（向量表 + blink + 链接脚本）。
 *
 * <p><b>与 ESP32 模板的差异</b>：STM32 无 ROM 里的 FreeRTOS——固件
 * 从向量表裸写起（模板生成可直接编译链接的最小镜像，与 PC 模拟
 * 验证用的同款结构）。烧录走 `mcu_stm32`（AN3155 UART bootloader
 * 协议），需用户拨 BOOT0 进 bootloader。
 */
class McuStm32Template : Template {
  override val displayName = "STM32 固件"
  override val description =
      "STM32 单片机 C 固件工程（向量表 + blink，F4 系列）。烧录走 UART " +
          "bootloader——AI 助手 mcu_stm32 工具，手机经串口板直连"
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
      File(projectDir, "src").mkdirs()
      File(projectDir, "src/main.c").writeText(MAIN_C)
      File(projectDir, "src/stm32f407.ld").writeText(LINKER)
      File(projectDir, "Makefile").writeText(MAKEFILE)
      File(projectDir, "README.md").writeText(readme(options.projectName))
      listener?.onTemplateCreated(true, "STM32 固件工程已创建", projectDir)
    } catch (e: Exception) {
      listener?.onTemplateCreated(false, "创建失败: ${e.message}", null)
    }
  }

  private fun readme(project: String) =
      """
      # $project — STM32F4 固件

      最小可运行工程：向量表 + 复位处理 + LED（PD15，与 Discovery 板一致）。

      ## 烧录（AI 助手 + 串口板）

      硬件连接：串口板（CH340/CP210x）TX→PA10、RX→PA9，经 OTG 连手机。

      进 bootloader：**BOOT0 拨到 1，按一次 RESET**（串口板的 DTR/RTS
      接不到 STM32 的 BOOT0，必须手动）。

      然后对 AI 助手说：

      > 用 mcu_stm32 的 flash 把这个工程烧进去（chip 是 STM32F407）

      ## 编译

      NDK clang 交叉编译（`armv7m-none-eabi`），或 espressif 兼容的
      arm-none-eabi-gcc。AI 助手会引导完整流程。

      ## 文件

      - `src/main.c` — 向量表 + 复位 + LED
      - `src/stm32f407.ld` — F407 内存布局（1MB flash @0x08000000）
      - `Makefile` — arm-none-eabi-gcc 构建参考
      """.trimIndent() + "\n"

  companion object {
    private val MAIN_C =
        """
        /* STM32F407 最小固件：向量表 + 复位处理 + LED（PD15）。
         * 与 PC qemu 模拟验证同款结构——NDK clang -target armv7m-none-eabi 可直接编译。 */
        typedef unsigned int u32;

        void Reset_Handler(void);

        /* 向量表：初始 SP + reset PC（最小 2 项即可启动） */
        __attribute__((section(".isr_vector")))
        const void* vectors[] = {
            (void*)0x20020000, /* 初始栈顶（128KB RAM 末尾） */
            (void*)Reset_Handler,
        };

        void Reset_Handler(void) {
            /* RCC AHB1ENR：使能 GPIOD 时钟 */
            *(volatile u32*)0x40023830 |= (1 << 3);
            /* GPIOD MODER：PD15 输出 */
            *(volatile u32*)0x40020C00 |= (1 << 30);
            /* GPIOD ODR：PD15 置位（灯亮） */
            *(volatile u32*)0x40020C14 |= (1 << 15);
            for (;;) {}
        }
        """.trimIndent() + "\n"

    private val LINKER =
        """
        /* STM32F407：flash 1MB @0x08000000，RAM 128KB @0x20000000 */
        MEMORY {
          flash (rx)  : ORIGIN = 0x08000000, LENGTH = 1M
          ram   (rwx) : ORIGIN = 0x20000000, LENGTH = 128K
        }
        ENTRY(Reset_Handler)
        SECTIONS {
          .isr_vector : { KEEP(*(.isr_vector)) } > flash
          .text : { *(.text*) *(.rodata*) } > flash
          /DISCARD/ : { *(.comment) *(.note*) }
        }
        """.trimIndent() + "\n"

    private val MAKEFILE =
        """
        # STM32F4 构建（arm-none-eabi-gcc；或用 clang --target=armv7m-none-eabi）
        TARGET  = firmware
        PREFIX  = arm-none-eabi-
        CFLAGS  = -mcpu=cortex-m4 -mthumb -ffreestanding -nostdlib -O2
        LDFLAGS = -T src/stm32f407.ld -nostdlib

        all: $$(TARGET).bin

        $$(TARGET).elf: src/main.c src/stm32f407.ld
        \t$$(PREFIX)gcc $$(CFLAGS) -c src/main.c -o main.o
        \t$$(PREFIX)ld $$(LDFLAGS) -o $$(TARGET).elf main.o

        $$(TARGET).bin: $$(TARGET).elf
        \t$$(PREFIX)objcopy -O binary $$(TARGET).elf $$(TARGET).bin

        flash: $$(TARGET).bin
        \t@echo "烧录用 ACS AI 助手的 mcu_stm32 工具（BOOT0=1 + RESET 后）"

        clean:
        \trm -f main.o $$(TARGET).elf $$(TARGET).bin
        """.trimIndent() + "\n"
  }
}
