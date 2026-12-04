#!/usr/bin/env bash
# 在 Linux/WSL 重建 ACS 可选 CMake 包：build.sh <Linux x86_64 NDK 路径> <独立工作目录>
# 需要宿主 CMake、Ninja、curl、Python 3、OpenSSL 构建用的 Perl 和 make。JOBS 可限制并行度。
set -euo pipefail

NDK=$(realpath "${1:?指定 Android NDK 根目录}")
WORK=$(realpath -m "${2:?指定独立工作目录（建议在 WSL 的 Linux 文件系统）}")
JOBS=${JOBS:-8}
VERSION=4.5.1
NINJA_VERSION=1.13.2
NINJA_REV=3441b633c2fe2c494e958780ba0f4227b1327634
OPENSSL_VERSION=3.5.10
# Android 静态构建参考；只使用其 Bionic 兼容文件，不执行远端构建脚本。
RECIPE_REV=637dc8373b9092d84e334b18898fa2c931a603c9
TC="$NDK/toolchains/llvm/prebuilt/linux-x86_64/bin"
CC="$TC/aarch64-linux-android26-clang"
CXX="$CC++"
[[ -x "$CC" && -x "$CXX" ]] || { printf '无可用的 ARM64 NDK 编译器：%s\n' "$TC" >&2; exit 1; }

CACHE="$WORK/downloads"
mkdir -p "$CACHE" "$WORK/dist"
RUN=$(mktemp -d "$WORK/build.XXXXXXXX")
printf '本次构建目录：%s\n' "$RUN"
export LC_ALL=C SOURCE_DATE_EPOCH=0

fetch() {
    local url=$1 sha=$2 file="$CACHE/$3"
    if [[ ! -f "$file" ]] || ! printf '%s  %s\n' "$sha" "$file" | sha256sum --check --status; then
        curl --fail --location --silent --show-error --retry 2 --max-time 180 "$url" -o "$file.part"
        printf '%s  %s\n' "$sha" "$file.part" | sha256sum --check
        mv "$file.part" "$file"
    fi
    local dest="$RUN/$4"
    mkdir "$dest"
    tar -xzf "$file" --strip-components=1 -C "$dest"
}

fetch "https://github.com/Kitware/CMake/releases/download/v$VERSION/cmake-$VERSION.tar.gz" \
    a79bf33cbe05686fdf79c2bbbcfe5e8e62ad16d3d540fa737cbedfeed41fb69e "cmake-$VERSION.tar.gz" cmake
fetch "https://github.com/openssl/openssl/releases/download/openssl-$OPENSSL_VERSION/openssl-$OPENSSL_VERSION.tar.gz" \
    809c73022dfbda5dc7c6c6908cb838d59cbbace61c02f4e6b5cbf0b3c456ca03 "openssl-$OPENSSL_VERSION.tar.gz" openssl
fetch "https://codeload.github.com/ninja-build/ninja/tar.gz/$NINJA_REV" \
    bccc6197cd8c3ac2a439e26d6bf41506fe49c430cf3d593269a15379f24266ee "ninja-$NINJA_VERSION.tar.gz" ninja
fetch "https://codeload.github.com/HomuHomu833/cmake-custom/tar.gz/$RECIPE_REV" \
    2103ed7c91286762cfd0d87030118ea03385cb7f07e83f68aa52eaf9f96fb2ef cmake-custom.tar.gz recipe

COMPAT="$RUN/recipe/patches/cmake"
"$CC" -c "$COMPAT/bionic_tls_align.S" -o "$RUN/bionic_tls_align.o"
LINK_FLAGS="-static -Wl,-z,max-page-size=16384 $RUN/bionic_tls_align.o"
common=(
    -G Ninja -DCMAKE_SYSTEM_NAME=Linux -DCMAKE_SYSTEM_PROCESSOR=aarch64
    -DCMAKE_BUILD_TYPE=Release -DBUILD_TESTING=OFF
    "-DCMAKE_C_COMPILER=$CC" "-DCMAKE_CXX_COMPILER=$CXX"
    "-DCMAKE_EXE_LINKER_FLAGS=$LINK_FLAGS" "-DCMAKE_AR=$TC/llvm-ar"
    "-DCMAKE_RANLIB=$TC/llvm-ranlib" "-DCMAKE_STRIP=$TC/llvm-strip"
    "-DCMAKE_CXX_COMPILER_AR=$TC/llvm-ar" "-DCMAKE_CXX_COMPILER_RANLIB=$TC/llvm-ranlib"
)
STAGE="$RUN/stage/$VERSION"

# Android API 26 没有 posix_spawn；复用已固定的上游 Ninja 兼容实现。
cmake -S "$RUN/ninja" -B "$RUN/ninja-out" "${common[@]}" \
    "-DCMAKE_CXX_FLAGS=-include $COMPAT/android_compat.h" "-DCMAKE_INSTALL_PREFIX=$STAGE"
