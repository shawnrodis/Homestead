<p align="center">
  <img src="assets/icon.png" alt="Homestead icon" width="120">
</p>

# Homestead

A dashboard for Smart Life / Tuya lights, plugs, switches, and scenes, with live RTSP cameras, a thermostat tile, a DroneMobile car tile, and weather.

I built Homestead for my own home, because I wanted those pieces in one place on the monitor where I actually sit.

There are three editions, and they share one version number:

- **Windows:** a native Rust + egui app with a per-user installer. No admin rights needed.
- **macOS:** the same app as a universal (Apple Silicon + Intel) `.dmg`. It is unsigned, so first launch needs the Gatekeeper step under [Download](#download).
- **Web:** one self-contained file, `web/Homestead.html`. Open it from disk or any static host. It is also live at [shawnrodis.github.io/Homestead](https://shawnrodis.github.io/Homestead).

On Android there is no full port — Smart Life, Tuya, and Tapo already cover phones well. **Homestead Companion** (`android/`) is a small widgets app for the gaps: thermostat, DroneMobile car, and Wake-on-LAN home-screen widgets. It versions on its own; grab the `.apk` from the `companion-v…` releases.

All editions sign in with the Smart Life or Tuya Smart account you already use, and control devices through Tuya's cloud API.

## Screenshots

<p align="center">
  <img src="docs/battlestation.jpg" alt="Homestead running on a second monitor at a real desk setup" width="880">
  <br><em>On a second monitor at my desk. Camera feed and a few details are blurred.</em>
</p>

<p align="center">
  <img src="docs/screenshot-dashboard.jpg" alt="The Homestead dashboard: Thermostat, Weather, Car, Cameras, Lighting with group controls, and device cards" width="640">
  <br><em>Thermostat with the compact Weather tile beside it, Car, Cameras, Lighting, and device cards.</em>
</p>

<p align="center">
  <img src="docs/screenshot-settings.jpg" alt="Homestead Settings: appearance, updates, startup, connection, cameras, thermostat, car, weather, and help" width="640">
  <br><em>Settings. Account and network details are redacted.</em>
</p>

## Download

Get the latest build from [Releases](https://github.com/shawnrodis/Homestead/releases).

**Windows:** run `Homestead-Setup-v<version>.exe`. It installs per user to `%LOCALAPPDATA%\Homestead`, adds Start Menu shortcuts and an uninstaller, and does not ask for administrator rights.

**macOS:** open `Homestead-v<version>.dmg` and drag the app into Applications. There is no Apple Developer certificate behind it, so macOS will refuse the first launch and offer to move it to Trash. Do not. Open **System Settings → Privacy & Security**, scroll to Security, click **Open Anyway**, authenticate, and confirm **Open**. After that it opens normally. The terminal alternative, before first launch, is `xattr -dr com.apple.quarantine /Applications/Homestead.app`. On older macOS, right-click → Open does the same job.

**Web:** use the hosted copy above, or the `Homestead-vX.Y.Z.html` asset on the release.

The desktop installers are around 47 MB because they bundle FFmpeg for live camera video. See [Cameras](#cameras).

## What it does

- **Devices and scenes.** Every device and scene from your account, with switches, brightness and colour-temperature sliders (2700K to 6500K), colour swatches and a colour picker, and one-tap scenes. Commands apply right away and roll back with an error message if Tuya rejects them.
- **Layout you control.** Pin devices, make groups, rename devices with an alias, hide ones you never use, and reorder cards and sections in Edit mode. Unassigned lights collect in a Lighting section; RTSP cameras collect in Cameras. The Lighting header and any group with a light get master controls that broadcast to every member.
- **Resizable tiles.** In Edit mode, drag a corner to resize both axes, or an edge to resize one axis. Sizes snap to steps rather than landing anywhere. Double-click a handle to reset a tile.
- **Quiet refresh.** The dashboard refreshes on its own, starting at 30 seconds and stretching to five minutes while Tuya rate-limits, then easing back down. Rate limiting does not pop up warnings. Real errors, like a device that is offline, still show.
- **Themes and density.** Dark, Light, and true-black themes, 7 accent colours, comfortable or compact cards, and search. Settings are remembered locally.
- **Desktop extras.** Start with the OS, keep running in the tray or menu bar, and (Windows only) snap the window to a chosen monitor from the header. Settings → Diagnostics log can save the full dashboard and Settings as tall PNGs in Downloads, for documentation. Those files stay on your machine.

## Thermostat, car, and weather

**Thermostat.** Mode (Off/Heat/Cool/Auto), indoor temperature, setpoint, and fan from one tile. Two ways to connect:

- **HomeKit, local.** Pair a HomeKit thermostat such as a Resideo T6 Pro and control it over your home network, with no cloud involved. Run HomeKit Reset on the unit first (Menu → Reset → HomeKit Reset → Yes), because it only advertises for pairing after a reset. HomeKit pairing is single-controller: only one computer can hold it.
- **Resideo Connect, cloud (Windows and Mac).** Sign in under Settings → Thermostat on Resideo's own page in your browser (the same account as the Resideo Connect phone app), then paste the redirect address back into Homestead. Your password never enters the app. This is the path for a second computer that cannot pair over HomeKit. Sign in separately on each computer; do not copy the app config between machines.

The tile prefers HomeKit when this computer is paired, uses the cloud otherwise, and says which. Your Resideo app and Alexa control keep working either way.

**Car (DroneMobile, Windows and Mac).** Battery voltage with a low-battery warning, lock and alarm state, a diagram showing any open door, hood, or trunk, cabin temperature, and how fresh the reading is. Lock, Unlock, Remote start, Stop engine, and Open trunk sit behind a collapsed Controls section, and each command asks you to solve a small arithmetic puzzle in a confirmation naming the action and vehicle. There are no panic, aux, or location commands, and the hood is sensor-only.

Refreshing wakes the car for a fresh report, as does opening Homestead, and it auto-wakes every 2 hours while running when the reading is stale. Each wake counts against DroneMobile's monthly command allowance (community-reported around 500 per month, account-wide). Cached status reads are free.

**Weather.** A compact tile beside the Thermostat by default: current temperature and condition, today's high and low, and feels-like. Make it bigger for humidity, wind, an hourly strip, and a daily outlook. Location comes from your IP address (ipwho.is, falling back to ipapi.co) and conditions from Open-Meteo. Both are free, with no account or API key. Settings → Weather can turn the tile off or pin a city, ZIP code, or coordinates instead, which skips the IP lookup. It refreshes about every 30 minutes and keeps the last reading when offline.

## Cameras

Add Tapo or other RTSP cameras in Edit mode. Video plays inside the tile, always contain-fit so the whole feed stays visible and nothing is cropped. Watch opens a larger player. Each tile has a 12 fps / Native frame-rate switch, and desktop tiles can record to MP4 in your Downloads folder.

On Windows and Mac, a bundled FFmpeg decodes the stream, paced by the camera's own frame timestamps. If no FFmpeg is found beside the app, at the optional path in Settings, or on `PATH`, previews turn off and Watch falls back to an external player (VLC by default) or a configured stream gateway.

Browsers cannot decode RTSP, so the web edition needs a stream gateway (go2rtc or MediaMTX) for in-page video. Without one, Watch hands the stream to a player app.

FFmpeg attribution: the Windows installer bundles `ffmpeg.exe` from the [gyan.dev](https://www.gyan.dev/ffmpeg/builds/) FFmpeg 7.1.1 essentials build ([source](https://github.com/GyanD/codexffmpeg/releases/tag/7.1.1)), licensed under GPL v3. Its license text is in [`licenses/`](licenses/FFmpeg-LICENSE.txt).

## Edition differences

Desktop-only features say so in the web edition instead of showing dead controls. In particular:

- The web edition has **no Car tile**. A browser page cannot hold the DroneMobile sign-in and session, and a bridge through the desktop app is not currently planned.
- The web edition has **no Resideo Connect cloud thermostat**. Resideo's sign-in and API do not accept calls from a browser page. The web thermostat tile works through the desktop app's HomeKit bridge on the same computer instead.
- Camera recording and the full screenshot are desktop-only.

## Privacy and security notes

- Tuya credentials go only to Tuya's servers over HTTPS. If you choose "Keep me logged in", they are stored only on your device (browser local storage on web, a JSON config in your user profile on desktop) so the app can sign back in when the session expires.
- DroneMobile and Resideo passwords are never stored; Resideo sign-in happens only on Resideo's own web page, so that password never enters Homestead or Companion at all. Only a sign-in token is kept. The HomeKit setup code is not stored either.
- The DroneMobile and Resideo Connect integrations use each service's unofficial app API. Either can break when the service changes. That is the trade-off for having those tiles at all.
- Homestead checks GitHub for a newer release each time it opens. Settings → App updates can check manually, and **Reinstall latest** fetches the newest published build even when the version number is unchanged, which is how same-version patches arrive. On Windows and Mac the download is verified by name, size, and SHA-256 before install, with rollback to the previous build if the swap fails. The web edition offers the new file, and the hosted copy is always current.

Pick the region where your Smart Life account was registered (US, EU, or CN) and the app you use (Smart Life or Tuya Smart). The wrong region is the most common cause of "login failed". China-region traffic in the web edition's Auto mode goes through a community CORS proxy, configurable in Settings → Connection.

## What's new in 2.1.0

- **Patched 2026-12-19:** Server mode keeps a tray icon now.
  It starts hidden in the tray at sign-in, closing the window
  hides back to the tray, and the tray menu can open
  Homestead, toggle Server mode, or quit the tray shell.
  While hidden, background polling pauses, the dashboard is
  not rendered, and camera/stats stay on demand; the
  Companion service still runs separately from boot. My
  Startup & background choices are kept underneath and come
  back when Server mode turns off.

- **Patched 2026-12-19:** Companion Find My Phone listener is
  persistent now — on by default once paired (explicit off
  stays off), foreground service survives Companion being
  closed or swiped away, watchdog restarts it after an OS
  kill, Wi-Fi lock keeps it reachable with the screen off,
  and Accounts → Find My Phone shows battery status with a
  one-tap unrestricted-battery request (Samsung: Settings →
  Apps → Homestead Companion → Battery → Unrestricted).
  Force stop is the one exception: Android will not restart
  any app after that until it is opened again.

- **Patched 2026-12-19:** Companion's **Test both routes**
  now answers where you tapped it — the button switches to
  "Testing…" with a spinner and "Testing LAN route, then
  fallback route…" underneath, then the verdict (same PC,
  different PCs, or which route didn't answer) stays inline
  in the fallback editor. Before, the result was wiped by
  the completion refresh before it could be read. Testing
  with unsaved fallback edits says to save first instead of
  silently testing the old address.

- **Patched 2026-12-19:** the **Companion service** is now
  separate from **Server mode** and on by default (Windows,
  including existing installs). The same Homestead.exe runs
  as a SYSTEM service from boot, so Companion status, PC
  stats, and sleep/hibernate/reboot work before sign-in and
  after logout whether Server mode is on or not. First launch
  asks once for admin to install it; declining does not nag,
  and Settings → Accounts has the service toggle plus
  Install/repair and Check buttons. Turning the service off
  uninstalls it. Server mode is now only low-power/no-GUI
  behaviour (GUI autostart off, closing quits, hidden polling
  pauses) and never installs or removes the service. The
  service samples nothing while idle. Companion's Reboot
  prompt says the same. Field gate: update desktop, approve
  the one-time admin prompt, reboot and do **not** sign in;
  from Companion check stats and puzzle-gated Reboot with
  Server mode off. Not field-verified yet.

- **Patched 2026-12-19:** removing a paired PC in Companion is
  puzzle-gated now, same as Hibernate/Reboot — the ✕ on the
  PCs tab and in Accounts → Paired PCs asks the math puzzle
  first, since removal drops the pairing and getting the PC
  back means pairing again from the desktop.
- **Patched 2026-12-19:** Companion PC stats meters line up —
  the disk row's value column was wider than the others, which
  squeezed its gauge segments smaller; every row now shares one
  value-column width, so all 14-segment gauges match. PC control
  chips also wrap as whole chips instead of squeezing the last
  one until its label breaks mid-word ("Addr/ess" next to Wake).
- **Patched 2026-12-19:** Companion update prompt is hard to
  miss now — a popup on the Home tab when an update or patched
  build is ready (once per build per session; Later leaves the
  banner up), a bigger accent-bordered banner, and a re-check
  whenever Home is opened so updates landing while the app
  sits open still surface.
- **Patched 2026-12-19:** car name trimmed on desktop and
  Companion — a vehicle named "Honda Accord" now reads just
  "2022 Honda Accord" instead of repeating itself in
  parentheses. A distinct custom name still shows both.
- **Patched 2026-12-19:** Companion declutter — no Wake chip on
  a PC that's already awake, the Wake-on-LAN list under PCs only
  shows machines that aren't paired PCs (no more duplicates of
  the cards above), GPU model name is off the Home card too
  (meters stay), and the car card drops the module-reading
  footnote/asterisk and the location-source parenthetical.
- **Patched 2026-12-19:** **Find My Phone widget** on the desktop
  dashboard — Ring / Stop / Show location with registration
  status and age, resizable like the other wide tiles,
  removable in Edit mode and re-added from the edit bar
  ("+ Add Find My Phone"). Settings → Accounts keeps the same
  controls.
- **Patched 2026-12-19:** **Server mode** service (Windows,
  off by default everywhere including existing installs).
  Settings \u2192 Accounts toggle: the same Homestead.exe runs as
  a SYSTEM service (`--service`, auto-start, restart on
  failure) owning Companion's token endpoint on port 18781, so
  status, identity, on-demand PC stats/processes, and
  sleep/hibernate/reboot work before sign-in and after logout.
  GUI autostart turns off, closing the window quits, hidden
  background polling pauses; desktop yields the port to the
  service and token/stats changes sync to it. Install/uninstall
  ask once for admin; config/log in
  `%ProgramData%\Homestead` (config ACL: SYSTEM +
  Administrators), firewall program rule added. One app, one
  installer, one update path: the update helper stops/restarts
  the service around the swap (one admin prompt). Off removes
  the service and restores current behaviour exactly.
  Field gate: enable on the server, reboot, do **not** sign in;
  from Companion check stats, then puzzle-gated Reboot; confirm
  it answers again pre-login, then sign in and confirm desktop
  yields the port. Not field-verified yet.
- **Patched 2026-12-19:** idle-CPU audit behind **Server mode**
  (off by default everywhere; off is exactly the old
  behavior). On: camera decode
  runs only for an on-screen window, the player, or a polling
  Picket widget; PC stats sample only while Companion polls;
  off-screen UI wakes slow from 500 ms to 5 s with refresh
  rates unchanged. Tray event threads now block instead of
  waking 25×/s. For a 24/7 server sitting in the tray.
- **Patched 2026-12-19:** Companion Widgets cleanup — the tab is
  just a compact widget catalog now. Wake-on-LAN moved to PCs,
  Find My Phone to Accounts, and Updates/Screenshots/Diagnostics
  to a new Settings tab. MAC/IP/port hide behind Edit/Address,
  chips are smaller, explanatory text is trimmed, the duplicate
  PC-stats card is gone from Widgets, and GPU model names no
  longer show on the PCs tab (meters stay).

- **Patched 2026-12-19:** per-PC **Reboot** in Companion's PCs tab,
  beside Wake/Hibernate and puzzle-gated like them, through the
  desktop's token-authorized `POST /power/reboot`. Unsaved work is
  lost. It works at the Windows lock screen while Homestead runs
  in the logged-in session. Logged out or before sign-in it only
  works with Server mode enabled on that PC; otherwise Homestead
  is not running then.

- **Patched 2026-12-19:** Companion thermostat edits now stage
  first — the temperature slider, Heat/Cool/Auto/Off pills,
  the −/+ setpoint buttons, and the fan toggle change only a
  draft shown on the card ("Unsaved: …"). Nothing is sent to
  the thermostat until **Confirm changes**; **Cancel** drops
  the draft and the card reverts to the actual state.

- **Patched 2026-12-19:** Find My Phone reliability — Companion
  restarts its listener on app open, boot, and app update (updates
  and reboots killed it while the toggle still said Listening),
  re-registers on network changes, and registers its Wi-Fi address
  instead of a VPN/cellular one. Desktop Ring/Stop now show the
  phone's actual answer or the exact failure (the result was
  discarded, leaving "Ringing…" up), connect with a timeout, and
  show the registered address and its age. Both ends log each step.

- **Patched 2026-12-19:** camera panel cleanup — compact header, quality and frame-rate are aligned segmented controls (fixed label column, equal segments, one height) instead of mismatched bulky pills, uniform action buttons, tighter spacing; web edition matches. Feed stays contain-fit, never cropped.

- **Patched 2026-12-19:** closing the desktop window minimizes
  to the tray/menu bar by default on fresh installs (and configs
  predating the setting); a saved explicit off stays off. Quit
  remains on the tray icon menu.

- **Patched 2026-12-19:** automatic daily layout backups on
  desktop, like Picket: one `layout-YYYY-MM-DD.json` a day in a
  `Backups` folder beside the config, newest 7 kept, written on
  open (and at midnight while running). Settings → Backup &
  restore lists them with a Restore button each and a toggle
  (on by default). Same contents as a manual export — never
  passwords or tokens, and restoring never signs anyone out.

- **Patched 2026-12-19:** "Share PC stats" is on by default on
  fresh desktop installs (and configs predating the setting);
  a saved explicit off stays off. While off, nothing is sampled.

- **Patched 2026-12-19:** Companion can now confirm a PC's LAN
  address and its public fallback address reach the same
  computer. Desktop Homestead serves a stable machine id at
  `GET /power/identity` (token-authorized, persisted across
  restarts); the fallback-address editor in Companion's PCs tab
  gains **Test both routes**, which asks both addresses for
  that id and warns in red if they name different PCs, or
  explains which route didn't answer.

- **Patched 2026-12-19:** no login gate — desktop and web open
  straight to the dashboard; the Smart Life / Tuya sign-in form
  lives in Settings → Accounts. Existing sessions are untouched.

- **Patched 2026-12-19:** desktop Settings cleanup — search stays
  pinned above the scroll area, Accounts is one status line per
  account, Backup & restore and Stream gateway & cameras start
  folded shut (as does the diagnostics log), and the long
  explanations are trimmed to one line each. Weather/Car refresh
  intervals already live on their tiles.

- **Patched 2026-12-19:** Resideo sign-in is browser-only now, on
  desktop and in Companion. The email/password fields (and the
  headless sign-in behind them) are gone — they no longer worked
  against Resideo's sign-in page. "Sign in with browser" opens
  Resideo's own page; paste the redirect address back to finish.
  Existing sign-ins keep working, and the account email shown
  comes from the sign-in token.

- **Patched 2026-12-19:** Companion pull-to-refresh now refreshes
  everything on the tab you're on. Home: thermostat, car (cached
  status, never wakes it) with outside temperature, and the
  selected PC's stats. PCs: every paired PC's stats and awake
  state, plus online checks for unpaired Wake-on-LAN machines.
  Accounts: both account sessions, each paired PC's reachability
  and stats on/off, and Find My Phone registration. Widgets:
  the data behind every widget, Find My Phone registration, and
  the update check. Everything is attempted even if one item
  fails, and failures are shown together; a PC that doesn't
  answer counts as asleep, not an error.
- **Patched 2026-12-19:** Companion gets the desktop jump-start
  warning: at or below 11.0 V the car card (and voltage/car
  widgets) says it likely needs a jump start, cross-referenced
  with the outside temperature where the car is. Weather follows
  the phone's own location by default, assuming the car is with
  you; "Car location" on the car card sets a manual city/ZIP
  override for when it isn't (clear it to go back to phone
  location). Fallbacks when there's no GPS fix: the weather
  location paired from the desktop, then network location — the
  card always labels which source the temperature came from.
  Conditions from Open-Meteo, same as desktop.
- **Patched 2026-12-19:** Companion's Disk row is now a meter
  like Task Manager's: active-time % for the most active drive
  (100 − % Idle Time on Windows, I/O-time share on Linux),
  with read/write MB/s beside it. Long-press shows overall and
  per-drive active % too, and the shown drive follows the
  highest active % (same anti-flap hysteresis).
- **Companion v0.3.4 (2026-12-19):** long-press any PC stat
  (CPU, GPU core, VRAM, RAM, Disk) in Companion for the top apps
  using it on that PC, grouped by executable and refreshed every
  2 seconds while the sheet is open. New Disk stat: overall
  read/write MB/s sampled on the desktop (Windows PhysicalDisk
  counters, per-drive), the card shows the most active drive and
  only switches when another drive beats it by 25% + 1 MB/s for
  three polls straight (no flapping), and long-pressing Disk
  shows overall + per-drive breakdown plus top apps by disk use.
  Per-process GPU/VRAM/disk come from the Windows GPU Engine, GPU
  Process Memory and process IO counters; CPU/RAM work on
  Windows, macOS and Linux desktops. Desktop endpoint is
  token-authorized and gated on the same "Share PC stats" toggle (on by default).
  The PCs tab is cleaned up to match: one card per PC with the
  selected PC marked by an accent border and dot (no "selected"
  text), address muted under the hostname, compact chip actions
  (Select/Wake/Hibernate/Address/remove), the fallback-address
  editor collapsed behind its chip, tighter aligned meters, and
  the explanatory paragraphs removed.
- **Patched 2026-12-19:** the PCs-tab cleanup extends across
  Companion: Home (pill mode/fan selectors, chip refresh and car
  controls, tighter cabin/voltage rows, footnote trimmed),
  Accounts (signed-in dot + muted email, chip sign-in/out/pair/
  diagnostics actions, counts in card headers), Widgets (compact
  catalog rows with size labels, chip actions, one-line status for
  Find My Phone DND/location), and the home-screen widgets
  (16dp corners, pill buttons, consistent padding/title size).
  Explanatory paragraphs are gone or one line throughout.
- **Patched 2026-12-19:** Companion error banners stay on their
  own tab. DroneMobile/Resideo errors show on Home and Accounts
  only (not PCs or Widgets), PC power errors on PCs, capture
  results on Widgets; the persistent car/thermostat errors also
  appear inside their Accounts sign-in cards.
- **Patched 2026-12-19:** Companion update-system audit. The
  version now comes from the build config (no duplicate constant
  to go stale); the whole release list is scanned and the
  highest Companion version wins instead of trusting list order;
  automatic checks throttle to every 6 hours with the last result
  cached (manual Check for updates always runs); downloaded APKs
  are verified against GitHub's SHA-256 digest, not just size;
  install permission is asked before downloading; and a cancelled
  installer no longer marks a patch as installed — it is offered
  again until the install actually lands.
- **Patched 2026-12-19:** PC stats read integrated graphics on
  Windows PCs without NVIDIA (e.g. the server): GPU core from the
  Windows GPU Engine performance counters (Task Manager's metric),
  GPU memory used from GPU Adapter Memory counters, and the real
  adapter name + memory size from DXGI instead of `--%` and a
  literal "null" name in Companion. NVIDIA PCs still use
  nvidia-smi `utilization.gpu`; Companion's stats note now says
  which source a PC is using. Companion also gains a per-PC
  manual public IP/hostname fallback (PCs tab, optional `:port`):
  when a PC's LAN address is unreachable, stats/power/Find My
  Phone registration retry at the fallback address, and whichever
  route answered last is tried first. The editor warns that the
  endpoint is plain HTTP, so a forwarded port is exposed and
  unencrypted — VPN remains the safer path.
- **Patched 2026-12-19:** Companion DroneMobile sign-in no longer
  reads "expired" right after a manual sign-in. Companion now
  confirms the Cognito remembered device and sends its device key
  on token refresh (like desktop); network/rate-limit refresh
  failures retry once and report as themselves instead of a false
  expiry, and the stale banner clears on sign-in/sign-out.
- **Patched 2026-12-19:** Companion VRAM gets its own meter row
  (percent + used/total GB) in Home, the PCs tab, and the PC stats
  widget, separate from GPU core.
- **Companion v0.3.3 (2026-12-19):** multi-PC pairing — pair as
  many desktops as you like (main rig, server, …), no cap. The
  **PCs** tab lists every paired PC with live CPU/GPU/RAM; the
  selected one drives the Home card and widget and polls every
  second, the rest every 5 seconds. Each PC keeps its own power
  token, stats on/off state and cached stats; Wake-on-LAN sleep/hibernate
  goes to that target's own PC, and Find My Phone registers with
  (and can be rung by) every paired PC. Pairing an additional PC
  keeps the account emails/settings already on the phone. Existing
  single pairing migrates automatically. All widget functionality
  is in the app too, organized by tab: Home has thermostat and car
  controls, the PCs tab has per-PC Wake and puzzle-gated
  Hibernate/Sleep (plus wake buttons for unpaired Wake-on-LAN
  machines), Accounts has pairing/sign-ins, Widgets has widget
  setup and Find My Phone.

- **Patched 2026-12-19:** PC-stats GPU is labelled **GPU core**
  in Companion (app, PC tab and widget). It was already
  nvidia-smi `utilization.gpu` — the core-utilization metric
  NVIDIA overlay reports — but sampled every 6 seconds, so it
  lagged the overlay; desktop now samples it every second.

- **Patched 2026-12-19:** pairing no longer dies silently at
  Windows Firewall. The pairing and phone-power listeners bind
  0.0.0.0, but inbound needs a firewall program rule the
  per-user installer can't add — so the phone timed out on Wi-Fi
  and VPN alike while other LAN services worked. Starting
  pairing now checks for the "Homestead Companion" rule and
  asks once via the admin prompt to add it (all profiles, so
  VPN-routed traffic counts); Settings → Accounts also has an
  **Allow through Windows Firewall** button. Listener bind and
  incoming peer are in the diagnostics log.

- **Companion v0.3.2 (2026-12-19):** PC stats get their own **PC**
  tab in the app — live CPU/GPU/RAM gauges from the paired desktop,
  polling every second while open, instead of only the home-screen
  widget (and a card buried at the bottom of Home). The screen
  reads the desktop's own "Share PC stats" state live, so turning
  it on after pairing no longer needs a re-pair; not-paired,
  stats-off and desktop-unreachable states say so plainly.

- **Patched 2026-12-19:** desktop pairing now shows the actual
  pairing code under the QR with a **Copy pairing code** button
  (previously only host:port was shown, so Companion's paste field
  had nothing to paste), and Companion's screenshot upload reads
  the picked image once into memory via the document picker —
  some providers refuse a second open of the same file, which
  failed with "the file could not be opened".

- **Companion v0.3.1 (2026-12-19):** pairing can upload a
  screenshot/image of the desktop QR code instead of scanning it
  live; the image is decoded on the phone and follows the same
  pairing flow, with a clear error if no Homestead QR is found.

- **Patched 2026-12-19:** minimizing Homestead no longer drops
  the Picket widget camera frame rate (the widget snapshot and
  camera frames are served off the UI thread, whose repaints
  throttle while minimized), and Stream 1 HD is honoured by the
  tile/widget pump at 960x540 instead of a downscaled SD mini
  frame (Windows feed; Mac and web unchanged).

- **Patched 2026-12-19:** Companion QR pairing / Find My Phone
  fixed — Android was blocking the plain-HTTP LAN calls
  (cleartext), so pairing never reached the desktop. Companion
  now allows LAN cleartext (cloud stays HTTPS), re-registers
  Find My Phone on every open, and logs each pairing/registration
  step; desktop persists the registered phone across restarts.

- **Patched 2026-12-19:** minimizing Homestead no longer drops
  the Picket widget camera frame rate (the widget snapshot and
  camera frames are served off the UI thread, whose repaints
  throttle while minimized), and Stream 1 HD is honoured by the
  tile/widget pump at 960x540 instead of a downscaled SD mini
  frame (Windows feed; Mac and web unchanged).

- **Patched 2026-12-19:** the widget snapshot's weather now
  carries the condition code/label and the hourly forecast, so
  Picket's Homestead picket can draw the same weather icons and
  hourly strip as this app's Weather tile (Windows feed; Mac and
  web unchanged).

- More brands in Settings → Accounts: Philips Hue, TP-Link Kasa,
  Belkin Wemo, and ecobee. * Untested — I don't own this hardware,
  so I can't officially support it; built from each brand's
  documented/local protocol. Nest/Ring need developer credentials
  a shipped app can't bundle, so they're not included. Accounts is
  grouped now: Connected accounts, Phone & desktop, More brands.

## What's new in 2.0.14

- **Patched 2026-12-19:** QR pairing now confirms itself on both
  ends — the phone vibrates (two short pulses for success, three
  longer buzzes for failure) and pops up a checklist of everything
  connected with actual values (accounts, thermostat, weather,
  intervals, theme, Wake-on-LAN machine, PC power, Find My Phone,
  PC stats opt-in state), and the desktop pops up the same list
  plus whether the phone registered for Find My Phone. Companion
  also follows the Android system light/dark theme (dark is OLED
  true black), and the PC stats card now lives in the Widgets tab
  too, saying plainly when stats are off.

- **Patched 2026-12-19:** camera frame rate and quality are linked
  with Picket both ways — the widget snapshot carries each camera's
  fps/quality and Picket writes changes back to the camera record,
  so changing either app updates the other immediately.

- **Companion v0.2.0 + desktop power endpoint:** Wake-on-LAN 1×1
  widget (per-widget machine picker), awake/asleep state confirmed
  by desktop Homestead over the LAN (green = awake), puzzle-gated
  hibernate (primary) / sleep from the widget, PC CPU/GPU/RAM stats
  (live ~1s in the app, slower widget), and Find My Phone — ring
  loudly/vibrate/flash through silent (DND bypass with granted
  access), stop controls, and GPS location on desktop. Pair the
  phone again (Settings → Accounts) to hand it the power token.
  Web edition: version bump only (no LAN endpoint from a browser).

## What's new in 2.0.13

- **Accounts section** (Settings, desktop + web): every sign-in in
  one place — Smart Life/Tuya, Resideo Connect, DroneMobile,
  HomeKit — with status and disconnect. Existing sessions are
  preserved; nothing signs you out.
- **Backup & restore** (Settings, desktop + web): export your
  layout (widgets, positions, sizes), settings, cameras and account
  details to a JSON file and restore after a logout or reset.
  Backups never contain passwords or session tokens, restoring
  never signs anyone out, and desktop/web backups restore in each
  other.
- **Companion patched 2026-12-19** (same v0.1.0; in-app update
  picks it up): swipe-down pull-to-refresh, desktop refresh
  intervals on the thermostat/car cards (5/15/30/60/120 minutes,
  defaults 30/60; widgets follow, Android background floor is
  15 minutes), proper widget-picker previews for every widget,
  a manual Check for updates button, and Capture all screens
  (app tabs + widgets to Pictures/HomesteadCompanion). Patched
  again 2026-12-19: widget-picker previews re-rendered at double
  resolution with supersampled anti-aliasing (jagged picker text),
  smoother gauge/car-diagram rendering in app and widgets; live
  viewfinder QR scanner in the app (photo scan failed on dense
  codes), shorter pairing QR payload and a bigger desktop QR
  (desktop v2.0.13 patched the same day), pairing errors in red.
- **Patched 2026-12-19** (desktop v2.0.13, same version): widget snapshot now includes a mini camera frame + frame-rate mode for Picket's Homestead picket preview.
- **Picket widgets:** [Picket](https://github.com/shawnrodis/Picket) can show a Homestead picket on your Windows desktop (weather, thermostat, car, mini camera preview). It reads a read-only snapshot from this app on the same PC (`http://127.0.0.1:18780/widgets`) — no passwords or stream URLs, nothing leaves the computer. Enable it in Picket Settings → Homestead widgets.
- **Companion pairing** (desktop): Settings → Accounts → Pair phone
  shows a QR code; Homestead Companion scans it and receives account
  emails and settings over your Wi-Fi (one-time key, encrypted, no
  passwords or sessions — sign in on the phone).

## What's new in 2.0.12

- **Resideo Connect cloud thermostat** for Windows and Mac, alongside HomeKit local control. See [Thermostat, car, and weather](#thermostat-car-and-weather).
- **Patched through 2026-12-17** (same version, all editions; use **Reinstall latest** to pick these up): silent self-update on Windows joins Mac, with patch detection for rebuilt same-version assets and an update check that reports its result and retries on failure; configurable Weather and Car refresh intervals; Settings search; every widget addable and removable; compact device cards; resize handles on every edge and corner with decoupled axes, visible pull bars, and contain-fit camera video that never crops; weather night icons fixed; Resideo's new Auth0 sign-in flow supported, with the Windows browser sign-in URL truncation fixed; the UI auto-scales with window size; and long Settings explanations moved behind collapsed Details sections.

Older release notes are on the [Releases](https://github.com/shawnrodis/Homestead/releases) page.

## Build from source

Building is optional. On Windows, install Rust via [rustup](https://rustup.rs), then:

```powershell
cargo build --release
```

Cross-compile from Linux, which is how releases are built:

```bash
sudo apt install mingw-w64 nsis
rustup target add x86_64-pc-windows-gnu
cargo build --release --target x86_64-pc-windows-gnu
cp target/x86_64-pc-windows-gnu/release/Homestead.exe installer/
cd installer && makensis installer.nsi
```

Settings live at `%APPDATA%\Homestead\config.json` on Windows. The shared design rules for all editions are in [DESIGN.md](DESIGN.md), and the web edition is `web/Homestead.html`.

## Donations

Homestead is free and open source, and it will stay that way. If it helped and you want to say thanks: [Venmo @Shawn-Rodis](https://venmo.com/u/Shawn-Rodis) or [Cash App $ShawnRodis](https://cash.app/$ShawnRodis). Completely optional.

## License

GPL-3.0. See [LICENSE](LICENSE). Copyright (c) 2026 Shawn Rodis.
