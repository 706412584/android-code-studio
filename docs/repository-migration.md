# Android Code Studio 独立迁仓方案与验收

## 结论

新建非 Fork 仓库，保留审核后的 Git 历史，停止定期合并旧上游分支；保留上游归属和按需引入补丁的能力。独立 App 使用新的 `applicationId` 和由我们管理的发行签名。旧仓、下载和旧版更新暂时保留；首版不把新 APK 作为旧版的覆盖更新。

**先证明 arm64 的新包名和自编译工具链能跑通，再建仓和切发行。** 首轮只处理实际绑定旧包名或旧私有路径的首装环节，以及阻碍双包共存的安装身份。SDK 平台、Gradle、模板等不依赖宿主包名的部分直接复用，不全量重命名 Java/Kotlin namespace，不改默认值，不把旧数据迁移混入探针。

## 迁移范围与风险

| 范围 | 决策和注意事项 |
| --- | --- |
| 仓库和许可 | 从确认过的已提交基线迁入审核后的主线及必要标签。不用共享工作区的暂存文件作为迁移输入，不镜像推送所有 refs。先审计所迁历史中的密钥容器、凭据和超限二进制；确有污染才在隔离副本过滤或采用注明来源的干净快照。保留 GPLv3、上游署名、第三方许可以及发行制品对应源码和构建配方。Git 历史不会带走旧仓的 Issues、Release 附件、Secrets 或 Star。 |
| Android 安装身份 | 拆开 `applicationId` 与源代码 `namespace`，保留类名、JNI 符号和用户项目的包名。清点合并清单、DocumentsProvider/SAF、FileProvider、权限名、广播/安装回调、Termux 组件查找、嵌入用户工程的 LogWire。运行时宿主包名与代码类名分别解析。旧新版同机时，不争抢全局 authority 或权限名、不串日志。 |
| 手机工具链 | 两个 ARM ABI 的 `libtermux-bootstrap.so` 都内嵌旧 `PREFIX`（`bash`、`apt` 和软链接均有证据），不能直接复用。新前缀的核心 deb、bootstrap、JDK 及必要依赖由自有环境重建；文本重包只用于确认适用的包。SDK 平台和其他与前缀无关的固定版本可校验后复用。记录源码提交、补丁、编译镜像/NDK、ABI、前缀和制品 SHA-256；把仓外配方与依赖变成可重建输入，不把个人绝对路径当产品依赖。 |
| 发行及下载 | 正式发布用远程 CLI；保留常规/CN × arm64/armv7，且仅整包。同一发行序列使用同一个新包名、证书和递增 `versionCode`。APK 更新、首装/按需工具清单和 APT 源分别梳理；允许固定版本、固定校验值的外部依赖，不把旧上游可变分支用作首装前置。新仓重新配置签名 Secrets、Release 及镜像最小写权限。先校验实际可下载 APK 和 CN 分卷，再发布清单；旧清单永远不指向新包。 |
| 旧用户数据 | 新包名是新装，相同证书也不会继承旧私有目录和系统授权。共享工程重新选目录授权，私有工程通过 Git 或明确导出/导入转移。旧版继续可用，不让两版同时写同一工程。SDK、Termux 和缓存重建；普通工程 ZIP 不携带明文签名密码或凭据，工程原签名从单独备份安全导入。首版工程和工程签名可迁；会话先支持导出留存，不承诺自动恢复，账号和授权重新配置。 |
| 回退 | 门槛未过，不切更新端点、不要求用户卸载旧版。独立版已安装后的回退是恢复最后已知可用代码并用同一新包名、同一签名、更高 `versionCode` 发修复包，不依赖系统允许降级。 |

主要核对位置：`core/app/build.gradle.kts`、`core/app/src/main/AndroidManifest.xml`、`termux/shared/.../TermuxConstants.java`、`termux/application/.../TermuxInstaller.java`、`external/logwire`、`tools/repack-package.README.md`、`tools/apt-mirror`、`.github/workflows/asm_build.yml`、`tools/publish-cn-apk.ps1`。应用更新入口与 `AcsProvider`、`IdeSetupConfigurationFragment` 的工具清单不是一条链路，不能只改一个仓库常量。

## 正式首发门槛

| 门槛 | 通过证据 |
| --- | --- |
| 独立构建 | 干净检出和空缓存的远程 runner 连续两次成功出包；不需要旧仓写权限、个人绝对路径和未登记的本地文件。普通 push/PR 产生 0 个 Release。 |
| APK、更新和共存 | 4/4 APK 的包名、ABI、版本、证书和清单匹配；合并清单无旧版冲突。新旧同机启动且旧数据不变，安装回调和日志进正确的 App。常规和 CN 分别完成 `N → N+1` 覆盖且保留新数据；错包名、错证书及降级包在交给系统安装器前被拒绝。 |
| 干净首装 | 两个承诺支持的 ABI 均实跑；arm64 覆盖 Android 10 和 16。无旧缓存完成终端、工具安装、模板同步、编译、安装运行和日志。必需工具均有固定版本、可追溯来源、SHA-256，活动路径无旧前缀。 |
| 国内分发 | GitHub 不可达时 CN 仍能首装；两个 ABI 的 CN 资产可下载、正确拼接并通过 SHA-256 和签名校验；没有热更新补丁或指向旧版的更新请求。 |
| 迁移和退路 | 实测一份旧私有工程能够导出、还原、源码校验一致并用原工程签名构建。回退预案不碰旧版数据、不要求降级或卸载，且不改已安装独立版的签名。 |

