#!/usr/bin/env bash
# 重建原生分析引擎的组件包：radare2 + r2ghidra（Android arm64）。
#
# 引擎不随 APK 打包，而是作为可选组件发到项目 Release（tag 见 core/app 里 ReleaseAssets 的
# RELEASE_TAG），首次使用时才下载。本脚本的产物（默认都在 build/r2-bundle 下，不进 git）：
#   stage/arm64-v8a/r2.so         启动器。文件名必须以 r2 开头——r2 按 argv[0] 的基名分派主程序
#   stage/arm64-v8a/libr_*.so     引擎的 23 个库（官方构建，去符号）
#   stage/arm64-v8a/r2ghidra.so   反编译插件（本脚本交叉编译）
#   stage/arm64-v8a/r2sleigh.so   Ghidra 处理器规格，其实是一个 zip
#   stage/native/NOTICE、licenses/ 第三方许可声明与许可证全文
#   dist/acs-r2-<版本>-arm64-v8a.zip   以上全部打成的组件包；脚本最后打印它的 sha256
#
# 发布：tools/publish-optional-components.ps1 上传组件包。应用只认 ReleaseAssets.R2_ENGINE 里
# 钉住的 sha256，对不上就不安装，所以重新打包后必须把新打印的值填回那里。
#
# 为什么引擎用官方二进制、插件自己编：官方 Android arm64 包是唯一可追溯的构建，重新编译
# 省不了多少体积；而 r2ghidra 没有 Android 预编译包，只能对着官方库的头文件交叉编译。
# 插件与引擎必须同版本（r2 加载插件时校验 ABI 版本），所以下面的版本号要一起升，
# 并同步 core/ai-tool 里 R2Runtime.VERSION 与 ReleaseAssets 里的文件名。
#
# 规格只带 Android 原生库会用的三种架构，且每种只留 r2ghidra 实际会选中的那一个语言
# （r2ghidra src/ArchMap.cpp：arm64→AARCH64:LE:64:v8A，arm32→ARM:LE:32:v7，x86/x64→x86:LE:{32,64}:default）。
# 同族的其它 .sla（大端、ARMv4/5/6/8、Apple 变体）r2 选不到；.ldefs/.cspec/.pspec 全留，体积很小。
# r2 的 share 目录（主题、脚本、Windows 类型库等）不打包——实测对工具用到的命令没有影响。
#
# 用法：
#   tools/r2-bundle/build.sh                    # 全流程
#   NDK=/path/to/ndk/28.* tools/r2-bundle/build.sh
#   SKIP_PLUGIN=1 tools/r2-bundle/build.sh      # 只更新引擎与规格，保留现有插件
#   WORK=/dir tools/r2-bundle/build.sh          # 下载缓存、暂存与中间文件（默认 build/r2-bundle）
#   python tools/r2-bundle/package.py stage dist/xxx.zip   # 只把现成的暂存目录重新打包
#
# 依赖：NDK r28+（clang、llvm-strip、llvm-nm）、python 3、curl、unzip。
# meson 与 ninja 装进 $WORK 下的 venv；已有安装的话可用 MESON=、NINJA= 直接指定。
# 首次运行需要联网下载 4 个固定 sha256 的输入包，之后走缓存。

set -euo pipefail

R2_VERSION=6.2.6
R2GHIDRA_VERSION=6.2.6
# 与官方 r2 包的构建目标一致（ACS 的 minSdk 是 26）。
API=28
SLEIGH_FAMILIES="AARCH64 ARM x86 data"
SLEIGH_LANGUAGES="AARCH64.sla ARM7_le.sla x86.sla x86-64.sla"

BASE_URL=https://github.com/radareorg/radare2/releases/download
R2GHIDRA_URL=https://github.com/radareorg/r2ghidra/releases/download
R2_ANDROID_SHA256=dc7e71c8d6dd9692f0a1a6c12b4717873b3e3771e1b57a5c3c08e760f9a3e40c
R2_SOURCE_SHA256=1a0e09c0f781337ae8cd3f4a1d295ac64344d0b019031f75755dbc8e246b9f8a
R2GHIDRA_SOURCE_SHA256=4fe9aeb4ab226b6b552b5d61a284f9b6b08b20579bbac1bcaa6785bfe957991f
SLEIGH_SHA256=dc824a89a0cdb589407932875da1e3e5eb86f8f8fa37e01920489a73b73efc2c

