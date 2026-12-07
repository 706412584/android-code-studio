#!/usr/bin/env python3
"""Twoyi 发行资产只读离线审计。

设计约束（与 docs/plans 的 T1 门槛一致）：

* 默认只读：不联网、不执行 APK/ROM 内任何内容、不落盘解包。
* APK 通过 zipfile 直接从压缩包读取 ELF/资源；ROM 用 tarfile 流式枚举。
* 路径/链接检查只做静态判定；合法客体绝对链接（如 /system/...）只做
  重映射分析，不在宿主原样解析。
* 输出机器可读 JSON，明确区分 pass / fail / unknown；未知不填 0，
  哈希或字节数不匹配不得视为合法资产。

用法：

    python tools/twoyi/audit.py --apk <path> --rom <path> --out report.json

只审计已完整下载的资产；下载/校验不属于本脚本职责。
"""

from __future__ import annotations

import argparse
import hashlib
import io
import json
import posixpath
import re
import struct
import sys
import tarfile
import zipfile
from dataclasses import dataclass, field
from datetime import datetime, timezone
from pathlib import Path
from typing import Any, BinaryIO, Iterable, Optional

TOOL_VERSION = 1

# ELF 常量（仅用到的）
ET_EXEC, ET_DYN = 2, 3
EM_AARCH64 = 183
PT_LOAD, PT_DYNAMIC, PT_INTERP = 1, 2, 3
DT_NULL, DT_NEEDED, DT_STRTAB, DT_STRSZ, DT_RPATH, DT_RUNPATH, DT_SONAME = (
    0, 1, 5, 10, 15, 29, 14,
)

# 允许的 ELF 依赖：AOSP 平台库；出现名单外依赖只标记待审，不直接断言恶意。
KNOWN_ANDROID_SONAMES = {
    "libc.so", "libm.so", "libdl.so", "liblog.so", "libandroid.so",
    "libEGL.so", "libGLESv2.so", "libz.so", "libnativewindow.so",
    "libjnigraphics.so", "libstdc++.so", "libsync.so", "libui.so",
    "libcutils.so", "libhardware.so", "libutils.so", "libbase.so",
    "libc++_shared.so",
}

HARDCODED_PATH_RE = re.compile(rb"/(?:data|sdcard|storage|system|vendor|proc|dev)/[A-Za-z0-9_.@%+/-]{0,160}")
JNI_CLASS_PATTERNS = [b"io/twoyi/Renderer", b"io.twoyi.Renderer", b"io.twoyi"]

PERMISSION_RE = re.compile(rb"android\.permission\.[A-Z_]{3,64}")
TELEMETRY_KEYWORDS = [b"appcenter", b"AppCenter", b"umeng", b"bugly", b"crashlytics"]

ADB_KEYS = {
    "ro.secure", "ro.debuggable", "ro.adb.secure", "ro.allow.mock.location",
    "service.adb.root", "persist.sys.usb.config", "ro.build.type",
    "ro.build.tags", "ro.build.version.sdk", "ro.build.fingerprint",
    "ro.product.model", "ro.product.device",
}

INIT_ADB_RE = re.compile(
    r"\b(service\s+adbd|socket\s+adbd|adbd|adbd_tcp|--port|service\.adb\.root|"
    r"ro\.adb\.secure|persist\.adb\.tcp\.port|setprop\s+sys\.usb\.config)\b"
)

LICENSE_BASENAMES = {"license", "license.txt", "copying", "notice", "notice.txt", "copyright"}


class AuditError(ValueError):
    """输入资产自身无法安全解析。"""


class ElfError(AuditError):
    pass


# ---------------------------------------------------------------------------
# 通用
# ---------------------------------------------------------------------------


def sha256_file(path: Path, chunk: int = 1 << 20) -> str:
    digest = hashlib.sha256()
    with path.open("rb") as fh:
        for block in iter(lambda: fh.read(chunk), b""):
            digest.update(block)
    return digest.hexdigest()


def _asset_record(path: Path, expected: Optional[dict]) -> dict:
    record: dict[str, Any] = {
        "path": str(path),
        "exists": path.is_file(),
        "size": None,
        "sha256": None,
        "expected_size": None,
        "expected_sha256": None,
        "size_ok": "unknown",
        "sha256_ok": "unknown",
    }
    if not path.is_file():
        return record
    record["size"] = path.stat().st_size
    record["sha256"] = sha256_file(path)
    if expected:
        record["expected_size"] = expected.get("size")
        record["expected_sha256"] = expected.get("sha256")
        record["size_ok"] = record["size"] == expected.get("size")
        record["sha256_ok"] = record["sha256"] == expected.get("sha256")
    return record


def _finding(severity: str, code: str, message: str, **extra: Any) -> dict:
    finding = {"severity": severity, "code": code, "message": message}
    finding.update(extra)
    return finding


def _gate(gate_id: str, status: str, detail: str) -> dict:
    if status not in {"pass", "fail", "unknown"}:
        raise ValueError(f"bad gate status: {status}")
    return {"id": gate_id, "status": status, "detail": detail}


# ---------------------------------------------------------------------------
# ELF
# ---------------------------------------------------------------------------