cmake --build "$RUN/ninja-out" --parallel "$JOBS"
cmake --install "$RUN/ninja-out" --strip

(
    cd "$RUN/openssl"
    CC="$CC" AR="$TC/llvm-ar" RANLIB="$TC/llvm-ranlib" \
        ./Configure linux-aarch64 no-shared no-module no-dso no-tests no-async no-afalgeng \
        --prefix="$RUN/ssl" --libdir=lib --openssldir=/etc/ssl
    make -j"$JOBS" build_libs
    make install_dev
)

# 取上游配方的 Android 专用适配。匹配点必须存在，避免换源码时静默跳过补丁。
python3 - "$RUN/cmake" <<'PY'
import sys
from pathlib import Path

root = Path(sys.argv[1])


def replace(path, old, new):
    path = root / path
    text = path.read_text()
    if old not in text:
        raise SystemExit(f"补丁匹配失败：{path}: {old!r}")
    path.write_text(text.replace(old, new))


# Android API 26 的头文件不提供 libuv 使用的 affinity/posix_spawn 接口。
# 保留 libuv 自带的 fork/exec 路径，不改它的子进程协议。
uv = "Utilities/cmlibuv/src/unix/process.c"
# Bionic 的时间接口已在 libc 内，没有单独的 librt。
replace("Utilities/cmlibuv/CMakeLists.txt", "list(APPEND uv_libraries dl rt)",
        "list(APPEND uv_libraries dl)")
replace(uv, "#if defined(__linux__) || defined(__FreeBSD__)",
        "#if (defined(__linux__) || defined(__FreeBSD__)) && !defined(__ANDROID__)")
spawn_guard = "#if !defined(__ANDROID__) || __ANDROID_API__ >= 28\n"
replace(uv, "static uv_once_t posix_spawn_init_once", spawn_guard + "static uv_once_t posix_spawn_init_once")
replace(uv, "} posix_spawn_fncs;", "} posix_spawn_fncs;\n#endif")
replace(uv, "#if defined(__APPLE__)\nstatic void uv__spawn_init_can_use_setsid",
        spawn_guard + "#if defined(__APPLE__)\nstatic void uv__spawn_init_can_use_setsid")
replace(uv, "static int uv__spawn_and_init_child_fork(", "#endif\n\nstatic int uv__spawn_and_init_child_fork(")
replace(uv, "  uv_once(&posix_spawn_init_once", spawn_guard + "  uv_once(&posix_spawn_init_once")
replace(uv, "  if (err != UV_ENOSYS)\n    return err;\n\n  /* This pipe",
        "  if (err != UV_ENOSYS)\n    return err;\n#endif\n\n  /* This pipe")
# SDK 目录安装不是 Termux 包：即使 PREFIX 未设或没有对应头文件，也能配置工程。
replace("Modules/CMakeDetermineSystem.cmake", "        file(READ ${_ANDROID_API_LEVEL_H} _ANDROID_API_LEVEL_H_CONTENT)",
        '        set(_ANDROID_API_LEVEL_H_CONTENT "")\n'
        '        if(EXISTS "${_ANDROID_API_LEVEL_H}")\n'
        '          file(READ "${_ANDROID_API_LEVEL_H}" _ANDROID_API_LEVEL_H_CONTENT)\n'
        '        endif()')
# 保留 CMake 原有显式 CA 与 SSL_CERT_* 优先级，其后使用 ACS/Termux 的 CA bundle。
replace("Source/cmCurl.cxx", '#  define CMAKE_CAFILE_FEDORA',
        '#  ifdef __ANDROID__\n'
        '  else if (cmSystemTools::GetEnv("HOME", env_ca) &&\n'
        '           cmSystemTools::FileExists(env_ca += "/../usr/etc/tls/cert.pem", true)) {\n'
        '    ::CURLcode res = ::curl_easy_setopt(curl, CURLOPT_CAINFO, env_ca.c_str());\n'
        '    check_curl_result(res, "Unable to set TLS/SSL Verify CAINFO: ");\n'
        '  }\n'
        '#  endif\n'
        '#  define CMAKE_CAFILE_FEDORA')
PY

# libarchive 需要 iconv。API 26 头文件隐藏这三项声明，但 NDK 静态 libc 已提供实现。
# 仅给此次静态构建的 libarchive 暴露声明，不修改 NDK 或放宽其它 API 检查。
SYSROOT="$TC/../sysroot"
python3 - "$SYSROOT/usr/include/iconv.h" "$RUN" <<'PY'
import sys
from pathlib import Path

header = Path(sys.argv[1]).read_text()
guard = "#if __BIONIC_AVAILABILITY_GUARD(28)"
annotation = " __INTRODUCED_IN(28)"
assert header.count(guard) == header.count(annotation) == 3
Path(sys.argv[2], "iconv.h").write_text(header.replace(guard, "#if 1").replace(annotation, ""))
PY