ROOT="$(cd "$(dirname "${BASH_SOURCE[0]}")/../.." && pwd)"
HERE="$ROOT/tools/r2-bundle"
WORK="${WORK:-$ROOT/build/r2-bundle}"
DL="$WORK/downloads"
STAGE="$WORK/stage"
JNI="$STAGE/arm64-v8a"
ASSETS="$STAGE/native"
PACKAGE="$WORK/dist/acs-r2-$R2_VERSION-arm64-v8a.zip"

# 原生 Windows 工具（clang、meson、python）不认 /d/... 这种 MSYS 路径：关掉参数改写，
# 传给它们的路径一律过 to_native 转成 D:/...。
case "$(uname -s)" in
  MINGW*|MSYS*|CYGWIN*)
    export MSYS_NO_PATHCONV=1 MSYS2_ARG_CONV_EXCL='*'
    to_native() { cygpath -m "$1"; }
    ;;
  *)
    to_native() { echo "$1"; }
    ;;
esac

sha256_of() { sha256sum "$1" | cut -d' ' -f1; }

extract_files() { # 压缩包 目标目录：只解出普通文件，跳过符号链接
  "$VENV_PY" - "$(to_native "$1")" "$(to_native "$2")" <<'PY'
import sys, tarfile
with tarfile.open(sys.argv[1]) as archive:
    for member in archive:
        if member.isreg():
            archive.extract(member, sys.argv[2])
PY
}

fetch() { # url sha256 文件名
  local url=$1 want=$2 dest="$DL/$3"
  if [ -f "$dest" ] && [ "$(sha256_of "$dest")" = "$want" ]; then
    echo "已缓存 $3"
    return
  fi
  mkdir -p "$DL"
  echo "下载 $url"
  curl -fL --retry 3 -o "$dest.part" "$url"
  local got
  got="$(sha256sum "$dest.part" | cut -d' ' -f1)"
  if [ "$got" != "$want" ]; then
    echo "sha256 不符：$3 期望 $want，实际 $got" >&2
    rm -f "$dest.part"
    exit 1
  fi
  mv "$dest.part" "$dest"
}

# ---- 工具 -------------------------------------------------------------------
NDK="${NDK:-${ANDROID_NDK_HOME:-${ANDROID_NDK_ROOT:-}}}"
if [ -z "$NDK" ] || [ ! -d "$NDK/toolchains/llvm/prebuilt" ]; then
  echo "请用 NDK=/path/to/ndk 指定 NDK 目录（需要 r28 或更新）" >&2
  exit 2
fi
NDK_TAG=""
for tag in windows-x86_64 linux-x86_64 darwin-x86_64; do
  if [ -d "$NDK/toolchains/llvm/prebuilt/$tag" ]; then NDK_TAG=$tag; fi
done
NDK_BIN="$(to_native "$NDK")/toolchains/llvm/prebuilt/$NDK_TAG/bin"
STRIP="$NDK_BIN/llvm-strip"
NM="$NDK_BIN/llvm-nm"

PYTHON="${PYTHON:-$(command -v python || command -v python3)}"
if [ -z "$PYTHON" ]; then
  echo "找不到 python，可用 PYTHON=/path/to/python 指定" >&2
  exit 2
fi
mkdir -p "$WORK"
if [ -n "${MESON:-}" ] && [ -n "${NINJA:-}" ]; then
  VENV_PY="$(to_native "$PYTHON")"
else
  if [ ! -e "$WORK/venv" ]; then
    "$PYTHON" -m venv "$(to_native "$WORK/venv")"
  fi
  if [ -e "$WORK/venv/Scripts/python.exe" ]; then
    VENV_BIN=Scripts; PY_EXE=python.exe; MESON_EXE=meson.exe; NINJA_EXE=ninja.exe
  else
    VENV_BIN=bin; PY_EXE=python; MESON_EXE=meson; NINJA_EXE=ninja
  fi
  VENV_PY="$(to_native "$WORK/venv/$VENV_BIN/$PY_EXE")"
  "$VENV_PY" -m pip install --quiet meson ninja
  MESON="$(to_native "$WORK/venv/$VENV_BIN/$MESON_EXE")"
  NINJA="$(to_native "$WORK/venv/$VENV_BIN/$NINJA_EXE")"
fi