def parse_elf(data: bytes) -> dict:
    """解析 ELF 头、PT_INTERP、PT_LOAD 对齐与 DT_NEEDED。

    只做静态读取，不校验签名、不映射内存、不执行。结构非法抛 ElfError。
    """
    if len(data) < 52 or data[:4] != b"\x7fELF":
        raise ElfError("not an ELF file")
    ei_class = data[4]
    ei_data = data[5]
    if ei_class not in (1, 2):
        raise ElfError(f"unsupported ELF class {ei_class}")
    if ei_data not in (1, 2):
        raise ElfError(f"unsupported ELF data encoding {ei_data}")
    endian = "<" if ei_data == 1 else ">"
    is64 = ei_class == 2

    if is64:
        if len(data) < 64:
            raise ElfError("truncated ELF64 header")
        (e_type, e_machine, _e_version, _e_entry, e_phoff, _e_shoff, _e_flags,
         _e_ehsize, e_phentsize, e_phnum) = struct.unpack_from(endian + "HHIQQQIHHH", data, 16)
    else:
        (e_type, e_machine, _e_version, _e_entry, e_phoff, _e_shoff, _e_flags,
         _e_ehsize, e_phentsize, e_phnum) = struct.unpack_from(endian + "HHIIIIIHHH", data, 16)

    if e_phentsize <= 0 or e_phnum <= 0:
        raise ElfError("no program headers")
    if e_phoff + e_phnum * e_phentsize > len(data):
        raise ElfError("program headers out of bounds")

    loads: list[dict] = []
    interpreter: Optional[str] = None
    dynamic_offset: Optional[int] = None
    dynamic_size = 0
    for index in range(e_phnum):
        off = e_phoff + index * e_phentsize
        if is64:
            p_type, _p_flags, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, p_align = struct.unpack_from(
                endian + "IIQQQQQQ", data, off
            )
        else:
            p_type, p_offset, p_vaddr, _p_paddr, p_filesz, _p_memsz, _p_flags, p_align = struct.unpack_from(
                endian + "IIIIIIII", data, off
            )
        if p_type == PT_INTERP:
            if p_offset + p_filesz > len(data):
                raise ElfError("PT_INTERP out of bounds")
            interpreter = data[p_offset:p_offset + p_filesz].split(b"\x00", 1)[0].decode("utf-8", "replace")
        elif p_type == PT_LOAD:
            loads.append({"offset": p_offset, "vaddr": p_vaddr, "filesz": p_filesz, "align": p_align})
        elif p_type == PT_DYNAMIC:
            dynamic_offset = p_offset
            dynamic_size = p_filesz

    needed: list[str] = []
    soname: Optional[str] = None
    runpath: Optional[str] = None
    if dynamic_offset is not None:
        dyn_entry = 16 if is64 else 8
        if dynamic_offset + dynamic_size > len(data):
            raise ElfError("PT_DYNAMIC out of bounds")
        entries: list[tuple[int, int]] = []
        count = dynamic_size // dyn_entry
        for i in range(count):
            off = dynamic_offset + i * dyn_entry
            if is64:
                tag, val = struct.unpack_from(endian + "qQ", data, off)
            else:
                tag, val = struct.unpack_from(endian + "iI", data, off)
            if tag == DT_NULL:
                break
            entries.append((tag, val))
        strtab_vaddr = next((v for t, v in entries if t == DT_STRTAB), None)
        if strtab_vaddr is not None:
            strtab_offset = _vaddr_to_offset(strtab_vaddr, loads)
            if strtab_offset is not None:
                def read_str(idx: int) -> str:
                    start = strtab_offset + idx
                    if start < 0 or start >= len(data):
                        return ""
                    end = data.find(b"\x00", start)
                    if end < 0:
                        return ""
                    return data[start:end].decode("utf-8", "replace")

                for tag, val in entries:
                    if tag == DT_NEEDED:
                        needed.append(read_str(val))
                    elif tag == DT_SONAME:
                        soname = read_str(val)
                    elif tag in (DT_RPATH, DT_RUNPATH):
                        runpath = read_str(val)

    return {
        "class": "ELF64" if is64 else "ELF32",
        "data": "little" if ei_data == 1 else "big",
        "osabi": data[7],
        "type": "DYN" if e_type == ET_DYN else ("EXEC" if e_type == ET_EXEC else f"type_{e_type}"),
        "machine": "AArch64" if e_machine == EM_AARCH64 else f"machine_{e_machine}",
        "machine_id": e_machine,
        "interpreter": interpreter,
        "soname": soname,
        "needed": needed,
        "runpath": runpath,
        "load_alignments": [load["align"] for load in loads],
    }


def _vaddr_to_offset(vaddr: int, loads: Iterable[dict]) -> Optional[int]:
    for load in loads:
        start = load["vaddr"]
        end = start + load["filesz"]
        if start <= vaddr < end:
            return load["offset"] + (vaddr - start)
    return None


def scan_hardcoded_paths(data: bytes) -> list[str]:
    paths: list[str] = []
    seen: set[str] = set()
    for match in HARDCODED_PATH_RE.finditer(data):
        text = match.group(0).decode("utf-8", "replace")
        if text not in seen:
            seen.add(text)
            paths.append(text)
    return paths


OLD_APP_PATH = "/data/data/io.twoyi"


