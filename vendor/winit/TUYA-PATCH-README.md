# Vendored winit 0.30.13 (Tuya patch)

Base: upstream winit 0.30.13 from crates.io, unchanged except for TWO patches:

- `src/platform_impl/windows/event_loop.rs` (`WM_DPICHANGED`) +
  `src/platform_impl/windows/dark_mode.rs` (`WIN10_BUILD_VERSION` made
  `pub(crate)`): on Windows 11 (build >= 22000), apply the rect Windows
  suggests instead of winit's conservative-rect + `MonitorFromWindow`
  adjustment. During a drag, `MonitorFromWindow` still answers with the
  monitor being left, so the old path nudges the window back, triggers
  another `WM_DPICHANGED`, and the window grows and stays on the wrong
  monitor at the wrong scale (rust-windowing/winit#4041, #4600).

This is a port of upstream winit#4341 (master commit 488c036a), as carried
by storytold/winit patch W1 (the patch that makes PdfCraft stable across
mixed-DPI monitors). It is NOT a fork: no other behavior is changed. The macOS patch
above is Homestead's own (2026-12-20), not upstream.

- `src/platform_impl/macos/app_state.rs`: implement
  `applicationShouldHandleReopen:hasVisibleWindows:` and a
  guarded `applicationDidBecomeActive:` on winit's app delegate.
  Upstream implements neither, so a window ordered out for
  close-to-tray could never come back from a Dock click or
  Cmd-Tab (only a minimized window restored, leaving a Dock
  thumbnail). Reopen with no visible windows unhides and orders
  key-capable windows front (deminiaturizing first); activation
  does the same except during launch itself, so a minimized
  launch stays hidden until the user asks for it. The same
  delegate also implements `applicationShouldTerminate:`:
  Cmd-Q / Dock Quit cancel and hide the window (quit lives on
  the menu-bar menu only), while shutdown/restart/logoff quit
  reasons in the Apple event terminate normally.

DROP THIS VENDORED COPY once an upstream winit release ships the fix and
eframe moves to it — then remove the `[patch.crates-io]` entry in Cargo.toml
and delete this directory.
