#!/bin/bash
# 上传 Python 3.14 闭包到 Gitee acs-apt-arm64 的 tools-debs-v1 Release
# 从 Windows 侧跑（Git Bash）：WSL 里代理劫持会 401，Windows 侧已验证可用。
# token 从 ~/.gitee_token 读，不进命令行历史。
set -u
TOKEN=$(tr -d '\r\n' < "$USERPROFILE/.gitee_token" 2>/dev/null || tr -d '\r\n' < "$HOME/.gitee_token")
[ -n "$TOKEN" ] || { echo "NO TOKEN"; exit 1; }

REPO="wu-yongchengsvip_admin/acs-apt-arm64"
TAG="tools-debs-v1"
# termux-packages output 通过 WSL 路径挂载访问
OUT="/d/../wsl$"  # 占位，实际由调用者传 deb 目录

# 文件清单（绝对路径由 $1 传入目录拼接）
FILES=(python_3.14.10-1_aarch64.deb python-ensurepip-wheels_3.14.10-1_all.deb
  gdbm_1.26-1_aarch64.deb libandroid-posix-semaphore_0.1-4_aarch64.deb
  "ncurses_6.6.20260307+really6.5.20250830_aarch64.deb")

DIR="${1:-/d/android/tmp-debs}"
cd "$DIR" || { echo "bad dir: $DIR"; exit 1; }

# 1) 找/建 Release（tools-debs-v1）
RID=$(curl -sS --max-time 30 "https://gitee.com/api/v5/repos/$REPO/releases/tags/$TAG?access_token=$TOKEN" | grep -oE '"id":[0-9]+' | head -1 | cut -d: -f2)
if [ -z "$RID" ]; then
  echo "creating release $TAG ..."
  RID=$(curl -sS --max-time 30 -X POST "https://gitee.com/api/v5/repos/$REPO/releases?access_token=$TOKEN" \
    -d "tag_name=$TAG" -d "name=$TAG" \
    -d "body=rg(ripgrep) 与 python 3.14 等 aarch64 deb（com.tom.rv2ide 前缀）" \
    | grep -oE '"id":[0-9]+' | head -1 | cut -d: -f2)
fi
[ -n "$RID" ] || { echo "no release id"; exit 1; }
echo "release $TAG id=$RID"

# 2) 逐个上传（含额外传入的第 2+ 个参数文件名，用于 rg）
ARGS=("$@")
if [ ${#ARGS[@]} -gt 1 ]; then
  FILES+=("${ARGS[@]:1}")
fi

for f in "${FILES[@]}"; do
  [ -f "$f" ] || { echo "MISSING $f"; continue; }
  echo "=== uploading $f ($(stat -c%s "$f") bytes) ==="
  curl -sS --max-time 900 -X POST \
    "https://gitee.com/api/v5/repos/$REPO/releases/$RID/attach_files" \
    -F "access_token=$TOKEN" -F "file=@$f"
  echo
done

# 3) 校验
echo "=== verify assets ==="
curl -sS --max-time 30 "https://gitee.com/api/v5/repos/$REPO/releases/tags/$TAG?access_token=$TOKEN" \
  | grep -oE '"name":"[^"]*\.deb[^"]*"'
