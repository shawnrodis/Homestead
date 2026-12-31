#!/usr/bin/env python3
"""Delta-update producer (patched 2026-12-31).

Builds bsdiff (BSDIFF40) deltas for one release asset and
merges them into the release's delta-manifest.json, in the
shared fleet format:

  {"schema": 1, "app": "<slug>", "version": "<ver>",
   "assets": [{"platform": "windows|macos|android",
               "asset_name": "<full asset filename>",
               "full_sha256": "<hex>", "full_size": <bytes>,
               "deltas": [{"from_sha256": "<hex>",
                           "from_size": <bytes>,
                           "delta_asset": "<filename>",
                           "delta_sha256": "<hex>",
                           "delta_size": <bytes>,
                           "algorithm": "bsdiff"}]}]}

Two bases are tried, because both update paths are real:
  1. the asset this upload replaces on the same release
     (same-version patch -> patch, the common fleet case);
  2. the same platform's asset on the previous release
     (version -> version).
A base that is missing, identical to the new asset, or whose
delta is not smaller than the full asset is skipped and
logged. Every delta is reconstructed and hash-checked here
before it is written into the manifest; a delta that does
not reproduce the full asset byte-for-byte fails the run.

Consumers (Homestead, Companion, Launching Reality) only
apply a delta when their cached previous installer hashes
to from_sha256, then verify the delta and the reconstructed
asset; anything else is a full download. This script never
touches the full asset itself.

Usage (CI): see .github/workflows/{windows,release-mac,
android}.yml. Bases and the existing manifest are fetched
from the public release download URLs; no token needed.
"""

import argparse
import hashlib
import json
import os
import subprocess
import sys
import tempfile
import urllib.request

MANIFEST_NAME = "delta-manifest.json"


def sha256_bytes(data):
    return hashlib.sha256(data).hexdigest()


def sha256_file(path):
    h = hashlib.sha256()
    with open(path, "rb") as f:
        for chunk in iter(lambda: f.read(1 << 20), b""):
            h.update(chunk)
    return h.hexdigest()


def bsdiff(old, new):
    """BSDIFF40 patch bytes old -> new."""
    try:
        import bsdiff4
        return bsdiff4.diff(old, new)
    except ImportError:
        pass
    # Fall back to the bsdiff CLI (apt/brew "bsdiff").
    with tempfile.TemporaryDirectory() as td:
        old_p, new_p, patch_p = (os.path.join(td, n)
                                 for n in ("old", "new", "patch"))
        with open(old_p, "wb") as f:
            f.write(old)
        with open(new_p, "wb") as f:
            f.write(new)
        subprocess.run(["bsdiff", old_p, new_p, patch_p], check=True)
        with open(patch_p, "rb") as f:
            return f.read()


def bspatch(old, patch):
    try:
        import bsdiff4
        return bsdiff4.patch(old, patch)
    except ImportError:
        pass
    with tempfile.TemporaryDirectory() as td:
        old_p, patch_p, new_p = (os.path.join(td, n)
                                 for n in ("old", "patch", "new"))
        with open(old_p, "wb") as f:
            f.write(old)
        with open(patch_p, "wb") as f:
            f.write(patch)
        subprocess.run(["bspatch", old_p, new_p, patch_p], check=True)
        with open(new_p, "rb") as f:
            return f.read()


def fetch(url):
    """Bytes at url, or None on 404 (asset not uploaded yet)."""
    req = urllib.request.Request(
        url, headers={"User-Agent": "homestead-delta-producer"})
    try:
        with urllib.request.urlopen(req, timeout=300) as resp:
            return resp.read()
    except urllib.error.HTTPError as e:
        if e.code == 404:
            return None
        raise


def release_asset_url(repo, tag, name):
    return f"https://github.com/{repo}/releases/download/{tag}/{name}"


def previous_release(repo, tag_prefix, version):
    """(tag, version) of the newest release below `version`
    sharing the tag prefix, or None. Version compare is
    numeric per component."""
    url = f"https://api.github.com/repos/{repo}/releases?per_page=100"
    req = urllib.request.Request(url, headers={
        "User-Agent": "homestead-delta-producer",
        "Accept": "application/vnd.github+json"})
    with urllib.request.urlopen(req, timeout=60) as resp:
        releases = json.load(resp)

    def key(v):
        return tuple(int(p) if p.isdigit() else 0
                     for p in v.split("."))

    best = None
    for rel in releases:
        if rel.get("draft"):
            continue
        tag = rel.get("tag_name", "")
        if not tag.startswith(tag_prefix):
            continue
        ver = tag[len(tag_prefix):]
        if key(ver) >= key(version):
            continue
        if best is None or key(ver) > key(best[1]):
            best = (tag, ver)
    return best


