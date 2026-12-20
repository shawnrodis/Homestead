# Homestead Companion (Android)

A small widgets app for the two things the official apps don't
widget: my thermostat (Resideo Connect), my car (DroneMobile —
battery voltage especially), and my PC (Wake-on-LAN, stats,
Find My Phone). Smart Life/Tapo already cover lights
and cameras on mobile, so this deliberately doesn't.

Widgets, styled like the desktop tiles:

- **Car voltage 1×1** — battery voltage with the segmented gauge
- **Thermostat 1×1** — indoor temp, setpoint −/+
- **Car status row (4×1)** — car diagram, voltage, lock/engine/doors/trunk
- **Thermostat row (4×1)** — temp, gauge, mode, setpoint −/+
- **Car card (4×2)** — voltage, cabin temp, status, and the
  puzzle-gated Lock/Unlock/Start/Stop/Trunk controls
- **Thermostat card (3×2)** — mode buttons and setpoint
- **Wake-on-LAN 1×1** — one-tap magic packet to a PC/server;
  placing it asks which machine it wakes (name + MAC, optional
  IP/host and UDP port). Add several machines in the Widgets
  tab and give each its own button. Needs Wake-on-LAN enabled
  on the target and the phone on the same network. Linked to
  the paired desktop it shows awake (green) vs asleep, confirms
  wakes via desktop Homestead, and tapping while awake offers
  puzzle-gated hibernate (primary) / sleep.
- **PC stats row (4×1)** — CPU/GPU/RAM gauges from desktop
  Homestead. Widget refresh is Android-paced (~30 min); the
  Home and Widgets-tab cards poll every 3 seconds for the live
  view. PC stats are on by default on the desktop (toggle in
  Settings → Accounts); the
  card says so plainly while off.

Find My Phone (Widgets tab): with listening on, desktop
Homestead can ring this phone at alarm volume + vibrate +
flash (through silent; DND bypass if you grant
notification-policy access — the app guides you), stop it,
and ask for GPS location over the LAN. Listening runs a
foreground service with a permanent notification.

The app itself is just sign-in and settings. Widgets refresh from
cached cloud state about every 30 minutes; they never wake the car
on their own (DroneMobile counts cellular wakes against a monthly
allowance) — tap ↻ for a cached refresh, or use Wake in the app.

Pairing: on desktop, Settings → Accounts → Pair phone, then scan
the QR code here (Accounts tab). That brings over account emails
and settings over your Wi-Fi — no passwords or sessions; sign in
to each account on the phone. The phone vibrates on the result
(two short pulses = paired, three longer buzzes = failed) and
shows a checklist of everything connected; the desktop shows the
same list plus phone registration.

Theme follows the Android system light/dark setting; dark is
OLED true black.

Updates: the app checks GitHub on open (once a day) and offers the
new APK in-app, same as desktop. Companion releases are tagged
`companion-vX.Y.Z` (prereleases, so the desktop updater never sees
them) and version independently of desktop.

Build: `./gradlew :app:assembleRelease` (JDK 17, Android SDK 35).
