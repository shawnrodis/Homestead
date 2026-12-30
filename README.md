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

On Android there is no full port — Smart Life, Tuya, and Tapo already cover phones well. **Homestead Companion** (`android/`) covers the gaps: thermostat and DroneMobile car cards and widgets, live stats and Wake/Hibernate/Reboot for as many paired computers as you like, and Find My Phone. A computer can be associated with the Smart Life plug that powers it (you pick it — nothing is matched automatically): Wake / Power on tries Wake-on-LAN first, waits up to 3 minutes, and if the computer is still offline power-cycles the plug (off, 5 seconds, on) so BIOS power-on-after-AC-loss boots it. The phone's plug choice takes effect immediately; telling the computer is silent background sync only. Sign in to Smart Life in Companion Accounts to discover and cycle plugs directly from the phone; a manual Power cycle plug asks the same math puzzle as Hibernate/Reboot first. It versions on its own; grab the `.apk` from the `companion-v…` releases.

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
    <td><img src="docs/companion/homestead-home-v5.jpg" alt="Companion Home tab" width="260"></td>
    <td><img src="docs/companion/homestead-pcs-v5.jpg" alt="Companion Computers tab" width="260"></td>
    <td><img src="docs/companion/homestead-accounts-v5.jpg" alt="Companion Accounts tab" width="260"></td>
    <td><img src="docs/companion/homestead-settings-v5.jpg" alt="Companion Settings tab" width="260"></td>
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

The desktop installers are around 45 MB because they bundle FFmpeg for live camera video. See [Cameras](#cameras).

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
- Homestead updates itself. It checks GitHub on every fresh opening, every few minutes while running (tray and Server mode included, window never needs opening), and on wake from sleep; Companion checks hourly in the background too. A newer version or a same-version patch then downloads, verifies (name, size, SHA-256; Companion also checks the APK signer), installs and relaunches with nothing to press. The restart waits out only a fullscreen app (a game); there is no staged-rollout delay and no active-use wait — every machine and Companion installs and relaunches as soon as an update is detected. If a new desktop build crashes on first launch, the previous version is restored automatically and that build is quarantined. Settings → App updates still has **Check for updates** and **Reinstall latest** as a manual override that bypasses the fullscreen deferral. On Windows the service grants signed-in users start/stop so updates need no admin prompt (one prompt may appear on the first update from an older version); silent installs never prompt for the PawnIO driver. Companion uses Android's silent self-update where Android allows it and otherwise surfaces Android's own install confirmation directly. The hosted web copy reloads itself; a local HTML file downloads the new file instead.

Pick the region where your Smart Life account was registered (US, EU, or CN) and the app you use (Smart Life or Tuya Smart). The wrong region is the most common cause of "login failed". China-region traffic in the web edition's Auto mode goes through a community CORS proxy, configurable in Settings → Connection.

## What's new in 2.11.0

Companion has an Apps tab for Launching Reality. Pick a
computer and it shows every app Launching Reality knows
about there: installed or not, installed and latest
version, patch and last-updated times, and whether an
update is owed, current, or unknown (unknown is stated,
never dressed up as current). A fleet health header
covers every paired computer at once: how many answered,
how many updates are owed in total, stale-catalog and
rate-limit warnings, version drift when the same app is
on different versions on different computers, and a
crash badge when an app's log tail ends in a panic or
crash. If Launching Reality is not installed on a
computer, the tab says so instead of erroring.

From that tab I can update, force-reinstall, install,
uninstall, open, and close apps on the chosen computer,
refresh its catalog, update everything owed one app at a
time with a landed confirmation per app, and roll back
when Launching Reality says a previous installer is
available. Uninstall, force, and rollback ask for
confirmation naming the app first, every action is
audit-logged on both ends, and if Windows needs an admin
prompt (UAC) on that computer, Companion says so instead
of pretending it worked. Actions go through a fixed
allowlist of command files Launching Reality picks up;
there is no arbitrary-command path.

Fleet logs live on that same Apps tab: pick a computer,
then an app, and shows that app's sanitized
log titled with both names (Homestead, Picket, Launching
Reality, Utility Closet, Mastering Reality, PaperTrail,
File Namer AI, Leveling Reality; phone/web-only apps say
so honestly). Copy all logs, also on Apps, is one press: Companion's
own diagnostics, every paired computer's version
inventory, and every fleet app's log, in one clipboard
text with a section per app, each bounded to its newest
120 lines with truncation stated and failures named per
section. Logs and Launching Reality never ride the relay
route (size and privacy); a computer reachable only by
relay says a direct route is needed instead of looking
like an old desktop. A missing app log and an old
Homestead build are also told apart in the message.

Unreachable computers now name every route: LAN, VPN,
IPv6, mapped, punch, and relay each say what happened,
including cooldown skips. On the desktop, a service that
owns the Companion port but rejects the pairing token is
detected as a token mismatch (it used to read as
"another Homestead owns the port" while Companion was
unreachable and the desktop looked healthy) and healed
with one admin-prompt resync; the resync reads the
newest desktop config across user profiles. The port
owner health-checks its own listener and rebinds if it
wedges, releasing the port to the service is verified
with a rebind fallback if the service never takes over,
and firewall rules are checked for a stale program path
at startup.

Companion v0.14.0 carries the Apps tab, fleet logs, and
Copy all logs above.

Patched 2026-12-30 (Companion v0.14.0): Home has no
thermostat or car Refresh buttons. Opening Home refreshes
both from cache (never wakes the car); pulling down is the
manual refresh — thermostat forced, car woken for a fresh
report unless it reported in the last 2 minutes. The
refresh-frequency dropdowns stay, and refreshing is exempt
from the thermostat math gate (setting changes still are
not). The log names the trigger, source, and each card's
age.

Patched 2026-12-30 (Companion v0.14.0): the Apps tab has
no Refresh or Refresh catalog button. Opening the tab or
pulling down refreshes it — cached fleet data shows
instantly with its age, each computer updates as it
answers, and a pull during a refresh joins that refresh
instead of starting another. A stale catalog (or one over
an hour old) asks Launching Reality on that computer to
re-check itself, then the fleet re-fetches; a fresh or
rate-limited catalog is left alone. The log names the
trigger, each computer's cache and catalog age, the
re-check decision and reason, fetch time, and verdicts.

Patched 2026-12-30 (Companion v0.14.0): interface cleanup,
nothing removed — Apps hides Update all when nothing is
owed, build/served-by and the wattage breakdown sit behind
Details, freshness reads "Updated just now", and tiles drop
the tap hint; Accounts merges the OpenVPN explanations into
one Details and collapses signed-in emails to a masked line;
Settings About/Diagnostics are tighter. Every expand/collapse
is logged.

Patched 2026-12-30 (desktop v2.11.0 + Companion v0.14.0):
CPU temperature and thermal throttling no longer depend on
package watts reading. A CPU with a working DTS sensor but
no readable RAPL/package-energy MSR (the N100 server)
reported null temp while HWiNFO showed 82-83 °C and
throttling; the service now reads package/core DTS, TjMax,
and the IA32 thermal-status/log bits through PawnIO
regardless of RAPL, merges them into GUI-served stats, and
Companion's Computers card warns on active throttling or
package temperature at/above 90 °C (boolean only, no
invented percentage). Server mode may re-offer the service
install once per build when the service is missing, so a
server does not stay GUI-served with null temps. Thermal
diagnostics log service state, sensor-port probe result,
per-MSR read outcome (error codes, TjMax, DTS delta,
computed temp), fallback reason, and throttling on first
failure/transitions plus a 5-minute failing heartbeat;
temp/throttling/fallback ride the log health line. GPU
temperature is vendor-generic: NVIDIA NVML/nvidia-smi,
AMD/Intel via LibreHardwareMonitor/WMI when running, and
Intel iGPU falls back to package DTS labeled
"intel-igpu/package-dts (proxy, not measured iGPU)" in
payload, catalog, card, log, and health line; AMD without
LHM stays null with the fallback reason logged. All
adapters enumerate via DXGI (name/vendor/VRAM, primary =
most dedicated VRAM) with per-GPU catalog entries and a
multi-GPU card summary; Intel Arc/discrete never gets the
package proxy, and ADL/IGCL DLL presence is named in the
fallback reason when no measured path reads.

Patched 2026-12-28 (desktop v2.11.0 Windows): I
hardened Homestead against antivirus false positives
after Defender quarantined a sibling app. Homestead.exe
(the same binary is the Companion service) and the
installer now carry a proper version resource (product,
publisher, version) instead of being anonymous unsigned
binaries. Start with Windows is a visible Startup-folder
shortcut now, not a registry Run-key value read and
written through reg.exe on every launch; the old value
is removed on first launch of this build, the shortcut
is only rewritten when it changes, and every persistence
outcome is logged. The OS-version and App Paths probes
read the registry directly instead of spawning reg.exe.
Downloaded update installers, the update helper script,
and its log live in LocalAppData\\Homestead\\updates
under real names instead of a Temp folder. The log also
warns clearly if ffmpeg.exe or PawnIO_setup.exe goes
missing beside the exe (what a quarantine looks like
from inside). Diagnostics also save to Downloads like
crash reports do: a timestamped
Homestead-diagnostics-…log copy is written automatically
(at most once a day per cause) when a bundled exe is
missing, the main exe is missing/quarantine-suspected at
startup, a service takeover fails, or an update fails,
and Settings → Diagnostics has Save log to Downloads
for a manual copy — sanitized and bounded either way.
Companion has the same Save to Downloads action in
Settings diagnostics (its crash reports already landed
in Downloads). Later the same evening the desktop exe
vanished with no Defender history entry for it: the
installer renamed the exe aside, extracted, then deleted
the renamed copy unconditionally, so a blocked/failed
extraction deleted the only copy. The installer now
stages Homestead.exe.new, proves it landed, swaps by
rename, verifies, and restores the old exe on any
failure — it can no longer delete the only copy.
Elevation (service install/restart, firewall rules) and
opening URLs also no longer shell out to PowerShell or
rundll32; they use ShellExecute runas/open directly.
No feature removed; same
v2.11.0, Windows
installer replaced in place.

Patched 2026-12-28 (desktop v2.11.0 Windows +
Companion v0.14.0): the Apps tiles showed "vunknown"
and unknown patch/updated times everywhere. Launching
Reality names apps by repo ("LaunchingReality",
"PhotoCraftExpress") and the broker was matching
Companion slugs against those ids, so most tiles never
found their state; matching is canonical now, the
Launching Reality tile comes from its own state,
rollback versions read the field Launching Reality
actually writes, and remote actions translate slugs to
repo ids before queueing. Unknowns show as —, never
"vunknown", and phone/web-only apps (PhotoCraft,
Toolbox, Lumpiacraft) no longer offer a Windows
Install. The Apps tab is a tile grid like Launching
Reality's now — real app icons from its cache (initial
tiles when none is cached), two columns on a phone,
tap a tile for its actions and logs. A manual Apps or
stats fetch no longer gets every route
"cooldown-skipped" after polling failures; cooldowns
throttle polling only, while a GitHub rate limit on
the Companion update check now backs off honestly
until GitHub's reset instead of retrying every open.
Stats always name where the CPU reading came from
(desktop vs service) and the service build, even when
the desktop measured it itself. Find My Phone moved
from Accounts to Settings; Accounts is sign-ins,
pairing, and OpenVPN only.

