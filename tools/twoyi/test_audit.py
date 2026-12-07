#!/usr/bin/env python3
"""tools/twoyi/audit.py 的离线回归测试。

不请求网络、不运行候选二进制；所有样本在内存或临时目录构造。
"""

from __future__ import annotations

import hashlib
import io
import json
import struct
import sys
import tarfile
import tempfile
import unittest
import zipfile
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import audit  # noqa: E402


def build_elf64(extra: bytes = b"", needed: tuple[str, ...] = ("libc.so", "liblog.so")) -> bytes:
    ehdr_size = 64
    phentsize = 56
    phnum = 3
    phoff = ehdr_size
    interp = b"/system/bin/linker64\x00"
    interp_off = phoff + phentsize * phnum
    strtab = b"\x00" + b"".join(name.encode() + b"\x00" for name in needed)
    strtab_off = interp_off + len(interp)
    dyn_off = strtab_off + len(strtab)
    dyn_entries = []
    offset = 1
    for name in needed:
        dyn_entries.append((audit.DT_NEEDED, offset))
        offset += len(name.encode()) + 1
    dyn_entries.append((audit.DT_STRTAB, strtab_off))
    dyn_entries.append((audit.DT_STRSZ, len(strtab)))
    dyn_entries.append((audit.DT_NULL, 0))
    dyn = b"".join(struct.pack("<qQ", tag, value) for tag, value in dyn_entries)
    total = dyn_off + len(dyn) + len(extra)

    ident = b"\x7fELF" + bytes([2, 1, 1, 0, 0]) + b"\x00" * 7
    header = ident + struct.pack(
        "<HHIQQQIHHHHHH",
        audit.ET_DYN, audit.EM_AARCH64, 1, 0, phoff, 0, 0,
        ehdr_size, phentsize, phnum, 64, 0, 0,
    )
    assert len(header) == ehdr_size, len(header)

    phdrs = b""
    phdrs += struct.pack("<IIQQQQQQ", audit.PT_LOAD, 5, 0, 0, 0, total, total, 0x1000)
    phdrs += struct.pack("<IIQQQQQQ", audit.PT_INTERP, 4, interp_off, interp_off, interp_off, len(interp), len(interp), 1)
    phdrs += struct.pack("<IIQQQQQQ", audit.PT_DYNAMIC, 6, dyn_off, dyn_off, dyn_off, len(dyn), len(dyn), 8)
    body = header + phdrs + interp + strtab + dyn + extra
    assert len(body) == total, (len(body), total)
    return body


def build_apk(path: Path, apk_sha_override: str | None = None) -> dict:
    manifest = (
        b"\x03\x00\x08\x00\x00\x00\x00\x00"
        b"android.permission.INTERNET\x00"
        b"android.permission.WRITE_EXTERNAL_STORAGE\x00"
    )
    libtwoyi = build_elf64(extra=b"/data/data/io.twoyi/rootfs/data/data/io.twoyi/log.txtio/twoyi/Renderer")
    libloader = build_elf64(extra=b"")
    with zipfile.ZipFile(path, "w") as zf:
        zf.writestr("AndroidManifest.xml", manifest)
        zf.writestr("classes.dex", b"dex\n035\x00appcenter-sdk-noise")
        zf.writestr("lib/arm64-v8a/libtwoyi.so", libtwoyi)
        zf.writestr("lib/arm64-v8a/libloader.so", libloader)
    sha = hashlib.sha256(path.read_bytes()).hexdigest()
    return {"name": path.name, "size": path.stat().st_size, "sha256": apk_sha_override or sha}


def add_member(tf: tarfile.TarFile, name: str, payload: bytes = b"", mode: int = 0o644,
               mtype: bytes = tarfile.REGTYPE, linkname: str = "") -> None:
    info = tarfile.TarInfo(name)
    info.type = mtype
    info.mode = mode
    if mtype == tarfile.REGTYPE:
        info.size = len(payload)
        tf.addfile(info, io.BytesIO(payload))
    elif mtype in (tarfile.SYMTYPE, tarfile.LNKTYPE):
        info.linkname = linkname
        tf.addfile(info)
    else:
        info.size = 0
        tf.addfile(info)


def build_rom_bytes() -> bytes:
    buffer = io.BytesIO()
    with tarfile.open(fileobj=buffer, mode="w:gz") as tf:
        add_member(tf, "init", b"#!/system/bin/sh\n", mode=0o750)
        add_member(
            tf, "init.rc",
            b"service adbd /system/bin/adbd\n    class core\n    user root\n    socket adbd seqpacket 660 root system\n",
        )
        add_member(tf, "default.prop", b"ro.adb.secure=0\nro.secure=0\nro.build.type=userdebug\n")
        add_member(tf, "system/bin/sh", mtype=tarfile.SYMTYPE, linkname="/system/bin/mksh")
        add_member(tf, "system/evil", b"", mtype=tarfile.SYMTYPE, linkname="../../outside-root")
        add_member(tf, "dev/null", mtype=tarfile.CHRTYPE)
        add_member(tf, "dupe.txt", b"first")
        add_member(tf, "dupe.txt", b"second")
        add_member(tf, "system/bin/su", b"su-binary", mode=0o4755)
        add_member(tf, "system/lib64/libfoo.so", b"\x7fELF" + b"\x00" * 64 + b"/data/data/io.twoyi/rootfs\x00")
        add_member(tf, "system/etc/NOTICE", b"license text")
        add_member(tf, "../escape.txt", b"bad")
    return buffer.getvalue()