# ---- 输入 -------------------------------------------------------------------
fetch "$BASE_URL/$R2_VERSION/radare2-$R2_VERSION-android-aarch64.tar.gz" "$R2_ANDROID_SHA256" r2-android.tar.gz
fetch "$BASE_URL/$R2_VERSION/radare2-$R2_VERSION.tar.xz" "$R2_SOURCE_SHA256" r2-src.tar.xz
fetch "$R2GHIDRA_URL/$R2GHIDRA_VERSION/r2ghidra-$R2GHIDRA_VERSION.tar.xz" "$R2GHIDRA_SOURCE_SHA256" r2ghidra-src.tar.xz
fetch "$R2GHIDRA_URL/$R2GHIDRA_VERSION/r2ghidra_sleigh-$R2GHIDRA_VERSION.zip" "$SLEIGH_SHA256" sleigh.zip

# ---- 引擎：官方构建去符号 ----------------------------------------------------
# 包里的启动器 bin/radare2 与库 libr_x.so 都是指向真实文件（r2blob、libr_x.so.6.2.6）的符号链接。
# 只解出普通文件：链接在 Windows 上建不出来，而且产物只需要真实文件。
rm -rf "$WORK/engine" "$WORK/r2-src" "$WORK/r2ghidra" "$WORK/sleigh" "$WORK/build"
mkdir -p "$WORK/engine" "$WORK/r2-src" "$WORK/r2ghidra" "$WORK/sleigh" "$JNI" "$ASSETS"
extract_files "$DL/r2-android.tar.gz" "$WORK/engine"
ENGINE_LIB="$(dirname "$(find "$WORK/engine" -name 'libr_core.so.*' -type f | head -1)")"
ENGINE_BIN="$(dirname "$(find "$WORK/engine" -type f -name r2blob | head -1)")"
rm -f "$JNI/r2.so" "$JNI"/libr_*.so
for lib in "$ENGINE_LIB"/libr_*.so.*; do
  name="$(basename "$lib")"
  "$STRIP" --strip-unneeded -o "$(to_native "$JNI/${name%%.so.*}.so")" "$(to_native "$lib")"
done
"$STRIP" --strip-unneeded -o "$(to_native "$JNI/r2.so")" "$(to_native "$ENGINE_BIN/r2blob")"

# ---- 插件：交叉编译 ----------------------------------------------------------
if [ -z "${SKIP_PLUGIN:-}" ]; then
  extract_files "$DL/r2-src.tar.xz" "$WORK/r2-src"
  extract_files "$DL/r2ghidra-src.tar.xz" "$WORK/r2ghidra"
  R2_SRC="$WORK/r2-src/radare2-$R2_VERSION"
  GHIDRA_SRC="$WORK/r2ghidra/r2ghidra-$R2GHIDRA_VERSION"

  # r2 的源码树不能直接当 include 路径用（缺 make install 生成的两个头，sdb 头的位置也不对）。
  "$VENV_PY" "$(to_native "$HERE/prepare_r2_headers.py")" \
    --r2-src "$(to_native "$R2_SRC")" --templates "$(to_native "$HERE/r2-headers")" \
    --out "$(to_native "$WORK/r2-include")"

  # 覆盖上游的 meson 文件：上游只支持 pkg-config 找 r2、且假定能运行目标平台产物。
  cp "$HERE/meson/r2ghidra.meson.build" "$GHIDRA_SRC/meson.build"
  cp "$HERE/meson/r2ghidra.meson_options.txt" "$GHIDRA_SRC/meson_options.txt"
  cp "$HERE/meson/ghidra-native.meson.build" "$GHIDRA_SRC/subprojects/ghidra-native/meson.build"
  cp "$HERE/meson/ghidra-native.meson_options.txt" "$GHIDRA_SRC/subprojects/ghidra-native/meson_options.txt"

  # cross 文件里的 python 只在配置阶段用（读源码清单、打补丁）。
  sed -e "s|@NDK_BIN@|$NDK_BIN|g" -e "s|@API@|$API|g" -e "s|@PY@|$VENV_PY|g" \
    "$HERE/cross-android-arm64.ini.in" > "$WORK/cross-android-arm64.ini"

  # 前缀必须按目标平台（Android/POSIX）写：只取构建产物，不执行 install。
  # 插件对着上一步放进暂存目录的那套库链接——它运行时加载的就是这些文件
  # （官方包里 libr_x.so 是链接，链接器要的是去掉版本号的文件名）。
  # 版本脚本只导出 radare_plugin；-z defs 保证没有未解析的 C++ 运行时符号（libc++ 静态链入）。
  rm -rf "$WORK/build"
  "$MESON" setup "$(to_native "$WORK/build")" "$(to_native "$GHIDRA_SRC")" \
    --cross-file "$(to_native "$WORK/cross-android-arm64.ini")" \
    --prefix /opt/r2ghidra --buildtype release \
    "-Dextra_link_args=-static-libstdc++ -Wl,-z,defs -Wl,-z,max-page-size=16384 -Wl,--version-script=$(to_native "$HERE/core_r2ghidra.map")" \
    -Dr2_incdir="$(to_native "$WORK/r2-include/libr")" \
    -Dr2_libdir="$(to_native "$JNI")" \
    -Dsleigh=false -Dtools=false
  "$NINJA" -C "$(to_native "$WORK/build")"
  rm -f "$JNI/r2ghidra.so"
  "$STRIP" --strip-unneeded -o "$(to_native "$JNI/r2ghidra.so")" "$(to_native "$WORK/build/core_r2ghidra.so")"

  # ---- 许可证文本：从同一份源码包里取，和二进制同源同版本 ----
  LICENSES="$ASSETS/licenses"
  rm -rf "$LICENSES"
  mkdir -p "$LICENSES"
  cp "$R2_SRC/COPYING.md" "$LICENSES/radare2-COPYING.md"
  cp "$GHIDRA_SRC/LICENSE.md" "$LICENSES/r2ghidra-LICENSE.md"
  cp "$GHIDRA_SRC/COPYING" "$LICENSES/r2ghidra-COPYING"
  cp "$GHIDRA_SRC/subprojects/ghidra-native/LICENSE" "$LICENSES/ghidra-native-LICENSE"
  cat > "$ASSETS/NOTICE" <<NOTICE
