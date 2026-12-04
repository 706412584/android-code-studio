#!/bin/bash
# repack-package.sh —— 把 Termux 官方源的 deb 重打包为 ACS 前缀（com.tom.rv2ide）
#
# 用途：官方 deb 的安装路径写死 ./data/data/com.termux，在 ACS（包名
#       com.tom.rv2ide）下 dpkg 直接 Permission denied。本脚本下载官方 deb、
#       重写全部路径与维护脚本 shebang、重打包并校验零残留。
#
# 产出：<out>/<pkg>_<version>_<arch>.deb + stdout 打印 sha256（供 JdkMirror/
#       NodeMirror 式的代码登记，或上传 Gitee Release 后记录）。
#
# 用法（在 WSL 里跑；官方源需要代理时用环境变量 http_proxy/https_proxy）：
#   ./repack-package.sh <package> [more packages...]
#   ./repack-package.sh nodejs-lts npm          # 按官方源当前最新版
#   ./repack-package.sh -v 24.23.0 nodejs-lts   # 指定版本
#   ./repack-package.sh --all-arch nodejs-lts   # aarch64 + arm + i686 + x86_64
#
# 关于 sha256 可重复性：tar 层（安装内容）已用固定 epoch 钉死，两次产出的
# data.tar/control.tar 完全一致；但 ar 归档头带构建时刻，**整包 hash 每次不同**。
# 登记哈希时以本次产出打印的为准（上传什么记什么），不要试图复算。
# 依赖：curl、dpkg-deb、file、sed、awk（WSL Ubuntu 默认齐）。
#
# 注意：
# - 包名含 "+"（如 libc++）：Gitee 附件名里 + 会被上传接口变成空格——上传前
#   请改名（本次 nodejs 链用 libcxx 代替，deb 内 Package 名不变，不影响安装）。
# - 只重打包**运行时不需要改名的二进制**。极少数包（如 termux-tools）自身
#   带硬编码包名行为，官方对 ACS 前缀另有适配版，不要用本脚本处理它们。

set -euo pipefail

REPO="https://packages-cf.termux.dev/apt/termux-main"
SRC_PKG_NAME="com.termux"
DST_PKG_NAME="com.tom.rv2ide"
OUT_DIR="${OUT_DIR:-./repacked}"
ARCH="${ARCH:-aarch64}"
VERSION=""
ALL_ARCH=false
# 可重复产出的归一化时间戳（1970-01-01）。见 repack_one 里的说明。
REPACK_EPOCH="${REPACK_EPOCH:-0}"

usage() {
    sed -n '2,25p' "$0" | sed 's/^# \{0,1\}//'
    exit 1
}

while [[ $# -gt 0 ]]; do
    case "$1" in
        -v|--version) VERSION="$2"; shift 2;;
        -a|--arch) ARCH="$2"; shift 2;;
        --all-arch) ALL_ARCH=true; shift;;
        -h|--help) usage;;
        -*) echo "unknown option: $1"; usage;;
        *) PKGS+=("$1"); shift;;
    esac