def build_entry(platform, asset_name, new_bytes, bases):
    """Manifest asset entry + {delta_filename: patch_bytes}.
    bases: list of (label, old_bytes)."""
    full_sha = sha256_bytes(new_bytes)
    entry = {
        "platform": platform,
        "asset_name": asset_name,
        "full_sha256": full_sha,
        "full_size": len(new_bytes),
        "deltas": [],
    }
    patches = {}
    seen_from = set()
    for label, old in bases:
        if old is None:
            print(f"delta: base {label} not present, skipped")
            continue
        from_sha = sha256_bytes(old)
        if from_sha == full_sha:
            print(f"delta: base {label} identical to new asset, skipped")
            continue
        if from_sha in seen_from:
            print(f"delta: base {label} duplicates an earlier base, skipped")
            continue
        seen_from.add(from_sha)
        patch = bsdiff(old, new_bytes)
        if not patch.startswith(b"BSDIFF40"):
            raise SystemExit(f"delta: {label} patch is not BSDIFF40")
        # Producer self-verify: the delta must reproduce the
        # full asset exactly, or it never reaches a release.
        if sha256_bytes(bspatch(old, patch)) != full_sha:
            raise SystemExit(
                f"delta: {label} reconstruction hash mismatch")
        if len(patch) >= len(new_bytes):
            print(f"delta: base {label} delta {len(patch)}B not "
                  f"smaller than full {len(new_bytes)}B, skipped")
            continue
        name = f"{asset_name}.delta-{from_sha[:12]}.bsdiff"
        patches[name] = patch
        entry["deltas"].append({
            "from_sha256": from_sha,
            "from_size": len(old),
            "delta_asset": name,
            "delta_sha256": sha256_bytes(patch),
            "delta_size": len(patch),
            "algorithm": "bsdiff",
        })
        print(f"delta: {label} -> {name} {len(patch)}B "
              f"(full {len(new_bytes)}B, "
              f"saved {len(new_bytes) - len(patch)}B)")
    return entry, patches


def merge_manifest(existing, app, version, entry):
    """Replace this platform's entry, keep other platforms
    from the same version (sequential per-platform uploads
    merge into one manifest)."""
    assets = []
    if existing and existing.get("schema") == 1 \
            and existing.get("app") == app \
            and existing.get("version") == version:
        assets = [a for a in existing.get("assets", [])
                  if a.get("platform") != entry["platform"]]
    assets.append(entry)
    assets.sort(key=lambda a: a.get("platform", ""))
    return {"schema": 1, "app": app, "version": version,
            "assets": assets}


def main(argv=None):
    ap = argparse.ArgumentParser(description=__doc__)
    ap.add_argument("--repo", default="shawnrodis/Homestead")
    ap.add_argument("--app", required=True,
                    help="manifest app slug, e.g. homestead")
    ap.add_argument("--version", required=True)
    ap.add_argument("--tag", required=True,
                    help="release tag the asset uploads to")
    ap.add_argument("--tag-prefix", required=True,
                    help="tag prefix before the version, e.g. v "
                         "or companion-v")
    ap.add_argument("--platform", required=True,
                    choices=["windows", "macos", "android"])
    ap.add_argument("--asset", required=True,
                    help="path to the new full asset file")
    ap.add_argument("--asset-name",
                    help="release filename (default: basename)")
    ap.add_argument("--out-dir", required=True,
                    help="where delta files + manifest are written")
    ap.add_argument("--base-file", action="append", default=[],
                    help="extra local base file (repeatable); "
                         "mainly for tests/offline runs")
    ap.add_argument("--no-fetch", action="store_true",
                    help="do not fetch bases/manifest from GitHub")
    args = ap.parse_args(argv)

    asset_name = args.asset_name or os.path.basename(args.asset)
    with open(args.asset, "rb") as f:
        new_bytes = f.read()
    print(f"delta: {asset_name} {len(new_bytes)}B "
          f"sha256={sha256_bytes(new_bytes)}")

    bases = []
    existing = None
    if not args.no_fetch:
        # Base 1: the asset being replaced on this release.
        bases.append((
            f"same-release {args.tag}",
            fetch(release_asset_url(args.repo, args.tag, asset_name))))
        # Base 2: previous release's same-platform asset. Its
        # filename carries its own version.
        prev = previous_release(args.repo, args.tag_prefix,
                                args.version)
        if prev:
            prev_tag, prev_ver = prev
            prev_name = asset_name.replace(args.version, prev_ver)
            bases.append((
                f"previous-release {prev_tag}",
                fetch(release_asset_url(args.repo, prev_tag,
                                        prev_name))))
        else:
            print("delta: no previous release found")
        raw = fetch(release_asset_url(args.repo, args.tag,
                                      MANIFEST_NAME))
        if raw:
            try:
                existing = json.loads(raw)
            except ValueError:
                print("delta: existing manifest unreadable, "
                      "starting fresh")
    for path in args.base_file:
        with open(path, "rb") as f:
            bases.append((f"local {os.path.basename(path)}", f.read()))

    entry, patches = build_entry(args.platform, asset_name,
                                 new_bytes, bases)
    manifest = merge_manifest(existing, args.app, args.version,
                              entry)
    os.makedirs(args.out_dir, exist_ok=True)
    for name, patch in patches.items():
        with open(os.path.join(args.out_dir, name), "wb") as f:
            f.write(patch)
    manifest_path = os.path.join(args.out_dir, MANIFEST_NAME)
    with open(manifest_path, "w") as f:
        json.dump(manifest, f, indent=2)
        f.write("\n")
    print(f"delta: wrote {len(patches)} delta(s) + "
          f"{MANIFEST_NAME} to {args.out_dir}")
    if not patches:
        print("delta: no usable delta; consumers will full-download")
    return 0


if __name__ == "__main__":
    sys.exit(main())