radare2 引擎组件包的许可声明
============================

本包是 Android Code Studio 的可选组件：原生库分析（binary_disasm）用的 radare2 引擎、
r2ghidra 反编译插件与处理器规格。它不随 APK 打包，首次使用时下载，解压后在应用数据目录里运行。

包里的二进制由 tools/r2-bundle/build.sh 从以下固定版本、固定 sha256 的上游发行物构建，
可用该脚本复现：

1. radare2 $R2_VERSION（libr_*.so、r2.so）
   https://github.com/radareorg/radare2/releases/download/$R2_VERSION/radare2-$R2_VERSION-android-aarch64.tar.gz
   官方 Android arm64 构建，只用 llvm-strip 去掉符号，代码未修改。
   License: LGPLv3（部分依赖与插件为其它许可，见 licenses/radare2-COPYING.md）

2. r2ghidra $R2GHIDRA_VERSION（r2ghidra.so）
   https://github.com/radareorg/r2ghidra/releases/download/$R2GHIDRA_VERSION/r2ghidra-$R2GHIDRA_VERSION.tar.xz
   由上述脚本交叉编译；对构建文件的适配在 tools/r2-bundle/meson/，源码未修改。
   License: LGPL-3.0-only（见 licenses/r2ghidra-LICENSE.md 与 licenses/r2ghidra-COPYING）

3. ghidra-native（随 r2ghidra 源码包分发，静态链入 r2ghidra.so）
   License: Apache License 2.0（见 licenses/ghidra-native-LICENSE）

4. SLEIGH 处理器规格（r2sleigh.so，一个 zip）
   https://github.com/radareorg/r2ghidra/releases/download/$R2GHIDRA_VERSION/r2ghidra_sleigh-$R2GHIDRA_VERSION.zip
   来自 Ghidra 项目的处理器定义，只保留 AARCH64 / ARM / x86 用到的语言文件。
   License: Apache License 2.0

Android Code Studio 自身以 GPL-3.0-or-later 发布，与上述许可兼容。
NOTICE
fi