class ElfParserTest(unittest.TestCase):
    def test_parses_interpreter_dependencies_and_alignment(self) -> None:
        elf = audit.parse_elf(build_elf64())
        self.assertEqual(elf["class"], "ELF64")
        self.assertEqual(elf["machine"], "AArch64")
        self.assertEqual(elf["interpreter"], "/system/bin/linker64")
        self.assertEqual(elf["needed"], ["libc.so", "liblog.so"])
        self.assertIn(0x1000, elf["load_alignments"])

    def test_rejects_non_elf(self) -> None:
        with self.assertRaises(audit.ElfError):
            audit.parse_elf(b"not an elf")

    def test_scan_hardcoded_paths(self) -> None:
        paths = audit.scan_hardcoded_paths(b"x/data/data/io.twoyi/rootfs\x00/sdcard/foo\x00")
        self.assertIn("/data/data/io.twoyi/rootfs", paths)
        self.assertIn("/sdcard/foo", paths)

    def test_path_patch_plan_lengths(self) -> None:
        payload = b"x/data/data/io.twoyi/rootfs/opengles2\x00y"
        short = audit.plan_path_patch(payload, "/data/data/io.twy")
        self.assertTrue(short["fits"])
        self.assertTrue(short["all_nul_terminated"])
        self.assertEqual(short["count"], 1)
        self.assertEqual(short["occurrences"][0]["replacement"], "/data/data/io.twy/rootfs/opengles2")

        long = audit.plan_path_patch(payload, "/data/data/com.example.twoyi")
        self.assertFalse(long["fits"])
        self.assertEqual(long["occurrences"][0]["replacement"], "/data/data/com.example.twoyi/rootfs/opengles2")

    def test_normalize_member_names(self) -> None:
        self.assertEqual(audit._normalize_member_name("./system/bin/sh"), ("system/bin/sh", None))
        for bad in ("/etc/passwd", "../evil", "a/../../evil", "a\\b"):
            normalized, error = audit._normalize_member_name(bad)
            self.assertEqual(normalized, "")
            self.assertIsNotNone(error, bad)


