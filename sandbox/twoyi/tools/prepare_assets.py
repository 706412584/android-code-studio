#!/usr/bin/env python3
"""Prepare the private Twoyi prototype's native libraries.

This script is intentionally local-only and offline:

1. verifies the pinned release APK against tools/twoyi/assets.json;
2. extracts libloader.so/libadb.so;
3. rewrites /data/data/io.twoyi in libOpenglRender.so to the companion's
   data directory with fixed-length, NUL-terminated replacements;
4. copies the locally rebuilt libtwoyi.so.

The ROM, prebuilt blobs and output libraries are not committed to git.
"""

from __future__ import annotations

import argparse
import hashlib
import json
import sys
import zipfile
from pathlib import Path

ORIGINAL_APP_DIR = "/data/data/io.twoyi"


def sha256(data: bytes) -> str:
    return hashlib.sha256(data).hexdigest()


def verify_apk(path: Path, manifest_path: Path) -> None:
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    expected = manifest["assets"]["apk"]
    size = path.stat().st_size
    digest = sha256(path.read_bytes())
    if size != expected["size"] or digest != expected["sha256"]:
        raise SystemExit(
            f"APK does not match the pinned manifest: size={size} sha256={digest}"
        )


def patch_fixed_length(data: bytes, app_dir: str) -> bytes:
    if app_dir == ORIGINAL_APP_DIR:
        # The loader hardcodes this canonical path; no rewrite is needed.
        return data
    if len(app_dir.encode()) > len(ORIGINAL_APP_DIR):
        raise ValueError("candidate app dir is longer than the original")
    old = ORIGINAL_APP_DIR.encode()
    new = app_dir.encode()
    buffer = bytearray(data)
    index = 0
    count = 0
    while True:
        index = buffer.find(old, index)
        if index < 0:
            break
        end = index + len(old)
        while end < len(buffer) and buffer[end] != 0:
            end += 1
        if end == len(buffer):
            raise ValueError("unterminated path occurrence; refusing to patch")
        suffix = bytes(buffer[index + len(old):end])
        new_end = index + len(new) + len(suffix)
        if new_end > end:
            raise ValueError("replacement does not fit")
        buffer[index:index + len(new)] = new
        buffer[index + len(new):new_end] = suffix
        buffer[new_end:end] = b"\x00" * (end - new_end)
        count += 1
        index = new_end
    if count == 0:
        raise ValueError("no hardcoded Twoyi path found in renderer")
    return bytes(buffer)


def main(argv: list[str] | None = None) -> int:
    repo_root = Path(__file__).resolve().parents[3]
    parser = argparse.ArgumentParser(description=__doc__)
    parser.add_argument("--apk", required=True, type=Path, help="pinned signed release APK")
    parser.add_argument("--twoyi-so", required=True, type=Path, help="locally rebuilt libtwoyi.so")
    parser.add_argument("--app-dir", default=ORIGINAL_APP_DIR)
    parser.add_argument("--manifest", type=Path,
                        default=repo_root / "tools" / "twoyi" / "assets.json")
    parser.add_argument("--out", type=Path,
                        default=Path(__file__).resolve().parents[1]
                        / "app" / "src" / "main" / "jniLibs" / "arm64-v8a")
    args = parser.parse_args(argv)

    verify_apk(args.apk, args.manifest)
    if not args.twoyi_so.is_file():
        raise SystemExit(f"rebuilt libtwoyi.so not found: {args.twoyi_so}")

    args.out.mkdir(parents=True, exist_ok=True)
    with zipfile.ZipFile(args.apk) as archive:
        renderer = archive.read("lib/arm64-v8a/libOpenglRender.so")
        patched = patch_fixed_length(renderer, args.app_dir)
        if args.app_dir != ORIGINAL_APP_DIR and ORIGINAL_APP_DIR.encode() in patched:
            raise SystemExit("renderer still contains the upstream path")
        if len(patched) != len(renderer):
            raise SystemExit("renderer length changed")
        (args.out / "libOpenglRender.so").write_bytes(patched)
        for name in ("libloader.so", "libadb.so"):
            (args.out / name).write_bytes(archive.read(f"lib/arm64-v8a/{name}"))

    twoyi = args.twoyi_so.read_bytes()
    if ORIGINAL_APP_DIR.encode() in twoyi:
        raise SystemExit("rebuilt libtwoyi.so still contains the upstream path")
    (args.out / "libtwoyi.so").write_bytes(twoyi)

    for path in sorted(args.out.glob("*.so")):
        print(f"{path.name}\t{path.stat().st_size}\t{sha256(path.read_bytes())}")
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