## 第一轮 arm64 探针

- 基线 `b27382f7`，候选 ID `dev.acs.probe1`（不是正式包名），只在隔离副本改代码，独立测试签名。只针对黑鲨 `9c18cb30`（Android 10）；设备操作前先协调使用权。
- 先用自编译配方产出新前缀 bootstrap、APT/JDK 最小闭包，记录制品哈希。可用受控离线制品，不借旧 UID、缓存或 Ubuntu/proot 替代原生 Termux。
- 内测 APK 静态核对新 ID、arm64、证书及合并清单后再装：旧包不卸载、不重装、不清数据。核对旧安装状态前后一致，新 App UID 和目录独立，终端执行并验证新 `PREFIX`、`HOME` 与 JDK/SDK。
- 通过内置 Empty Activity 创建探针私有目录内的 Kotlin 工程；以 IDE 同步完成、IDE 本地编译返回成功且出现模板 APK 为闭环证据。本轮不代替双 ABI、Android 16、双渠道发行或旧数据迁移验收。

### 首轮验证记录（2026-12-08）

| 步骤 | 状态 | 证据 |
| --- | --- | --- |
| 源码基线和设备预检 | 已确认 | `b27382f7` 已导出；黑鲨仍有 `com.tom.rv2ide`，候选 ID 未安装。 |
| 新前缀制品 | 静态核验通过 | 从 Termux 配方提交 `3dd560a19cafa0ee55b4371b7d86c3fc772de95a` 交叉编译 Bash、APT 2.8.4、OpenJDK 25.0.5.1 等。bootstrap 含 72 包、另有 32 个 JDK 安装包；JNI ZIP、ABI、依赖版本、SDK 36 和 SHA-256 已核对，未把真机运行算作通过。 |
| 合并清单和 Kotlin 编译 | 通过 | `:core:app:processDebugMainManifest --offline` 和 `:core:app:compileDebugKotlin --offline` 成功；安装 ID 为 `dev.acs.probe1`，组件类名不变；Provider authority 和声明的自定义权限不再使用旧 ID。最终 APK 仍须再核对。 |
| 探针 APK | 通过 | `dev.acs.probe1` / versionCode 1090 / 仅 arm64，v2 专用证书 `02512a69…c84b`；10 个 authority 和声明的权限均为新前缀；APK 内嵌 bootstrap ZIP 字节 SHA 与生成输入一致；33/33 离线制品校验通过。 |
| 共存与首装 | 通过 | 全新安装（不带 `-r`/`-d`），旧版 UID 10304、versionCode、lastUpdateTime 前后不变；新 UID 10374、数据目录独立。首装终端返回 0；以探针身份复核 bash 5.3.20、java/javac 25.0.5.1、dpkg 104 包均为 `ii`、APT 无活动源、aapt2 SHA 与随包一致，活动路径无旧前缀。 |
| 模板同步与构建 | 通过（含绕行） | Empty Activity Kotlin（AGP 9.2.0 / Kotlin 2.3.21 / SDK 36，模板默认值未改），存于探针私有 HOME。首次同步因 `usr/tmp` 缺失失败（见下）；仅重启探针进程后同步成功，依赖从阿里云镜像现拉，未借旧缓存。IDE `:app:assembleDebug` 报 `BUILD SUCCESSFUL in 2m 32s`，产出 `app-debug.apk`（SHA `51ab116a…b543`，`com.example.myapp837264`，工程自身 Android Debug 证书）。模板未安装运行，日志去向未实测。 |

### 首轮发现

- **既有缺陷（非迁移引入，旧版同样存在）**：`termux/shared/.../FileUtils.java:1313` 的 `clearDirectory` 用 `PathsKt.deleteRecursively` 删除了目录本身，与注释“只清内容”不符。`TermuxService.onDestroy` 清 `$TMPDIR` 后 `usr/tmp` 消失，同进程内 Gradle 报 `java.io.tmpdir ... doesn't exist`，直到进程重启由 `Environment` 补建。`TermuxInstaller.java:295` 清 `~/storage` 同受影响。修法：只删子项。
- **隔离缺陷（正式迁移必须改）**：
  - `PermissionsFragment.kt:171` 用编译期 `BuildInfo.PACKAGE_NAME` 构造 `package:` URI，安装权限按钮打开的是旧版的设置页；应改为运行时包名。
  - `LogSender.java:54/60/177` 硬编码旧包名与 action 并 `bindService` 旧版；`logging/logsender/src/main/AndroidManifest.xml:25` 硬编码旧前缀 `uses-permission`（旧版声明为 `normal`，会被授予）。用户工程注入的 LogSender 同样指向旧版。
  - `JdkMirror`、`PythonMirror`、`RgMirror`、`NodeMirror` 指向按旧前缀编译的 deb；`ReleaseAssets.java:91` 与 `KotlinLspUpdater` 仍使用旧发布源。