def plan_path_patch(data: bytes, new_app_dir: str, sample_limit: int = 40) -> dict:
    """静态评估把 /data/data/io.twoyi 重写为候选目录的可行性。

    只做定长二进制替换分析：候选目录不得长于原目录，替换后以 NUL 填充
    保持字节长度不变。C 字符串可接受 NUL 截断；长度感知的字符串视图可能
    不接受，因此这里只给出静态结论，最终仍须真机验证。
    """
    base_too_long = len(new_app_dir.encode()) > len(OLD_APP_PATH)
    occurrences: list[dict] = []
    total = 0
    all_fit = True
    all_nul_terminated = True
    for match in re.finditer(re.escape(OLD_APP_PATH.encode()), data):
        start = match.start()
        end = start + len(OLD_APP_PATH)
        while end < len(data) and data[end] != 0:
            end += 1
        nul_terminated = end < len(data)
        original = data[start:end].decode("utf-8", "replace")
        suffix = original[len(OLD_APP_PATH):]
        replacement = new_app_dir + suffix
        fits = not base_too_long and len(replacement.encode()) <= len(original.encode())
        total += 1
        all_fit = all_fit and fits
        all_nul_terminated = all_nul_terminated and nul_terminated
        if len(occurrences) < sample_limit:
            occurrences.append({
                "offset": start,
                "original": original[:200],
                "replacement": replacement[:200],
                "fits": fits,
                "nul_terminated": nul_terminated,
            })
    return {
        "fits": all_fit and not base_too_long,
        "all_nul_terminated": all_nul_terminated,
        "reason": "候选目录长于原目录，定长替换不可能" if base_too_long else None,
        "count": total,
        "occurrences": occurrences,
    }


# ---------------------------------------------------------------------------
# APK
# ---------------------------------------------------------------------------


def _scan_manifest_strings(data: bytes) -> dict:
    permissions = sorted({m.group(0).decode("utf-8", "replace") for m in PERMISSION_RE.finditer(data)})
    if not permissions:
        # binary AXML 也可能用 UTF-16 字符串池
        utf16 = data.decode("utf-16-le", "ignore").encode("utf-8", "ignore")
        permissions = sorted({m.group(0).decode("utf-8", "replace") for m in PERMISSION_RE.finditer(utf16)})
    return {"permissions": permissions, "heuristic": True}


