//! Delta updates (patched 2026-12-31): the consumer half of
//! tools/delta_manifest.py. A release may carry
//! delta-manifest.json (shared fleet format, schema 1) with
//! bsdiff (BSDIFF40) deltas from the previous installer to
//! the new one. The rule is fail-closed and never partial:
//! a delta is applied only when the cached previous
//! installer hashes to the manifest's from_sha256, the
//! downloaded delta hashes to delta_sha256, and the
//! reconstructed installer hashes to full_sha256 (which
//! must also match the release asset's own digest/size).
//! Any mismatch, missing piece, or error is a full
//! download, logged with its reason by the caller.

use serde::Deserialize;
use sha2::Digest;
use std::io::Read;
use std::path::{Path, PathBuf};

#[derive(Debug, Deserialize)]
pub struct Manifest {
    pub schema: u32,
    pub app: String,
    pub version: String,
    #[serde(default)]
    pub assets: Vec<ManifestAsset>,
}

#[derive(Debug, Deserialize)]
pub struct ManifestAsset {
    pub platform: String,
    pub asset_name: String,
    pub full_sha256: String,
    pub full_size: u64,
    #[serde(default)]
    pub deltas: Vec<ManifestDelta>,
}

#[derive(Debug, Clone, Deserialize)]
pub struct ManifestDelta {
    pub from_sha256: String,
    pub from_size: u64,
    pub delta_asset: String,
    pub delta_sha256: String,
    pub delta_size: u64,
    pub algorithm: String,
}

fn is_sha256(s: &str) -> bool {
    s.len() == 64 && s.chars().all(|c| c.is_ascii_hexdigit())
}

/// Pick the manifest entry for this exact asset, validating
/// every field the consumer will trust. `full_sha256` /
/// `full_size` are the release asset's own digest/size: the
/// manifest must agree with them, never override them.
pub fn select_asset<'a>(
    manifest: &'a Manifest,
    app: &str,
    version: &str,
    platform: &str,
    asset_name: &str,
    full_sha256: &str,
    full_size: u64,
) -> Result<&'a ManifestAsset, String> {
    if manifest.schema != 1 {
        return Err(format!("manifest schema {} unsupported", manifest.schema));
    }
    if manifest.app != app {
        return Err(format!("manifest app {:?} is not {app:?}", manifest.app));
    }
    if manifest.version != version {
        return Err(format!(
            "manifest version {} is not {version}", manifest.version));
    }
    let entry = manifest.assets.iter()
        .find(|a| a.platform == platform && a.asset_name == asset_name)
        .ok_or_else(|| format!(
            "manifest has no {platform} entry for {asset_name}"))?;
    if !is_sha256(&entry.full_sha256)
        || !entry.full_sha256.eq_ignore_ascii_case(full_sha256)
    {
        return Err("manifest full_sha256 disagrees with release digest".into());
    }
    if entry.full_size != full_size || full_size == 0 {
        return Err("manifest full_size disagrees with release size".into());
    }
    if entry.deltas.is_empty() {
        return Err("manifest entry carries no deltas".into());
    }
    for d in &entry.deltas {
        if d.algorithm != "bsdiff" {
            return Err(format!("delta algorithm {:?} unsupported", d.algorithm));
        }
        if !is_sha256(&d.from_sha256) || !is_sha256(&d.delta_sha256)
            || d.from_size == 0 || d.delta_size == 0
            || d.delta_size >= full_size
        {
            return Err("manifest delta entry malformed".into());
        }
        // The delta filename becomes a URL path segment and a
        // local filename: plain name only, no separators.
        if d.delta_asset.is_empty()
            || d.delta_asset.contains(['/', '\\'])
            || d.delta_asset.contains("..")
        {
            return Err("manifest delta_asset name unsafe".into());
        }
    }
    Ok(entry)
}

pub fn sha256_hex(data: &[u8]) -> String {
    format!("{:x}", sha2::Sha256::digest(data))
}

pub fn sha256_file(path: &Path) -> Result<String, String> {
    let mut f = std::fs::File::open(path).map_err(|e| e.to_string())?;
    let mut h = sha2::Sha256::new();
    let mut buf = [0u8; 65536];
    loop {
        let n = f.read(&mut buf).map_err(|e| e.to_string())?;
        if n == 0 { break; }
        h.update(&buf[..n]);
    }
    Ok(format!("{:x}", h.finalize()))
}

