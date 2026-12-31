#!/usr/bin/env python3
"""Producer tests: python3 -m unittest tools.test_delta_manifest
(or run this file directly). Needs bsdiff4 or the bsdiff CLI,
same as the producer itself."""

import hashlib
import os
import sys
import unittest

sys.path.insert(0, os.path.dirname(os.path.abspath(__file__)))
import delta_manifest as dm


def blob(seed, n=200_000):
    out = bytearray()
    x = seed
    while len(out) < n:
        x = (x * 1103515245 + 12345) & 0x7FFFFFFF
        out += x.to_bytes(4, "little")
    return bytes(out[:n])


class DeltaManifestTest(unittest.TestCase):
    def test_roundtrip_and_manifest_shape(self):
        old = blob(7)
        new = old[:50_000] + b"patched" * 100 + old[50_700:]
        entry, patches = dm.build_entry(
            "windows", "Homestead-Setup-v2.11.0.exe", new,
            [("same-release", old)])
        self.assertEqual(entry["platform"], "windows")
        self.assertEqual(entry["full_size"], len(new))
        self.assertEqual(entry["full_sha256"],
                         hashlib.sha256(new).hexdigest())
        self.assertEqual(len(entry["deltas"]), 1)
        d = entry["deltas"][0]
        self.assertEqual(d["algorithm"], "bsdiff")
        self.assertEqual(d["from_sha256"],
                         hashlib.sha256(old).hexdigest())
        self.assertEqual(d["from_size"], len(old))
        patch = patches[d["delta_asset"]]
        self.assertTrue(patch.startswith(b"BSDIFF40"))
        self.assertEqual(d["delta_size"], len(patch))
        self.assertEqual(d["delta_sha256"],
                         hashlib.sha256(patch).hexdigest())
        self.assertEqual(dm.bspatch(old, patch), new)

    def test_identical_and_missing_bases_skipped(self):
        new = blob(3, 50_000)
        entry, patches = dm.build_entry(
            "macos", "Homestead-v2.11.0.dmg", new,
            [("missing", None), ("same", new)])
        self.assertEqual(entry["deltas"], [])
        self.assertEqual(patches, {})

    def test_duplicate_base_deduped(self):
        old = blob(11)
        new = old + b"extra" * 1000
        entry, _ = dm.build_entry(
            "android", "Homestead-Companion-v0.14.0.apk", new,
            [("a", old), ("b", old)])
        self.assertEqual(len(entry["deltas"]), 1)

    def test_merge_replaces_own_platform_keeps_others(self):
        existing = {"schema": 1, "app": "homestead",
                    "version": "2.11.0",
                    "assets": [
                        {"platform": "windows", "asset_name": "old"},
                        {"platform": "macos", "asset_name": "dmg"}]}
        entry = {"platform": "windows", "asset_name": "new",
                 "deltas": []}
        merged = dm.merge_manifest(existing, "homestead",
                                   "2.11.0", entry)
        names = {a["platform"]: a["asset_name"]
                 for a in merged["assets"]}
        self.assertEqual(names, {"windows": "new", "macos": "dmg"})
        # A different version starts fresh.
        merged = dm.merge_manifest(existing, "homestead",
                                   "2.12.0", entry)
        self.assertEqual(len(merged["assets"]), 1)


if __name__ == "__main__":
    unittest.main()
