#!/usr/bin/env python3
"""把暂存目录里的引擎文件打成可发布的组件包（确定性 zip），并打印它的 sha256。

用法：
  python tools/r2-bundle/package.py <stage-dir> <out.zip>

  stage-dir/arm64-v8a/   r2.so、libr_*.so、r2ghidra.so、r2sleigh.so
  stage-dir/native/      NOTICE、licenses/*

包内布局与引擎目录一致（二进制都在根下），应用解压后直接把它当引擎目录用
（core/ai-tool 的 R2EngineInstaller）。条目顺序、时间戳、压缩级别全部固定：
同样的输入得到逐字节相同的包，所以代码里钉住的 sha256 不会因为重新打包而变。
"""

import hashlib
import pathlib
import sys
import zipfile

FIXED_TIME = (2026, 1, 1, 0, 0, 0)
REQUIRED = ("r2.so", "r2ghidra.so", "r2sleigh.so")


def main():
    if len(sys.argv) != 3:
        sys.exit(__doc__)
    stage, out = pathlib.Path(sys.argv[1]), pathlib.Path(sys.argv[2])
    binaries = sorted(p for p in (stage / "arm64-v8a").iterdir() if p.is_file())
    names = {p.name for p in binaries}
    missing = [name for name in REQUIRED if name not in names]
    if missing:
        sys.exit("stage is missing " + ", ".join(missing))

    entries = [(p, p.name) for p in binaries]
    notice = stage / "native" / "NOTICE"
    if notice.is_file():
        entries.append((notice, "NOTICE"))
    entries += [(p, "licenses/" + p.name) for p in sorted((stage / "native" / "licenses").iterdir()) if p.is_file()]

    out.parent.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(out, "w", zipfile.ZIP_DEFLATED, compresslevel=9) as archive:
        for path, name in entries:
            info = zipfile.ZipInfo(name, date_time=FIXED_TIME)
            info.compress_type = zipfile.ZIP_DEFLATED  # 传 ZipInfo 时不会沿用 ZipFile 的默认压缩
            info.external_attr = (0o755 if name.endswith(".so") else 0o644) << 16
            archive.writestr(info, path.read_bytes(), compresslevel=9)

    data = out.read_bytes()
    print("%s  %s  %d bytes (%.2f MiB, %d entries)" % (
        hashlib.sha256(data).hexdigest(), out.name, len(data), len(data) / 1048576, len(entries)))


if __name__ == "__main__":
    main()
