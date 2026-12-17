<p align="center">
  <img src="assets/icon.png" alt="Homestead icon" width="120">
</p>

# Homestead

A clean, modern dashboard for your **Smart Life / Tuya** devices — lights,
plugs, switches and scenes — plus live RTSP cameras, a thermostat
(HomeKit local, or Resideo Connect cloud), a DroneMobile car tile,
and a weather tile, in editions
that look and behave the same (desktop-only features are noted where
they apply):

- **Windows app** (this repo's Rust + egui program): a small native app
  with a per-user installer — no admin rights needed.
- **macOS app** (the same program, since v1.4.0): a universal
  (Apple Silicon + Intel) `.dmg`, built by CI on each release. It's
  unsigned — see [Download](#download) for the one-time Gatekeeper
  bypass.
- **Web app** (`web/Homestead.html`): a single self-contained
  HTML file — open it in any modern browser, from disk or any static host.
  No build step, no dependencies. Also live at
  [shawnrodis.github.io/Homestead](https://shawnrodis.github.io/Homestead).

> **Android?** There is no Android port, by design — Smart Life, Tuya,
> and Tapo already exist as Android apps and do the mobile job well. If
> you absolutely must have an APK version of this, wrap the web edition
> yourself with [web-to-app](https://github.com/shiaho777/web-to-app).

All editions sign in to Tuya's cloud with the same account you use in the Smart Life
(or Tuya Smart) app and control devices through Tuya's own API — the same
approach as the classic Smart Life web dashboards, with the tidy,
customisable interface they always deserved.

## Screenshots

<p align="center">
  <img src="docs/battlestation.jpg" alt="Homestead running on a second monitor at a real desk setup" width="880">
  <br><em>On duty at a real desk — the dashboard lives on the second monitor. (Camera feed and a few details blurred for privacy.)</em>
</p>

<p align="center">
  <img src="docs/screenshot-dashboard.jpg" alt="The Homestead dashboard: Thermostat, Weather, Car, Cameras, Lighting with group controls, and device cards" width="640">
  <br><em>The dashboard itself — Thermostat with the compact Weather tile beside it, the Car tile, Cameras, the Lighting section with group-wide controls, and the device cards. (Camera feed and personal details blurred/redacted for privacy.)</em>
</p>

<p align="center">
  <img src="docs/screenshot-settings.jpg" alt="Homestead Settings: appearance, updates, startup, connection, cameras, thermostat, car, weather, and help" width="640">
  <br><em>Settings — appearance, updates, startup behaviour, camera gateway, thermostat pairing, DroneMobile car, and weather location. (Account and network details redacted for privacy.)</em>
</p>

## Download

**Windows:** grab `Homestead-Setup-v<version>.exe` from
[Releases](https://github.com/shawnrodis/Homestead/releases) and
run it — per-user install to `%LOCALAPPDATA%\Homestead`, with
Start Menu shortcuts and an uninstaller. No administrator rights required.

**macOS:** grab `Homestead-v<version>.dmg` from the same
release, open it, and drag the app into Applications. The build is
**unsigned** (no Apple Developer certificate), so on first launch macOS
refuses and offers to move it to Trash — don't. Instead open **System
Settings → Privacy & Security**, scroll to the Security section, and
click **Open Anyway** next to the app, then authenticate (Touch ID or
password) and confirm **Open**. After that it opens normally. (Terminal
alternative, before first launch:
`xattr -dr com.apple.quarantine /Applications/Homestead.app`;
on older macOS versions, right-click → Open does the same job.) One
universal binary covers both Apple Silicon and Intel Macs.

The installers are larger than they used to be (~47 MB) because they
bundle ffmpeg for live camera video — see [Camera video](#camera-video)
below. The web edition is the `Homestead-vX.Y.Z.html` asset on the
same release. All editions share one version number and check for updates
themselves (Settings → App updates). (Building from source is optional;
instructions below.)

## Features

- **Live dashboard** — every device and scene from your Smart Life / Tuya
  account, with always-on autorefresh that adjusts itself (30s when
  things are healthy, stretching to five minutes while Tuya
  rate-limits, then walking back down).
- **Real controls** — on/off switches, brightness and colour-temperature
  sliders (2700K–6500K), colour swatches + full colour picker for colour
  lights and strips, one-tap scene running. Commands are optimistic and
  roll back with an error toast if Tuya rejects them.
- **Your order, your rooms** — sections sort A–Z by name by default; in
  Edit mode you can drag cards to reorder them inside a section (or use
  ↑/↓; that order sticks, and each section has a "Reset to name order"
  button), create groups, rename devices with an alias, and hide devices
  you never use. Sections appear **Cameras → Pinned → Lighting → your
  groups → Ungrouped → Scenes** by default, and in Edit mode every
  section header has ↑/↓ buttons to move the section itself — your
  arrangement is remembered. The Thermostat, Weather and Car
  sections sit above Cameras by default.
- **Automatic Lighting & Cameras sections** — unassigned bulbs and
  strips gather in a built-in **Lighting** section, and RTSP cameras in
  a built-in **Cameras** section; assigning anything to your own group
  always wins.
- **Group controls** — the Lighting header (and any group containing a
  light) gets a master switch, average brightness / colour-temperature
  sliders and colour swatches that broadcast to every member, in two
  aligned columns: brightness with 1/25/50/75/100% presets beneath it,
  colour temperature with the swatches beneath it.
- **RTSP cameras with live in-tile video** — add Tapo (or any RTSP)
  cameras in Edit mode; cards sit alongside devices with pinning,
  grouping and ordering, and the picture plays right inside the tile.
  ▶ Watch opens a big player, each tile has a 12 fps / Native
  frame-rate switch, and desktop tiles can **record to MP4** in your
  Downloads folder. Tiles are snap-resizable in Edit mode (see
  below), and the desktop camera tile's stream resolution follows
  its size. See [Camera video](#camera-video).
- **Thermostat (HomeKit local, or Resideo Connect cloud)** — control
  mode, temperature, setpoint, and fan from its dashboard tile, with
  icon mode buttons (Off/Heat/Cool/Auto), a setpoint slider beside
  the −/+ stepper (desktop), and a segmented indoor-temperature
  gauge with a setpoint marker on the same scale. Two paths:
  **HomeKit** — pair a HomeKit thermostat (e.g. Resideo T6 Pro) and
  control it directly over your home network, no cloud. Before
  pairing, run HomeKit Reset on the unit (Menu → Reset → HomeKit
  Reset → Yes): the unit only advertises itself for pairing after a
  reset, even if HomeKit is already in use elsewhere. HomeKit
  pairing is single-controller, so only one computer can hold it.
  **Resideo Connect cloud** (Windows and Mac, v2.0.12) — sign in
  under Settings → Thermostat with the same email and password as
  the Resideo Connect phone app (browser sign-in fallback for
  CAPTCHA/multi-factor accounts), and that computer controls the
  thermostat through Resideo's cloud from anywhere — the path for a
  second computer that cannot pair. The tile uses HomeKit when this
  computer is paired, the cloud otherwise, and says which. It uses
  Resideo's unofficial app API (like the DroneMobile car tile), so
  it can break when Resideo changes their service; your password is
  never stored, only a sign-in token. Sign in separately on each
  computer — do not copy the app config between machines. Your
  Resideo app and Alexa control keep working untouched either way.
  The web edition's thermostat tile works through the desktop app's
  HomeKit bridge; the cloud path is desktop-only (Resideo's sign-in
  and API don't accept calls from a browser page).
- **Car (DroneMobile)** — a dashboard tile in the Windows and Mac
  editions showing battery voltage (segmented gauge plus number,
  with a low-battery warning), a padlock icon with lock/alarm
  state, a top-down car diagram highlighting any open door,
  hood, or trunk, cabin temperature with its own gauge, and
  how fresh the reading is. Lock, Unlock, Remote start, Stop
  engine and Open trunk hide behind a collapsed Controls
  disclosure, each gated by a small arithmetic puzzle in a
  confirmation naming the action and vehicle (no panic/aux/
  location commands; hood is sensor-only). Refresh truly wakes
  the car for a fresh report, as does opening
  Homestead, and it auto-wakes every 2 hours while running when
  the reading is stale. Each wake counts against DroneMobile's
  monthly command allowance (community-reported ~500/month,
  account-wide; cached status reads are free). It uses
  DroneMobile's unofficial cloud API. Sign in under Settings →
  Car (DroneMobile); your password is never stored. The web
  edition does not have the Car tile — a browser page cannot hold
  the DroneMobile sign-in/session itself, and a web tile would
  need a local bridge through the desktop app, which is not
  currently planned.
- **Weather tile** — a compact corner tile by default (current
  temperature and condition, today's high/low, feels-like) sitting
  beside the Thermostat tile; resize it larger for humidity, wind,
  an hourly strip and a daily outlook. All editions. Location comes from your IP address (ipwho.is, falling
  back to ipapi.co) and conditions from Open-Meteo — both free, no
  account or API key. Settings → Weather can turn the tile off or
  pin a city, ZIP code or coordinates instead (skipping the IP
  lookup). It refreshes about every 30 minutes and keeps the last
  reading for offline display.
- **Snap-resizable tiles** — in Edit mode, drag any tile's corner
  to resize both axes, its right edge for width only, or its bottom
  edge to expand vertically; sizes **snap to steps**, never
  freeform. Device/scene/camera cards snap to 1, 2 or 3 columns or
  the full row; the Thermostat, Weather and Car tiles snap to width
  steps (25/40/55/70/85/100%) and height steps (Compact / Tall /
  Taller / Fill row — Fill matches the tallest tile in the row, so
  the compact Weather tile can grow down into the blank space
  beside the Thermostat and unlock its hourly/daily detail).
  Double-click a handle to reset that tile to its default size. This replaces the old camera
  Normal/Large/Wide size choice — an existing camera size carries
  over as the equivalent step.
- **No rate-limit nagging** — when Tuya rate-limits, the apps never show
  a warning: they quietly keep the last known states, retry commands a
  moment later, and stretch the refresh interval until things settle.
  Genuine errors (a device that's actually offline) are still reported.
- **Pinned shortcuts** — pin any device with 📌 and a full working copy
  appears in the Pinned section; the device also stays in its
  group below. Scenes always get their own Scenes section.
- **Start with the OS & tray (native apps)** — Settings →
  Startup & background can launch the app at startup (Windows: per-user
  Run key; macOS: a LaunchAgent — no admin either way) as a normal
  window, minimized to the tray / menu bar, or maximized, and can keep
  it running in the tray when the window is closed — click the icon to
  reopen it, Quit on its menu to exit. (Native-only: the web edition's
  Settings says which features are app-only and links here.)
- **Snap to a monitor (Windows app)** — the header's 🖥 Monitor menu
  moves the window onto the display you pick and maximizes it there.
  (The mechanism is Windows'; the multi-monitor desk this was built
  for is a Windows one, so the macOS app doesn't offer it.)
- **Make it yours** — Dark / Light / **Black** (true-black) themes, 7
  accent colours, comfortable / compact card density, search box.
  Everything is remembered locally.
- **Self-updating** — all editions check GitHub for a newer release
  every time they open (Settings → App updates can also check now,
  and **Reinstall latest** fetches the newest published build even
  when the version number is unchanged, so same-version patches are
  picked up); the Windows app downloads and launches the new
  installer itself, the macOS app downloads the new `.dmg` in-app
  (verified by name/size/SHA-256, so no browser quarantine prompt),
  swaps its own bundle in place after quit, and relaunches — with
  rollback to the old bundle and a manual-`.dmg` fallback on any
  failure — and the web edition offers
  the new file (and the hosted copy is always current).
- **Full screenshot (desktop)** — Settings → Diagnostics log can save
  the entire dashboard and all of Settings as two tall PNGs in your
  Downloads folder, for documentation pictures (saved locally only,
  never uploaded).
- **Private by design** — your credentials go only to Tuya's own servers
  over HTTPS. "Keep me logged in" stores them only on your device
  (web: this browser's local storage; native apps: a JSON config in your
  user profile) so the app can silently re-login when the session expires.

## What's new in 2.0.12

- **Patched again 2026-12-17** (same-version patch, all editions):
  **Settings explanations trimmed.** Long explanations now sit
  behind collapsed-by-default **Details** disclosures (Help
  topics likewise), with short summaries and all controls /
  essential instructions still visible; no detail removed.
  Full-screenshot capture expands them so documentation images
  still show everything. Web edition matches.

- **Patched again 2026-12-17** (same-version patch, all editions):
  **auto-scale with window size.** Narrowing the window shrinks
  the whole UI proportionally (fonts, tiles, controls) instead
  of wrapping widgets into dead space; widening grows it back.
  1500pt wide = 100%, clamped 70%–115%, eased smoothly on
  resize. Web edition matches.
- **Patched again 2026-12-17** (same-version patch, all editions —
  update check on open): the on-open update/patch check now
  reports itself. Every check logs its start and result
  (newer / patched / up-to-date / first-check baseline /
  dismissed / failed) to the diagnostics log, an automatic
  detection also raises a toast pointing at the dashboard
  banner (not just the banner, which is easy to miss when
  scrolled), and a failed automatic check retries twice
  (45 s apart) instead of failing silently until next launch.
- **Patched again 2026-12-17** (same-version patch, all editions):
  **Windows self-update** joins Mac: version updates and
  same-version patches offer **Update now**; the installer
  downloads in-app (verified name/size/SHA-256), the app quits,
  a helper runs the installer silently (`/S`, no wizard),
  relaunches, and restores the previous executable if anything
  fails, with the downloaded installer offered for manual
  install. The refresh-intervals / Settings-search / compact
  cards / widget add-remove patch below (first shipped Mac-only,
  including a Mac self-update test patch) now ships to Windows
  and web too.
- **Patched again 2026-12-17** (same-version patch, all editions;
  first shipped Mac first): **configurable refresh
  intervals.** The Weather and Car tiles each carry a compact
  dropdown beside ↻ Refresh (not in Settings): Every
  5/15/30/60/120 minutes (defaults: Weather 30 minutes,
  Car cached status 1 hour), applied live and persisted.
  **Settings search:** a search box at the top of Settings
  filters/highlights sections by keyword (controls and synonyms
  included), jumps to the first match, hides non-matching
  sections, and Clear restores everything.
  **Mac self-update:** version updates and same-version patches
  (fingerprint detection) offer **Update now** in the banner and
  Settings → App updates; the `.dmg` downloads in-app (no browser,
  no quarantine), is verified (name/size/SHA-256/bundle id),
  mounted and staged, then a helper swaps the bundle in place
  after quit, strips any quarantine xattr, and relaunches —
  rolling back to the old bundle on failure, with the downloaded
  disk image offered for manual install. Car
  cached-status reads are free and never wake the car; manual,
  launch, and automatic wakes (now also configurable:
  Off/1/2/4 hours, default 2) count against DroneMobile's
  monthly command allowance. Also **patch detection**: the
  update check compares the installed release asset's
  fingerprint (name/size/updated time/digest) with the latest
  release, and prompts "Patched build available" with an
  Update now action when the same version was rebuilt —
  dismissible per asset, no repeat nagging. Device/scene
  grid cards are now compact by default (content-sized, no
  forced tall base; small height tiers clip/compact controls
  inside the card). Every widget is addable/removable:
  edit-mode ✕ removes Weather/Thermostat/Car (connection
  kept), edit bar +Add weather/thermostat/car/camera/group
  restores; device/scene/camera hide + Settings unhide and
  group delete already existed. The Lighting/group controls
  strip also resizes via pull bars and can be removed/re-added
  (+ Add lighting). Same-version
  patch — install via **Reinstall latest**.

- **Patched again 2026-12-16** (same-version patch, all editions;
  field screenshot — Clear evening icon looked like a weird double
  crescent and the hourly strip showed suns at 6–9 PM):
  **weather icons fixed.** Clear-night is now a clean filled
  crescent moon (was two stroked arcs), and hourly icons use
  Open-Meteo's per-hour `is_day` (sunrise/sunset fallback), so
  evening hours show moons and partly-cloudy nights get the
  moon-behind-cloud variant. Daily icons stay daytime, as they
  summarize the whole day. Same-version patch — install via
  **Reinstall latest**.

- **Patched again 2026-12-16** (same-version patch, all editions;
  Mac field screenshot — UI overlaps in
  Edit mode with the camera shrunk far): **edit-mode compact
  layout contained.** The camera side-controls column compacts
  hard at short heights (small buttons, combined Edit/Delete/Pin
  and group/move rows, secondary text hidden) and is clipped to
  the card, so it can no longer overflow into the next section's
  header. Resize pull bars and corner marks now hug the actual
  card frame (not the section header above or spacing below)
  and clip to card ∩ viewport, so grips never float over
  Car/Cameras/Lighting headers or their move arrows.
- **Patched again 2026-12-16** (same-version patch, all editions;
  Mac field report — the camera widget
  wouldn't shrink, only the video inside it): **camera widget
  height follows the drag to small sizes.** The side-controls
  layout floored the card at 560pt in Edit mode (380pt otherwise)
  of dead space; that floor is gone (185/140pt compact minimums,
  controls compact with secondary text hidden at short heights).
  Grid height tiers now reach 16%/30%/55% of natural (was
  45%/65%/85%) with finer drag steps, the locked height can go
  to 80pt, and an explicitly-shrunk camera no longer inherits
  the row's cached height. The whole feed stays contain-fit.
- **Patched again 2026-12-16** (same-version patch, all editions —
  Mac first, then Windows/web on Shawn's go-ahead; Mac field
  report — shrinking the camera widget cropped the feed):
  **camera video
  is contain-fit, never cropped.** The whole 16:9 feed is always
  visible inside the widget at any size — the video shrinks
  maintaining aspect ratio with clean letterbox/pillarbox bars
  instead of crop-filling (which cut off the top/sides). The
  ▶ Watch player gets the same treatment (its old height cap
  stretched wide windows). Camera controls (name, stream
  quality, frame rate, Watch/Record, edit tools) wrap and
  reflow cleanly at narrow/short widget sizes, and a
  wide+short widget (dragged wider, top/bottom shrunk) moves
  them into a column on the right of the video instead of
  below it. Web edition matches (object-fit: contain, side
  controls when wide+short, shrink tiers to 16%).
- **Patched again 2026-12-16** (same-version patch, all editions;
  Mac field report — left/right pull bars grew the camera both
  ways): **resize axes decoupled.** A camera's video height was
  derived from its width (16:9), so a width-only drag dragged the
  height along. Starting any resize drag now captures the
  widget's current height (as a fraction of dashboard width, so
  window scaling stays fluid); left/right drags freeze it,
  top/bottom drags scale it, corners change both — on wide
  tiles, camera and grid cards alike. Crop-fill absorbs the
  camera aspect change; double-click a pull bar resets. Also:
  the Edit-mode bar is sticky with an opaque background (content
  scrolls beneath cleanly, no overlap with section headers or
  buttons) and pull bars clip to the dashboard viewport.
- **Patched again 2026-12-16** (same-version patch, all editions;
  Mac field report — camera resized full-width, no pull bars
  visible, couldn't shrink it back):
  - **Visible accent pull bars on every resize handle.** The grips
    were dim 2.4pt lines sitting exactly on the card edge,
    half-clipped by the viewport on a full-width card. Pull bars
    are now accent pills (edge centres) and L-marks (corners),
    inset inside the card, drawn above card content including
    camera video.
  - **Full edge rule on camera and grid cards too.** Corners
    resize both axes, left/right pull bars change width/span,
    top/bottom pull bars change height: a camera's video area
    scales through height tiers (45%–240% of natural, crop-fill,
    never distorted), device/scene cards gain a minimum height.
    Heights persist per card; double-click any pull bar resets.
  - **Stepwise grid shrink.** A full-row card in a wide grid
    needed a ~400pt drag before width snapping left Full; each
    ~110pt of drag now moves one span tier (Full → 3 → 2 → 1).
- **Patched again 2026-12-16** (same-version patch, all editions;
  Mac field report — Weather bottom-edge drag did nothing):
  - **Resize handles on every edge and corner.** Corners resize
    both axes, top/bottom edges height only, left/right edges
    width only (grid cards: left/right + corners for span).
    The old bottom handle was a 10pt strip inside the tile edge
    and the first height tier needed a ~70pt pull past the tile
    bottom, so a normal drag appeared dead. Handles are now
    16pt, straddling the edge, with cursor feedback, and drags
    are delta-anchored so a ~50pt pull reaches Tall.
- **Patched again 2026-12-16** (same-version patch, all editions):
  - **Vertical tile expansion.** Wide tiles (Thermostat / Weather /
    Car) gain Edit-mode edge handles beside the corner: right edge
    changes width only, bottom edge changes height only, snapping
    to Compact / Tall / Taller / Fill row. Fill matches the row's
    tallest tile, so Weather can fill the blank space below it
    beside the Thermostat; Tall unlocks the hourly strip and
    Taller/Fill the details + daily outlook even in the narrow
    corner column, and Thermostat/Car content spreads vertically.
    Heights persist per tile; double-click any handle resets size.
- **Patched 2026-12-16** (same-version patch, all editions; Mac dmg completed 2026-12-16 after Shawn cleared the Mac build):
  - **Resideo sign-in fixed.** Resideo migrated their sign-in to
    Auth0's New Universal Login (identifier-first
    `/u/login/identifier` → `/u/login/password`), which broke the
    classic login dance ("sign-in page returned HTTP 302"), and
    the app-scheme redirect bounced desktop browsers to
    `myid.resideo.com/auth-error`. Direct sign-in now drives the
    new flow (classic kept as fallback; a bot-detection security
    challenge is reported as such and routed to browser sign-in),
    and both flows use the registered https callback
    (`login.resideo.com/ios/…/callback`), which lands readable in
    the browser address bar for pasting back. If the security
    challenge fails in Brave, disable Shields/ad-blocking for
    `login.resideo.com` or use another browser.
  - **Browser sign-in URL truncation fixed (Windows).** Opening
    the browser via `cmd /C start` split the authorize URL on
    `&`, so Resideo received only `?state=…` with no `client_id`
    and answered `myid.resideo.com/auth-error` (invalid_request).
    The URL is now handed to Windows as a single argument
    (rundll32 FileProtocolHandler), query string intact.

- **Resideo Connect cloud thermostat (Windows and Mac).** A second
  thermostat path beside HomeKit local control. HomeKit pairing is
  single-controller — only one computer can hold it — so a second
  machine previously had no thermostat tile at all. Now: sign in
  under Settings → Thermostat with your Resideo Connect account
  (the same email/password as the phone app; a browser sign-in
  fallback covers CAPTCHA and multi-factor accounts), and the
  Thermostat tile appears on that machine, driven through
  Resideo's cloud — mode, setpoint slider, fan, humidity, and hold
  status, polling about every 90 seconds. The tile prefers HomeKit
  when this computer is paired and says which source it is using
  ("via HomeKit (local)" / "via Resideo Connect (cloud)"). This
  uses Resideo's unofficial app API, like the DroneMobile car
  tile, so it can break when Resideo changes their service; your
  password is never stored, only a sign-in token, and each
  computer signs in separately. The web edition is version-bumped
  only: Resideo's sign-in and API don't accept calls from a
  browser page, so the web thermostat tile still works through
  the desktop app's HomeKit bridge (documented in web Settings
  and Help). API facts verified against the open-source
  [ha-resideo](https://github.com/sfcodes/ha-resideo) client (MIT);
  Homestead's implementation is its own.

## What's new in 2.0.11

- **Patched 2026-12-15** (same-version patch, Windows + web assets swapped; Mac held):
  - **Weather tile.** A new Weather section on the dashboard (all
    editions) showing current temperature and condition with a drawn
    condition icon, feels-like, humidity, wind, today's high/low, an
    hourly strip and a daily outlook. By default it occupies the
    space beside the Thermostat tile in landscape (Thermostat 55% +
    Weather 40% of the row) and stacks below it in portrait/narrow
    windows. Location is found from your IP address via ipwho.is
    (falling back to ipapi.co) and conditions come from Open-Meteo —
    both free, no account, no API key, and nothing else is sent.
    Settings → Weather can turn the tile off or pin a manual location
    (city, ZIP code, or coordinates), which skips the IP lookup
    entirely. It refreshes about every 30 minutes (↻ Refresh fetches
    now), fetches in the background without blocking the dashboard,
    and keeps the last reading on screen — marked stale — when a
    refresh fails or you're offline.
  - **Snap-resizable tiles.** In Edit mode every tile gains a
    bottom-right corner handle: drag to resize, and the size **snaps
    into place** at discrete steps — it is deliberately not freeform.
    Device, scene and camera cards snap to 1, 2 or 3 grid columns or
    the full row; the Thermostat, Weather and Car tiles snap to width
    steps of 25/40/55/70/85/100%. The snapped size previews live while
    dragging, the layout reflows around it, and the choice is
    remembered per tile. Double-click a handle to reset that tile to
    its default size. The camera tile's old **Size**
    Normal/Large/Wide control is replaced by this mechanism: an
    existing camera size migrates to the equivalent step (Normal = 1
    column, Large = 2, Wide = full row) and the tile's stream
    resolution follows the snapped size as before.
  - **Edit-bar layout fix.** The Edit-mode bar's instruction text no
    longer runs underneath the + New group / + Add camera /
    + Add thermostat / + Add car buttons, and the Done button is no
    longer cut off at the right edge: the text wraps inside its own
    space and the buttons wrap to a second row when the window is too
    narrow for both, at any width or orientation (all editions).
  - **Bigger thermostat Mode buttons.** The Off/Heat/Cool/Auto
    buttons are larger — taller, with bigger icons and text,
    sharing the tile width evenly — so they fill the Thermostat
    tile better (all editions).
  - **Bigger temperature gauges.** The Car tile's cabin-temperature
    gauge and the Thermostat tile's indoor gauge use larger
    segments and text so they fill their tile blocks, balanced
    with the tile height (the Car voltage gauge grows with them;
    web thermostat gauge likewise).
  - **Tapo secure-login hash variants.** Newer Tapo camera firmware
    (e.g. C200/C110/C210 fw 1.4.4+) changed the secure login's
    `device_confirm` to a SHA1 chain and reports the secure-login
    challenge as error -40211 instead of -40413 on some builds; both
    are now recognised. All known confirm variants (SHA256, MD5 and
    SHA1 chains, upper- and lowercase hex) are tested in memory
    against the single challenge the camera issues — no extra sign-in
    attempts — and the matching variant drives the digest login; the
    diagnostics log names which variant matched. A KLAP handshake
    answered with error -40210 is now reported plainly as "KLAP not
    supported by this camera firmware" instead of looking like a
    credentials failure.


- **Car tile mileage removed.** The tile no longer shows a
  mileage figure: DroneMobile's mileage value is
  GPS-estimated distance accumulated since activation (a true
  CAN-bus odometer reading only on supported modules and
  installs), so it does not reflect the car's real odometer.
  Everything else on the tile — battery voltage and
  low-battery warning, engine and lock/alarm state,
  doors/trunk/hood, cabin temperature, reading freshness, and
  the launch/manual/2-hour forced refresh — is unchanged.
  The web edition is version-bumped to 2.0.11 but still has
  no Car tile (a browser page cannot hold the DroneMobile
  sign-in/session; a web tile would need a desktop-app
  bridge, not currently planned).
- **Car tile voltage gauge.** A segmented bar gauge now sits
  beside the voltage number, like the DroneMobile app's own
  readout: 14 segments, lit count following a
  state-of-charge-ish curve from 11.0 V (empty) to 12.7 V
  (full), coloured on DroneMobile's own scheme: red at
  11.6 V and below, orange above that, green at 12.0 V and
  beyond. The numeric voltage and low-battery warning are
  unchanged.
- **Car tile cabin gauge, lock icon, and car diagram.** The
  cabin temperature gets a matching segmented gauge (0 °F
  empty to 120 °F full; blue below 50 °F, green 50-85 °F,
  orange above 85 °F, red above 105 °F). A padlock icon —
  closed and green when locked, open and orange when
  unlocked — sits beside the lock status, and a compact
  top-down car diagram highlights any open door, hood, or
  trunk in orange. All text readouts remain.
- **Edit-mode shortcuts.** The edit bar now always shows
  "+ Add thermostat" and "+ Add car" (desktop) alongside
  "+ New group" and "+ Add camera", even once paired/
  connected; they jump straight to the relevant Settings
  panel. The web edit bar keeps its "+ Add thermostat"
  shortcut visible the same way (no Car button on web — the
  Car tile is desktop-only).
- **Camera recording.** Each camera tile (and the Watch
  player) gains a Record/Stop button (desktop only): a
  separate ffmpeg process records the card's configured
  stream (Stream 1 HD / Stream 2 SD as selected; if the
  camera refuses a second session on it, recording retries
  once on the other stream) to a timestamped MP4 in your
  Downloads folder (your actual Downloads folder, including
  Windows folder redirection) — video copied without re-encoding, audio
  converted to AAC when the camera provides it, tile
  playback unaffected, several cameras can record at once. A red
  REC indicator with elapsed time shows while recording;
  stopping (or quitting) finalizes the file cleanly. The web
  edition has no record button.
- **Dashboard screenshot.** Settings → Diagnostics log gains
  "Save full screenshot" (desktop only): it captures the
  entire dashboard AND all of Settings, scrolling each top
  to bottom, as two tall timestamped PNGs in your Downloads
  folder (your actual Downloads folder, including Windows
  folder redirection), then restores your view and scroll
  positions — for updating documentation pictures. The
  settings part may show account email/device details.
  Saved locally only, never uploaded. The web edition has
  no screenshot button.
- **Reinstall latest.** Settings → App updates gains a
  "Reinstall latest" button beside "Check for updates" (all
  editions): it downloads and installs the newest published
  build even when the version number is unchanged, so
  same-version patched builds are picked up without a manual
  download. Same verified asset path as the updater; refuses
  if the latest release were somehow older than installed.
- **Warm/cool white presets.** The Warm white swatch now sets
  true white mode at 4000K and Cool white at 6500K on
  colour-temperature devices and groups (all editions);
  colour-only devices get the closest blackbody RGB
  approximation (#ffd1a3 / #fffefa). Brightness is preserved.
- **Thermostat temperature gauge.** The Thermostat tile
  (Windows, Mac, and web) gains a segmented
  indoor-temperature gauge, 40-100 °F, with a setpoint marker
  on the same scale so indoor vs target reads at a glance
  (Auto mode marks its heat-to / cool-to pair). Mode,
  setpoint, and fan controls are unchanged.

**Patched 2026-12-15** (same version, assets swapped after
field feedback):

- Camera recording fixed: it failed instantly in the field
  ("stream unavailable"). Audio is now converted to AAC
  (Tapo G.711 audio cannot be stored in MP4), recording
  retries once on the camera's other stream if a second
  session on the card's stream is refused, and the
  diagnostics log now records the sanitized ffmpeg error.
- Screenshot now captures the entire dashboard AND all of
  Settings as two tall PNGs, restoring view/scroll after.
- Screenshots and recordings save to your actual Downloads
  folder, including Windows known-folder redirection,
  instead of assuming $USERPROFILE\Downloads.
- Voltage disclaimer: the Car tile voltage carries an
  asterisk — DroneMobile measures at the module's
  connection point, which reads lower than true battery
  voltage; actual voltage is somewhat higher. (No
  calibration offset; thresholds unchanged.)
- Car controls (desktop): Lock, Unlock, Remote start,
  Stop engine, and Open trunk hide behind a collapsed
  "Controls" disclosure at the Car tile's bottom. Every
  command requires solving a small arithmetic puzzle in a
  confirmation naming the action and vehicle — deliberate
  friction against accidental presses. Commands count
  against DroneMobile's monthly cellular allowance; the
  tile refreshes afterward to show the resulting state.
  No panic/aux/location commands; hood is sensor-only.
- Temperature gauges (Car cabin + Thermostat indoor, web
  included) now share one gradual blue-to-red gradient —
  each lit segment takes the gradient colour at its
  position, so both bars read as thermometers with
  consistent colouring. Voltage keeps its DroneMobile
  red/orange/green zones.
- Monitor menu marker fixed: "This window is here" now
  follows the monitor the window actually occupies
  (MonitorFromWindow identity, physical-overlap fallback)
  instead of a points-space test that broke under mixed
  DPI — a scaled portrait display no longer reads as the
  landscape primary. Detection changes are logged.
- Startup-monitor self-check extended: after a maximized
  launch the window is re-verified against the preferred
  monitor for two minutes (outer bound three), with up to
  two corrective snaps for slow boot/display enumeration.
  Manually moving the window stops the check permanently —
  it never fights the user. Outcomes are logged.
- Thermostat + Car tiles are full-width with flow layout:
  their blocks wrap across the width like words in a
  paragraph (status, gauges, controls fill the row, wrap
  when narrow), harmonized as siblings. (Side-by-side
  widget pairing was tried and removed in this patch
  cycle; old pairing data in configs is ignored.)
- More compact device tiles: tighter card padding and
  icons across Lighting/groups/Ungrouped/Scenes/Pinned
  (web too), so rows shrink and short cards no longer
  balloon with dead space.
- Thermostat/Car tiles recomposed as grouped blocks
  (status/gauge, mode, setpoint, fan; vehicle/voltage/
  footnote, cabin, diagram/status) that wrap as whole
  units at any width/orientation — no split sentences,
  heights hug content. Car control buttons gained
  painter-drawn icons (padlocks, power, power+stop,
  raised-trunk car) beside their labels.
- Thermostat setpoint slider (50–90°F, 1°F steps) beside
  the −/+ buttons (desktop; web keeps the −/+ stepper);
  writes once on release.
- Record button redrawn: centered red dot + label.
- Group brightness presets 1/25/50/75/100% beside the
  overall brightness slider (native + web).
- Update check on every opening (background, silent
  unless a newer version exists), native + web.
- "Reinstall latest" button beside "Check for updates"
  (all editions), so same-version patches like this one
  are picked up without a manual download.
- **Patched again 2026-12-15** (field screenshot): the
  thermostat setpoint slider rendered broken (floating
  knob, invisible track, displaced value). It now uses
  the app's own slim slider with a visible track, live
  value in the −/+ row, and 50°F/90°F end labels; the
  thermostat tile blocks were tightened and the empty
  "Fan control" header no longer shows when the
  thermostat exposes no fan.
- **Patched again 2026-12-15** (field log): a rejected
  Tapo sign-in retried roughly every second, stacking
  identical error toasts (~150 attempts in minutes —
  lockout risk). Now: one attempt per user action;
  rejected credentials hard-stop with a single clear
  error (with protocol/status detail) until you
  reconnect in Settings; network errors back off
  exponentially (30s → 15min cap); identical toasts
  dedupe and the stack caps at four; the error also
  shows quietly on the camera tile. Sign-in hardening:
  account email is trimmed/lowercased before hashing
  (the camera hashes it exactly as registered), and
  legacy login also tries the older-firmware "admin"
  username.
- **Patched again 2026-12-15** (Tapo sign-in root cause):
  cameras report `encrypt_type` as an array (`["3"]`), but
  the secure-login probe only accepted the string form, so
  the secure flow never ran and plain login failed with
  error_code -40401; KLAP handshake1 likewise answered with
  a small JSON error body (cameras speak the legacy secure
  protocol natively). Now: array form accepted, legacy
  secure login tried first (KLAP fallback), secure login
  falls through email → "admin" username on device_confirm
  mismatch, and handshake diagnostics log the response's
  safe shape (status/content-type/error_code).
- Thermostat Mode buttons gained painter-drawn icons
  (Off = power, Heat = flame, Cool = snowflake, Auto =
  circular arrows) beside their labels; web uses inline
  SVG equivalents.
- Lighting group header is now two aligned columns:
  Brightness slider with the 1/25/50/75/100% presets
  beneath it, Colour temperature slider with the colour
  swatches beneath it (native + web).

- **Patched again 2026-12-15** (field screenshot — widgets
  must never go off screen): the wide-tile row
  (Thermostat/Weather/Car) used egui's wrapped placer,
  which under-reported tile widths and placed all three on
  one overflowing row — Weather clipped at the right edge
  and Car pushed entirely off-screen. Rows are now packed
  by hand so widths + gaps never exceed the dashboard;
  tiles wrap or shrink (the 340pt minimum yields to the
  viewport), inner blocks clamp to their tile, group-header
  panels clamp and wrap, and the web wide tiles cap at
  100% width. Mode buttons and cabin/indoor gauges fill
  their tiles vertically (taller buttons/segments). Tapo:
  sign-in errors now name every protocol attempted (a
  legacy failure was silently dropped behind the KLAP
  detail) and never advise enabling Third-Party
  Compatibility when the camera answered with an
  auth/protocol error. Weather now defaults to a small
  compact corner tile (25% tier: current temp, condition,
  H/L, feels-like) beside the thermostat; details and
  hourly/daily strips appear at larger snapped tiers.

- **Patched again 2026-12-15** (field screenshot — Weather
  still clipped in portrait; Tapo controls removed): the
  wide-row packer was correct, but egui's wrapped placer
  never wraps nested vertical block scopes, so the
  thermostat card's blocks rendered unwrapped and expanded
  the card past its column, pushing Weather off the right
  edge. Thermostat/Weather/Car card blocks now pack into
  rows by hand (like the wide tiles) and render row by
  row; a headless render test at field sizes (portrait
  1212×2070, landscape, narrow) with default and persisted
  legacy tiers asserts every drawn shape stays inside the
  viewport. Thermostat default tier is now 70% beside the
  compact 25% Weather corner. Tapo local camera controls
  are removed entirely at the owner's direction: no
  Settings panel, no tile toggles or error line, no
  sign-in attempts; a stored Tapo account from earlier
  patches is ignored on load and dropped on the next
  save. RTSP cameras (Tapo Stream 1/2 templates, live
  tiles, Watch, Record) are unchanged.

- **Patched again 2026-12-16** (Mac field screenshot —
  widgets scale with window size, never cut off): wide
  tiles now scale fluidly — a tile that doesn't fit at its
  snapped tier shrinks to the remaining row width instead
  of wrapping and stranding its row-mate (Weather beside
  Car when no thermostat is paired), rows stretch to fill
  the dashboard, and a lone wide tile fills its row.
  Card blocks, gauges, mode buttons and the car diagram
  scale proportionally with tile width; status text wraps
  inside its block; card frame margins are reserved so
  content can never paint past its tile. A lone camera
  scales up with the window. Headless render tests cover
  Mac-like landscape, portrait and narrow widths, with and
  without a thermostat. Web edition matches.

## What's new in 2.0.10

- **Car tile forced refresh.** Refresh now truly wakes the car
  (one DroneMobile DEVICE_STATUS command) and waits for a fresh
  report, instead of only re-reading the cached status. Homestead
  also wakes the car once when it opens (skipped if the reading is
  under 5 minutes old, so simultaneous Windows+Mac boots don't
  double-spend) and automatically every 2 hours while running —
  but only when the cached reading is already older than 2 hours,
  so whichever client (Windows, Mac, or the official app) woke
  the car most recently covers the others. Each wake counts
  against DroneMobile's monthly command allowance
  (community-reported ~500/month, account-wide; worst case for
  the 2-hour auto-wake alone is ~12/day ≈ 360/month if the data
  is always stale, with manual and launch wakes extra). Cached
  status polling every ~5 minutes is unchanged and free. Status
  stays read-only: no lock, start, or trunk commands exist. The
  web edition is version-bumped to 2.0.10 but still has no Car
  tile (a browser page cannot hold the DroneMobile
  sign-in/session; a web tile would need a desktop-app bridge,
  not currently planned).

## What's new in 2.0.9

- **Car tile (DroneMobile).** A new read-only Car section in
  the Windows and Mac editions shows your car's battery
  voltage (with a low-battery warning at 11.8 V), engine and
  lock/alarm state, doors/trunk/hood, cabin temperature,
  mileage, and how fresh the reading is. It polls
  DroneMobile's cached status about every 5 minutes and
  never wakes or operates the car — no start, lock, or trunk
  commands exist in the app. Sign in under Settings → Car
  (DroneMobile); MFA is supported and your password is never
  stored. The web edition is version-bumped to 2.0.9 but does
  not include the Car tile: a browser page cannot hold the
  DroneMobile sign-in/session itself, so the tile is Windows
  and Mac desktop only. A web tile would require a local
  bridge through the desktop app (like the thermostat bridge)
  and is not currently planned.

## What's new in 2.0.8

- **Native camera tiles now pace by the camera's own clock —
  as smooth as VLC.** The tile reads each frame's true
  timestamp from the stream and shows it at its own time,
  instead of at even intervals the app invented. That was
  the last systematic difference from VLC: bursty delivery
  used to play back bursty, no matter how clean the release
  schedule was. With timestamps, bursts absorb and the
  picture stays smooth — even with no buffer at all, so
  the Buffer slider is gone. The even-interval pacer
  remains as an automatic fallback if timestamps ever fail
  to arrive. This release also folds in every patched
  2.0.7 Windows fix, so Windows and Mac are back on the
  same build.

## What's new in 2.0.7

- **Camera tiles have a frame-rate switch.** Every camera tile
  now has a 12 fps / Native toggle. 12 fps is the default, as
  before — light on CPU. Native runs the tile at the camera's
  own frame rate, so the picture is noticeably smoother (like
  the external player), at the cost of more CPU. The choice is
  saved per camera and survives restarts. The ▶ Watch player
  still uses 12 fps.

## What's new in 2.0.6

- **The refresh rate now adjusts itself.** The fixed interval
  options are gone — header and Settings both show a read-only
  "Auto" rate instead. Normal refreshes start at 30 seconds, step
  up when discovery gets throttled (up to five minutes), and walk
  back down as discoveries succeed. The diagnostics log shows each
  change. The every-180-seconds re-login cadence is untouched.
- **Diagnostics log description updated** to "Recent thermostat
  and sync activity," since the log covers Tuya sync lines too,
  not just thermostat operations.

### Patched 2.0.6 (same version — the release files were updated in place, no new release)

- **Maximized launches remember their monitor (Windows).** The
  launch check's clock used to start before a sleeping display
  had even appeared, and monitors were identified only by a
  number Windows can reshuffle across boots. The clock now
  starts once the target display first appears, and the monitor
  is identified by name and orientation too. Field-verified.
- **The thermostat recovers when its network address changes.**
  The app used to pin the address from pairing time forever, so
  a new address meant refused connections until re-pairing. On
  a connect failure it now looks the thermostat up by name, and
  if it answers from a new address, updates the saved address
  and retries — no re-pairing. Field-verified on Windows.
- **Mac Dock icon and Dock-click restore (Mac).** The Dock icon
  no longer turns into the framework's default glyph while the
  app runs — the app now supplies its own house artwork. And
  closing to the menu bar now minimizes instead of hiding, so
  a plain Dock click brings the window back instead of
  requiring Quit and reopen.

## What's new in 2.0.5

- **The manual Refresh button is gone.** Autorefresh is now the only
  way Tuya states update, and it is always on — no off switch, since
  with no manual button, off would leave states frozen. The interval
  dropdown stays.
- **Re-login is gated to every 180 seconds.** Normal refreshes run
  every 30 seconds on the existing session; a background simulated
  log-off/log-in runs only when at least 180 seconds (plus a small
  safety margin) have passed since the last login, so the app can
  never trip Tuya's one-auth-per-180-seconds limit. The diagnostics
  log shows each re-login, roughly every three minutes.

## What's new in 2.0.4

- **Refresh re-logs in first.** Every refresh cycle — manual and
  automatic — now signs in again in the background before fetching,
  so discovery runs on a fresh session exactly like a manual login
  does. If the login itself is ever throttled, re-logins pause for
  five minutes and refresh continues on the existing session; if no
  login is saved, refresh runs on the existing session as before.

## What's new in 2.0.3

- **Thermostat sets verify before reporting failure.** A lost
  response no longer means a false "control failed" — the app
  re-checks the exact settings it wrote, and if the change stuck
  there is no error line at all. Genuine failures get a short
  plain-language message instead of a network dump.
- **Refresh states match login states.** A refresh cycle that comes
  back thin no longer knocks known-good lights to Off: the app
  keeps the last-known state instead of defaulting, and heals the
  stored data on the next full cycle — so autorefresh shows the
  same states as a fresh login, with no re-login needed. The
  diagnostics log notes when a thin payload is held.

## What's new in 2.0.2

- **Thermostat section hides until paired, like Cameras.** No section,
  no card, no "Not paired" text on the dashboard until a thermostat
  is actually paired. Add one from the editing-mode edit bar's
  "+ Add thermostat" button (desktop jumps to the Thermostat panel
  in Settings; web reveals the pairing flow).
- **Lights refresh heals itself.** When a session goes stale, the app
  now re-signs in in the background with the saved login and retries
  — for manual Refresh and autorefresh alike. If no login is saved,
  the diagnostics log says so plainly instead of freezing silently.
  Fresh sign-ins now default "Keep me logged in" to on.
- **Diagnostics log covers Tuya sync too.** Discovery and login
  outcomes (ok, rate-limited with backoff, failed with the message)
  are logged alongside the thermostat entries, sanitized so no
  credentials or tokens ever land in the log.
- **Thermostat buttons never grey out.** Every tap paints instantly,
  even while another set is still running or timing out; rapid taps
  merge so only the latest intent reaches the thermostat, and a
  failed set still shows its error and snaps back — with buttons
  live throughout.

## What's new in 2.0.1

- **Thermostat controls respond instantly.** Tapping a mode button,
  setpoint, or fan now updates the tile right away instead of
  waiting on the round-trip — no more "Working…" while a change
  goes out. If a change genuinely fails, the tile shows the error
  and snaps back to the thermostat's real state.

## What's new in 2.0.0

- **Renamed to Homestead — and this one is a fresh install.** The app
  has grown well past Tuya and Smart Life (thermostat control, monitor
  handling, cameras), so it gets a name of its own. Installing 2.0.0
  does NOT touch your existing install: the old app keeps working
  side by side, with its own settings, while Homestead starts clean
  in its own folders. That means signing in to Tuya again, re-pairing
  the thermostat from scratch, and redoing pins, groups, and section
  order in the new install. Nothing is carried over, on purpose.
- **Thermostat fixes.** Temperature changes work now: setpoint writes
  are rounded to the step the thermostat itself accepts, instead of
  being rejected. Mode changes show immediately — a successful change
  is confirmed at once rather than waiting on a slow re-read. The
  status line shows the mode you set (what the wall unit shows), not
  whether the unit happens to be running right now. Status refreshes
  happen silently in the background with no "Working…" line. The
  Thermostat section now has the same collapse arrow as Cameras and
  Lighting. And Settings has a diagnostics log with Copy, so a
  thermostat problem can be pasted for debugging instead of guessed at.
- **Stricter maximized-launch monitor handling.** When the app is set
  to start maximized, it re-checks after launch that it actually
  landed on the monitor it was last on, and corrects itself if it
  didn't — still by monitor identity only, never by saved window
  position, so a disconnected display can never strand it off-screen.

## What's new in 1.6.3

- **Fixed: the thermostat tile showed 0 values (Off, 32°F) instead of
  the real state.** Two causes: the app only recognized full-length
  characteristic labels (some thermostats use short ones), and it
  trusted the first model answer for values even when that answer
  carried none. Labels are now normalized, and the app fetches the
  readings explicitly when the first answer omits them.
- **Thermostat is now its own moveable category.** It used to be
  pinned at the top of the dashboard; it now sits in the section
  order like Cameras and Lighting, with the same up/down move
  buttons in editing mode, and its position is saved. It still
  starts at the top by default, and it still shows even with no
  devices or under a search.

## What's new in 1.6.2

- **Fixed: the thermostat tile couldn't read the thermostat's state
  after pairing.** Some thermostats (including the Resideo T6 Pro)
  answer state requests in chunked pieces, which the app's reader
  didn't reassemble — so refreshes failed even though pairing had
  worked. The reader now handles chunked answers, and answers with
  no length header as a fallback. Pairing itself is unchanged from
  1.6.1.

## What's new in 1.6.1

- **Fixed: pairing with thermostats that show a fresh setup code on
  every attempt.** Some thermostats (including the Resideo T6 Pro)
  generate a new code each time pairing starts, so typing a code
  before tapping Pair could never succeed. Pairing is now two steps:
  Start pairing makes the thermostat show its fresh code, then you
  type that code and tap Finish pairing. The web edition follows the
  same two-step flow through the desktop app's bridge.
- **Small fix:** the setup-code field's hint now reads
  "e.g. 123-45-678" so it can't be mistaken for a filled-in code.

## What's new in 1.6.0

- **New: HomeKit thermostat control.** The desktop editions (Windows
  and macOS) can now discover, pair with, and control a HomeKit
  thermostat on your home network — for example a Resideo/Honeywell
  T6 Pro Smart — with a dashboard tile for indoor temperature, mode,
  setpoint, and fan. Pairing uses the code shown on the thermostat's
  screen; the pairing keys are stored in the app's config like the
  saved Tuya login, and the setup code itself is never stored.
  Control is local-network only: the app must be running on your
  home network, and your Resideo app and Alexa control keep working
  untouched.
- **Web edition: thermostat via the desktop app.** A browser page
  can't speak HomeKit directly, so the web edition talks to the
  desktop app over a loopback-only bridge on the same computer: when
  the desktop app is running, the web tile shows the same thermostat
  controls; when it isn't, the tile says so instead of showing dead
  controls.

## What's new in 1.5.0

- **Fixed: dragging the window between monitors.** On a mixed-DPI desk
  (for example a 1440p landscape monitor beside a 4K portrait one) the
  window used to grow and get stuck on the wrong monitor mid-drag.
  It now follows the drag cleanly onto the other monitor. (The
  underlying interface toolkit was also updated, which fixed a
  related bug where dashboard tiles slowly grew taller on their own.)
- **New: Maximized launches remember their monitor.** If Settings →
  Startup & background → Launch as is set to Maximized, the app
  reopens maximized on the monitor it was last on — after a reboot,
  for example — instead of wherever Windows happens to put it. If
  that display is no longer connected, it just opens maximized where
  Windows puts it. Normal and minimized launches are unchanged.

## What's new in 1.4.0

- **New: a native macOS app joins every release.** Each release now
  also ships `SmartLifeTuyaDesktop-v<version>.dmg` — a universal
  (Apple Silicon + Intel) build of this same app, assembled by CI
  from the release tag. It's the full app, not a subset: dashboard,
  cameras (with the same bundled-ffmpeg live tiles — a per-arch
  static ffmpeg rides inside the bundle), menu-bar tray with
  close-to-tray and start-at-login (a per-user LaunchAgent),
  single-instance behaviour, and the same themes and layout.
- **Unsigned, on purpose.** There's no Apple Developer certificate
  behind it, so Gatekeeper will refuse the first double-click —
  right-click → Open once (or `xattr -dr com.apple.quarantine` the
  app) and it launches normally from then on. The macOS updater
  matches: it downloads the new `.dmg` and opens it — drag into
  Applications to replace, then relaunch.
- **One honest difference:** the 🖥 **Snap to monitor** button is
  Windows-only (its move is done with Win32 calls, and the
  multi-monitor desk it was built for is a Windows desk), so it
  doesn't appear in the macOS app. The Windows-only tray balloon
  likewise has no macOS equivalent; everything else is 1:1.
- Windows and web are unchanged apart from the version — the
  Windows app just also learned to never mistake the `.dmg` for
  its own update (and vice versa).

## What's new in 1.3.2

- **Fixed: the Lighting header's colour-temperature slider
  sent 2700K to every light.** The header slider still spoke
  pre-1.3.1 units in two places: touching it collapsed its
  value to the first stop (so the readout snapped to 2700K
  mid-drag), and releasing it broadcast the raw stop *index*
  where the fan-out expects the API-scale value — which
  clamped to the minimum, 2700K, whatever stop you'd actually
  picked. It now converts the chosen stop exactly like the
  card sliders do, so a header drag sets every light to the
  stop you chose (2700 / 3000 / 4000 / 5000 / 6500K).
- **The header brightness slider was audited end-to-end** and
  already dispatched correctly (the dragged percent reaches
  every bulb, device-mapped exactly once). Both header
  sliders are now covered by tests that drive the real header
  with simulated drags — in both editions — so the wiring
  can't silently break again. (The web edition's header
  wiring was verified by the same drive test; it was not
  affected.)

## What's new in 1.3.1

- **Fixed: Snap to monitor didn't move the window.** On
  mixed-DPI setups (e.g. a 1440p main screen beside a 4K
  portrait screen) the 1.3.0 snap computed its target with the
  wrong display's scaling and the window stayed put. The move
  is now done in physical pixels with the arrival verified
  before the window maximizes — pick a display in the
  **🖥 Monitor** menu and the window really goes there.
- **Brightness sliders show 1–100% again — honestly.** The
  bulbs switch off entirely below 11%, so 11% is the true
  minimum: the slider's bottom now displays "1%" for that
  minimum instead of letting you drag a lit bulb to its
  switch-off point. A bulb sitting at its minimum reads "1%",
  full brightness reads "100%", and everything in between is
  scaled to match — in both editions, cards and group header
  alike.
- **Colour temperature snaps to five stops.** Temp sliders
  now land exactly on 2700K, 3000K, 4000K, 5000K or 6500K.
  A bulb reporting something in between (3780K, say) displays
  at the nearest stop, and group changes broadcast an exact
  stop to every light.

## What's new in 1.3.0

- **Snap to monitor (Windows app).** A new **🖥 Monitor** button
  in the header lists your displays (name, resolution,
  orientation, which one is primary, and which one the window
  is on). Pick one and the window moves there and maximizes —
  handy with multiple monitors, including portrait ones. It
  acts only when you click: nothing is saved, and how the app
  starts is unchanged. In the **web edition** (Chrome/Edge), the
  same button picks a screen for fullscreen instead — a page
  can't move its own window — and is hidden where the browser
  doesn't support that.
- **Fixed: every light showing as Off.** The service reports a
  light's on/off as text (`"true"`/`"false"`) while plugs use a
  real on/off value; the app only understood the plug format,
  so all lights read Off (and their brightness readings were
  dropped too). Lights now report correctly in both editions.
- **The colour-only strip lost its brightness slider** (e.g.
  the Desk RGB strip). Through this service it reports on/off
  and colour only — no brightness or colour temperature — so it
  no longer shows controls the service can't honour; colour and
  on/off still work, and it still joins group colour and
  on/off broadcasts. (The strip itself can dim in the official
  app; this service just doesn't expose it.)
- **Group header sliders aligned.** The colour-temperature
  slider sat a few points lower than the brightness slider in
  section headers; both tracks now share one baseline.
- **Black is the default theme** on a fresh install. If you
  already picked Dark or Light, your choice is kept.
- **Removed: window position memory (was 1.2.5).** Startup
  placement is back to the plain OS default — see the note on
  the 1.2.5 section below.

## What's new in 1.2.5

> **Removed in 1.3.0.** The placement memory below could reopen
> the window slightly off-screen (title bar out of reach) on
> some multi-monitor setups, so the feature was taken back out;
> 1.3.0 starts with the OS-default placement, and the new
> 🖥 Monitor snap (above) covers moving between displays.

- **The app remembers where its window was (Windows app).**
  Window position, size and maximized state are saved as you
  use the app, and the next launch reopens on the same monitor
  in the same place — including a second monitor in portrait.
  The saved spot is checked against the monitors you actually
  have now: if that monitor was unplugged or your layout
  changed so the window would land off-screen, it falls back
  to the default placement instead of vanishing. Starts
  minimized to the tray exactly as before — the placement
  applies underneath, so opening from the tray lands in the
  right place.

## What's new in 1.2.4

- **Fixed: "Minimized (to tray)" launches opening as a normal
  window (Windows app).** The saved Launch-as mode is now
  honoured by *every* launch, not only ones that arrive through
  the Windows-startup entry with its command-line flag: a launch
  carrying `--minimized`/`--maximized` still wins for that launch,
  but an ordinary launch (Start Menu, shortcut — including
  Windows' automatic relaunch of running apps at sign-in, which
  passes no flag at all) now falls back to the saved mode. And
  while a minimized launch hasn't been explicitly shown from the
  tray, the app re-asserts its hidden state every frame, so it
  can neither flash on screen nor stick open. Regression-tested
  for the arg-less launch case.

## What's new in 1.2.3

- **Fixed: the Lighting header's controls tangling (Windows app).**
  The Brightness and Colour temperature label/slider pairs in a
  section header no longer interleave or staircase, and the colour
  swatches stay on their own line: each control group is now one
  solid mini-panel, and whole groups wrap to the next line on
  narrow windows — never their insides. (The web header already
  laid its groups out this way.)
- **Fixed: device names still truncating to "De…" / "Kit…"
  (Windows app).** At the card widths the grid actually produces,
  the pin + toggle + hide buttons simply leave too little room
  for a full name on the same line — so on narrow cards they now
  move to their own line under the name (the hide button does the
  same on scene cards), and names like "Kitchen Light 1" render
  in full at every window size. Proven by a new render test that
  reads back the text the app actually draws, including after a
  minimized (tiny-window) start followed by a resize. The web
  edition's headers wrap the same way.
- **Fixed: tray Open never working and Quit only working while
  the window was open (Windows app).** Tray clicks were only
  being read when the app drew a frame — and a hidden window
  draws none, so the clicks sat unread forever. A dedicated tray
  thread now receives them: Open restores the window directly
  (even from the tray, even minimized), and Quit runs the real
  exit — drop the icon, stop camera streams, save, close. A
  second launch while hidden also brings the window back
  reliably now.
- **Fixed: RGB strip cards had no brightness slider (both
  editions).** A colour-only strip can dim — it just does it
  through its colour command — so it (and the Lighting header)
  now gets a brightness slider that rides the colour's
  brightness. Colour temperature stays hidden for strips: they
  genuinely can't do it.
- **Brightness now goes down to 1% (both editions).** The slider
  floor was 11%; cards and group controls now reach 1%.

## What's new in 1.2.2

- **Fixed: system tray (Windows app).** Launching the app while it was
  already running hidden in the tray no longer starts a second copy —
  the app is single-instance now: a repeat launch just brings the
  running window back (visible, un-minimized, focused) and exits.
  That also ends the multiplying tray icons, and the tray's Open /
  Quit and left-click restore work reliably (tray events are pumped
  on a short heartbeat while the window is hidden, and Quit removes
  the icon before exiting).
- **Fixed: camera tiles stuck on "Feed unavailable".** A tile whose
  camera address changed (e.g. DHCP gave it a new IP) restarts its
  stream from the current settings immediately; retries back off
  2s → 4s → 8s at most (was up to 15s) and reset the moment the
  window is focused again, you click the tile or Watch, or the big
  player connects. "Feed unavailable" is now a **Retry** button, and
  after repeated failures the tile shows why in small print (e.g.
  "Connection refused", "401 Unauthorized"). Opening the big player
  also pauses that camera's tile stream — Tapo cameras only allow
  about two concurrent streams — and the tile resumes when it closes.
- **Fixed: brightness slider vanishing from light cards (both
  editions).** A refresh payload that reports placeholder values
  (brightness missing, colour temperature 0) no longer wipes the
  controls: sliders follow what a light *can* do, values keep their
  last-known readings through thin refreshes, lights no longer all
  snap to 2700K, and the Lighting header keeps both sliders too.
- **Fixed: names truncating on wide cards (Windows app).** Device,
  camera and scene names now lay out against the card's real width —
  the space reserved for the pin/toggle/hide buttons was over-counted
  — so wide cards show full names again.

## What's new in 1.2.1

- **Fixed: camera Edit/Delete buttons that didn't respond in Edit mode**
  (Windows app). A press on a card immediately started a drag, which
  hid the card mid-click — so the release never landed on its buttons.
  Drags now start only after ~8px of pointer travel, and clicks always
  land. Camera ids are also unique-generated now (they were bare
  timestamps) with automatic repair of any duplicates from older
  versions, and edit/delete report honestly instead of failing
  silently.
- **Resizable camera cards** — Normal / Large / Wide per camera (Edit
  mode), in both editions; the Windows tile stream resolution follows
  the size.
- **Sections can be reordered** — ↑/↓ on every section header in Edit
  mode, persisted; and the default order is now **Cameras first**:
  Cameras → Pinned → Lighting → groups → Ungrouped → Scenes.
- **Startup & tray (Windows app)** — Start-with-Windows with a
  Normal / Minimized / Maximized launch choice, and an optional
  keep-running-in-the-tray mode with a tray icon (Open / Quit).
- **Painted play/pause icon** on camera tiles (the ⏸ glyph rendered
  as a blob through the fallback font) — now two drawn bars / a
  triangle in a tidy chip.
- **Web edition note** — Settings (and Help) now say plainly which
  features are Windows-app-only, with a "Get the Windows app" link.

## Camera video

Camera tiles play **live video in place** — no external player needed:

- **Windows and Mac apps:** a bundled copy of **FFmpeg** decodes each
  camera's RTSP stream, paced by the camera's own frame timestamps
  (as smooth as VLC; an even-interval pacer is the automatic
  fallback). Tiles use the low-bandwidth stream (Tapo Stream 2) at a
  small size and the card's chosen quality when larger; clicking a
  tile (or ▶ Watch) opens the big in-app player at the quality
  picked on the card, with a quality switch. Record saves the
  card's stream to a timestamped MP4 in Downloads. If a feed
  drops, the tile quietly retries on its own. The app looks for ffmpeg
  beside its own exe first (that's where the installer puts it), then
  at the optional path in Settings → Stream gateway & cameras, then on
  `PATH`; if none is found, previews turn off and Watch falls back to
  an external player (VLC by default) or a configured stream gateway.
- **Web edition:** browsers can't decode RTSP, so when a stream gateway
  (go2rtc / MediaMTX) is configured in Settings, tiles embed the
  gateway's feed (go2rtc MJPEG / MediaMTX HLS) and Watch plays in-page;
  without a gateway, Watch hands the stream to a player app as before.

**FFmpeg attribution.** The Windows installer bundles `ffmpeg.exe`
from the [gyan.dev](https://www.gyan.dev/ffmpeg/builds/) **FFmpeg
7.1.1 essentials** static build
([source](https://github.com/GyanD/codexffmpeg/releases/tag/7.1.1)).
FFmpeg is licensed under the **GNU GPL v3** — its full license text
ships in the install folder (`licenses\FFmpeg-LICENSE.txt`, and in
this repo under `licenses/`) — which is compatible with this project's
own GPL-3.0. Bundling it is why the installer is ~47 MB.

## Which region / platform?

Pick the **region where your Smart Life account was registered** (US / EU /
CN) and the app you use (**Smart Life** or **Tuya Smart**). The wrong region
is the most common cause of "login failed". US and EU accounts connect
directly; China-region traffic is routed through a community CORS proxy in
the web edition's "Auto" mode (configurable in Settings → Connection).

## Build from source

On Windows (install Rust via [rustup](https://rustup.rs) first):

```powershell
cargo build --release
```

Cross-compile from Linux (what the releases are built with):

```bash
# mingw-w64 provides the linker and windres
sudo apt install mingw-w64 nsis
rustup target add x86_64-pc-windows-gnu
cargo build --release --target x86_64-pc-windows-gnu
# installer:
cp target/x86_64-pc-windows-gnu/release/Homestead.exe installer/
cd installer && makensis installer.nsi
```

The build script generates a small `.rc` (exe icon +
`assets/Homestead.manifest`), compiles it with windres and links
the result directly, embedding the icon and the asInvoker manifest. Settings are stored at
`%APPDATA%\Homestead\config.json`.

## The editions stay in step

All editions share one design system — same layout, colours, cards and
behaviour rules — documented in [DESIGN.md](DESIGN.md). The web edition is
at `web/Homestead.html`; it talks to the same Tuya API with the
same value scales and control payloads as the desktop apps. Where a
feature is desktop-only (Car tile, camera recording, screenshot), the
web edition says so plainly instead of showing dead controls.

## Project layout

```
Homestead/
├── src/main.rs            # the desktop app (egui; Windows + macOS)
├── src/hap.rs             # native HomeKit (HAP) thermostat client
├── src/bridge.rs          # loopback bridge for the web thermostat tile
├── src/drone.rs           # DroneMobile car tile client
├── src/resideo.rs         # Resideo Connect cloud thermostat client
├── src/weather.rs         # weather tile (IP location + Open-Meteo)
├── build.rs               # embeds icon + admin-free manifest via windres
├── assets/
│   ├── Homestead.ico      # exe icon
│   ├── Homestead.manifest # asInvoker manifest
│   ├── icon.png                      # runtime / README icon
│   ├── ffmpeg.exe                    # bundled FFmpeg 7.1.1 (GPL v3) for live camera video
│   └── fonts/                        # embedded glyph fallbacks (egui)
├── licenses/
│   └── FFmpeg-LICENSE.txt            # FFmpeg's GPL v3 license text
├── web/
│   └── Homestead.html   # the web edition (single file)
├── installer/
│   └── installer.nsi                 # per-user NSIS installer
├── DESIGN.md              # shared design tokens for both editions
└── Cargo.toml
```

## Donations

Homestead is free and open source, and it will stay that way.
If it helped you and you'd like to say thanks, donations are
completely optional — any amount is good, and no amount is expected.

- **Venmo:** [@Shawn-Rodis](https://venmo.com/u/Shawn-Rodis)
- **Cash App:** [$ShawnRodis](https://cash.app/$ShawnRodis)

## License

GPL-3.0 — see [LICENSE](LICENSE). Copyright (c) 2026 Shawn Rodis.