def audit_apk(path: Path, expected: Optional[dict], candidate_app_dir: Optional[str] = None) -> dict:
    record = _asset_record(path, expected)
    result: dict[str, Any] = {"asset": record, "native_libs": [], "manifest": None, "findings": []}
    findings: list[dict] = result["findings"]
    if not record["exists"]:
        findings.append(_finding("high", "apk_missing", "APK 不存在，无法审计"))
        return result

    try:
        archive = zipfile.ZipFile(path)
    except (zipfile.BadZipFile, OSError) as exc:
        findings.append(_finding("high", "apk_unreadable", f"APK 无法作为 zip 打开: {exc}"))
        return result

    with archive:
        infos = archive.infolist()
        names = [info.filename for info in infos]
        duplicates = sorted({name for name in names if names.count(name) > 1})
        unsafe_names = [name for name in names if _unsafe_zip_name(name)]
        if duplicates:
            findings.append(_finding("medium", "apk_duplicate_entries", "APK 含重复条目", names=duplicates[:20]))
        if unsafe_names:
            findings.append(_finding("high", "apk_unsafe_entry_names", "APK 含绝对路径或穿越条目", names=unsafe_names[:20]))

        lib_entries = [info for info in infos if info.filename.startswith("lib/") and info.filename.endswith(".so")]
        abis = sorted({info.filename.split("/")[1] for info in lib_entries if len(info.filename.split("/")) >= 3})
        if any(abi != "arm64-v8a" for abi in abis):
            findings.append(_finding("medium", "apk_extra_abi", "APK 含非 arm64-v8a ABI", abis=abis))

        for info in lib_entries:
            try:
                payload = archive.read(info)
            except (OSError, RuntimeError, zipfile.BadZipFile) as exc:
                findings.append(_finding("high", "apk_lib_unreadable", f"{info.filename} 无法读取: {exc}"))
                continue
            entry: dict[str, Any] = {
                "path": info.filename,
                "size": info.file_size,
                "sha256": hashlib.sha256(payload).hexdigest(),
                "elf": None,
                "hardcoded_paths": [],
                "jni_class_refs": [],
            }
            try:
                entry["elf"] = parse_elf(payload)
            except ElfError as exc:
                findings.append(_finding("high", "apk_lib_not_elf", f"{info.filename} 不是可解析 ELF: {exc}"))
            paths = scan_hardcoded_paths(payload)
            entry["hardcoded_paths"] = paths
            entry["jni_class_refs"] = sorted({
                marker.decode("utf-8", "replace")
                for marker in JNI_CLASS_PATTERNS
                if marker in payload
            })
            if candidate_app_dir:
                entry["path_patch_plan"] = plan_path_patch(payload, candidate_app_dir)
            result["native_libs"].append(entry)

        if "AndroidManifest.xml" in archive.namelist():
            try:
                result["manifest"] = _scan_manifest_strings(archive.read("AndroidManifest.xml"))
            except (OSError, RuntimeError) as exc:
                findings.append(_finding("medium", "apk_manifest_unreadable", f"AndroidManifest.xml 读取失败: {exc}"))
        else:
            findings.append(_finding("high", "apk_manifest_missing", "APK 缺少 AndroidManifest.xml"))

        dex_names = [name for name in names if re.fullmatch(r"classes\d*\.dex", name)]
        telemetry_hits = []
        for name in dex_names:
            try:
                dex = archive.read(name)
            except (OSError, RuntimeError):
                continue
            for keyword in TELEMETRY_KEYWORDS:
                if keyword in dex:
                    telemetry_hits.append({"entry": name, "keyword": keyword.decode("utf-8", "replace")})
        if telemetry_hits:
            findings.append(_finding("medium", "apk_telemetry_strings", "dex 中发现遥测/统计关键词", hits=telemetry_hits[:20]))

    # ---- 断言级检查 ----
    required = {"lib/arm64-v8a/libtwoyi.so", "lib/arm64-v8a/libloader.so"}
    present = {entry["path"] for entry in result["native_libs"]}
    missing = sorted(required - present)
    if missing:
        findings.append(_finding("high", "apk_required_libs_missing", "缺少启动所需 native 库", libs=missing))

    for entry in result["native_libs"]:
        elf = entry.get("elf")
        if not elf:
            continue
        if elf["machine"] != "AArch64":
            findings.append(_finding("high", "elf_machine_mismatch", f"{entry['path']} 不是 AArch64", machine=elf["machine"]))
        if elf["interpreter"] != "/system/bin/linker64":
            findings.append(_finding("medium", "elf_interpreter_unexpected", f"{entry['path']} 解释器异常", interpreter=elf["interpreter"]))
        unknown = [name for name in elf["needed"] if name not in KNOWN_ANDROID_SONAMES]
        if unknown:
            findings.append(_finding("medium", "elf_unknown_dependency", f"{entry['path']} 含名单外依赖，需人工核对", needed=unknown))
        if elf["load_alignments"] and min(elf["load_alignments"]) < 0x4000:
            findings.append(_finding(
                "low", "elf_page_align_below_16k",
                f"{entry['path']} LOAD 对齐小于 16 KiB；旧设备可运行，新系统 16 KiB 页要求需另验",
                alignments=elf["load_alignments"],
            ))
        if any(path.startswith("/data/data/io.twoyi") for path in entry["hardcoded_paths"]):
            findings.append(_finding(
                "high", "native_hardcoded_app_data_path",
                f"{entry['path']} 写死 /data/data/io.twoyi；独立包名必须重编译或证明可重定位",
                paths=[p for p in entry["hardcoded_paths"] if p.startswith("/data/data/io.twoyi")],
            ))

    permissions = result["manifest"]["permissions"] if result["manifest"] else []
    if "android.permission.INTERNET" in permissions:
        findings.append(_finding("low", "manifest_requests_internet", "manifest 请求 INTERNET；原型应默认离线"))
    if "android.permission.WRITE_EXTERNAL_STORAGE" in permissions:
        findings.append(_finding("medium", "manifest_requests_external_storage", "manifest 请求外部存储；原型不应申请"))

    result["summary"] = {
        "native_lib_count": len(result["native_libs"]),
        "abis": sorted({entry["path"].split("/")[1] for entry in result["native_libs"]}),
        "permissions": permissions,
        "installed_size": sum(info.file_size for info in infos),
    }
    return result


def _unsafe_zip_name(name: str) -> bool:
    if not name or name.startswith("/") or "\\" in name:
        return True
    parts = name.split("/")
    return any(part == ".." for part in parts)


# ---------------------------------------------------------------------------
# ROM (tar)
# ---------------------------------------------------------------------------


@dataclass
class RomLimits:
    max_entries: int = 250_000
    max_total_bytes: int = 4 << 30
    max_member_scan: int = 512 * 1024
    max_elf_scan: int = 64 << 20
    sample_limit: int = 25


@dataclass
class RomAuditState:
    entries: int = 0
    total_bytes: int = 0
    regular_files: int = 0
    directories: int = 0
    symlinks: int = 0
    hardlinks: int = 0
    device_nodes: list[str] = field(default_factory=list)
    fifos: list[str] = field(default_factory=list)
    setuid: list[str] = field(default_factory=list)
    escaping_links: list[dict] = field(default_factory=list)
    absolute_guest_links: list[dict] = field(default_factory=list)
    all_escaping_links: list[dict] = field(default_factory=list)
    all_absolute_links: list[dict] = field(default_factory=list)
    entry_types: dict[str, str] = field(default_factory=dict)
    link_remap: dict = field(default_factory=dict)
    duplicates: list[str] = field(default_factory=list)
    key_files: dict[str, dict] = field(default_factory=dict)
    license_files: list[dict] = field(default_factory=list)
    elf_files_scanned: int = 0
    hardcoded_elf_total: int = 0
    patch_all_fits: Optional[bool] = None
    patch_all_nul_terminated: Optional[bool] = None
    hardcoded_elfs: list[dict] = field(default_factory=list)
    adb: dict = field(default_factory=lambda: {
        "adbd_paths": [],
        "adbd_links": [],
        "init_rc_hits": [],
        "init_services_sample": [],
        "props": {},
    })
    findings: list[dict] = field(default_factory=list)




