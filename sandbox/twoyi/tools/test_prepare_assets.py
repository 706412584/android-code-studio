#!/usr/bin/env python3
"""Offline tests for prepare_assets.py (no APK/ROM needed)."""

from __future__ import annotations

import sys
import unittest
from pathlib import Path

sys.path.insert(0, str(Path(__file__).resolve().parent))
import prepare_assets  # noqa: E402


class PatchTest(unittest.TestCase):
    def test_patches_nul_terminated_suffix(self) -> None:
        data = b"x\0/data/data/io.twoyi/rootfs/dev/socket\0tail"
        patched = prepare_assets.patch_fixed_length(data, "/data/data/io.twy")
        self.assertEqual(len(data), len(patched))
        self.assertNotIn(b"/data/data/io.twoyi", patched)
        self.assertIn(b"/data/data/io.twy/rootfs/dev/socket", patched)
        self.assertTrue(patched.endswith(b"tail"))

    def test_rejects_unterminated(self) -> None:
        with self.assertRaises(ValueError):
            prepare_assets.patch_fixed_length(b"/data/data/io.twoyi/rootfs", "/data/data/io.twy")

    def test_rejects_long_candidate(self) -> None:
        with self.assertRaises(ValueError):
            prepare_assets.patch_fixed_length(
                b"/data/data/io.twoyi/rootfs\0", "/data/data/com.example.twoyi")

    def test_canonical_path_is_noop(self) -> None:
        data = b"/data/data/io.twoyi/rootfs"
        self.assertEqual(data, prepare_assets.patch_fixed_length(data, prepare_assets.ORIGINAL_APP_DIR))

    def test_rejects_missing_path(self) -> None:
        with self.assertRaises(ValueError):
            prepare_assets.patch_fixed_length(b"nothing here", "/data/data/io.twy")


if __name__ == "__main__":
    unittest.main()