done
[[ ${#PKGS[@]} -eq 0 ]] && usage

mkdir -p "$OUT_DIR"
WORK=$(mktemp -d /tmp/repack.XXXXXX)
trap 'rm -rf "$WORK"' EXIT

# ---------- 1. 从官方源索引解析下载路径 ----------
# 输出（tab 分隔）：filename  version
# 索引先落到临时文件再 awk——管道直连会让 awk 的 exit 触发 curl SIGPIPE
# （表现为无害但吓人的 `curl: (23)` 报错）。
query_index() {
    local pkg="$1" arch="$2" ver_want="${3:-}"
    local idx="$WORK/Packages-$arch"
    if [[ ! -s "$idx" ]]; then
        curl -sS --max-time 120 -o "$idx" "$REPO/dists/stable/main/binary-$arch/Packages"
    fi
    awk -v pkg="$pkg" -v want="$ver_want" '
        /^Package: /{name=substr($0,10)}
        /^Version: /{ver=substr($0,10)}
        /^Filename: /{
            fn=substr($0,11)
            if (name==pkg && (want=="" || ver==want)) { print fn "\t" ver; exit }
        }
    ' "$idx"
}

# ---------- 2. 单个 deb 重打包 ----------
repack_one() {
    local pkg="$1" arch="$2" ver_want="$3"
    local row fn ver
    row=$(query_index "$pkg" "$arch" "$ver_want")
    if [[ -z "$row" ]]; then
        echo "ERROR: $pkg ($arch)${ver_want:+ version $ver_want} 不在官方源索引中" >&2
        return 1
    fi
    fn="${row%%$'\t'*}"; ver="${row##*$'\t'}"
    local base orig out
    base="$(basename "$fn")"                       # nodejs-lts_24.23.0_aarch64.deb
    orig="$WORK/$base"
    out="$OUT_DIR/$base"

    echo "=== [$pkg $ver $arch] $base"
    curl -sS --max-time 600 -o "$orig" "$REPO/$fn"
    local dir="$WORK/rp-$pkg-$arch"
    rm -rf "$dir"; mkdir -p "$dir"
    dpkg-deb -R "$orig" "$dir"

    # 目录级迁移：data/data/com.termux → data/data/<新包名>
    if [[ -d "$dir/data/data/$SRC_PKG_NAME" ]]; then
        if [[ -d "$dir/data/data/$DST_PKG_NAME" ]]; then
            echo "FATAL: $dir 已存在 $DST_PKG_NAME（不该发生）" >&2; return 1
        fi
        mv "$dir/data/data/$SRC_PKG_NAME" "$dir/data/data/$DST_PKG_NAME"
    fi

    # 文本级重写：维护脚本、conffiles、包内文本（.sh/.py/.js/.pc 等）
    # 二进制文件不碰（dpkg-deb 重建 data.tar 时按原样打包）。
    local cnt=0 f
    while IFS= read -r -d '' f; do
        if file -b --mime "$f" 2>/dev/null | grep -q "^text/"; then
            if grep -q "data/data/$SRC_PKG_NAME" "$f" 2>/dev/null; then
                sed -i "s|data/data/$SRC_PKG_NAME|data/data/$DST_PKG_NAME|g" "$f"
                cnt=$((cnt+1))
            fi
        fi
    done < <(find "$dir" -type f -print0)

    # dpkg-deb -b 要求维护脚本可执行（R 解出的原值理论保留，sed 后统一补齐）
    local s
    for s in preinst postinst prerm postrm triggers; do
        [[ -f "$dir/DEBIAN/$s" ]] && chmod 755 "$dir/DEBIAN/$s"
    done
    [[ -f "$dir/DEBIAN/conffiles" ]] && chmod 644 "$dir/DEBIAN/conffiles"

    # 可重复产出：dpkg-deb -b 会把「解包目录里的 mtime」原样打进 tar，而 -R 解出时
    # 目录/DEBIAN 层的 mtime 是解包时刻——同一输入每跑一次 hash 都变，没法登记。
    # 钉一个固定 epoch（默认 0 = 1970）到所有条目，产出即为输入的确定函数。
    find "$dir" -print0 | xargs -0 touch --no-dereference -d "@$REPACK_EPOCH"

    dpkg-deb -b "$dir" "$out" >/dev/null

    # ---------- 3. 校验：零残留 + 元数据完好 ----------
    local bad
    bad=$(dpkg-deb -c "$out" 2>/dev/null | grep -c "com\.termux/files" || true)
    if [[ "$bad" -ne 0 ]]; then
        echo "FATAL: $out 仍有 $bad 处 com.termux 路径残留" >&2
        return 1
    fi
    # 维护脚本 shebang 抽查
    for s in preinst postinst prerm postrm; do
        if [[ -f "$dir/DEBIAN/$s" ]] && head -1 "$dir/DEBIAN/$s" | grep -q "$SRC_PKG_NAME"; then
            echo "FATAL: $out 的 $s shebang 未重写" >&2; return 1
        fi
    done
    echo "    rewritten files: $cnt  →  $out ($(stat -c%s "$out") bytes)"
    echo "    sha256: $(sha256sum "$out" | cut -d' ' -f1)"
}

# ---------- 主流程 ----------
rc=0
for pkg in "${PKGS[@]}"; do
    if $ALL_ARCH; then
        for a in aarch64 arm i686 x86_64; do
            repack_one "$pkg" "$a" "$VERSION" || rc=1
        done
    else
        repack_one "$pkg" "$ARCH" "$VERSION" || rc=1
    fi
done
echo
echo "=== 产出目录: $OUT_DIR ==="
ls -la "$OUT_DIR"
exit $rc
