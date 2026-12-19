# Homestead Companion (Android)

A small widgets app for the two things the official apps don't
widget: my thermostat (Resideo Connect) and my car (DroneMobile —
battery voltage especially). Smart Life/Tapo already cover lights
and cameras on mobile, so this deliberately doesn't.

Widgets, styled like the desktop tiles:

- **Car voltage 1×1** — battery voltage with the segmented gauge
- **Thermostat 1×1** — indoor temp, setpoint −/+
- **Car status row (4×1)** — car diagram, voltage, lock/engine/doors/trunk
- **Thermostat row (4×1)** — temp, gauge, mode, setpoint −/+
- **Car card (4×2)** — voltage, cabin temp, status, and the
  puzzle-gated Lock/Unlock/Start/Stop/Trunk controls
- **Thermostat card (3×2)** — mode buttons and setpoint

The app itself is just sign-in and settings. Widgets refresh from
cached cloud state about every 30 minutes; they never wake the car
on their own (DroneMobile counts cellular wakes against a monthly
allowance) — tap ↻ for a cached refresh, or use Wake in the app.

Pairing: on desktop, Settings → Accounts → Pair phone, then scan
the QR code here (Accounts tab). That brings over account emails
and settings over your Wi-Fi — no passwords or sessions; sign in
to each account on the phone.

Updates: the app checks GitHub on open (once a day) and offers the
new APK in-app, same as desktop. Companion releases are tagged
`companion-vX.Y.Z` (prereleases, so the desktop updater never sees
them) and version independently of desktop.

Build: `./gradlew :app:assembleRelease` (JDK 17, Android SDK 35).
