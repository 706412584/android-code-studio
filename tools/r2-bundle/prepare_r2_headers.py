#!/usr/bin/env python3
"""Build an "installed layout" radare2 include tree for compiling plugins.

radare2's source tree cannot be used as an include path directly:
  * libr/include only has the templates r_userconf.h.acr / r_version.h.in
  * the sdb headers live in subprojects/sdb/include, but r2's headers include
    them as <sdb/...>, which only works after "make install" put them under
    <prefix>/include/libr/sdb

"make install" of radare2 copies libr/include/** -> <prefix>/include/libr/,
sdb headers -> <prefix>/include/libr/sdb/ and drops the two generated headers
next to them. This script reproduces that layout under --out/libr without
touching the radare2 source directory:

    <out>/libr/*.h  <out>/libr/r_util/*.h ...   (copied from libr/include)
    <out>/libr/sdb/*.h                          (copied from subprojects/sdb/include/sdb)
    <out>/libr/r_version.h  <out>/libr/r_userconf.h   (from the templates dir)

Compile with -I<out> and #include <r_core.h> works like on an installed r2.
Files ending in .acr / .in are not copied (they are templates).
"""
import argparse
import shutil
import sys
from pathlib import Path


def copy_tree(src: Path, dst: Path, skip_suffixes=('.acr', '.in')) -> int:
    n = 0
    for p in sorted(src.rglob('*')):
        if not p.is_file():
            continue
        if p.name.endswith(skip_suffixes):
            continue
        rel = p.relative_to(src)
        target = dst / rel
        target.parent.mkdir(parents=True, exist_ok=True)
        shutil.copyfile(p, target)
        n += 1
    return n


def main() -> int:
    ap = argparse.ArgumentParser()
    ap.add_argument('--r2-src', required=True, help='radare2 6.2.6 source tree')
    ap.add_argument('--templates', required=True, help='dir with r_version.h and r_userconf.h')
    ap.add_argument('--out', required=True, help='output include root (will contain libr/)')
    a = ap.parse_args()

    r2 = Path(a.r2_src)
    out = Path(a.out)
    libr_inc = r2 / 'libr' / 'include'
    sdb_inc = r2 / 'subprojects' / 'sdb' / 'include' / 'sdb'
    for d in (libr_inc, sdb_inc):
        if not d.is_dir():
            print(f'error: missing directory {d}', file=sys.stderr)
            return 1

    if out.exists():
        shutil.rmtree(out)
    dst = out / 'libr'
    dst.mkdir(parents=True)
    n1 = copy_tree(libr_inc, dst)
    n2 = copy_tree(sdb_inc, dst / 'sdb', skip_suffixes=())
    for name in ('r_version.h', 'r_userconf.h'):
        shutil.copyfile(Path(a.templates) / name, dst / name)
    print(f'prepared r2 include tree at {dst}: {n1} r2 headers, {n2} sdb headers, 2 generated headers')
    return 0


if __name__ == '__main__':
    raise SystemExit(main())