- **体验问题**：`PermissionsFragment` 的权限状态是 `by lazy`，在外部完成授权后不刷新，需重建页面。
- **工具链缺口**：随包 SDK 不含 platform-tools，同步报警告，不影响本轮构建。
- **范围外偏差**：Kotlin LSP 由人工点击安装，从 `acs-lsp-mirror` 下载，保留并记录。探针向导因 `:171` 缺陷打开旧版设置页，测试中误把旧版 `REQUEST_INSTALL_PACKAGES` 关为 `deny`，已立即恢复为 `allow` 并在后续每步复核；旧版其他状态未变。
- **本轮未覆盖**：armv7、Android 16、双渠道发行、`N → N+1` 覆盖更新、旧数据迁移（模板安装运行与日志去向已在第二轮补测）。

### 第二轮验证：修复版探针（2026-12-09）

仅在隔离副本修复三处（`evidence/probe-fix.diff`，主仓未改）：`FileUtils.clearDirectory` 只删子项；`PermissionsFragment` 用运行时包名；`LogSender` 常量与 logsender 清单的 `queries`/`uses-permission` 改为探针 ID（正式迁移须由 `applicationId` 生成，不得硬编码）。重建 APK SHA `2a18e513…0744`，包名、证书、ABI、bootstrap 与离线制品核验同首轮。卸载探针自身后全新安装（UID 10375），旧版全程不变。

| 步骤 | 状态 | 证据 |
| --- | --- | --- |
| 权限向导 | 通过 | 「安装软件包」打开探针自己的设置页（开关初始关闭），MIUI 拦截页显示 ACS Migration Probe；返回后两个授权按钮经回调变灰，无需重启。旧版 appop 未被触碰。 |
| 首装后同进程同步 | 通过，无需绕行 | 首装终端退出、TermuxService 实例已重建，同一 PID 内 `usr/tmp` 仍在，Empty Activity 首次同步 128 s 达「项目已初始化」。`onDestroy` 为 verbose 日志，执行过一次系由服务 createTime 与 PID 推断。 |
| 模板构建、安装与运行 | 通过 | `:app:assembleDebug` 成功；经系统安装器安装 `com.example.myapp897191` 并启动。 |
| 日志去向 | 通过（需开启开关） | `DevOpsPreferences.logsenderEnabled` 默认 `false`，默认构建不注入日志库（未生成 `ide-logger-init.gradle`，模板 dex 无 LogWire）。在探针「隐私、开发者与关于 → 开发者选项 → 启用 LogSender」开启后重建：模板 dex 含 LogWire 与 `dev.acs.probe1`、无 `com.tom.rv2ide`；运行时 `Bind service result: true` → `Service connected` → 持续 `Sent`，探针 `LogReceiverService` 的客户端为模板进程；旧版进程未被拉起。 |

- 实际走的日志通道是 `external/logwire`（目标包取自 `LWProperties.PACKAGE_NAME`，同样须改为由 `applicationId` 生成）。`logging/logsender` 的修复只做了静态核验：合并清单中已无旧前缀。用户工程经 `LogSenderPlugin` 走 Maven 依赖的那条路径本轮未触发。
- 遗留：Kotlin LSP 安装对话框会遮挡编辑器状态栏，自动化需先关掉；LSP 与组件更新仍指向旧发布源。
- 证据：`evidence/apk2-verify.txt`、`logwire-aar-verify.txt`、`device-reinstall-r2.txt`、`device-onboarding-r2.txt`、`device-sync-r2.txt`、`tmp-fix-exercised-check.txt`、`device-build-run-r2b.txt`、`logsender-default-check*.txt`、`device-enable-logsender-5.txt`、`device-logwire-e2e-2.txt`、`device-cleanup-r2.txt`；截图与日志在 `evidence/ui2/`。

证据目录：`F:/acs-build-cache/acs-migration-probe-20261208/`。`offline-inputs.json` 记录包版本、SDK 来源和制品哈希；`bootstrap.log`、`termux-apt-triehash.log`、`termux-jdk25-resumed.log` 分别记录 bootstrap、APT 和 JDK 构建。WSL 在独立 `/data` 和 NDK 副本中编译，原自编环境未改。探针配方仅为首轮解开 Python/Tk 和 PulseAudio/libsndfile/mpg123 构建环，不能当作发布配方。实机证据在 `evidence/`：`apk-verify*.txt`（探针 APK）、`device-install.txt`、`device-setup-verify*.txt`（共存与首装）、`device-sync-failure.txt`、`tmp-deletion-source*.txt`、`cleardirectory-origin.txt`（tmp 根因）、`device-sync-retry.txt`、`device-first-build.txt`、`template-apk-verify.txt`（同步与构建），截图与进程日志在 `evidence/ui/`。