def _link_suffix(target: str) -> Optional[str]:
    marker = "/rootfs/"
    index = target.rfind(marker)
    if index >= 0:
        return target[index + len(marker):]
    if target.startswith(("/system/", "/vendor/", "/storage/", "/sdcard/", "/mnt/")):
        return target[1:]
    return None


def _plan_link_remap(state: RomAuditState) -> dict:
    items = []
    remappable = True
    for link in state.all_absolute_links + state.all_escaping_links:
        suffix = _link_suffix(link["target"])
        exists = bool(suffix) and suffix in state.entry_types
        is_symlink = link.get("type") == "symlink"
        can_map = (is_symlink and suffix is not None
                   and (exists or suffix.startswith(("storage/", "mnt/", "dev/", "data/"))))
        remappable = remappable and can_map
        if len(items) < 50:
            items.append({
                "name": link["name"],
                "target": link["target"],
                "suffix": suffix,
                "target_exists": exists,
                "remappable": can_map,
            })
    return {"remappable": remappable, "count": len(state.all_absolute_links) + len(state.all_escaping_links), "items": items}



def audit_rom(path: Path, expected: Optional[dict], limits: Optional[RomLimits] = None,
              candidate_app_dir: Optional[str] = None) -> dict:
    record = _asset_record(path, expected)
    result: dict[str, Any] = {"asset": record, "summary": None, "key_files": {}, "adb": None, "findings": []}
    if not record["exists"]:
        result["findings"].append(_finding("high", "rom_missing", "ROM 不存在，无法审计"))
        return result
    with path.open("rb") as fh:
        try:
            result.update(audit_rom_stream(fh, limits, candidate_app_dir))
        except (tarfile.TarError, OSError, EOFError) as exc:
            result["findings"].append(_finding("high", "rom_unreadable", f"ROM 无法作为 tar.gz 流读取: {exc}"))
    result["asset"] = record
    return result


