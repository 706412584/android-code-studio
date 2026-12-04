# repack-package.sh —— Termux 官方 deb → ACS 前缀重打包

把 Termux 官方源（packages-cf.termux.dev）的 aarch64 deb 重打包成 ACS 可安装的版本：
官方 deb 的安装路径写死 `./data/data/com.termux`，在 ACS（包名 `com.tom.rv2ide`）下
`dpkg -i` 直接 `Permission denied`。本脚本下载官方 deb → 重写全部路径与维护脚本
shebang → `dpkg-deb -b` 重打 → 校验零残留。

## 用法（WSL Ubuntu）

```bash
# 代理（官方源直连不通时）
export http_proxy=http://<网关>:7887 https_proxy=http://<网关>:7887

./tools/repack-package.sh nodejs-lts npm          # 一个或多个包，官方源最新版
./tools/repack-package.sh -v 24.23.0 nodejs-lts   # 指定版本
./tools/repack-package.sh --all-arch nodejs-lts   # 全架构（aarch64/arm/i686/x86_64）
OUT_DIR=/tmp/out ARCH=aarch64 ./tools/...         # 输出目录与架构可覆盖
```

产出 `./repacked/<name>_<ver>_<arch>.deb`，stdout 打印 sha256。

## 之后的两步（人工）

1. **上传**：`curl -K`（token 从配置文件读，不进命令行）传到 Gitee
   `wu-yongchengsvip_admin/acs-apt-arm64` 对应 Release（如 `node-debs-v1`）。
   ⚠️ **资产名不能含 `+`**：Gitee 上传接口会把 `++` 变空格（libc++ → `libc  `），
   上传前改名（如 `libcxx`），deb 内 Package 名不受影响。
2. **登记**：在 App 代码里登记文件名 + sha256（参照 `NodeMirror` / `JdkMirror`
   的 PACKAGES 表）。>100MB 的包按 95MB 分卷（参照 JDK25 的 part.00/01）。

## 已知边界

- **sha256 每次产出不同**：tar 层（安装内容）已钉死确定，但 ar 归档头带构建时刻。
  上传什么就登记什么，不要复算。
- **同包名不同 ABI 的依赖**要特别处理（见 `NodeMirror.PACKAGES` 的例子）：
  - libicu 77→79：按 `.so.79` 文件存在判「已装」，包名判会漏装
  - libc++ 28c→30：按 dpkg status 版本判（NDK 新符号 `__hash_memory`）
- **`termux-tools` 这类带包名硬编码行为的包**不要用本脚本——官方对 ACS 前缀
  另有适配版本。
- 需要改源码/打补丁的（如 openjdk-25 的 37 个 Android patch）走 termux-packages
  自编译（参照 `~/termux-packages-jdk25`，`properties.sh` 改包名后全源码构建）。

## 与 apt-mirror 的关系

| 工具 | 场景 |
|---|---|
| `repack-package.sh`（本工具） | 单个包：官方 deb → ACS 前缀 deb，喂给镜像登记或手动安装 |
| `apt-mirror/build-mirror.ps1` | 整个首装闭包：本地镜像 → file: 本地源 tar，一次性恢复 |