/// Find a cached previous installer in `dir` whose size and
/// SHA-256 match one of the manifest deltas. Candidates are
/// files matching `is_installer_name`; `.download` partials
/// never qualify (only verified files carry the real name).
/// Returns (path, delta). Hashing a ~50 MB file is the price
/// of trusting it as a base; size filters first.
pub fn find_cached_base(
    dir: &Path,
    is_installer_name: impl Fn(&str) -> bool,
    deltas: &[ManifestDelta],
) -> Option<(PathBuf, ManifestDelta)> {
    let mut candidates: Vec<PathBuf> = std::fs::read_dir(dir).ok()?
        .flatten()
        .map(|e| e.path())
        .filter(|p| p.file_name()
            .and_then(|n| n.to_str())
            .map(|n| is_installer_name(n) && !n.ends_with(".download"))
            .unwrap_or(false))
        .collect();
    // Newest first: the patch-to-patch base is the likely hit.
    candidates.sort_by_key(|p| std::cmp::Reverse(
        std::fs::metadata(p).and_then(|m| m.modified()).ok()));
    for path in candidates {
        let size = std::fs::metadata(&path).map(|m| m.len()).unwrap_or(0);
        let Some(delta) = deltas.iter().find(|d| d.from_size == size)
        else { continue };
        match sha256_file(&path) {
            Ok(sha) if sha.eq_ignore_ascii_case(&delta.from_sha256) => {
                return Some((path, delta.clone()));
            }
            _ => continue,
        }
    }
    None
}

/// Keep the newest `keep` verified installers in the cache
/// dir (the delta bases for the next update); delete older
/// ones and stale `.download` partials. Never deletes
/// `keep_file` itself.
pub fn prune_installer_cache(
    dir: &Path,
    is_installer_name: impl Fn(&str) -> bool,
    keep: usize,
    keep_file: &Path,
) {
    let Ok(entries) = std::fs::read_dir(dir) else { return };
    let mut installers: Vec<PathBuf> = Vec::new();
    for e in entries.flatten() {
        let path = e.path();
        let Some(name) = path.file_name().and_then(|n| n.to_str())
        else { continue };
        if name.ends_with(".download") {
            let _ = std::fs::remove_file(&path);
        } else if is_installer_name(name) {
            installers.push(path);
        }
    }
    installers.sort_by_key(|p| std::cmp::Reverse(
        std::fs::metadata(p).and_then(|m| m.modified()).ok()));
    for (i, path) in installers.iter().enumerate() {
        if i >= keep && path != keep_file {
            let _ = std::fs::remove_file(path);
        }
    }
}

// ---------------------------------------------------------------------------
// BSDIFF40 apply. Format: 8-byte magic, three 8-byte
// sign-magnitude little-endian lengths (control, diff, new
// size), then bzip2(control), bzip2(diff), bzip2(extra).
// Control is a stream of (x, y, z) triples: copy x bytes
// from diff added byte-wise onto old[oldpos..], append y
// bytes from extra, then oldpos += z. Every bound is
// checked; a malformed patch is an Err, never a panic, and
// the caller falls back to the full download.
// ---------------------------------------------------------------------------

fn offtin(buf: &[u8]) -> i64 {
    let mut y: i64 = buf[7] as i64 & 0x7F;
    for i in (0..7).rev() {
        y = y * 256 + buf[i] as i64;
    }
    if buf[7] & 0x80 != 0 { -y } else { y }
}

fn bz2_decompress(data: &[u8], what: &str) -> Result<Vec<u8>, String> {
    let mut out = Vec::new();
    bzip2::read::BzDecoder::new(data)
        .read_to_end(&mut out)
        .map_err(|e| format!("bsdiff {what} block: {e}"))?;
    Ok(out)
}