def audit_rom_stream(fileobj: BinaryIO, limits: Optional[RomLimits] = None,
                     candidate_app_dir: Optional[str] = None) -> dict:
    limits = limits or RomLimits()
    state = RomAuditState()
    seen: set[str] = set()
    duplicate_seen: set[str] = set()
    sample = limits.sample_limit

    with tarfile.open(fileobj=fileobj, mode="r|gz") as tf:
        for member in tf:
            state.entries += 1
            if state.entries > limits.max_entries:
                state.findings.append(_finding("high", "rom_too_many_entries", f"条目超过上限 {limits.max_entries}"))
                break

            normalized, name_error = _normalize_member_name(member.name)
            if name_error:
                state.findings.append(_finding("high", "rom_unsafe_member_name", name_error, name=member.name[:200]))
                continue
            if normalized in seen:
                if normalized not in duplicate_seen:
                    duplicate_seen.add(normalized)
                    if len(state.duplicates) < sample:
                        state.duplicates.append(normalized)
            seen.add(normalized)

            if member.issym() or member.islnk():
                target = member.linkname
                link_info = {"name": normalized, "target": target[:300], "type": "symlink" if member.issym() else "hardlink"}
                state.entry_types[normalized] = "symlink"
                if target.startswith("/"):
                    if len(state.absolute_guest_links) < sample:
                        state.absolute_guest_links.append(link_info)
                    if len(state.all_absolute_links) < 500:
                        state.all_absolute_links.append(link_info)
                else:
                    base = posixpath.dirname(normalized) if member.issym() else ""
                    resolved = posixpath.normpath(posixpath.join(base, target))
                    if resolved == ".." or resolved.startswith("../"):
                        if len(state.escaping_links) < sample:
                            link_info["resolved"] = resolved
                            state.escaping_links.append(link_info)
                        if len(state.all_escaping_links) < 500:
                            item = dict(link_info)
                            item["resolved"] = resolved
                            state.all_escaping_links.append(item)
                if member.issym():
                    state.symlinks += 1
                else:
                    state.hardlinks += 1
                if "adbd" in posixpath.basename(normalized):
                    state.adb["adbd_links"].append({"name": normalized, "target": target[:300]})
                continue

            if member.ischr() or member.isblk():
                if len(state.device_nodes) < sample:
                    state.device_nodes.append(normalized)
                continue
            if member.isfifo():
                if len(state.fifos) < sample:
                    state.fifos.append(normalized)
                continue

            if member.isdir():
                state.entry_types[normalized] = "dir"
                state.directories += 1
                continue

            if not member.isfile():
                continue

            state.entry_types[normalized] = "file"
            state.regular_files += 1
            state.total_bytes += member.size
            if state.total_bytes > limits.max_total_bytes:
                state.findings.append(_finding("high", "rom_too_large", f"解压总量超过上限 {limits.max_total_bytes} 字节"))
                break
            if member.size > 0 and member.mode & 0o6000:
                if len(state.setuid) < sample:
                    state.setuid.append(normalized)

            _record_key_file(state, normalized, member)
            if posixpath.basename(normalized).lower() in LICENSE_BASENAMES and len(state.license_files) < sample:
                state.license_files.append({"name": normalized, "size": member.size})

            needs_text = _should_scan_member(normalized)
            extracted = tf.extractfile(member)
            if extracted is not None:
                head = extracted.read(4)
                if head == b"\x7fELF" and member.size > limits.max_elf_scan:
                    state.findings.append(_finding(
                        "medium", "rom_elf_too_large",
                        f"{normalized} 超过 ELF 扫描上限 {limits.max_elf_scan} 字节，未检查其硬编码路径",
                    ))
                elif head == b"\x7fELF" and member.size <= limits.max_elf_scan:
                    payload = head + extracted.read(limits.max_elf_scan + 1 - len(head))
                    if len(payload) <= limits.max_elf_scan:
                        state.elf_files_scanned += 1
                        if OLD_APP_PATH.encode() in payload:
                            state.hardcoded_elf_total += 1
                            info = {"name": normalized, "size": member.size}
                            if candidate_app_dir:
                                plan = plan_path_patch(payload, candidate_app_dir)
                                info["path_patch_plan"] = plan
                                fits = plan["fits"]
                                nul_ok = plan["all_nul_terminated"]
                                state.patch_all_fits = fits if state.patch_all_fits is None else (state.patch_all_fits and fits)
                                state.patch_all_nul_terminated = (
                                    nul_ok if state.patch_all_nul_terminated is None
                                    else (state.patch_all_nul_terminated and nul_ok)
                                )
                            if len(state.hardcoded_elfs) < limits.sample_limit:
                                state.hardcoded_elfs.append(info)
                elif needs_text and member.size <= limits.max_member_scan:
                    payload = head + extracted.read(limits.max_member_scan + 1 - len(head))
                    if len(payload) <= limits.max_member_scan:
                        _scan_rom_member_text(state, normalized, payload)

    state.link_remap = _plan_link_remap(state)

    summary = {
        "entries": state.entries,
        "regular_files": state.regular_files,
        "directories": state.directories,
        "symlinks": state.symlinks,
        "hardlinks": state.hardlinks,
        "uncompressed_bytes": state.total_bytes,
        "device_nodes": state.device_nodes,
        "fifos": state.fifos,
        "setuid_sample": state.setuid,
        "escaping_links": state.escaping_links,
        "absolute_guest_links_sample": state.absolute_guest_links,
        "duplicates_sample": state.duplicates,
        "license_files": state.license_files,
        "link_remap": state.link_remap,
        "elf_files_scanned": state.elf_files_scanned,
        "hardcoded_elf_count": state.hardcoded_elf_total,
        "patch_all_fits": state.patch_all_fits,
        "patch_all_nul_terminated": state.patch_all_nul_terminated,
        "hardcoded_elfs_sample": state.hardcoded_elfs,
    }
    findings = state.findings
    if state.escaping_links:
        remap_ok = state.link_remap.get("remappable")
        findings.append(_finding(
            "info" if remap_ok else "high", "rom_escaping_links",
            "存在逃逸客体根目录的链接" + ("，均可显式重映射到客体根内" if remap_ok else ""),
            sample=state.escaping_links,
            link_remap=state.link_remap,
        ))
    if state.device_nodes:
        findings.append(_finding("high", "rom_device_nodes", "存在设备节点，禁止直接解包创建", sample=state.device_nodes))
    if state.duplicates:
        findings.append(_finding("medium", "rom_duplicate_entries", "存在重复条目（后写覆盖语义）", sample=state.duplicates))
    if state.setuid:
        findings.append(_finding("medium", "rom_setuid_files", "存在 setuid/setgid 文件", sample=state.setuid))
    if state.absolute_guest_links:
        findings.append(_finding(
            "info", "rom_guest_absolute_links",
            "存在客体绝对链接；导入器必须重映射到客体根内，不能按宿主绝对路径解析",
            count=len(state.absolute_guest_links), sample=state.absolute_guest_links,
            link_remap=state.link_remap,
        ))

    return {
        "summary": summary,
        "key_files": state.key_files,
        "adb": state.adb,
        "findings": findings,
    }


def _normalize_member_name(name: str) -> tuple[str, Optional[str]]:
    if not name or "\x00" in name:
        return "", "空名称或含 NUL"
    if name.startswith("/"):
        return "", "成员名是宿主绝对路径"
    if "\\" in name:
        return "", "成员名含反斜杠"
    parts = [part for part in name.split("/") if part not in ("", ".")]
    if any(part == ".." for part in parts):
        return "", "成员名含 .. 穿越"
    normalized = "/".join(parts)
    if not normalized:
        return "", None  # 根目录 ./ 条目
    return normalized, None


def _record_key_file(state: RomAuditState, name: str, member: tarfile.TarInfo) -> None:
    basename = posixpath.basename(name)
    key = None
    if name in {"init", "init.rc", "default.prop", "prop.default", "system/build.prop", "vendor/default.prop"}:
        key = name
    elif name.endswith("/default.prop") and len(state.key_files) < 40:
        key = name
    elif basename == "adbd":
        state.adb["adbd_paths"].append({"name": name, "size": member.size})
        key = name
    elif name in {"system/bin/sh", "system/bin/su", "system/xbin/su"}:
        key = name
    if key and key not in state.key_files:
        state.key_files[key] = {
            "path": key,
            "size": member.size,
            "mode": oct(member.mode & 0o7777),
            "type": "file",
        }