# ---- 规格：只取需要的处理器语言，打成一个 zip --------------------------------
# 规格包与引擎放进同一个组件包；运行时由 R2Runtime 从引擎目录里读它、解压出 sleigh/。
unzip -q -o "$DL/sleigh.zip" -d "$WORK/sleigh"
SLEIGH_SRC="$(dirname "$(find "$WORK/sleigh" -name AARCH64.sla | head -1)")"
SLEIGH_OUT="$JNI/r2sleigh.so"
"$VENV_PY" - "$(to_native "$SLEIGH_SRC")" "$(to_native "$SLEIGH_OUT")" "$SLEIGH_FAMILIES" "$SLEIGH_LANGUAGES" <<'PY'
import pathlib, sys, zipfile
src, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
families, languages = sys.argv[3].split(), set(sys.argv[4].split())
missing = sorted(languages - {f.name for f in src.iterdir()})
if missing:
    sys.exit("sleigh: language files not found: " + " ".join(missing))
picked = sorted(
    f for f in src.iterdir()
    if f.is_file() and f.name.startswith(tuple(families))
    and (not f.name.endswith(".sla") or f.name in languages))
with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as z:
    for f in picked:
        info = zipfile.ZipInfo(f.name, date_time=(2026, 1, 1, 0, 0, 0))  # 固定时间戳，产物可复现
        info.compress_type = zipfile.ZIP_DEFLATED  # 传 ZipInfo 时不会沿用 ZipFile 的默认压缩
        info.external_attr = 0o644 << 16
        z.writestr(info, f.read_bytes(), compresslevel=9)
print("sleigh: %d files -> %s (%d bytes)" % (len(picked), out.name, out.stat().st_size))
PY

# ---- 校验 -------------------------------------------------------------------
# 引擎与插件都必须是 64 位小端 AArch64，且 LOAD 段按 16 KiB 对齐（16 KiB 页设备的要求）。
"$VENV_PY" - "$(to_native "$JNI")" <<'PY'
import pathlib, struct, sys
jni = pathlib.Path(sys.argv[1])
files = sorted(p for p in jni.iterdir() if p.name in ("r2.so", "r2ghidra.so") or p.name.startswith("libr_"))
if len(files) != 25:
    sys.exit("expected the launcher, 23 libr_*.so and r2ghidra.so, found %d files" % len(files))
total = 0
for f in files:
    d = f.read_bytes()
    total += len(d)
    if d[:5] != b"\x7fELF\x02" or d[5] != 1 or struct.unpack_from("<H", d, 18)[0] != 183:
        sys.exit("%s: not a little-endian AArch64 ELF64" % f.name)
    phoff = struct.unpack_from("<Q", d, 32)[0]
    phentsize, phnum = struct.unpack_from("<HH", d, 54)
    for i in range(phnum):
        base = phoff + i * phentsize
        if struct.unpack_from("<I", d, base)[0] == 1:  # PT_LOAD
            align = struct.unpack_from("<Q", d, base + 48)[0]
            if align < 0x4000:
                sys.exit("%s: LOAD segment aligned to %#x, need at least 0x4000" % (f.name, align))
print("verified %d ELF files, %d bytes (%.2f MiB)" % (len(files), total, total / 1048576))
PY
EXPORTED="$("$NM" -D --defined-only "$(to_native "$JNI/r2ghidra.so")" | awk '{print $NF}' | sort | tr '\n' ' ')"
if [ "$EXPORTED" != "radare_plugin " ]; then
  echo "r2ghidra.so 导出符号应为 radare_plugin，实际：$EXPORTED" >&2
  exit 1
fi
# 规格包是伪装成 .so 的 zip：确认它确实是 zip，且四个语言文件都在。
"$VENV_PY" - "$(to_native "$SLEIGH_OUT")" "$SLEIGH_LANGUAGES" <<'PY'
import sys, zipfile
with zipfile.ZipFile(sys.argv[1]) as z:
    names = set(z.namelist())
    if z.testzip() is not None:
        sys.exit("r2sleigh.so: corrupt archive entry " + z.testzip())
missing = [n for n in sys.argv[2].split() if n not in names]
if missing:
    sys.exit("r2sleigh.so: missing language files " + " ".join(missing))
print("verified r2sleigh.so: %d entries" % len(names))
PY

# ---- 打包：确定性 zip，应用按打印的 sha256 认它 --------------------------------
rm -f "$PACKAGE"
"$PYTHON" "$(to_native "$HERE/package.py")" "$(to_native "$STAGE")" "$(to_native "$PACKAGE")"
cat <<NEXT

组件包：$PACKAGE
把这个 sha256 填进 core/app 的 ReleaseAssets.R2_ENGINE，再用
tools/publish-optional-components.ps1 上传。
NEXT
