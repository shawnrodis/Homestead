fn main() {
    // Build stamp for the startup/crash diagnostics lines: same
    // version, different patch builds must be tellable apart.
    let secs = std::time::SystemTime::now()
        .duration_since(std::time::UNIX_EPOCH)
        .map(|d| d.as_secs()).unwrap_or(0);
    // Include the commit (CI provides GITHUB_SHA) so every
    // patch build is uniquely identifiable, and rerun when it
    // changes — a cached build-script output must never freeze
    // the stamp across patches.
    let sha = std::env::var("GITHUB_SHA").unwrap_or_default();
    let short: String = sha.chars().take(7).collect();
    let stamp = if short.is_empty() { format!("{secs}") }
        else { format!("{secs}-{short}") };
    println!("cargo:rustc-env=HOMESTEAD_BUILD_STAMP={stamp}");
    println!("cargo:rerun-if-env-changed=GITHUB_SHA");
    println!("cargo:rerun-if-changed=build.rs");
    // Only embed Windows resources when targeting Windows.
    if std::env::var("CARGO_CFG_TARGET_OS").as_deref() != Ok("windows") {
        return;
    }
    let out = std::path::PathBuf::from(std::env::var("OUT_DIR").unwrap());

    // .rc: exe icon + asInvoker manifest (no admin needed for
    // this app) + VERSIONINFO (patched 2026-12-28): an
    // unsigned exe with no version resource reads as anonymous
    // to SmartScreen/Defender heuristics; naming the product,
    // publisher and version is the cheapest trust signal
    // available without code signing. The same exe is the
    // SYSTEM service binary, so this covers both.
    let version = std::env::var("CARGO_PKG_VERSION")
        .unwrap_or_else(|_| "0.0.0".into());
    let mut parts: Vec<u32> = version.split('.')
        .map(|p| p.parse().unwrap_or(0)).collect();
    parts.resize(4, 0);
    let quad = format!("{},{},{},{}", parts[0], parts[1], parts[2], parts[3]);
    let rc = format!(
        "101 ICON \"assets/Homestead5.ico\"\n\
         1 24 \"assets/Homestead.manifest\"\n\
         1 VERSIONINFO\n\
         FILEVERSION {quad}\n\
         PRODUCTVERSION {quad}\n\
         FILEFLAGSMASK 0x3fL\n\
         FILEFLAGS 0x0L\n\
         FILEOS 0x40004L\n\
         FILETYPE 0x1L\n\
         FILESUBTYPE 0x0L\n\
         BEGIN\n\
         \x20   BLOCK \"StringFileInfo\"\n\
         \x20   BEGIN\n\
         \x20       BLOCK \"040904b0\"\n\
         \x20       BEGIN\n\
         \x20           VALUE \"CompanyName\", \"Shawn Rodis\"\n\
         \x20           VALUE \"FileDescription\", \"Homestead - Smart Life / Tuya device dashboard\"\n\
         \x20           VALUE \"FileVersion\", \"{version}\"\n\
         \x20           VALUE \"InternalName\", \"Homestead\"\n\
         \x20           VALUE \"LegalCopyright\", \"Copyright (C) 2026 Shawn Rodis\"\n\
         \x20           VALUE \"OriginalFilename\", \"Homestead.exe\"\n\
         \x20           VALUE \"ProductName\", \"Homestead\"\n\
         \x20           VALUE \"ProductVersion\", \"{version}\"\n\
         \x20       END\n\
         \x20   END\n\
         \x20   BLOCK \"VarFileInfo\"\n\
         \x20   BEGIN\n\
         \x20       VALUE \"Translation\", 0x409, 1200\n\
         \x20   END\n\
         END\n");
    std::fs::write(out.join("sltd.rc"), rc).unwrap();

    let status = std::process::Command::new("windres")
        .args([
            "--input-format=rc",
            "--output-format=coff",
            "--target=pe-x86-64",
        ])
        .arg(out.join("sltd.rc"))
        .arg(out.join("resource.o"))
        .status()
        .expect("failed to run windres (is mingw-w64 installed?)");
    assert!(status.success(), "windres failed");

    // Link the object directly (not via an archive, which the linker can discard).
    println!("cargo:rustc-link-arg={}", out.join("resource.o").display());
    println!("cargo:rerun-if-changed=assets/Homestead5.ico");
    println!("cargo:rerun-if-changed=assets/Homestead.manifest");
}