def _should_scan_member(name: str) -> bool:
    basename = posixpath.basename(name)
    if name.endswith(".rc"):
        return True
    if basename in {"default.prop", "prop.default", "build.prop"}:
        return True
    return False


def _scan_rom_member_text(state: RomAuditState, name: str, payload: bytes) -> None:
    text = payload.decode("utf-8", "replace")
    if name.endswith(".rc"):
        current_service: Optional[dict] = None
        for line_no, line in enumerate(text.splitlines(), 1):
            stripped = line.strip()
            service_match = re.match(r"service\s+(\S+)\s+(\S+)", stripped)
            if service_match:
                current_service = {
                    "name": service_match.group(1),
                    "path": service_match.group(2),
                    "file": name,
                    "line": line_no,
                }
                if len(state.adb["init_services_sample"]) < 80:
                    state.adb["init_services_sample"].append(current_service)
            elif current_service is not None:
                user_match = re.match(r"user\s+(\S+)", stripped)
                if user_match:
                    current_service["user"] = user_match.group(1)
            if INIT_ADB_RE.search(line):
                if len(state.adb["init_rc_hits"]) < 40:
                    state.adb["init_rc_hits"].append({
                        "file": name, "line": line_no, "text": stripped[:300],
                    })
        return
    for line in text.splitlines():
        stripped = line.strip()
        if not stripped or stripped.startswith("#") or "=" not in stripped:
            continue
        key, _, value = stripped.partition("=")
        key = key.strip()
        if key in ADB_KEYS and key not in state.adb["props"]:
            state.adb["props"][key] = value.strip()[:200]


# ---------------------------------------------------------------------------
# Gates
# ---------------------------------------------------------------------------


def build_gates(apk: Optional[dict], rom: Optional[dict],
                candidate_app_dir: Optional[str] = None) -> list[dict]:
    gates: list[dict] = []
    if apk is not None:
        asset = apk["asset"]
        if not asset["exists"]:
            gates.append(_gate("apk_hash", "fail", "APK 不存在"))
        elif asset["sha256_ok"] is True:
            gates.append(_gate("apk_hash", "pass", "APK 大小与 SHA-256 与固定清单一致"))
        elif asset["sha256_ok"] is False:
            gates.append(_gate("apk_hash", "fail", "APK 与固定清单不一致，拒绝视为合法发行资产"))
        else:
            gates.append(_gate("apk_hash", "unknown", "没有固定摘要可比对"))

        codes = {finding["code"] for finding in apk["findings"]}
        if "apk_required_libs_missing" in codes or "apk_lib_not_elf" in codes:
            gates.append(_gate("apk_native_closure", "fail", "native 库缺失或不可解析"))
        elif "elf_unknown_dependency" in codes:
            gates.append(_gate("apk_native_closure", "unknown", "存在名单外 ELF 依赖，需人工核对"))
        else:
            gates.append(_gate("apk_native_closure", "pass", "native 库均为 AArch64 且依赖在已知平台库内"))

        if "native_hardcoded_app_data_path" in codes:
            plans = [
                (entry["path"], entry.get("path_patch_plan"))
                for entry in apk["native_libs"]
            ]
            plans = [(path, plan) for path, plan in plans if plan]
            nul_ok = all(
                plan["all_nul_terminated"]
                for path, plan in plans
                if not path.endswith("/libtwoyi.so")
            )
            if candidate_app_dir and plans and nul_ok and all(plan["fits"] for _, plan in plans):
                gates.append(_gate(
                    "apk_relocatable", "unknown",
                    "候选目录可通过定长替换写入现有二进制；仍须重编译 Rust 启动器并在真机验证",
                ))
            else:
                gates.append(_gate(
                    "apk_relocatable", "fail",
                    "原生库写死 /data/data/io.twoyi，独立包名需重编译并验证",
                ))
        else:
            gates.append(_gate("apk_relocatable", "unknown", "未发现写死路径不等于已证明可重定位"))

    if rom is not None:
        asset = rom.get("asset")
        if asset is None:
            gates.append(_gate("rom_hash", "unknown", "流式审计未携带资产哈希记录"))
        elif not asset["exists"]:
            gates.append(_gate("rom_hash", "fail", "ROM 不存在"))
        elif asset["sha256_ok"] is True:
            gates.append(_gate("rom_hash", "pass", "ROM 大小与 SHA-256 与固定清单一致"))
        elif asset["sha256_ok"] is False:
            gates.append(_gate("rom_hash", "fail", "ROM 与固定清单不一致（常见原因：下载未完成），拒绝解析/安装"))
        else:
            gates.append(_gate("rom_hash", "unknown", "没有固定摘要可比对"))
        codes = {finding["code"] for finding in rom["findings"]}
        remap = (rom.get("summary") or {}).get("link_remap") or {}
        if "rom_device_nodes" in codes or "rom_unsafe_member_name" in codes or "rom_too_many_entries" in codes:
            gates.append(_gate("rom_archive_safety", "fail", "ROM 存在设备节点或危险成员名"))
        elif "rom_unreadable" in codes:
            gates.append(_gate("rom_archive_safety", "fail", "ROM 无法安全解析"))
        elif remap.get("count") and not remap.get("remappable"):
            gates.append(_gate("rom_archive_safety", "fail", "ROM 存在无法确定重映射的逃逸/绝对链接"))
        elif remap.get("count"):
            gates.append(_gate(
                "rom_archive_safety", "pass",
                f"{remap['count']} 个宿主/越界链接均可显式重映射到客体根内；导入器必须重写并复核",
            ))
        else:
            gates.append(_gate("rom_archive_safety", "pass", "未发现设备节点、危险成员名或链接"))
        props = (rom.get("adb") or {}).get("props") or {}
        secure = props.get("ro.adb.secure")
        if secure == "0":
            gates.append(_gate("rom_adb_auth", "fail", "ro.adb.secure=0：客体 adbd 无认证，不能作为产品命令通道"))
        elif secure == "1":
            gates.append(_gate("rom_adb_auth", "unknown", "ro.adb.secure=1，但密钥来源与监听地址仍需真机验证"))
        else:
            gates.append(_gate("rom_adb_auth", "unknown", "ROM 未提供 ro.adb.secure，监听范围与鉴权需另行验证"))
        summary = rom.get("summary") or {}
        hardcoded_count = summary.get("hardcoded_elf_count")
        patch_all_fits = summary.get("patch_all_fits")
        nul_ok = summary.get("patch_all_nul_terminated")
        if candidate_app_dir and hardcoded_count and patch_all_fits is True and nul_ok is True:
            gates.append(_gate(
                "rom_relocatable", "unknown",
                f"{hardcoded_count} 个 ROM ELF 含写死路径，均可定长且 NUL 结尾替换；仍须真机验证启动",
            ))
        elif candidate_app_dir and (patch_all_fits is False or nul_ok is False):
            gates.append(_gate(
                "rom_relocatable", "fail",
                "部分 ROM 硬编码路径过长或不是 NUL 结尾的 C 字符串，不能按字节定长替换",
            ))
        elif candidate_app_dir and hardcoded_count == 0:
            gates.append(_gate("rom_relocatable", "unknown", "ROM 中未发现写死路径；样本或扫描上限可能影响结论"))
        else:
            gates.append(_gate("rom_relocatable", "unknown", "未提供候选目录，未评估路径可重定位性"))
        gates.append(_gate("rom_license", "unknown", "发行说明未提供 ROM 源码；再分发许可未明确"))
    return gates