Patched 2026-12-28 (Companion v0.14.0): the Apps tab was
showing Accounts and the Accounts tab was showing Settings
— the new tab never got wired into the tab dispatch, so
the fleet tiles were unreachable. Each tab now shows its
own contents, and fleet logs plus Copy all logs live only
on Apps (they were also duplicated on Computers and in
Settings diagnostics, which keeps Companion's own log).
The bottom-bar "Computers" label also wrapped mid-word
with five tabs; labels are single-line at a smaller size
now. Tab taps, page enter/exit, any label/page mismatch,
and chip taps (including taps on disabled chips) are
logged, throttled and sanitized, so a routing bug like
this shows up in Copy diagnostics next time.

Patched 2026-12-28 (desktop v2.11.0, later): the service
takeover loop is fixed. The service's own watchdog exited
it whenever the desktop GUI owned the stats port, the
takeover verify window was shorter than the port's
TIME_WAIT plus bind retry, and every rebind restarted the
service again with no backoff — desktop CPU temp/watts
went null while it looped. Takeover failures now back off
5 minutes doubling to an hour, the verify window is
150 s, and the sensor merge no longer waits so long for
watts that its reply times out (os error 10060). A stale
or missing Windows Firewall rule (old program path) is
detected and re-added at startup, once a day at most.
Loopback self-probes log as self-probes, not as an older
Companion. Camera frame counts include hidden/widget-only
arrivals instead of reading 0. Same-version patch checks
no longer trust a releases ETag for a full hour. Logs now
carry the takeover timeline, sensor probe outcomes with
error codes, firewall rule program paths, and an
exe-missing/quarantine-suspected line at startup.

## What's new in 2.10.0

Companion can pull a computer's desktop logs: Computers tab
has a Desktop logs button (and one on each computer card) —
you pick exactly which paired computer, it fetches that
machine's sanitized diagnostics over the paired route ladder
(same redaction as Copy diagnostics, newest 300 lines), and
shows them in a viewer titled with the computer's name, with
Copy and Share. The log header names the computer, version,
GUI build, and service build. An older desktop answers with
a plain "update Homestead" message instead of a bare error.

Both ends now log a version handshake: Companion sends its
version/code/build/platform with stats and pairing requests,
Homestead logs which Companion it is talking to (unknown
explicitly for older builds), and stats payloads carry the
GUI build and service build as separate fields, so an old
service is provable from the Companion log alone.

A wedged service that refuses to stop (1052 NOT_STOPPABLE)
now self-heals from the unelevated GUI too: when the hard
stop fails only because the GUI cannot kill a SYSTEM process,
Homestead asks once via UAC and the elevated helper
hard-restarts the service onto the current exe — token
resynced from the desktop config, binPath verified, sensor
port verified against the new build stamp. Declining or a
failure backs off 24 hours per service pid/build instead of
nagging. A manual install over a still-running old service
does the same hard restart instead of leaving the old binary
serving. PawnIO temp/watts failures now name their Win32
error code.

Companion v0.13.0 carries the logs viewer/chooser and the
handshake above.

## What's new in 2.9.0

Patched 2026-12-28: CPU temp/watts no longer go null when the
desktop GUI owns the stats endpoint. PawnIO only opens elevated,
so the SYSTEM service now always serves its CPU readings on a
loopback sensor port and the GUI merges them into stats it
serves (served_by says desktop+service-sensors); the yield
watchdog no longer releases the endpoint to a service that
failed to restart. Diagnostics now log a transition-only
stats summary (serving process, sensor merge hit/miss,
sample age, missing-reason) and throttled PawnIO open
failures with their Win32 error code. Follow-up same day:
the merge now names exactly why it could not fill (sensor
port unreachable/stale sample/token mismatch) in the payload
and Companion logs, the service waits for a fresh sample
before answering the sensor port, a service restart only
counts when it truly stopped and started, and the update
helper restarts a still-running old service onto the new
binary and verifies its sensor port. Later same day: a
service that refuses to stop (1052 NOT_STOPPABLE, Running
but silent on 18781) no longer wedges updates — the
service now accepts stop while starting, and the update
helper/watchdog terminate the service process tree when
elevated (restart-on-failure cleared during the swap and
restored after) and restart it onto the new binary; a
build that staged its own fingerprint now baselines it
instead of reinstalling itself in a loop.

Patched 2026-12-28 (Companion v0.12.0): stopping a Find My
Phone ring on the lock screen now returns to the lock screen
instead of opening Companion, and unlocked it returns to the
app that was in front. The Stop screen is its own activity in
its own task (excluded from Recents); Companion itself no
longer shows over the lock screen. The listening and OpenVPN
notifications also moved to fresh notification channels
created with secret lock-screen visibility — channel settings
can't be changed after creation, so the earlier change never
took effect on the existing channels.
Patched 2026-12-28 (Companion v0.12.0): Find My Phone ring
sound is pickable in Companion Accounts → Find My Phone —
a system ringtone/alarm or a custom audio file, with preview.
The choice persists across reboots; if it ever goes missing
or unreadable the ring falls back to the default alarm.
Patched 2026-12-27 (Companion v0.12.0): Find My Phone ringing
now puts a big Stop ringing button on the phone itself — a
full-screen ring alert over the lock screen, a Stop ringing
action on its own high-importance notification, and either
volume key stops it too. Ring, flashlight, and vibration stop
immediately; desktop Ring/Stop already existed in the widget.
Patched again the same day: Android 14+ can silently withhold
the full-screen alert (and DND then hides the fallback
notification), so Accounts → Find My Phone now shows the
full-screen and notification grants with one-tap fixes, a
lowered ring-notification channel is replaced with a fresh
one, and the log records the whole alert state at ring time.
Patched 2026-12-27: camera decode only runs full-rate while
someone is watching (window on screen, Picket widget polling,
or the big player). With nobody watching, each camera pump
drops to keyframe-only decode with the RTSP connection held
open, so the tile shows a current picture the moment you come
back instead of a cold reconnect — and a stalled warm pump
still recovers on its own while hidden, hibernate included.
Patched 2026-12-25: Settings scroll viewport clipped at rail
height into a black void on wide windows; the rail/scroll row
now takes the full window height and columns are manual.
Patched 2026-12-25: the update banner kept announcing a patch
the installed build already was; it now confirms on the healthy
marker and never announces a staged build. Diagnostics log
moved from Thermostat to Help. Machine classification for the
estimate now uses battery/chassis evidence (Windows laptops
and Mac desktops class correctly). Widget snapshot stamp now
means confirmed-current (advances every publish), so unchanged
weather/thermostat/car data no longer raises a false stale
alarm in Picket; the feed etag ignores the stamp so 304s
still work.
Patched 2026-12-25: optimizations — presence publish backs
off hard after a mailbox 429 (2 min doubling to 30 min;
urgent offers unchanged), Companion reverse-channel
reconnect backs off exponentially with jitter and only a
session that lived a minute resets it, the HWinfo inventory
cache persists on disk with its hourly TTL so service
restarts skip the inventory burst, and GET /widgets answers
conditional polls with 304 + ETag when the snapshot is
unchanged (old widget hosts unaffected).
Patched 2026-12-26 (latest): auto-update completes while
Homestead is hidden in the tray — periodic check, retry
timer, staged-helper install/relaunch, and the healthy
marker now run from hidden housekeeping, not only ui()
passes; start-minimized launches run the on-open check too.
Fullscreen-game restart deferral remains the only wait.
Patched 2026-12-26 (later): the Picket widget refreshes while
Homestead is hidden in the tray — background housekeeping
(source polls, camera pump sync/watchdog, snapshot publish)
runs from eframe logic() on widget demand instead of only in
ui() passes a hidden window never gets; the camera stall
watchdog gives a fresh pump its full window instead of
restarting it every second against a pre-hibernate frame;
weather polls on cadence while a widget host watches.
Patched 2026-12-26: Companion auto-wakes the car when
DroneMobile data goes stale (age beyond max(2 h, 2x the cached
interval); failed wakes retry with 2 h doubling to 12 h backoff
so a dead car can't burn the cellular wake budget) instead of
re-reading cache forever. Removing a paired computer in
Companion now deletes its Wake-on-LAN target too — entirely
gone, manually added machines stay. Wattage: a failed PawnIO
open retries every 60 s instead of hiding CPU watts for the
process's life, and Companion shows the modeled estimate
(labeled modeled) when no sensor measured instead of the
gauge vanishing.

- Companion's wattage is one stacked gauge: measured CPU+GPU watts
  in the load colour, then the estimated platform + PSU-loss watts
  dimmer and hatched, scaled to the estimated total. The estimate
  is a component sum from your actual inventory (RAM modules,
  drives, fan count, board class, display on Mac laptops) divided
  by an explicit PSU-efficiency assumption, with the breakdown in
  the payload and named in Companion's caption. Inventory is read
  once after Companion first asks for stats and cached hourly;
  nothing is read while nobody polls.
- Companion's computer card also shows measured CPU and GPU
  temperatures next to their load rows and in the wattage
  caption, where a sensor exists (PawnIO DTS/SMN or
  Libre/OpenHardwareMonitor on Windows, IOReport on Mac,
  hwmon/NVML on Linux). No sensor means no number; stale
  readings hide instead of posing as live.
- The stats endpoint also carries a generic sensor catalog:
  every reading the desktop can take (temperatures, clocks,
  fans, voltages, power, loads) as label/unit/value/source.
  Companion pulls only the groups it needs (all of them
  while its Sensors section is expanded) and renders the
  catalog generically, so a new desktop sensor appears
  without a Companion update.
- HWinfo-level detail groups (CPU/GPU/memory/disk/network/system/
  sensors/battery) exist behind the stats endpoint, sampled and
  sent only for groups Companion explicitly asks for in a
  `fields` request member. Basic polls are unchanged in shape and
  cost; unasked groups never sample. Sensors come from
  Libre/OpenHardwareMonitor WMI on Windows when running, IOReport
  on Mac, hwmon on Linux — absent sources hide, never nag.
- Companion v0.13.0 renders the stacked gauge in-app and in the
  home widget.

## What's new in 2.8.0

- Settings uses the window: on wide windows a section rail on the
  left jumps to any card, and the cards split into two columns
  instead of one narrow column with wasted margins on both sides.
  Every card collapses from its header (search, rail jumps and full
  screenshots force cards open). Narrow windows keep the single
  column. Same sections, same controls, nothing removed.
- Companion v0.11.0 adds an estimated total PC draw gauge under the
  measured CPU+GPU gauge: measured watts plus a platform allowance
  (45 W desktop with dGPU, 12 W mini-PC/server, 8 W Mac laptop)
  divided by PSU efficiency (88/85/90%). Labeled estimated with the
  math shown; the measured gauge is unchanged.

## What's new in 2.7.0

- **Patched 2026-12-25 (desktop v2.7.0):** the Picket widget can now
  tell live data from a pre-hibernate snapshot. The widget snapshot
  carries generated_at_ms (system time of the last content change),
  widget demand checks the wall clock as well as the monotonic one
  (which pauses across hibernate, so the UI never got its wake), and
  POST /widgets/refresh lets Picket ask for new data — republish and
  camera pumps restart — without opening the full app.

- **Patched 2026-12-24 (desktop v2.7.0):** a Mac's RAM
  gauge showed "--%" in Companion. The native-stats change
  asked the 32-bit Mach entry point for the 64-bit VM
  counters, which it rejects, so RAM came back empty while
  CPU worked. It uses host_statistics64 now.

- **Patched 2026-12-24 (Companion v0.10.0):** Computer
  stats over Mapped/Punch showed a bare "not found" with no
  gauges while sessions connected fine. The delta-stats
  fallback for an older desktop keyed off "404" in the error
  text, but the HS1 rungs threw only the desktop's "not
  found" with no status, so the fallback never fired off
  the LAN route. HS1/relay errors now carry their HTTP
  status, the fallback recognizes a 404 however it's
  phrased, and definitive stats errors are logged by name
  in diagnostics instead of failing silently.

- **Patched 2026-12-24 (desktop v2.7.0, Companion
  v0.10.0):** fixed Computer stats showing "power endpoint
  error (HTTP 404)" with no gauges on the LAN route. The
  delta-stats request carried a JSON body on a GET, and
  Android's HTTP stack silently rewrites GET-with-body to
  POST, which the desktop didn't answer — so the first poll
  worked and every delta poll after it 404ed. Companion now
  sends delta stats as an explicit POST and refetches full
  stats if an older desktop 404s; the desktop answers POST
  stats on every route, plug-association sync works over
  the relay rung too, and power-endpoint requests are
  logged by method/path/status (never the token) so this
  class of failure is provable from diagnostics.

- **Patched 2026-12-24 (desktop v2.7.0):** hidden-tray
  rendering gate. Outside Server mode the dashboard used to
  keep rendering twice a second while hidden in the tray or
  minimized — about 172,800 invisible passes a day. Now an
  off-screen window renders nothing in any mode and wakes on
  a slow 5-second heartbeat (17,280 light passes a day);
  device, thermostat, and car background refresh keep their
  usual rates in the tray, camera decode still suspends
  while nobody is watching and still runs while Picket
  polls, and tray/menu-bar reopen is instant as before.
  Visible behaviour is unchanged. Web and Companion
  v0.10.0 are unchanged.

- **Patched 2026-12-24 (desktop + web v2.7.0):** removed
  the remaining restart deferrals. A detected update now downloads, verifies,
  installs and relaunches right away; the only
  remaining deferral is a fullscreen app (a game), where
  the download/staging still happen silently in the
  background and only the restart waits until fullscreen
  ends. Companion v0.10.0 never had that deferral, so
  its APK is unchanged. Note: a build installed before this
  patch still applies its old deferral to this one
  update — press **Check for updates** / **Update now** to
  install it immediately, after which no deferral applies.

- **Patched 2026-12-24 (desktop v2.7.0, Companion
  v0.10.0):** size and idle-cost optimizations. The Windows
  installer uses solid LZMA compression and the Mac DMG
  uses LZMA (ULMO; mounting needs macOS 10.15+, the app
  already needs 11.0), so both downloads shrink. Companion
  is arm64-only now — the 32-bit/x86 native libraries no
  phone here can load are gone; same signer and version,
  installs over the old build as a normal update. On macOS,
  Computer stats read CPU/RAM/idle from native Mach and
  CoreGraphics counters instead of spawning
  ioreg/top/sysctl/vm_stat every sample (80 process spawns
  a minute while watched down to the wake-assertion check
  cached at about 4 a minute). For Picket, camera frames
  are served as binary JPEG at
  `GET /widgets/camera/frame?id=<id>&seq=<last seq>` —
  an unchanged frame answers 304 with no body — and
  `GET /widgets?frames=none` omits the base64 PNG from the
  snapshot. Plain `GET /widgets` is unchanged, so older
  Picket builds keep working exactly as before.

- **Patched 2026-12-24 (desktop + web v2.7.0, Companion
  v0.10.0):** auto-install audit fixes. Desktop: a landed
  same-version patch is now confirmed on the post-relaunch
  check even when GitHub answers "not modified" — before, it
  could download and reinstall itself in a loop; a staged
  build is never re-downloaded while its install is landing,
  and the automatic retry timer now wakes the app even hidden
  in the tray. Web: a fingerprint recorded for an older
  version no longer reads as a phantom patch, deferral
  retries no longer spend a GitHub check every minute, and a
  dismissed local-file download is offered again. Companion:
  a fresh/hand install of the current version is a baseline,
  not a phantom patch reinstall; a failed download no longer
  arms the re-prompt guard, and size verification is
  fail-closed like the digest already was.

- **Patched 2026-12-24 (desktop + web v2.7.0, Companion
  v0.10.0):** removed the staged-rollout delay. Updates now
  download and install as soon as they are detected on every
  machine and on Companion — no more server-first, 30-minute
  Mac/web, 45-minute Companion, or ~1-hour main-PC wait. The
  quiet-restart deferrals are unchanged: the download,
  verification, and staging still happen silently in the
  background during a fullscreen game (low-priority thread,
  no window or focus steal) and only the restart/swap waits
  until the game ends. Companion still
  uses Android's install confirmation where Android requires
  it — presented automatically as soon as the download
  verifies, on opening and from the hourly background check
  alike, with no in-app press (if Android blocks the prompt from the
  background, a notification is posted and the next opening
  re-presents it; the one tap is Android's). The manual
  Check/Reinstall buttons still bypass the deferrals.

- **Optimization pass.** Asleep computers back off instead of
  being polled on a fixed cadence (manual refresh, wake, and
  network changes still act instantly); stats polling is
  coalesced per computer and sent as changed-fields-only
  deltas; relay frames compress inside their sealed envelope
  when both ends support it; presence publishes on change
  with a 6-hour heartbeat. Wattage/stats sampling is strictly
  on demand — no sensor reads while nobody is looking — and
  NVIDIA stats come from NVML instead of spawning nvidia-smi
  when the driver library is present. Hidden in the tray,
  camera decode and UI timers suspend until the window shows
  or Picket polls; cold start defers plug/backup/update work
  past the first frame. Companion **v0.10.0** alongside: at home
  on Wi-Fi with a computer already proven reachable over LAN,
  the OpenVPN tunnel waits instead of starting on open — any
  LAN failure starts it exactly as before, and away from home
  nothing changes. Companion is also smaller (24.3 MB APK,
  down from 35.3 MB) with display-size camera decode and
  batched writes. Logs are change-only with periodic
  summaries instead of repeating every poll.

## What's new in 2.6.0

- **Patched 2026-12-24 (desktop v2.6.0 Windows):** the
  update restart also defers while another app (game/video)
  is fullscreen in the foreground on Windows.

- **Fully automatic updates.** Homestead and Companion check
  on fresh opening and about hourly while running (tray,
  Server mode, and Companion background included), plus on
  wake/network return — then download, verify, install and
  relaunch with no button press. Same-version patches
  included. Restarts defer out of a fullscreen app;
  rollout is staged
  (server first, main PC ~1 h later); a build that crashes
  on first launch rolls back automatically and is
  quarantined; a small changelog note shows after an
  update. Manual Check/Reinstall buttons remain as an
  override. Companion **v0.9.0** alongside. One admin prompt
  may appear on this first Windows update if the service
  predates the start/stop grant; after that, none.

## What's new in 2.5.0

- **CPU wattage works out of the box.** The 2.4.0 gauge needed
  LibreHardwareMonitor running on Windows and hid entirely on
  Mac. Now the Windows installer bundles the official signed
  **PawnIO** driver (the HVCI-compatible driver
  LibreHardwareMonitor itself uses instead of blocklisted
  WinRing0; GPL-2.0, redistributed unmodified, restricted
  edition — signed modules only) and installs it with one admin
  prompt if it is absent, so CPU package watts are measured
  straight from the processor's own energy counter on Intel
  and AMD. Declining the prompt is fine: the app installs and
  CPU watts hide. If Homestead installed PawnIO, uninstalling
  Homestead removes it; a pre-existing PawnIO is left alone.
  On Apple Silicon Macs, CPU+GPU watts now come from IOReport
  energy counters (the powermetrics data, no root, no helper
  installed; via the MIT-licensed macmon library). Intel iGPU
  board watts still hide — no measured sensor exists — so an
  N100 shows CPU watts only. Still measured numbers only, no
  estimates. Companion **v0.8.2** alongside; update both ends.

- **Patched 2026-12-24 (desktop v2.5.0 Windows + Companion v0.8.2):**
  the wattage row never actually appeared on Windows cards —
  it was nested inside the macOS-only wake-assertions block,
  so the log said "rendered" while nothing composed. The row
  now sits under Disk in every awake computer card (Computers
  tab and Home), the log distinguishes parsed from composed,
  and a layout test guards the row's place. Home no longer
  waits for the slowest asleep computer before showing a
  card: it seeds from recently proven reachability and updates
  as each computer answers, so the most recently used awake
  computer shows even while another sleeps. Wattage total is
  always CPU+GPU from the same payload at both ends — no
  stale sampler totals.

- **Patched 2026-12-24 (desktop v2.5.0 + Companion v0.8.1):**
  GPU-only wattage could hide in Companion — total/max were
  computed in the 3-second sampler from a cloned cache while
  GPU watts arrive on their own 1-second thread, so a payload
  could carry GPU watts with a null total. Total/max are now
  derived at emission on the desktop and again on parse in
  Companion, and both ends log the watts they emit/receive
  (or why the gauge hides) once per change. The gauge max is
  dynamic per machine — GPU power limit plus observed CPU peak
  headroom, expanding when the observed total approaches it,
  session-peak based so it never jitters, 50 W steps; the
  N100 server's CPU-only gauge scales to tens of watts, not
  the desktop's ~450 W. Desktop and Companion show the same
  payload value. Companion v0.8.2 also drops offline/asleep
  computers from the Home tab entirely (no placeholder card;
  Computers tab still lists all). The gauge lives in Companion's Computers
  card with the other gauges; the desktop apps only measure
  and serve the numbers, they do not display them.

## What's new in 2.4.0

- **CPU+GPU wattage gauge.** Computer stats now include
  measured CPU package + GPU board watts — only concrete
  sensor numbers, no estimated allowance and no total-PC
  claim. GPU board power comes from NVIDIA's own reporting;
  CPU package power from Linux RAPL or, on Windows,
  LibreHardwareMonitor/OpenHardwareMonitor WMI if you run
  one (Windows has no driverless CPU package-power API and
  Homestead installs no kernel driver for a gauge; macOS
  powermetrics needs root). A component with no sensor
  hides, and with no sensor at all the gauge hides. Shown
  as another 14-segment gauge in Companion's Computers tab
  and computer-stats widget and in desktop Settings
  → Accounts, scaled from the GPU power limit and
  observed peaks. Sampling stays demand-gated. Companion
  is **v0.8.0** alongside this; update both ends for the
  gauge.

## What's new in 2.3.0

- **Patched 2026-12-22 (desktop v2.3.0 + Companion v0.7.0):**
  car freshness now uses the car's report timestamp, not fetch
  time. Companion never parsed DroneMobile's ISO timestamp, so
  stale cached data (engine-running voltage, unlocked) could
  show as just refreshed; manual/widget Refresh wakes the car
  (skipped if data is under 2 minutes old) and says so when no
  fresh report arrives. Diagnostics log voltage/lock/data age.

- **Patched 2026-12-21 (desktop v2.3.0 + Companion v0.7.0):** new
  flat geometric house icon everywhere — charcoal tile with a
  blue-to-purple roof and warm window. Windows keeps the
  backgroundless artwork (exe, installer, shortcuts, tray;
  shortcuts point at a new Homestead5.ico so Windows drops the
  cached icon), Mac adapts to light/dark/tinted Tahoe appearances
  with the padded tile as the pre-Tahoe fallback and a monochrome
  menu-bar template, Companion uses the same artwork as an adaptive
  icon with a themed monochrome layer, and the web favicon and
  Apple touch icon match.

- **Patched 2026-12-21 (desktop v2.3.0, Windows only):** the
  Windows icon is backgroundless now — just the house artwork on
  transparency, no tile behind it — on the exe, installer,
  shortcuts, and tray. Shortcuts point at a new Homestead4.ico
  beside the exe so Windows drops the cached tile icon, and the
  installer removes the older icon files. Mac, Companion, and
  web icons are unchanged.

- **Patched 2026-12-21 (desktop v2.3.0, Windows + web):** icon
  corners fixed — the new icon's rounded corners now have
  transparent corners instead of flat grey squares on the
  Windows exe, installer, shortcuts, tray, and web favicon.
  Shortcuts point at a new Homestead3.ico beside the exe so
  Windows drops the cached icon. The Mac icon was already
  padded and masked correctly, so the DMG is unchanged.

- **Patched 2026-12-21 (Companion v0.7.0):** the launcher icon
  is a proper Android adaptive icon now — the house artwork sits
  inside the safe zone over a full-bleed dark charcoal background,
  so launchers mask it rounded or round like other apps instead
  of showing the square tile. Legacy and round icons included.

- **Patched 2026-12-21 (desktop v2.3.0 + Companion v0.7.0):**
  Find My Phone reverse channel no longer needs mailbox
  presence to find the desktop: authenticated status/identity/
  registration/stats responses carry the desktop's outside
  candidates, Companion caches them per computer and tries the
  cached mapped/IPv6 route first from 5G with the app closed,
  refreshing the cache on every contact. Presence publishes
  only on real mapped/IPv6 changes, staggered per machine so
  desktops sharing one public address stop tripping ntfy rate
  limits together. Companion update checks throttle at
  30 minutes instead of 6 hours, so same-version patches are
  actually offered. Reverse-channel attempts and results are
  logged on both ends.

- **Patched 2026-12-21 (desktop v2.3.0 + Companion v0.7.0):**
  Find My Phone ring/stop/location no longer depend on a
  mailbox publish. Companion's background listener holds a
  persistent outbound HS1 session to each paired computer and
  the desktop pushes find requests down that channel first;
  the mailbox offer/relay is fallback only, so ntfy rate
  limits cannot starve an urgent ring. Presence publishes far
  less often (only real candidate changes, 10-minute floor),
  tunnel/hotspot addresses are never registered as the LAN
  target, and raw addresses are out of the Find My Phone UI.

- **Patched 2026-12-21 (desktop v2.3.0):** Find My Phone goes
  outside-first when the phone registered over HS1 or the LAN
  address just failed, instead of burning a 4-second timeout on
  a stale LAN address every ring; outside attempts and results
  are logged plainly. Presence rate-limit backoff is capped in
  minutes and no longer starves ring/relay publishes, and a
  rate-limited offer falls through to a direct relay frame.

- **Relay, the last resort.** If LAN, OpenVPN, IPv6, router
  mapping, and hole-punching all fail — symmetric NAT on both
  sides, say — Companion and the desktop exchange sealed,
  padded, authenticated frames through the same encrypted
  rendezvous mailbox (ntfy.sh) that already arranges punch.
  Stats, power controls, and Find My Phone ring/location ride
  it; nothing readable does, and the pairing token never
  leaves the LAN. It is deliberately slow and throttled
  (stats at most every few seconds, strict size and rate
  limits, replay protection), it depends on ntfy.sh being up
  and not rate-limiting, and Test routes labels it plainly
  as the last resort. The desktop answers relay requests
  pre-login through the service, same as direct routes.
  Companion is **v0.7.0** alongside this; both ends must
  update for relay to work. Its OpenVPN auto-connect toggle
  is gone: an imported profile always auto-connects when
  Companion opens, and removing the profile is the off switch.
- Mac menu-bar **Open Homestead** works again: the show
  dispatch resolved its main-queue symbol incorrectly and
  silently never fired, so the window only came back via the
  Dock. Diagnostics now log the tray show path end to end.

## What's new in 2.2.0

- **Outside-network access, built in.** Companion can reach a
  paired computer away from home with nothing extra to install — no
  VPN, no manual port forwarding. It tries routes in order:
  LAN, OpenVPN (if you imported a profile into Companion),
  IPv6 direct, automatic router port mapping
  (PCP/NAT-PMP/UPnP, TCP+UDP 18781 to this machine only,
  removed when you turn it off), NAT hole-punching arranged
  through an encrypted rendezvous mailbox, then the manual
  address if you set one. Outside traffic is encrypted and
  authenticated from the pairing token, which itself never
  leaves the LAN; the mailbox (ntfy.sh) only ever carries
  sealed presence/offers, never stats or commands. It turns on
  once a phone is paired — before that nothing is exposed —
  and Settings → Accounts has the toggle plus a live status
  line. Companion shows which route is in use and Test routes
  reports each rung with the reason it failed. Find My Phone
  ring/location work away from home over the same direct
  connection. Honest limit: if both networks use symmetric
  NAT and there's no IPv6 or router mapping, the direct
  connection can't be established — there's no relay. The
  manual address stays (now encrypted, under Advanced) until
  the automatic routes are proven on cellular.
- Companion is **v0.6.0** alongside this. It can import your
  `.ovpn` profile (Accounts → OpenVPN, inline certs/keys,
  username/password prompt if the profile needs one) and use it
  as the second route in the ladder. The tunnel is
  Companion-only — no other app's traffic enters it — it
  auto-connects when Companion opens, and it disconnects
  shortly after Companion leaves the foreground to save battery
  and free Android's single VPN slot. The profile and
  credentials are stored encrypted on the phone, never in
  backups or logs. Test routes shows the VPN rung with a plain
  reason (no profile, permission needed, connecting, connected,
  authentication failed, server unreachable, another VPN
  active). OpenVPN route uses the OpenVPN3 core (AGPLv3) via
  the tim06 OpenVPN library for Android; source is this repo
  and github.com/OpenVPN/openvpn3.
- **Companion v0.6.0 (2026-12-20):** paired computers can be
  reordered — drag the ⠿ handle on a computer card in the Computers tab;
  the order persists and shows the same in Accounts, and
  selection/tokens are untouched. Route fixes from the first
  cellular field test: the VPN rung field-verified over 5G,
  but stats stayed stale behind it — a VPN failure recorded
  while the tunnel was still connecting cooled the rung down
  for a minute, and polling paid the dead LAN timeout first.
  The last working rung now leads while fresh, a connected
  tunnel clears VPN cooldowns, and Test routes re-polls stats
  immediately. Mapped/Punch attempts made while Companion's
  own tunnel was up were egressing from inside the home LAN
  and hitting the router as a hairpin (refused/timed out);
  public route sockets now bind to the underlying
  Wi-Fi/cellular network so those rungs are tested and used
  from truly outside. Mapped failures read in plain words
  instead of a raw socket dump. Punch names which side's
  symmetric NAT blocks it, and background punch no longer
  blocks polling for the full test window.
- **Patched 2026-12-20 (desktop v2.2.0, Windows + Mac + web):**
  menu-bar Open works again on Mac — tray/menu-bar events are
  now handled off the frame loop like Windows, so Open
  Homestead brings the window back even while it's hidden
  (Dock click and Cmd-Tab already worked). Closing the window
  now always hides Homestead on both platforms — there is no
  setting for it anymore, and a stored off from older versions
  is ignored; the only way to quit is Quit on the
  tray/menu-bar menu (Mac Cmd-Q and Dock Quit just hide it;
  shutdown/restart/logoff still quit normally). Homestead
  also starts minimized/hidden by default now — one Settings
  checkbox, "Start minimized" (unchecked opens maximized; a
  stored choice is kept). Simplifications in the same patch:
  Computer stats (renamed from PC stats everywhere, since a
  Mac can be paired; the tab is Computers now) are always
  shared with paired devices, outside-network access is
  always on once paired (Companion's per-computer switch is
  the off switch), Find My Phone listening is always on once
  paired, keep-logged-in is always on, pairing is QR scan or
  paste code only (upload-screenshot removed), and diagnostics
  copy from one Copy diagnostics button. The manual fallback
  address stays in Advanced until the mapped route passes a
  clean cellular field test. The web edition's wording
  matches — closing a browser tab just closes the page.
  Diagnostics logging and automatic daily backups are always on (no checkboxes), the Weather tile is controlled from the dashboard only, and the stream-gateway fields sit in an Advanced fold. Companion v0.6.0 is patched in place for its share: tabs are Home / Computers / Accounts / Settings (widget catalog lives in Settings), Accounts no longer duplicates the paired-computers list, and the manual fallback address is deleted — the ladder is LAN → VPN → IPv6 → Mapped → Punch, stored fallback values ignored. Companion update downloads bypass the OpenVPN tunnel and go direct over Wi-Fi/cellular at full speed; the tunnel stays up for stats.
- **Patched 2026-12-20 (desktop v2.2.0, Mac):** clicking the
  Dock icon brings Homestead back after closing its window —
  the app stays in the Dock with its running dot and no
  minimized thumbnail, and now a Dock click (or Cmd-Tab back
  to it) reopens the window instead of doing nothing; only
  the menu-bar Open worked before. The menu-bar menu also
  gains the Server mode toggle (Open Homestead / Server mode
  / Quit, checkmark shows the state), and Settings → Accounts
  gains the matching Server mode checkbox on Mac — both run
  the same low-power menu-bar shell behaviour as on Windows.
- **Patched 2026-12-20 (desktop v2.2.0):** UPnP mappings are
  verified against the entry the router actually holds
  (internal client/port/enabled) before being published in
  presence — a stale neighbour-port entry pointing at the
  wrong host no longer advertises as working; NAT-PMP
  internal port is checked too. Find My Phone registration
  keeps a fresh home-LAN address instead of flapping to
  tunnel/carrier addresses reported while away. The service
  bind-retry log is throttled (first failure, then every
  ~5 minutes) with backoff instead of a line every 5 seconds.
- **Patched 2026-12-20 (Companion v0.4.0):** the car status row
  widget renders again — its rebuilt layout used a plain `View`
  divider, which Android widget hosts refuse to inflate, so the
  launcher showed its "tap to open so your widget can refresh"
  placeholder. Widgets also fall back to a tappable tile (and log
  the failure) instead of blanking if an update ever throws.
  DroneMobile sign-in stops hammering: widget updates no longer
  loop into refreshes, polls reuse the cached sign-in token
  instead of re-authenticating every time, a WAF/rate-limit block
  backs off exponentially (15m up to 6h, persisted) with cached
  car data and a "retrying at" note, and a credential rejection
  parks auto sign-in entirely — one "sign-in needs attention"
  state until you sign in again in Accounts, so retries can't
  feed an account lockout. Widget previews no longer use a
  vector drawable (Samsung's picker refused to inflate it:
  "Couldn't add widget"), and the car card's text ellipsizes
  instead of wrapping mid-word at small sizes.
- **Patched 2026-12-20 (desktop v2.2.0 + Companion v0.4.0):**
  route-ladder field fixes. Two Homesteads behind one router
  share a public IP, and Companion keyed UDP sessions by peer
  address alone, so the server's session could be reused for
  the desktop ("answered, but it is a different PC") — sessions
  are now tagged with the PC they authenticated as, crossed
  presence/offers naming another machine are ignored, and the
  punch rung also knocks the known LAN address. The phone's
  LAN candidate carried port 0 and was dropped, so at home the
  desktop could only knock the hairpin address. Desktop STUN
  now refreshes every minute (the query holds the NAT mapping
  open; 30-minute-old candidates pointed at dead mappings)
  and presence heartbeats every 10 minutes. A leftover generic
  "This computer" duplicate now merges when its pairing token
  matches another record, even while asleep. Port mapping got
  harder to refuse: SSDP asks for IGD:1, IGD:2 and the WAN
  services, SOAP uses the gateway's actual service type,
  permanent-lease-only routers (error 725) are retried, a
  failed mapping retries in 30 seconds instead of 5 minutes,
  and the failing step (no SSDP answer, no WAN service, refusal
  code) shows in desktop Settings, in presence, and in
  Companion's Test routes reason. The copyable diagnostics now
  include the Companion service log tail — the outside engine
  runs in the SYSTEM service, so its mapping/presence/punch
  lines were invisible in the GUI log before.

## What's new in 2.1.0

- **Patched 2026-12-20:** Find My Phone registration is shared
  between the desktop and the SYSTEM service, so the widget and
  Settings stop claiming no phone is registered when the service
  received the registration. The Mac reports its real name to
  Companion instead of "This computer", closing the window on
  Mac keeps the app in the Dock with its running dot (no
  minimized thumbnail), and the Reinstall latest button is gone
  (patch detection already offers patched builds). Companion:
  fallback-address Save and Test both routes now pop up success
  or failure with the reason and refuse addresses that don't
  resolve; the header subtitle moved to Settings → About;
  closed-app location pulls work with an honest permission
  state; duplicate PC cards merge by machine identity; GPU
  meters hide on Macs that don't report them; the car strip
  widget spacing is fixed and the 1x1 voltage widget shows the
  car name.

- **Patched 2026-12-19:** the **Companion service** is separate
  from **Server mode** and on by default on Windows (including
  existing installs). The same Homestead.exe runs as a SYSTEM
  service from boot, so Companion status, Computer stats, and
  sleep/hibernate/reboot work before sign-in and after logout
  either way. First launch asks once for admin to install it;
  declining doesn't nag, and Settings → Accounts has the toggle
  plus Install/repair and Check. Server mode (off by default
  everywhere) is only low-power behaviour now: a lightweight
  tray shell at sign-in, closing hides to the tray, and the
  tray menu can open Homestead, toggle Server mode, or quit
  the shell. Background polling pauses while hidden, the
  dashboard is not rendered, and camera/stats stay on demand.
  It never installs or removes the service, and my Startup &
  background choices come back when it turns off.
- **Patched 2026-12-19:** **Find My Phone widget** on the
  dashboard — Ring / Stop / Show location with registration
  status and age, resizable, removable in Edit mode. Companion's
  listener is persistent now: on by default once paired,
  survives the app being closed or swiped away, restarts after
  an OS kill, and Accounts shows battery status with a one-tap
  unrestricted-battery request. Force stop is the one exception
  — Android won't restart any app after that until it's opened.
  Ring/Stop show the phone's actual answer or the exact failure.
- **Patched 2026-12-19:** Companion declutter — no Wake chip on
  a PC that's already awake, no duplicate Wake-on-LAN rows for
  paired computers, GPU model names off the cards (meters stay), car
  card footnote and location parenthetical gone, and the car
  reads just "2022 Honda Accord" instead of repeating itself.
  Removing a paired computer is puzzle-gated, the update prompt pops
  up on Home, and **Test both routes** shows its progress and
  verdict inline in the fallback editor.
- **Patched 2026-12-19:** Companion Widgets cleanup — the tab is
  a compact widget catalog. Wake-on-LAN moved to PCs, Find My
  Phone to Accounts, Updates/Screenshots/Diagnostics to a new
  Settings tab. Thermostat edits stage behind Confirm/Cancel,
  pull-to-refresh refreshes everything on the tab you're on,
  and error banners stay on their own tab.
- **Patched 2026-12-19:** per-computer **Reboot** in Companion's PCs
  tab, puzzle-gated like Hibernate, beside Wake/Hibernate.
  Unsaved work is lost. It works at the Windows lock screen and,
  with the Companion service installed, before sign-in too.
- **Patched 2026-12-19:** no login gate — desktop and web open
  straight to the dashboard, sign-in lives in Settings →
  Accounts, existing sessions untouched. Resideo sign-in is
  browser-only on desktop and Companion (the email/password
  fields no longer worked); your password never enters the app.
  Settings search stays pinned, Accounts is one line per
  account, and the long sections start folded shut.
- **Patched 2026-12-19:** automatic daily layout backups on
  desktop (last 7, restore list and toggle in Settings, on by
  default), closing minimizes to the tray by default, and
  "Share Computer stats" is on by default. A saved explicit off stays
  off in each case.
- **Patched 2026-12-19:** camera panel cleanup — compact header,
  aligned segmented quality/frame-rate controls, uniform
  buttons, web matches, feed contain-fit. Minimizing no longer
  drops the Picket widget camera frame rate, and Stream 1 HD
  reaches the tile/widget at 960x540.
- **Patched 2026-12-19:** Companion Computer stats — Disk active-time
  meter like Task Manager's with read/write rates, most-active
  drive switching without flapping, long-press any stat for the
  top apps using it, integrated GPUs read properly (no more
  --% / "null"), GPU core sampled every second, and a per-computer
  public fallback address with a same-PC route check.
- **Companion v0.3.4 (2026-12-19):** long-press top apps and
  the Disk stat above, plus the clean redesign across Home,
  PCs, Accounts, Widgets, and the home-screen widgets.
- **Companion v0.3.3 (2026-12-19):** multi-PC pairing with no
  cap — every paired computer keeps its own token, stats, and cached
  state; the Computers tab polls the selected PC every second and
  the rest every 5. All widget functionality is in the app,
  organized by tab. Existing single pairing migrates on its own.
- **Companion v0.3.2 (2026-12-19):** Computer stats get their own tab
  — live CPU/GPU/RAM gauges polling every second while open,
  reading the desktop's Share Computer stats state live.
- **Companion v0.3.1 (2026-12-19):** pairing can upload a
  screenshot of the desktop QR code instead of scanning it live.
- **Patched 2026-12-19:** pairing fixes — the desktop shows the
  actual pairing code with a Copy button, screenshot upload
  reads the image once, Android LAN cleartext is allowed for
  pairing/Find My Phone (cloud stays HTTPS), and pairing asks
  once for the Windows Firewall rule instead of timing out
  silently on Wi-Fi and VPN alike.
- **Patched 2026-12-19:** Companion reliability — DroneMobile
  sign-in no longer reads "expired" right after signing in,
  VRAM has its own meter, the jump-start warning cross-checks
  outside temperature at the phone's location (manual Car
  location override available), and the update system verifies
  SHA-256, scans the whole release list, and re-offers a patch
  if the installer was cancelled.
- More brands in Settings → Accounts: Philips Hue, TP-Link
  Kasa, Belkin Wemo, and ecobee. Untested — I don't own this
  hardware, so I can't officially support it.

## What's new in 2.0.14

- **Patched 2026-12-19:** QR pairing now confirms itself on both
  ends — the phone vibrates (two short pulses for success, three
  longer buzzes for failure) and pops up a checklist of everything
  connected with actual values (accounts, thermostat, weather,
  intervals, theme, Wake-on-LAN machine, PC power, Find My Phone,
  Computer stats opt-in state), and the desktop pops up the same list
  plus whether the phone registered for Find My Phone. Companion
  also follows the Android system light/dark theme (dark is OLED
  true black), and the Computer stats card now lives in the Widgets tab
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
  (the four app tabs as full scrolling captures to Downloads/HomesteadCompanion). Patched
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

The installer bundles `ffmpeg.exe`, which is not committed to the repo. CI fetches it automatically; for a local installer build, download the pinned [FFmpeg 7.1.1 essentials build](https://github.com/GyanD/codexffmpeg/releases/download/7.1.1/ffmpeg-7.1.1-essentials_build.zip) (SHA-256 `04861d3339c5ebe38b56c19a15cf2c0cc97f5de4fa8910e4d47e5e6404e4a2d4`) and put its `bin/ffmpeg.exe` at `assets/ffmpeg.exe` before running `makensis`.

Settings live at `%APPDATA%\Homestead\config.json` on Windows. The shared design rules for all editions are in [DESIGN.md](DESIGN.md), and the web edition is `web/Homestead.html`.

## Donations

Homestead is free and open source, and it will stay that way. If it helped and you want to say thanks: [Venmo @Shawn-Rodis](https://venmo.com/u/Shawn-Rodis) or [Cash App $ShawnRodis](https://cash.app/$ShawnRodis). Completely optional.

## License

GPL-3.0. See [LICENSE](LICENSE). Copyright (c) 2026 Shawn Rodis.