class ApkAuditTest(unittest.TestCase):
    def test_apk_findings_and_gates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk_path = Path(tmp) / "sample.apk"
            expected = build_apk(apk_path)
            result = audit.audit_apk(apk_path, expected)
            self.assertTrue(result["asset"]["sha256_ok"])
            self.assertEqual(result["summary"]["abis"], ["arm64-v8a"])
            self.assertEqual(len(result["native_libs"]), 2)
            codes = {finding["code"] for finding in result["findings"]}
            self.assertIn("native_hardcoded_app_data_path", codes)
            self.assertIn("manifest_requests_internet", codes)
            self.assertIn("apk_telemetry_strings", codes)
            self.assertIn("android.permission.INTERNET", result["summary"]["permissions"])

            gates = {gate["id"]: gate["status"] for gate in audit.build_gates(result, None)}
            self.assertEqual(gates["apk_hash"], "pass")
            self.assertEqual(gates["apk_native_closure"], "pass")
            self.assertEqual(gates["apk_relocatable"], "fail")

    def test_short_candidate_makes_apk_patchable_statically(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk_path = Path(tmp) / "sample.apk"
            expected = build_apk(apk_path)
            result = audit.audit_apk(apk_path, expected, "/data/data/io.twy")
            twoyi = next(lib for lib in result["native_libs"] if lib["path"].endswith("libtwoyi.so"))
            self.assertTrue(twoyi["path_patch_plan"]["fits"])
            self.assertFalse(twoyi["path_patch_plan"]["all_nul_terminated"])
            gates = {gate["id"]: gate["status"] for gate in audit.build_gates(result, None, "/data/data/io.twy")}
            self.assertEqual(gates["apk_relocatable"], "unknown")

    def test_hash_mismatch_is_fail(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            apk_path = Path(tmp) / "sample.apk"
            expected = build_apk(apk_path, apk_sha_override="0" * 64)
            result = audit.audit_apk(apk_path, expected)
            self.assertFalse(result["asset"]["sha256_ok"])
            gates = {gate["id"]: gate["status"] for gate in audit.build_gates(result, None)}
            self.assertEqual(gates["apk_hash"], "fail")

    def test_missing_apk(self) -> None:
        result = audit.audit_apk(Path("/nonexistent/twoyi.apk"), None)
        self.assertFalse(result["asset"]["exists"])
        codes = {finding["code"] for finding in result["findings"]}
        self.assertIn("apk_missing", codes)


class RomAuditTest(unittest.TestCase):
    def test_rom_safety_adb_and_links(self) -> None:
        rom = build_rom_bytes()
        result = audit.audit_rom_stream(io.BytesIO(rom))
        summary = result["summary"]
        self.assertEqual(len(summary["escaping_links"]), 1)
        self.assertEqual(summary["escaping_links"][0]["name"], "system/evil")
        self.assertTrue(any(link["name"] == "system/bin/sh" for link in summary["absolute_guest_links_sample"]))
        self.assertEqual(summary["device_nodes"], ["dev/null"])
        self.assertEqual(summary["duplicates_sample"], ["dupe.txt"])
        self.assertEqual(summary["setuid_sample"], ["system/bin/su"])
        self.assertTrue(any(item["name"] == "system/etc/NOTICE" for item in summary["license_files"]))
        self.assertEqual(result["adb"]["props"]["ro.adb.secure"], "0")
        self.assertTrue(result["adb"]["init_rc_hits"])
        adbd_service = next(
            item for item in result["adb"]["init_services_sample"] if item["name"] == "adbd"
        )
        self.assertEqual(adbd_service["user"], "root")
        self.assertIn("init", result["key_files"])

        codes = {finding["code"] for finding in result["findings"]}
        self.assertIn("rom_escaping_links", codes)
        self.assertIn("rom_device_nodes", codes)
        self.assertIn("rom_unsafe_member_name", codes)

        gates = {gate["id"]: gate["status"] for gate in audit.build_gates(None, result)}
        self.assertEqual(gates["rom_archive_safety"], "fail")
        self.assertEqual(gates["rom_adb_auth"], "fail")

    def test_rom_hardcoded_paths_are_patchable_with_short_candidate(self) -> None:
        result = audit.audit_rom_stream(
            io.BytesIO(build_rom_bytes()), candidate_app_dir="/data/data/io.twy"
        )
        summary = result["summary"]
        self.assertEqual(summary["hardcoded_elf_count"], 1)
        self.assertTrue(summary["patch_all_fits"])
        sample = summary["hardcoded_elfs_sample"][0]
        self.assertEqual(sample["name"], "system/lib64/libfoo.so")
        self.assertTrue(sample["path_patch_plan"]["fits"])

        gates = {gate["id"]: gate["status"] for gate in audit.build_gates(None, result, "/data/data/io.twy")}
        self.assertEqual(gates["rom_relocatable"], "unknown")

    def test_remappable_links_pass_safety_gate(self) -> None:
        buffer = io.BytesIO()
        with tarfile.open(fileobj=buffer, mode="w:gz") as tf:
            add_member(tf, "system/lib64/libfoo.so", b"lib")
            add_member(
                tf, "system/app/X/lib/arm64/libfoo.so",
                mtype=tarfile.SYMTYPE,
                linkname="../../../../../../../../../../user/0/io.twoyi/profiles/default/rootfs/system/lib64/libfoo.so",
            )
            add_member(
                tf, "mnt/sdcard",
                mtype=tarfile.SYMTYPE,
                linkname="/data/data/io.twoyi/rootfs/storage/self/primary",
            )
        result = audit.audit_rom_stream(io.BytesIO(buffer.getvalue()))
        remap = result["summary"]["link_remap"]
        self.assertTrue(remap["remappable"])
        self.assertEqual(remap["count"], 2)
        gates = {gate["id"]: gate["status"] for gate in audit.build_gates(None, result)}
        self.assertEqual(gates["rom_archive_safety"], "pass")

    def test_rom_hash_mismatch(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            rom_path = Path(tmp) / "rootfs.tar.gz"
            payload = build_rom_bytes()
            rom_path.write_bytes(payload)
            expected = {"size": len(payload) + 1, "sha256": "0" * 64}
            result = audit.audit_rom(rom_path, expected)
            self.assertFalse(result["asset"]["size_ok"])
            self.assertFalse(result["asset"]["sha256_ok"])
            gates = {gate["id"]: gate["status"] for gate in audit.build_gates(None, result)}
            self.assertEqual(gates["rom_hash"], "fail")

    def test_rom_limits_stop_oversized_archive(self) -> None:
        result = audit.audit_rom_stream(io.BytesIO(build_rom_bytes()), audit.RomLimits(max_total_bytes=8))
        codes = {finding["code"] for finding in result["findings"]}
        self.assertIn("rom_too_large", codes)


class ReportTest(unittest.TestCase):
    def test_report_has_machine_readable_gates(self) -> None:
        with tempfile.TemporaryDirectory() as tmp:
            root = Path(tmp)
            apk_path = root / "sample.apk"
            expected = build_apk(apk_path)
            manifest_path = root / "assets.json"
            manifest_path.write_text(json.dumps({"assets": {"apk": expected}}), encoding="utf-8")
            report = audit.build_report(apk_path, None, manifest_path)
            self.assertEqual(report["tool_version"], audit.TOOL_VERSION)
            self.assertTrue(report["gates"])
            self.assertIsNotNone(report["apk"])
            self.assertIsNone(report["rom"])


if __name__ == "__main__":
    unittest.main()