def build_report(apk_path: Optional[Path], rom_path: Optional[Path], manifest_path: Path,
                 candidate_app_dir: Optional[str] = None) -> dict:
    manifest = json.loads(manifest_path.read_text(encoding="utf-8"))
    assets = manifest.get("assets", {})
    apk = audit_apk(apk_path, assets.get("apk"), candidate_app_dir) if apk_path else None
    rom = audit_rom(rom_path, assets.get("rom"), candidate_app_dir=candidate_app_dir) if rom_path else None
    return {
        "tool_version": TOOL_VERSION,
        "generated_at": datetime.now(timezone.utc).isoformat(timespec="seconds"),
        "manifest": {
            "repository": manifest.get("repository"),
            "release": manifest.get("release"),
            "source_commit": manifest.get("source_commit"),
        },
        "candidate_app_dir": candidate_app_dir,
        "apk": apk,
        "rom": rom,
        "gates": build_gates(apk, rom, candidate_app_dir),
        "provenance": manifest.get("provenance"),
        "notes": [
            "哈希匹配只证明资产与固定清单一致，不证明安全、许可完备或可运行。",
            "本工具不运行 APK/ROM/脚本，也不解包到磁盘；ROM 内容未执行。",
        ],
    }


def main(argv: Optional[list[str]] = None) -> int:
    parser = argparse.ArgumentParser(description="Twoyi 发行资产只读离线审计")
    parser.add_argument("--apk", type=Path, help="已下载的签名 APK")
    parser.add_argument("--rom", type=Path, help="已完整下载的 rootfs.tar.gz")
    parser.add_argument(
        "--manifest", type=Path,
        default=Path(__file__).with_name("assets.json"),
        help="固定摘要清单（默认同目录 assets.json）",
    )
    parser.add_argument("--out", type=Path, help="报告 JSON 输出路径；省略则打印到 stdout")
    parser.add_argument(
        "--candidate-app-dir", default=None,
        help="候选应用数据目录（如 /data/data/io.twy），用于静态评估定长路径替换",
    )
    args = parser.parse_args(argv)
    if not args.apk and not args.rom:
        parser.error("至少提供 --apk 或 --rom 之一")

    report = build_report(args.apk, args.rom, args.manifest, args.candidate_app_dir)
    payload = json.dumps(report, ensure_ascii=False, indent=2, sort_keys=False)
    if args.out:
        args.out.write_text(payload + "\n", encoding="utf-8")
    else:
        print(payload)

    failed = [gate for gate in report["gates"] if gate["status"] == "fail"]
    if failed:
        for gate in failed:
            print(f"GATE FAIL {gate['id']}: {gate['detail']}", file=sys.stderr)
        return 1
    return 0


if __name__ == "__main__":
    raise SystemExit(main())
