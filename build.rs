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

    // Minimal .rc: exe icon + asInvoker manifest (no admin needed for this app).
    std::fs::write(
        out.join("sltd.rc"),
        "101 ICON \"assets/Homestead5.ico\"\n1 24 \"assets/Homestead.manifest\"\n",
    )
    .unwrap();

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