pub fn apply_bsdiff(old: &[u8], patch: &[u8]) -> Result<Vec<u8>, String> {
    if patch.len() < 32 || &patch[..8] != b"BSDIFF40" {
        return Err("not a BSDIFF40 patch".into());
    }
    let ctrl_len = offtin(&patch[8..16]);
    let diff_len = offtin(&patch[16..24]);
    let new_size = offtin(&patch[24..32]);
    if ctrl_len < 0 || diff_len < 0 || new_size < 0 {
        return Err("bsdiff header has negative length".into());
    }
    let (ctrl_len, diff_len, new_size) =
        (ctrl_len as usize, diff_len as usize, new_size as usize);
    // Sanity cap: installers are tens of MB; refuse absurd
    // allocations from a corrupt/hostile manifest+delta pair
    // (the hash checks would catch it, but after the alloc).
    if new_size > 512 * 1024 * 1024 {
        return Err("bsdiff new size implausible".into());
    }
    let ctrl_end = 32usize.checked_add(ctrl_len)
        .filter(|&e| e <= patch.len())
        .ok_or("bsdiff control block overruns patch")?;
    let diff_end = ctrl_end.checked_add(diff_len)
        .filter(|&e| e <= patch.len())
        .ok_or("bsdiff diff block overruns patch")?;
    let ctrl = bz2_decompress(&patch[32..ctrl_end], "control")?;
    let diff = bz2_decompress(&patch[ctrl_end..diff_end], "diff")?;
    let extra = bz2_decompress(&patch[diff_end..], "extra")?;
    if ctrl.len() % 24 != 0 {
        return Err("bsdiff control block not a triple stream".into());
    }

    let mut new = vec![0u8; new_size];
    let (mut oldpos, mut newpos) = (0i64, 0usize);
    let (mut diffpos, mut extrapos) = (0usize, 0usize);
    for triple in ctrl.chunks_exact(24) {
        let x = offtin(&triple[0..8]);
        let y = offtin(&triple[8..16]);
        let z = offtin(&triple[16..24]);
        if x < 0 || y < 0 {
            return Err("bsdiff control has negative copy".into());
        }
        let (x, y) = (x as usize, y as usize);
        if newpos.checked_add(x).map(|e| e > new_size).unwrap_or(true)
            || diffpos.checked_add(x).map(|e| e > diff.len()).unwrap_or(true)
        {
            return Err("bsdiff diff copy overruns".into());
        }
        for i in 0..x {
            let old_byte = if oldpos + i as i64 >= 0
                && (oldpos + i as i64) < old.len() as i64
            {
                old[(oldpos + i as i64) as usize]
            } else {
                0
            };
            new[newpos + i] = diff[diffpos + i].wrapping_add(old_byte);
        }
        newpos += x;
        diffpos += x;
        oldpos += x as i64;
        if newpos.checked_add(y).map(|e| e > new_size).unwrap_or(true)
            || extrapos.checked_add(y).map(|e| e > extra.len()).unwrap_or(true)
        {
            return Err("bsdiff extra copy overruns".into());
        }
        new[newpos..newpos + y].copy_from_slice(&extra[extrapos..extrapos + y]);
        newpos += y;
        extrapos += y;
        oldpos += z;
    }
    if newpos != new_size {
        return Err(format!(
            "bsdiff produced {newpos} of {new_size} bytes"));
    }
    Ok(new)
}

#[cfg(test)]
mod tests {
    use super::*;
    use base64::Engine;

    // Fixture generated with bsdiff4 (the producer's library):
    // old = fox sentence x40 + 0..255 x4, new = edited
    // sentence x40 + 255..0 x4 + "tail".
    fn fixture() -> (Vec<u8>, Vec<u8>) {
        let mut old = b"The quick brown fox jumps over the lazy dog. "
            .repeat(40);
        for _ in 0..4 { old.extend(0u8..=255); }
        let patch = base64::engine::general_purpose::STANDARD.decode(
            "QlNESUZGNDArAAAAAAAAADoAAAAAAAAADAsAAAAAAABCWmg5MUFZJlNZfFovYwAABcAAVZAgADDABkzUxY2Hy4XckU4UJB8Wi9jAQlpoOTFBWSZTWSSVW6EAAADgANAAYABMACAAUIYAKVA0zmqjKjgVeqO7CeE3UYJ8XckU4UJAklVuhEJaaDkxQVkmU1m2+U57AABE/////////////////////////////////////////////8ACHAABJgAJgACYAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAJMABMAATAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABJgAJgACYAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAAABVVSAGgGgAmmAAAAATACYAAAABoBoJgRiYNAAAAAAAAAAAAEwBoAACGEGIcQ8iBESJETIoRUixAkXIwRkjRGyOEdIIjxHyQEhJESMkhJSTEnPwJQfiSklUAlZBy0lxLyYExJkTMmhNSbE3JwTknROyeE9J8T8oBQShFDKIUUoxRykH5FJKUUsphTSnFPKgVEqR+ZUyqFVKsVcrBWStFbK4V0rxXywFhLEWMshZSzFnLQWktRCWwtpbi3lwLiXIgyBuZUiI3Qupdi7l4LyQhBEJei9l8L6foX4v5gDAmCMGfqfsYQwphj9zDmIMSYoxZCmMMaY4x5kDImSMmZQypljLmYMyZozZnDOmeM+aA0JojRmkNKaY05qDUmqNWaw1prjXmwNibI2ZtDam2Nubg3Jujdm8N6b435wDgnCOGcQ4pxjjnIOSco5ZzDmnOOedA6J0jpnUOqfwdY652DsnaO2dw7p3iGO+eA8J4jxnkPKeY856D0nqPWew9p7j3nwP5P6P7PifI+Z9D/D/T/j/z6n2IWAhvuLuSKcKEhbfKc9g==")
            .unwrap();
        (old, patch)
    }

