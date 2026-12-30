# Homestead Companion (Android)

My phone companion for Homestead: the things the official apps
don't widget. Thermostat (Resideo Connect), car (DroneMobile —
battery voltage especially), and my PCs (live stats, Wake,
Hibernate, Reboot, Find My Phone). Smart Life/Tapo already cover
lights and cameras on mobile, so this deliberately doesn't.

Tabs: **Home** (thermostat + car + most recently used PC), **PCs** (every
paired computer, Wake-on-LAN machines), **Accounts** (pairing,
sign-ins, OpenVPN, Find My Phone), **Widgets** (widget catalog),
**Settings** (updates, screenshots, diagnostics). Pull down on
any tab to refresh everything on it.

PCs: pair as many desktops as you like, no cap. Each keeps its
own token and stats on/off state. Home and the Computer
stats widget automatically follow the computer you used most
recently (keyboard/mouse/trackpad activity reported by each
desktop; no Select button). That computer polls every second
on the Computers tab, the rest every 5 while reachable. A
computer that cannot be reached shows only "Offline / asleep"
— its last stats are not kept on the card or widget — and its
polling backs off exponentially instead of hammering every
route (30 s doubling to a 2-minute cap in the foreground,
15 minutes in the background; pull-to-refresh, Wake, test
routes, network changes, and fresh presence reset it
instantly). Relay rate limits (HTTP 429) honor Retry-After,
and the Find My Phone mailbox listener backs off
exponentially. Stats polls from Home, PCs, and widgets are
coalesced into one request per computer and travel as
changed-fields-only deltas after the first full snapshot;
relay frames compress inside their sealed envelope when the
desktop supports it. On home Wi-Fi with a computer already
proven reachable over LAN, the OpenVPN tunnel waits instead
of starting on open — any LAN failure starts it exactly as
before, and away from home nothing changes. Stats are CPU, GPU core,
VRAM, RAM, and Disk (active-time % like Task Manager, with
read/write rates; the card follows the most active drive).
Long-press any stat for the top apps using it on that PC.
PCs are sorted alphabetically by name, and Accounts lists
them the same way. A Mac card also has "Keeping this Mac
awake": the sleep-preventing processes from
`pmset -g assertions`, with assertion type and age. Desktop
Homestead shows the same list in Settings → Accounts on Mac.
Wake/Hibernate/Sleep/Reboot and removing a PC are puzzle-gated.
A PC can carry a public fallback address for when the LAN one is
unreachable, with **Test both routes** to confirm both reach the
same computer. Saving validates the address (syntax and DNS —
a name that doesn't resolve is refused, with the reason in a
popup), and the route test pops its verdict up too. PCs are
matched by the desktop's stable machine identity, so re-pairing
the same computer (a Mac pairs as "This computer" until its real
hostname is known) updates its card instead of duplicating it;
duplicates merge on refresh, keeping tokens, fallback address,
and Wake-on-LAN targets. GPU/VRAM meters hide on PCs that don't
report them (Mac) instead of showing --%. That endpoint is plain HTTP, so a forwarded port
is exposed and unencrypted — a VPN is safer where possible.

Routes to a paired computer, in order: LAN, OpenVPN, IPv6 direct,
automatic router port mapping, NAT hole-punching, then Relay —
sealed frames through the encrypted rendezvous mailbox as a
last resort when every direct route fails. Relay is throttled
and depends on ntfy.sh availability and rate limits. The Computers tab shows the route in
use and Test routes reports each rung with the reason it
failed. The last working route leads while fresh, and the
public rungs (IPv6/mapped/punch/manual) bind to the underlying
Wi-Fi/cellular network so Companion's own tunnel doesn't turn
them into hairpin attempts from inside the house.

OpenVPN (Accounts tab): import your `.ovpn` file — inline
certificates/keys supported, username/password prompt if the
profile needs one — or paste a profile. Show/replace/remove
the profile and update or clear its credentials there. The
tunnel carries only Companion's own traffic; no other app is
affected. It auto-connects when Companion opens (no toggle;
removing the profile is the off switch) and disconnects shortly after Companion leaves the
foreground, which saves battery and frees Android's single
VPN slot — Android allows one VPN at a time, so this can
replace another VPN and another VPN can replace this, and
Companion says so plainly instead of failing silently. The
profile and credentials are stored encrypted on the phone,
never in backups or logs. Find My Phone's listener and
mailbox keep working with the tunnel down; over the VPN rung
it needs the tunnel up, normally while Companion is open.
Uses the OpenVPN3 core (AGPLv3) via the tim06 OpenVPN library
for Android.

Widgets, styled like the desktop tiles:

- **Car voltage 1x1** — car name, battery voltage, segmented gauge
- **Thermostat 1x1** — indoor temp, setpoint -/+
- **Car status row (4x1)** — car diagram, voltage, lock/engine/doors/trunk
- **Thermostat row (4x1)** — temp, gauge, mode, setpoint -/+
- **Car card (4x2)** — voltage, cabin temp, status, and the
  puzzle-gated Lock/Unlock/Start/Stop/Trunk controls
- **Thermostat card (3x2)** — mode buttons and setpoint
- **Wake-on-LAN 1x1** — one-tap magic packet; placing it asks
  which machine it wakes. Needs Wake-on-LAN enabled on the
  target and the phone on the same network. Linked to a paired
  desktop it shows awake vs asleep, and tapping while awake
  offers puzzle-gated hibernate/sleep.
- **Computer stats row (4x1)** — CPU/GPU/VRAM/RAM/Disk gauges from
  desktop Homestead. Widget refresh is Android-paced (~30 min);
  the app polls live. Computer stats are on by default on the desktop
  (toggle in Settings → Accounts there).

Widgets refresh from cached state and never wake the car on
their own — DroneMobile counts cellular wakes against a monthly
allowance. Thermostat edits in the app stage first and only
apply on Confirm; widget taps apply right away. At or below
11.0 V the car card warns it likely needs a jump start, checked
against the outside temperature where the car is (phone location
by default, manual override on the card).

Find My Phone (Accounts tab): on by default once paired, the
listener stays up in the background so desktop Homestead can
ring this phone at alarm volume + vibrate + flash through
silent (DND bypass if you grant notification-policy access),
stop it, and ask for GPS location over the LAN (allow location
"all the time" in Accounts for pulls while the app is closed;
failures say exactly which of permission / device location /
no-fix-yet it was). It survives the
app being closed or swiped away; force stop is the one
exception, since Android won't restart any app after that until
it's opened again. Accounts shows battery status with a one-tap
unrestricted-battery request.

Pairing: on desktop, Settings → Accounts → Pair phone, then scan
the QR code here, upload a screenshot of it, or paste the code.
That brings over account emails and settings over your Wi-Fi —
no passwords or sessions; sign in to each account on the phone.
Resideo sign-in is browser-only: sign in on Resideo's own page
and paste the redirect back, so your password never enters the
app.

Theme follows the Android system light/dark setting; dark is
OLED true black.

Updates: the app checks GitHub on every opening, with no
throttle, and shows the update banner (plus a popup on Home)
when a new or patched build is available. Later hides it only
until the next opening. Downloads are verified by SHA-256
before install. Companion releases are tagged
`companion-vX.Y.Z` as full releases, never prereleases (the
desktop updater skips them by tag prefix) and version
independently of desktop.

Build: `./gradlew :app:assembleRelease` (JDK 17, Android SDK 35).
