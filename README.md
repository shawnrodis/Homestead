<p align="center">
  <img src="assets/icon-readme.png" alt="Homestead icon" width="120">
</p>

# Homestead

A dashboard for Smart Life / Tuya lights, plugs, switches, and scenes, with live RTSP cameras, a thermostat tile, a DroneMobile car tile, and weather.

I built Homestead for my own home, because I wanted those pieces in one place on the monitor where I actually sit.

There are three editions, and they share one version number:

- **Windows:** a native Rust + egui app with a per-user installer. No admin rights needed.
- **macOS:** the same app as a universal (Apple Silicon + Intel) `.dmg`. It is unsigned, so first launch needs the Gatekeeper step under [Download](#download).
- **Web:** one self-contained file, `web/Homestead.html`. Open it from disk or any static host. It is also live at [shawnrodis.github.io/Homestead](https://shawnrodis.github.io/Homestead).

On Android there's no full port — Smart Life/Tuya/Tapo already cover phones. **Homestead Companion** covers the gaps: thermostat and car cards and widgets, PC stats and wattage, Wake/Hibernate/Reboot, Find My Phone, and an Apps tab for updating my other apps on each computer. A computer can be tied to the Smart Life plug that powers it (you pick it): Wake tries Wake-on-LAN first, waits up to 3 minutes, then power-cycles the plug if the machine is still offline. It versions on its own — grab the `.apk` from the `companion-v…` releases.

Sign-in is optional. Homestead opens straight to the dashboard; add the Smart Life or Tuya Smart account you already use under Settings → Accounts when you want your devices, and it controls them through Tuya's cloud API.

## Screenshots

<p align="center">
  <img src="docs/battlestation-v4.jpg" alt="Homestead running on a second monitor at a real desk setup" width="880">
  <br><em>On a second monitor at my desk. Camera feed and a few details are blurred.</em>
</p>

<p align="center">
  <img src="docs/screenshot-dashboard-v4.jpg" alt="The Homestead dashboard: Thermostat, Weather, Car, Cameras, Lighting with group controls, and device cards" width="640">
  <br><em>Thermostat with the compact Weather tile beside it, Car, Cameras, Lighting, and device cards.</em>
</p>

<p align="center">
  <img src="docs/screenshot-settings-v4.jpg" alt="Homestead Settings: appearance, updates, startup, connection, cameras, thermostat, car, weather, and help" width="640">
  <br><em>Settings. Account and network details are redacted.</em>
</p>

### Homestead Companion (Android)

<table>
  <tr>
    <td><img src="docs/companion/homestead-home-v9.jpg" alt="Companion Home tab" width="260"></td>
    <td><img src="docs/companion/homestead-pcs-v9.jpg" alt="Companion Computers tab" width="260"></td>
    <td><img src="docs/companion/homestead-apps-v9.jpg" alt="Companion Apps tab" width="260"></td>
  </tr>
  <tr>
    <td><img src="docs/companion/homestead-accounts-v9.jpg" alt="Companion Accounts tab" width="260"></td>
    <td><img src="docs/companion/homestead-settings-v9.jpg" alt="Companion Settings tab" width="260"></td>
    <td></td>
  </tr>
</table>

#### Widgets

<p align="center">
  <img src="docs/companion/homestead-widgets-home-v3.jpg" alt="Companion widgets on a phone home screen: car card, car status row, computer stats, car voltage, thermostat, Wake-on-LAN, and thermostat row" width="360">
</p>

<table>
  <tr>
    <td><img src="docs/companion/homestead-widgets-picker-car-v3.jpg" alt="Widget picker showing the car card and car status row widgets" width="260"></td>
    <td><img src="docs/companion/homestead-widgets-picker-car-voltage-pc-v3.jpg" alt="Widget picker showing the car voltage and computer stats widgets" width="260"></td>
    <td><img src="docs/companion/homestead-widgets-picker-thermostat-v3.jpg" alt="Widget picker showing the thermostat and thermostat card widgets" width="260"></td>
    <td><img src="docs/companion/homestead-widgets-picker-thermostat-wake-v3.jpg" alt="Widget picker showing the thermostat row and Wake-on-LAN widgets" width="260"></td>
  </tr>
</table>

## Download

Get the latest build from [Releases](https://github.com/shawnrodis/Homestead/releases).

**Windows:** run `Homestead-Setup-v<version>.exe`. It installs per user to `%LOCALAPPDATA%\Homestead`, adds Start Menu shortcuts and an uninstaller, and does not ask for administrator rights.

**macOS:** open `Homestead-v<version>.dmg` and drag the app into Applications. There is no Apple Developer certificate behind it, so macOS will refuse the first launch and offer to move it to Trash. Do not. Open **System Settings → Privacy & Security**, scroll to Security, click **Open Anyway**, authenticate, and confirm **Open**. After that it opens normally. The terminal alternative, before first launch, is `xattr -dr com.apple.quarantine /Applications/Homestead.app`. On older macOS, right-click → Open does the same job.

**Web:** use the hosted copy above, or the `Homestead-vX.Y.Z.html` asset on the release.

**Android (Companion):** install the APK from the [latest Companion release](https://github.com/shawnrodis/Homestead/releases/tag/companion-v0.14.0). It pairs with the desktop app by QR code (Settings → Accounts).

The Windows installer is about 33 MB and the Mac DMG about 52 MB — both bundle FFmpeg for live camera video. See [Cameras](#cameras).

## What it does

- **Devices and scenes.** Every device and scene from your account, with switches, brightness and colour-temperature sliders (2700K to 6500K), colour swatches and a colour picker, and one-tap scenes. Commands apply right away and roll back with an error message if Tuya rejects them.
- **Layout you control.** Pin devices, make groups, rename devices with an alias, hide ones you never use, and reorder cards and sections in Edit mode. Unassigned lights collect in a Lighting section; RTSP cameras collect in Cameras. The Lighting header and any group with a light get master controls that broadcast to every member.
- **Resizable tiles.** In Edit mode, drag a corner to resize both axes, or an edge to resize one axis. Sizes snap to steps rather than landing anywhere. Double-click a handle to reset a tile.
- **Quiet refresh.** The dashboard refreshes on its own, starting at 30 seconds and stretching to five minutes while Tuya rate-limits, then easing back down. Rate limiting does not pop up warnings. Real errors, like a device that is offline, still show.
- **Themes and density.** Dark, Light, and true-black themes, 7 accent colours, comfortable or compact cards, and search. Settings are remembered locally.
- **Desktop extras.** Start with the OS, closing minimizes to the tray/menu bar by default, and (Windows only) snap the window to a chosen monitor from the header. Settings → Diagnostics log can save the full dashboard and Settings as tall PNGs in Downloads, for documentation. Those files stay on your machine. Send log there (and in Companion's Settings) opens a prefilled GitHub issue with the newest sanitized log lines — you review and submit it yourself; nothing uploads automatically.
- **Backups.** Export your layout and settings to JSON, or let the desktop keep automatic daily backups (last 7) and restore from the list in Settings. Backups never contain passwords or tokens, and restoring never signs anyone out.
- **Companion link.** Pair Homestead Companion by QR code for Computer stats, Wake/Hibernate/Reboot, and Find My Phone (ring/stop/location from a dashboard widget or Settings → Accounts). The wattage gauge (measured CPU+GPU watts, scaled dynamically per machine) lives in Companion's Computers card; the desktop apps only measure and serve the numbers, they do not display them. On Windows, a small service (the same Homestead.exe, on by default, one admin prompt to install) answers the phone from boot, so reboot and stats work before sign-in. Server mode is separate and off by default: it keeps a lightweight tray shell and pauses background polling for a 24/7 server.
- **More brands.** Settings → Accounts also has Philips Hue, TP-Link Kasa, Belkin Wemo, and ecobee. Untested — I don't own this hardware, so I can't officially support it.

## Thermostat, car, and weather

**Thermostat.** Mode (Off/Heat/Cool/Auto), indoor temperature, setpoint, and fan from one tile. Two ways to connect:

- **HomeKit, local.** Pair a HomeKit thermostat such as a Resideo T6 Pro and control it over your home network, with no cloud involved. Run HomeKit Reset on the unit first (Menu → Reset → HomeKit Reset → Yes), because it only advertises for pairing after a reset. HomeKit pairing is single-controller: only one computer can hold it.
- **Resideo Connect, cloud (Windows and Mac).** Sign in under Settings → Thermostat on Resideo's own page in your browser (the same account as the Resideo Connect phone app), then paste the redirect address back into Homestead. Your password never enters the app. This is the path for a second computer that cannot pair over HomeKit. Sign in separately on each computer; do not copy the app config between machines.

The tile prefers HomeKit when this computer is paired, uses the cloud otherwise, and says which. Your Resideo app and Alexa control keep working either way.

**Car (DroneMobile, Windows and Mac).** Battery voltage with a low-battery warning, lock and alarm state, a diagram showing any open door, hood, or trunk, cabin temperature, and how old the car's own report is ("Car data … ago", orange when stale or untimestamped — a fresh fetch of DroneMobile's cached last-known state no longer reads as fresh). Lock, Unlock, Remote start, Stop engine, and Open trunk sit behind a collapsed Controls section, and each command asks you to solve a small arithmetic puzzle in a confirmation naming the action and vehicle. There are no panic, aux, or location commands, and the hood is sensor-only.

Refreshing wakes the car for a fresh report, as does opening Homestead, and it auto-wakes every 2 hours while running when the reading is stale. Each wake counts against DroneMobile's monthly command allowance (community-reported around 500 per month, account-wide). Cached status reads are free.

**Weather.** A compact tile beside the Thermostat by default: current temperature and condition, today's high and low, and feels-like. Make it bigger for humidity, wind, an hourly strip, and a daily outlook. Location comes from your IP address (ipwho.is, falling back to ipapi.co) and conditions from Open-Meteo. Both are free, with no account or API key. Settings → Weather can turn the tile off or pin a city, ZIP code, or coordinates instead, which skips the IP lookup. It refreshes about every 30 minutes and keeps the last reading when offline.

## Cameras

Add Tapo or other RTSP cameras in Edit mode. Video plays inside the tile, always contain-fit so the whole feed stays visible and nothing is cropped. Watch opens a larger player. Each tile has a 12 fps / Native frame-rate switch, and desktop tiles can record to MP4 in your Downloads folder.

On Windows and Mac, a bundled FFmpeg decodes the stream, paced by the camera's own frame timestamps. Full-rate decode runs only while the window is on screen, the Picket widget is polling, or the big player is open; otherwise each camera stays connected decoding keyframes only, so the picture is current the moment you return. If no FFmpeg is found beside the app, at the optional path in Settings, or on `PATH`, previews turn off and Watch falls back to an external player (VLC by default) or a configured stream gateway.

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
- Companion pairing carries account emails and settings only, never passwords or sessions; the phone signs in itself. Computer stats/power/Find My Phone run over your LAN first, then the outside route ladder (OpenVPN, IPv6, router mapping, hole-punching, relay), with a per-computer token; outside traffic is encrypted and authenticated from that token. If you import an OpenVPN profile into Companion, the profile and its username/password are stored encrypted on the phone only, never in backups or logs, and only Companion's own traffic uses that tunnel.
- Homestead updates itself: checks GitHub on opening, every few minutes while running, and on wake; downloads (a verified bsdiff delta from the cached previous installer when the release offers one, otherwise the full file), verifies (size + SHA-256; Companion also checks the APK signer), installs and relaunches on its own. Only a fullscreen app delays the restart. A build that crashes on first launch rolls back automatically. Check for updates / Reinstall latest in Settings override all of it.

Pick the region where your Smart Life account was registered (US, EU, or CN) and the app you use (Smart Life or Tuya Smart). The wrong region is the most common cause of "login failed". China-region traffic in the web edition's Auto mode goes through a community CORS proxy, configurable in Settings → Connection.

## What's new in 2.11.0 / Companion 0.14.0

Patched 2027-01-02: stale car data acts instead of just
sitting labelled. Reopening Homestead from the tray (or
opening Companion's Home) with stale car data now wakes the
car right away, whatever the periodic spacing says — only a
10-minute anti-spam gate applies. While someone is actually
looking (window on screen or Picket polling), the periodic
stale-wake spacing is capped at 1 hour instead of 2; the
configured interval still applies while nobody is watching,
and Off stays off. Whenever stale data is waiting, the tile,
Companion, and Picket show when the next wake or retry
fires, and the log records each wake decision with the
spacing remaining.

Patched 2027-01-02: stale car data retries instead of
just saying stale. The stale auto-wake fired as the desktop
woke from sleep, before the network was back, failed, and
that one failure burned the 2-hour wake spacing — nothing
retried and the tile sat on 13-hour-old data. Now a failed
car fetch or wake schedules a bounded retry (30 seconds,
doubling to a 10-minute cap) with the next attempt shown on
the tile and in Picket, a wake that never reached
DroneMobile does not count against the wake spacing, and a
recovered fetch with still-stale data wakes the car right
away. Companion does the same for transient wake failures.
Attempts and outcomes are logged.

Patched 2027-01-01: macOS Documents prompt, again. I
stopped touching Documents on Mac on Dec 30 (fleet and
Launching Reality paths live in Application Support), but
the prompt came back after an update — the build is ad-hoc
signed, so macOS resets the permission identity on every
update and any stray touch re-prompts. Now every fleet
stat/read refuses a Documents path by string check before
touching the filesystem, a launch started from Documents,
Desktop, or Downloads moves its working directory to the
config folder, and the startup log names the path classes
involved so a future prompt identifies its source.

Patched 2027-01-01: stale car data reads stale. Car data
older than 30 minutes (was 75) now leads with a prominent
"Stale — car last reported …" label naming both the car's
report time and when DroneMobile was last checked, the
voltage/cabin gauges and status dim and desaturate, and
lock/engine/panel facts are prefixed "As of …" so hour-old
driving data (charging voltage, unlocked) no longer reads
as current after parking. The root cause was cadence: the
hourly poll only re-read DroneMobile's cache and the auto
wake waited for 2-hour-old data. Now stale data triggers
the wake (attempts still spaced 2 hours apart, so at most
12 wakes a day), reopening Homestead or Companion's Home
tab with stale data wakes once, and the logs warn on stale
fetches/renders and on desktop-vs-phone car mismatches.
Companion widgets get the same treatment.

Patched 2027-01-01: Companion polish. Apps tile badges
no longer truncate ("Windows only", not "Windows only
\u2014 no\u2026"), tiles are tall enough that the action
button renders as a button instead of a thin bar, and
the Computers disk row names its units (MB/s).

Patched 2027-01-01: a desktop whose paired address was
not a LAN address (public/mapped) no longer strands
Companion at home — the LAN rung now runs broadcast
discovery by identity instead of throwing, adopts the
real LAN address, and never adopts a public address as
the paired host. Desktop port-mapping retries back off
(30 s to 5 min) when the gateway never answers, and an
hourly log line names presence age and mapping state.

Patched 2027-01-01: home Wi-Fi detection, refresh, and
honest labels. Companion records the home Wi-Fi gateway
fingerprint when LAN answers, so being home no longer
reads as foreign Wi-Fi (tunnel stuck connecting, LAN
demoted) after proof expiry or an app restart; the
tunnel never pre-warms on Wi-Fi, the LAN probe decides.
VPN is now always the last ladder rung
(LAN/Mapped/IPv6/Punch/Relay, then VPN) and only
starts when the ladder reaches it.
Pull-to-refresh runs computers in parallel with a bound
and per-section timing logs, routine "Refreshing…" is no
longer alarm-red, and Settings pull-down shows the
update-check result. Fleet health names patch drift vs
version drift, cached-copy age grammar fixed, and a
past-due catalog check reads "due now".

Patched 2027-01-01: Wake-on-LAN relay. Waking a computer
from Companion no longer depends on the phone being on
the home network (or the VPN): Companion asks any awake
paired Homestead to send the magic packet on its local
network, choosing by reachability recency — no machine
is assumed always-on or always home. If no relay answers
it falls back to the phone's own broadcast (home Wi-Fi /
VPN). The result names which computer relayed; a sent
packet is never claimed as a proven wake until the
target answers, and a relay-but-no-wake result lists the
likely causes (different network, WoL disabled, stale
MAC, no standby power). The Computers tab's
add-other-machine Wake-on-LAN section is removed;
paired-computer wake stays.

Patched 2027-01-01: self-update staging no longer aborts
when the running exe cannot be hashed in place (GUI +
SYSTEM service images mapped, Defender scanning a fresh
install). The helper copy is streamed with full file
sharing, hashed as it copies, retried with backoff, and
proven by the staged copy's hash + size; failures name
the Win32 error. UAC elevations are serialized so the
firewall heal and service install cannot race their
netsh rule writes, and the firewall helper verifies
every rule by re-query before reporting success. If
Defender quarantines the exe mid-update (field
2027-01-01: Trojan:Win32/Bearfoos.B!ml), staging names
it quarantine-suspected, aborts with service/previous
state intact, drops a Downloads bundle, and pauses
automatic retry for that build 24 hours instead of
looping into quarantine.

Patched 2027-01-01: out-of-network route ladder. Companion now
classifies where the phone actually is (home Wi-Fi needs a fresh
LAN answer, not just an association; foreign Wi-Fi and cellular
are "away"), caps the LAN probe short when away instead of
burning ladder seconds, and skips broadcast discovery when it
cannot help (away, or at home with fresh presence naming the
address that just failed). A mapped failure on stale presence
unthrottles the next presence refresh instead of re-dialing a
moved endpoint. A manual punch/relay call waits out a short
mailbox rate-limit gate instead of skipping the rung. Route logs
name the network class, LAN proof age, chosen route per
computer, and a failure class in Copy all logs. The ladder is
VPN-centered: off the home LAN the tunnel leads immediately
(foreign Wi-Fi pre-warms it on open; mapped answering is no
longer mistaken for home proof), IPv6/mapped/punch/relay only
follow if the tunnel is genuinely down, LAN is a last cheap
probe, and the tunnel stays warm five minutes in background.

Patched 2027-01-01: away with the tunnel stuck connecting,
every request used to serially burn the VPN rung's wait
before Mapped answered. Now one call waits for the tunnel
(single-flight), a tunnel-down verdict is cached for 30 s
so later calls skip straight to the next rung, the VPN
wait shrinks when the tunnel has already been connecting
a while, and a Mapped success no longer erases the VPN
failure. OpenVPN logs name where establishment is stuck
(last engine event, state age, failure category). Copy
all logs charges route-lock queueing and its catalog call
against the per-computer budget. The "Wake for fresh
stats" toggle is removed; it never worked reliably.


Companion has an Apps tab: pick a computer and see every app on it — installed version, latest version, whether an update is owed — and update, reinstall, install, uninstall, open, or close apps from the phone, with per-app logs and a Copy all logs bundle. Unreachable computers now say what each route (LAN, VPN, IPv6, mapped, punch, relay) actually did. Patched 2026-12-30: CPU temp/throttling read correctly on machines without wattage sensors, faster recovery when an awake computer stops answering, and Companion refresh cleanup (pull-to-refresh instead of Refresh buttons). Patched 2026-12-30: Companion's own This-phone tile judges same-version patches by build stamp and asset digest, so a patched build shows as owed instead of a version-only Current. Patched 2026-12-30: quieter, gentler fleet logs — a matched Android variant or a latest version filled from another computer no longer counts as a discrepancy, phone verdicts log only on transitions, Copy all logs fetches app sections in parallel (bounded to 3 per computer), identity/IPv6 probes are throttled and cached with counters in the log, and PaperTrail/File Namer AI logs on a Mac come from their real Application Support folders (legacy copy second) with source/mtime/age and a stale warning in the header. Patched 2026-12-31: the health line's errors_recent no longer counts zero counters (failures=0, crash_badges=0) as errors, so a clean fleet stops reporting 65+ phantom errors. Patched 2026-12-31: delta updates. Releases can carry a
delta-manifest.json with bsdiff deltas from the previous
installer (and from the same-version patch being replaced);
Homestead and Companion keep their verified installer
cached, and when it matches the manifest they download
only the delta, reconstruct, and hash-verify the result
before installing. Any mismatch or missing piece falls
back to the full download automatically, with the reason
in the diagnostics log and fleet status line. CI builds
now use exact-key caches (lockfile + toolchain + target,
no partial restores) with hit/miss and duration logged, a
weekly cold-build baseline, and fail-closed version/size/
SHA-256 verification of every artifact. Patched
2026-12-31: Companion Apps tiles show how Launching
Reality got the last installer — Last update: delta,
full (with the fallback reason when a delta fell back),
or cache — read from Launching Reality's download_path
through the desktop broker, with the raw value in
diagnostics and the Copy all logs inventory. Patched
2026-12-31: Apps tile icons stop 404ing — the broker
searches every Launching Reality folder for the icon
cache (not just the one holding state.json), Companion's
tile uses Homestead's cached icon, and a fingerprint is
only advertised for a real PNG. A missing icon backs off
for 6 hours on the phone with one summary log line per
computer instead of an error per tile. Homestead's own
log_source/mtime/size are real values in the catalog and
Copy all logs bundle, and loopback self-probes are
labeled as such instead of an older Companion. Patched
2027-01-01: the Windows self-update helper is now a named
copy of Homestead itself instead of a hidden PowerShell
script. It journals every stage to disk before quitting,
hash-verifies a backup of the current exe before stopping
the service, verifies the installer exit, the new exe, and
the service running again (reinstalling it if it vanished),
and rolls back exe and service together on failure. If the
helper is killed mid-update, the next launch detects the
incomplete update from the journal, exports diagnostics to
Downloads, and heals the service and firewall rules; a
missing service that was installed before is reinstalled
once per launch instead of never being offered again, and
a firewall rule pointing at nothing no longer hides behind
the 24-hour heal cooldown. The installer logs to
installer.log, restarts a service it stopped on abort
paths, and keeps the previous exe until the new one is
verified in place. Full notes: [desktop](https://github.com/shawnrodis/Homestead/releases/tag/v2.11.0) · [Companion](https://github.com/shawnrodis/Homestead/releases/tag/companion-v0.14.0). Older versions are on the [Releases page](https://github.com/shawnrodis/Homestead/releases).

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

The installer bundles `ffmpeg.exe`, which is not committed to the repo. CI fetches it automatically; for a local installer build, download the pinned [FFmpeg 7.1.1 essentials build](https://github.com/GyanD/codexffmpeg/releases/download/7.1.1/ffmpeg-7.1.1-essentials_build.zip) (SHA-256 `04861d3339c5ebe38b56c19a15cf2c0cc97f5de4fa8910e4d47e5e6404e4a2d4`) and put its `bin/ffmpeg.exe` at `assets/ffmpeg.exe` before running `makensis`.

Settings live at `%APPDATA%\Homestead\config.json` on Windows. The shared design rules for all editions are in [DESIGN.md](DESIGN.md), and the web edition is `web/Homestead.html`.

## Donations

Homestead is free and open source, and it will stay that way. If it helped and you want to say thanks: [Venmo @Shawn-Rodis](https://venmo.com/u/Shawn-Rodis) or [Cash App $ShawnRodis](https://cash.app/$ShawnRodis). Completely optional.

## License

GPL-3.0. See [LICENSE](LICENSE). Copyright (c) 2026 Shawn Rodis.