# 不让交叉构建找到宿主的 x86_64 库或 pkg-config 私有依赖。
PKG_CONFIG_PATH= PKG_CONFIG_LIBDIR="$RUN/ssl/lib/pkgconfig" \
cmake -S "$RUN/cmake" -B "$RUN/cmake-out" "${common[@]}" \
    "-DCMAKE_FIND_ROOT_PATH=$SYSROOT;$RUN/ssl" -DCMAKE_FIND_ROOT_PATH_MODE_PROGRAM=NEVER \
    -DCMAKE_FIND_ROOT_PATH_MODE_LIBRARY=ONLY -DCMAKE_FIND_ROOT_PATH_MODE_INCLUDE=ONLY \
    -DCMAKE_FIND_ROOT_PATH_MODE_PACKAGE=ONLY "-DICONV_INCLUDE_DIR=$RUN" \
    "-DCMAKE_C_FLAGS=-I$COMPAT" "-DCMAKE_CXX_FLAGS=-I$COMPAT" \
    "-DCMAKE_INSTALL_PREFIX=$STAGE" "-DOPENSSL_ROOT_DIR=$RUN/ssl" -DOPENSSL_USE_STATIC_LIBS=ON \
    -DCMAKE_USE_OPENSSL=ON -DCMAKE_USE_SYSTEM_LIBRARIES=OFF -DBUILD_SHARED_LIBS=OFF \
    -DKWSYS_LFS_WORKS=1 -DKWSYS_LFS_WORKS__TRYRUN_OUTPUT= -DHAVE_POLL_FINE_EXITCODE=1 \
    -DHAVE_POSIX_STRERROR_R=1 -DHAVE_POSIX_STRERROR_R__TRYRUN_OUTPUT= -DHAVE_GLIBC_STRERROR_R=0 \
    -DHAVE_FSETXATTR_5=1 -DHAVE_FSETXATTR_5__TRYRUN_OUTPUT= -DHAVE_FSETXATTR_6=1 -DHAVE_FSETXATTR_6__TRYRUN_OUTPUT= \
    -DHAVE_FCHDIR=ON -DHAVE_PIPE=ON -DHAVE_FUTIMESAT=OFF -DHAVE_LUTIMES=OFF -DHAVE_LCHMOD=OFF \
    -DHAVE_NL_LANGINFO=OFF -DHAVE_MEMMOVE=ON -DHAVE_MEMSET_EXPLICIT=OFF \
    -DHAVE_POSIX_SPAWNP=OFF -DHAVE_CLOSE_RANGE=OFF
cmake --build "$RUN/cmake-out" --parallel "$JOBS"
cmake --install "$RUN/cmake-out" --strip

mkdir "$STAGE/licenses"
cp "$RUN/cmake/LICENSE.rst" "$STAGE/licenses/CMake.txt"
cp "$RUN/ninja/COPYING" "$STAGE/licenses/Ninja.txt"
cp "$RUN/openssl/LICENSE.txt" "$STAGE/licenses/OpenSSL.txt"
cp "$RUN/recipe/LICENSE" "$STAGE/licenses/cmake-custom.txt"
cp "$NDK/NOTICE" "$STAGE/licenses/Android-NDK-NOTICE.txt"
printf 'Pkg.Desc = CMake %s (Android ARM64)\nPkg.Revision = %s\n' "$VERSION" "$VERSION" > "$STAGE/source.properties"
printf 'Kitware/CMake v%s\nninja-build/ninja v%s (%s)\nopenssl/openssl openssl-%s\nHomuHomu833/cmake-custom %s\n' \
    "$VERSION" "$NINJA_VERSION" "$NINJA_REV" "$OPENSSL_VERSION" "$RECIPE_REV" > "$STAGE/licenses/Sources.txt"
printf '\n构建工具链：\n' >> "$STAGE/licenses/Sources.txt"
"$CC" --version | awk 'NR == 1' >> "$STAGE/licenses/Sources.txt"

if [[ -n $(find "$STAGE" ! -type d ! -type f -print -quit) ]]; then
    printf '归档包含链接或特殊文件，拒绝打包。\n' >&2
    exit 1
fi
for bin in cmake cpack ctest ninja; do
    exe="$STAGE/bin/$bin"
    [[ -x "$exe" && $("$TC/llvm-readelf" -h "$exe") == *AArch64* ]]
    [[ $("$TC/llvm-readelf" -l "$exe") != *INTERP* && $("$TC/llvm-readelf" -d "$exe") != *NEEDED* ]]
done
OUT="$WORK/dist/cmake-$VERSION-android-arm64-v8a.tar.xz"
tar --sort=name --mtime=@0 --owner=0 --group=0 --numeric-owner -C "$RUN/stage" -cf - "$VERSION" \
    | xz -T2 -6 > "$RUN/package.tar.xz"
mv "$RUN/package.tar.xz" "$OUT"
sha256sum "$OUT"