    #[test]
    fn apply_bsdiff_roundtrip() {
        let (old, patch) = fixture();
        let new = apply_bsdiff(&old, &patch).unwrap();
        assert_eq!(new.len(), 2828);
        assert_eq!(sha256_hex(&new),
            "efd420707fc5722aae5f8e09fc5b68ac51e599f8fb927beedf7f79136fe45211");
    }

    #[test]
    fn apply_bsdiff_rejects_garbage() {
        let (old, patch) = fixture();
        assert!(apply_bsdiff(&old, b"").is_err());
        assert!(apply_bsdiff(&old, b"BSDIFF40").is_err());
        let mut bad = patch.clone();
        bad[40] ^= 0xFF; // corrupt control block
        assert!(apply_bsdiff(&old, &bad).is_err()
            || sha256_hex(&apply_bsdiff(&old, &bad).unwrap())
                != "efd420707fc5722aae5f8e09fc5b68ac51e599f8fb927beedf7f79136fe45211");
        // Truncated patch never panics.
        for n in [0, 8, 31, 32, 100, patch.len() - 1] {
            let _ = apply_bsdiff(&old, &patch[..n]);
        }
    }

    fn manifest() -> Manifest {
        serde_json::from_str(r#"{
            "schema": 1, "app": "homestead", "version": "2.11.0",
            "assets": [{
                "platform": "windows",
                "asset_name": "Homestead-Setup-v2.11.0.exe",
                "full_sha256": "aaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaaa",
                "full_size": 1000,
                "deltas": [{
                    "from_sha256": "bbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbbb",
                    "from_size": 900,
                    "delta_asset": "Homestead-Setup-v2.11.0.exe.delta-bbbbbbbbbbbb.bsdiff",
                    "delta_sha256": "cccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccccc",
                    "delta_size": 100,
                    "algorithm": "bsdiff"
                }]
            }]
        }"#).unwrap()
    }

    #[test]
    fn select_asset_validates() {
        let m = manifest();
        let sha = "a".repeat(64);
        assert!(select_asset(&m, "homestead", "2.11.0", "windows",
            "Homestead-Setup-v2.11.0.exe", &sha, 1000).is_ok());
        // Wrong platform / version / digest / size all refuse.
        assert!(select_asset(&m, "homestead", "2.11.0", "macos",
            "Homestead-Setup-v2.11.0.exe", &sha, 1000).is_err());
        assert!(select_asset(&m, "homestead", "2.12.0", "windows",
            "Homestead-Setup-v2.11.0.exe", &sha, 1000).is_err());
        assert!(select_asset(&m, "homestead", "2.11.0", "windows",
            "Homestead-Setup-v2.11.0.exe", &"d".repeat(64), 1000).is_err());
        assert!(select_asset(&m, "homestead", "2.11.0", "windows",
            "Homestead-Setup-v2.11.0.exe", &sha, 999).is_err());
    }

    #[test]
    fn cached_base_requires_hash_match() {
        let dir = std::env::temp_dir()
            .join(format!("homestead-delta-test-{}", std::process::id()));
        let _ = std::fs::remove_dir_all(&dir);
        std::fs::create_dir_all(&dir).unwrap();
        let base = dir.join("Homestead-Setup-v2.10.0.exe");
        std::fs::write(&base, b"previous installer").unwrap();
        let sha = sha256_hex(b"previous installer");
        let delta = ManifestDelta {
            from_sha256: sha.clone(),
            from_size: 18,
            delta_asset: "x.bsdiff".into(),
            delta_sha256: "c".repeat(64),
            delta_size: 10,
            algorithm: "bsdiff".into(),
        };
        let found = find_cached_base(&dir,
            |n| n.starts_with("Homestead-Setup-"), &[delta.clone()]);
        assert_eq!(found.map(|(p, _)| p), Some(base.clone()));
        // Same size, wrong bytes: no base, caller full-downloads.
        std::fs::write(&base, b"previous installeR").unwrap();
        assert!(find_cached_base(&dir,
            |n| n.starts_with("Homestead-Setup-"), &[delta]).is_none());
        let _ = std::fs::remove_dir_all(&dir);
    }
}
