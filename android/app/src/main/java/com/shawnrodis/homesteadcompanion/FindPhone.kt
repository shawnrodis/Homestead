package com.shawnrodis.homesteadcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.app.Service
import android.content.Context
import android.content.Intent
import android.hardware.camera2.CameraManager
import android.media.AudioAttributes
import android.media.AudioManager
import android.media.MediaPlayer
import android.media.RingtoneManager
import android.net.Uri
import android.os.Build
import android.os.IBinder
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.ServerSocket
import java.net.Socket
import kotlin.concurrent.thread

/** Find My Phone: desktop Homestead (Settings → Accounts → Find my
 *  phone) sends a token-authorized LAN request; the phone rings at
 *  alarm volume (bypasses silent/DND where the OS permits alarm
 *  stream), vibrates, and flashes the torch until stopped from the
 *  notification, the app, or desktop.
 *
 *  Listening needs a foreground service (Android kills background
 *  servers), toggled in the Widgets tab. The phone registers its
 *  LAN address with the paired desktop so desktop knows where to
 *  send the ring. Same token as the power endpoint. */
object FindPhone {
    const val PORT = 18782
    @Volatile var appContext: Context? = null

    /** Live ring state, read by the in-app full-screen Stop
     *  overlay (MainActivity polls it). The service is the
     *  only writer. */
    @Volatile var isRinging: Boolean = false

    /** When the Stop overlay last actually composed. The ring
     *  service compares this against ring start to prove the
     *  full-screen/direct launch landed — startActivity() does
     *  not throw when background-activity-launch rules silently
     *  swallow it, and a downgraded full-screen intent posts a
     *  shade notification without launching anything. */
    @Volatile var stopScreenShownAtMs: Long = 0

    /** Always ON once paired (no toggle; a stored off from older
     *  versions is ignored). Only Force stop stops it, until
     *  Companion is opened again. */
    fun isListening(ctx: Context): Boolean =
        Pcs.list(ctx).isNotEmpty()

    fun batteryExempt(ctx: Context): Boolean {
        val pm = ctx.getSystemService(Context.POWER_SERVICE) as android.os.PowerManager
        return pm.isIgnoringBatteryOptimizations(ctx.packageName)
    }

    /** One-tap system dialog for unrestricted battery. Without it
     *  Samsung/Android may defer or kill the listener in Doze. */
    fun openBatterySettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(
                    android.provider.Settings.ACTION_REQUEST_IGNORE_BATTERY_OPTIMIZATIONS,
                    android.net.Uri.parse("package:${ctx.packageName}"),
                ).addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_IGNORE_BATTERY_OPTIMIZATION_SETTINGS)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    /** Watchdog restart after swipe-away / OS kill. Force-stop is
     *  the one case Android will not let any app recover from
     *  until the user opens it again. */
    fun scheduleRestart(ctx: Context, delayMs: Long = 1_000) {
        if (!isListening(ctx)) return
        try {
            val am = ctx.getSystemService(Context.ALARM_SERVICE) as android.app.AlarmManager
            val pi = PendingIntent.getBroadcast(
                ctx, 18783,
                Intent(ctx, FindPhoneBootReceiver::class.java)
                    .setAction("com.shawnrodis.homesteadcompanion.RESTART_FIND_PHONE"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            am.setAndAllowWhileIdle(
                android.app.AlarmManager.RTC_WAKEUP,
                System.currentTimeMillis() + delayMs, pi,
            )
            DiagLog.log(ctx, "find-phone: watchdog restart scheduled in ${delayMs}ms")
        } catch (e: Exception) {
            DiagLog.log(ctx, "find-phone: watchdog schedule FAILED ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    fun setListening(ctx: Context, on: Boolean) {
        Store(ctx).put("find_listening", if (on) "1" else "0")
        if (on) ensureListening(ctx)
        else ctx.stopService(Intent(ctx, FindPhoneService::class.java))
    }

    /** (Re)start the listener if it should be on. Android kills the
     *  foreground service on every app update and reboot, and the
     *  listening flag alone does not bring it back — that left Ring
     *  connecting to a dead port while the toggle still said
     *  Listening. Called on app open, boot, and package replace.
     *  Returns an error line, or null. */
    fun ensureListening(ctx: Context, registerToo: Boolean = true): String? {
        appContext = ctx.applicationContext
        if (!isListening(ctx)) return null
        return try {
            val intent = Intent(ctx, FindPhoneService::class.java)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
            else ctx.startService(intent)
            DiagLog.log(ctx, "find-phone: listener (re)started")
            if (registerToo) thread { register(ctx) }
            null
        } catch (e: Exception) {
            DiagLog.log(ctx, "find-phone: listener start FAILED ${e.javaClass.simpleName}: ${e.message}")
            "Find My Phone listener could not start (${e.javaClass.simpleName}) — open Companion to retry."
        }
    }

    /** Tell every paired desktop where this phone listens, so
     *  Ring works from any of them. Registration rides the
     *  route ladder (LAN first, outside HS1 when away), which
     *  also proves pairing to the desktop and arms its
     *  outside access. Blocking. Null if at least one PC
     *  registered; otherwise the failure. */
    fun register(ctx: Context): String? {
        appContext = ctx.applicationContext
        val pcs = Pcs.list(ctx)
        if (pcs.isEmpty()) return "Pair with desktop first (Accounts tab)."
        // Stable registration address: the current Wi-Fi LAN
        // address, else the last one seen. Away from home the
        // only addresses on offer are the VPN tunnel, carrier
        // 464XLAT and the like — registering those flapped the
        // desktop's record between networks and stranded Ring.
        val host = lanIp()?.also { Store(ctx).put("find_phone_lan_host", it) }
            ?: Store(ctx).get("find_phone_lan_host")
            ?: return "No LAN address — connect to Wi-Fi."
        var ok = 0
        var lastError: String? = null
        for (pc in pcs) {
            try {
                Power.call(ctx, "POST", "/power/register-phone", timeoutMs = 5000,
                    pc = pc,
                    body = org.json.JSONObject().put("host", host).put("port", PORT)
                        .put("_peer", Power.peerJson())
                        .put("caps", org.json.JSONArray().put(RelayCodec.CAPABILITY)))
                DiagLog.log(ctx, "find-phone: registered $host:$PORT with ${pc.name} " +
                    "via ${Power.lastRouteLabel(pc) ?: "?"}")
                ok++
            } catch (e: Exception) {
                DiagLog.log(ctx, "find-phone: register with ${pc.name} failed — ${e.message}")
                lastError = "Could not reach ${pc.name} to register — is Homestead running?"
            }
        }
        return if (ok > 0) null else lastError
    }

    /** DND bypass needs notification-policy access, granted by the
     *  user in system settings (apps cannot grant it themselves). */
    fun dndAccessGranted(ctx: Context): Boolean {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.isNotificationPolicyAccessGranted
    }

    fun openDndSettings(ctx: Context) {
        ctx.startActivity(
            Intent(android.provider.Settings.ACTION_NOTIFICATION_POLICY_ACCESS_SETTINGS)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
        )
    }

    /** Android 14+: USE_FULL_SCREEN_INTENT is auto-granted only
     *  to calling/alarm apps. Everyone else needs a user grant,
     *  without which the ring's full-screen intent silently
     *  downgrades to a heads-up notification — which DND then
     *  suppresses, leaving a ringing phone with no visible
     *  Stop button anywhere (field report 2026-12-27). */
    fun canUseFullScreenIntent(ctx: Context): Boolean {
        if (Build.VERSION.SDK_INT < 34) return true
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.canUseFullScreenIntent()
    }

    fun openFullScreenSettings(ctx: Context) {
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                ctx.startActivity(
                    Intent(android.provider.Settings.ACTION_MANAGE_APP_USE_FULL_SCREEN_INTENT,
                        android.net.Uri.parse("package:${ctx.packageName}"))
                        .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                )
                return
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "find-phone: full-screen settings open failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
        openNotificationSettings(ctx)
    }

    /** "Display over other apps". Needed for the unlocked case:
     *  Android only fires a full-screen intent as a full-screen
     *  launch when the screen is off/locked; screen on and
     *  unlocked it downgrades to heads-up/shade by design
     *  (field report 2026-12-28: shade yes, pop-up no, grant
     *  held). The fallback is starting the Stop activity
     *  directly, and background-activity-launch rules silently
     *  block that from a background service unless the app
     *  holds this grant (one of the BAL exemptions). */
    fun canDrawOverlays(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 23 ||
            android.provider.Settings.canDrawOverlays(ctx)

    fun openOverlaySettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_MANAGE_OVERLAY_PERMISSION,
                    android.net.Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            DiagLog.log(ctx, "find-phone: overlay settings open failed " +
                "${e.javaClass.simpleName}: ${e.message}")
            openNotificationSettings(ctx)
        }
    }

    fun notificationsEnabled(ctx: Context): Boolean {
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        return nm.areNotificationsEnabled()
    }

    fun postNotificationsGranted(ctx: Context): Boolean =
        Build.VERSION.SDK_INT < 33 ||
            ctx.checkSelfPermission(android.Manifest.permission.POST_NOTIFICATIONS) ==
                android.content.pm.PackageManager.PERMISSION_GRANTED

    fun openNotificationSettings(ctx: Context) {
        try {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_APP_NOTIFICATION_SETTINGS)
                    .putExtra(android.provider.Settings.EXTRA_APP_PACKAGE, ctx.packageName)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        } catch (e: Exception) {
            ctx.startActivity(
                Intent(android.provider.Settings.ACTION_APPLICATION_DETAILS_SETTINGS,
                    android.net.Uri.parse("package:${ctx.packageName}"))
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
        }
    }

    // ---- Ring sound choice (Settings → Find My Phone) ----
    // Picked in the system ringtone/alarm picker, or a custom
    // audio file via OpenDocument with a persisted read grant.
    // Only the URI + display title are stored; logs name the
    // title only, never the URI/path (a custom file's path is
    // the user's business, and exception messages can carry it,
    // so ring-sound failures log the exception class only).
    // No choice stored = default alarm, the original behavior.
    private const val RING_URI_KEY = "find_ring_uri"
    private const val RING_TITLE_KEY = "find_ring_title"
    private const val RING_KIND_KEY = "find_ring_kind"
    const val RING_KIND_SYSTEM = "system"
    const val RING_KIND_CUSTOM = "custom"

    fun defaultRingUri(): Uri? =
        RingtoneManager.getDefaultUri(RingtoneManager.TYPE_ALARM)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_RINGTONE)
            ?: RingtoneManager.getDefaultUri(RingtoneManager.TYPE_NOTIFICATION)

    /** Stored choice URI, or null for the default alarm. */
    fun ringUri(ctx: Context): Uri? =
        Store(ctx).get(RING_URI_KEY)?.takeIf { it.isNotBlank() }
            ?.let { try { Uri.parse(it) } catch (e: Exception) { null } }

    /** "system", "custom", or null when on the default alarm. */
    fun ringKind(ctx: Context): String? =
        if (ringUri(ctx) == null) null else Store(ctx).get(RING_KIND_KEY)

    /** Display title of the current choice, for UI + logs. */
    fun ringTitle(ctx: Context): String {
        val stored = Store(ctx).get(RING_TITLE_KEY)?.takeIf { it.isNotBlank() }
        if (ringUri(ctx) != null && stored != null) return stored
        if (ringUri(ctx) != null) return titleForUri(ctx, ringUri(ctx)!!, "Chosen sound")
        val def = defaultRingUri()?.let { titleForUri(ctx, it, "") }
        return if (def.isNullOrBlank()) "Default alarm" else "Default alarm ($def)"
    }

    /** Human title for a sound URI: ringtone title, else the
     *  document display name, else [fallback]. Never returns a
     *  URI or path — a title that looks like one is refused. */
    fun titleForUri(ctx: Context, uri: Uri, fallback: String): String {
        fun clean(s: String?): String? = s?.trim()
            ?.takeIf { it.isNotBlank() && !it.contains("://") }
            ?.substringAfterLast('/')
            ?.takeIf { it.isNotBlank() }
        try {
            clean(RingtoneManager.getRingtone(ctx, uri)?.getTitle(ctx))
                ?.let { return it }
        } catch (e: Exception) {}
        try {
            ctx.contentResolver.query(
                uri, arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                null, null, null,
            )?.use { cursor ->
                if (cursor.moveToFirst()) clean(cursor.getString(0))?.let { return it }
            }
        } catch (e: Exception) {}
        return fallback
    }

    /** Save a picked sound (null URI = back to default alarm).
     *  Replacing/clearing a custom file releases its persisted
     *  read grant so grants do not pile up. */
    fun setRingChoice(ctx: Context, uri: Uri?, title: String, kind: String?) {
        val store = Store(ctx)
        val oldUri = ringUri(ctx)
        val oldKind = store.get(RING_KIND_KEY)
        if (oldKind == RING_KIND_CUSTOM && oldUri != null && oldUri != uri) {
            try {
                ctx.contentResolver.releasePersistableUriPermission(
                    oldUri, Intent.FLAG_GRANT_READ_URI_PERMISSION)
            } catch (e: Exception) {}
        }
        store.put(RING_URI_KEY, uri?.toString())
        store.put(RING_TITLE_KEY, if (uri == null) null else title)
        store.put(RING_KIND_KEY, if (uri == null) null else kind)
        DiagLog.log(ctx, "find-phone: ring sound set kind=${kind ?: "default"} " +
            "title='${if (uri == null) ringTitle(ctx) else title}'")
    }

    private fun preparePlayer(ctx: Context, uri: Uri, loop: Boolean): MediaPlayer {
        val player = MediaPlayer()
        try {
            player.setAudioAttributes(
                AudioAttributes.Builder()
                    .setUsage(AudioAttributes.USAGE_ALARM)
                    .setContentType(AudioAttributes.CONTENT_TYPE_SONIFICATION)
                    .build())
            player.setDataSource(ctx, uri)
            player.isLooping = loop
            // Synchronous prepare: a missing/unreadable/corrupt
            // choice throws here, where the caller can fall back
            // to the default alarm instead of ringing silently.
            player.prepare()
            return player
        } catch (e: Exception) {
            try { player.release() } catch (_: Exception) {}
            throw e
        }
    }

    private fun playUri(ctx: Context, uri: Uri, loop: Boolean): MediaPlayer =
        preparePlayer(ctx, uri, loop).apply { start() }

    /** Pick-time check for a custom file: prepares (without
     *  playing) so an unreadable/corrupt pick is refused up
     *  front instead of only failing at ring time. Blocking —
     *  call off the main thread. */
    fun canPlay(ctx: Context, uri: Uri): Boolean = try {
        preparePlayer(ctx, uri, loop = false).release()
        true
    } catch (e: Exception) {
        DiagLog.log(ctx, "find-phone: picked sound title=" +
            "'${titleForUri(ctx, uri, "Custom audio")}' cannot play " +
            "(${e.javaClass.simpleName})")
        false
    }

    /** Start the ring sound, looping on the alarm stream (the
     *  caller has already raised alarm volume / lifted DND).
     *  A stored choice that is missing or unreadable falls back
     *  to the default alarm — a silent ring is the one outcome
     *  Find My Phone must never produce. Null only if even the
     *  default cannot play. */
    fun startRingSound(ctx: Context): MediaPlayer? =
        startChosenOrDefault(ctx, loop = true, what = "ring").first

    /** One-shot preview of the current choice at the current
     *  alarm volume (volume is NOT raised for a preview).
     *  Returns the player plus a note when it fell back to the
     *  default or could not play at all. Caller stops/releases. */
    fun startPreview(ctx: Context): Pair<MediaPlayer?, String?> =
        startChosenOrDefault(ctx, loop = false, what = "preview")

    private fun startChosenOrDefault(
        ctx: Context, loop: Boolean, what: String,
    ): Pair<MediaPlayer?, String?> {
        val chosen = ringUri(ctx)
        if (chosen != null) {
            val title = ringTitle(ctx)
            try {
                val player = playUri(ctx, chosen, loop)
                DiagLog.log(ctx, "find-phone: $what sound playing " +
                    "kind=${ringKind(ctx)} title='$title'")
                return player to null
            } catch (e: Exception) {
                DiagLog.log(ctx, "find-phone: $what sound title='$title' " +
                    "unreadable (${e.javaClass.simpleName}) — " +
                    "falling back to default alarm")
                val fallback = playDefault(ctx, loop, what)
                return fallback to if (fallback != null)
                    "Chosen sound could not be read — using the default alarm."
                else "Chosen sound could not be read, and the default alarm failed too."
            }
        }
        val player = playDefault(ctx, loop, what)
        return player to if (player == null) "Default alarm could not play." else null
    }

    private fun playDefault(ctx: Context, loop: Boolean, what: String): MediaPlayer? {
        val uri = defaultRingUri() ?: run {
            DiagLog.log(ctx, "find-phone: $what sound NULL (no default alarm/ringtone URI)")
            return null
        }
        return try {
            val player = playUri(ctx, uri, loop)
            DiagLog.log(ctx, "find-phone: $what sound playing " +
                "kind=default title='${titleForUri(ctx, uri, "Default alarm")}'")
            player
        } catch (e: Exception) {
            DiagLog.log(ctx, "find-phone: $what default alarm failed " +
                "(${e.javaClass.simpleName})")
            null
        }
    }

    /** Ring channel ids, oldest first. A channel whose importance
     *  the user (or a system restore) lowered below HIGH, or whose
     *  DND bypass was switched off, can never be raised again by
     *  the app — Android keeps the user's channel settings — so
     *  the ring migrates to the next fresh id instead of staying
     *  buried. First existing healthy channel wins; otherwise the
     *  first id that does not exist yet. */
    val RING_CHANNEL_IDS = listOf(
        "find_phone_ring", "find_phone_ring_v2", "find_phone_ring_v3",
        "find_phone_ring_v4", "find_phone_ring_v5",
    )

    private fun ringChannelHealthy(ctx: Context, ch: NotificationChannel): Boolean {
        if (ch.importance < NotificationManager.IMPORTANCE_HIGH) return false
        // Bypass only counts when policy access is held; without
        // the grant Android reports canBypassDnd=false even on a
        // fresh channel, and migrating would churn ids forever.
        if (dndAccessGranted(ctx) && !ch.canBypassDnd()) return false
        return true
    }

    /** The ring channel to post on, creating it (HIGH, bypass
     *  DND) when it does not exist yet. Logs a migration. */
    fun ensureRingChannel(ctx: Context): String {
        if (Build.VERSION.SDK_INT < 26) return RING_CHANNEL_IDS[0]
        val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
        for (id in RING_CHANNEL_IDS) {
            val ch = nm.getNotificationChannel(id)
            if (ch == null) {
                nm.createNotificationChannel(
                    NotificationChannel(id, "Find My Phone ring",
                        NotificationManager.IMPORTANCE_HIGH)
                        .apply { setBypassDnd(true) }
                )
                if (id != RING_CHANNEL_IDS[0]) {
                    DiagLog.log(ctx, "find-phone: ring channel migrated to $id " +
                        "(older channel importance lowered or DND bypass off)")
                }
                return id
            }
            if (ringChannelHealthy(ctx, ch)) return id
        }
        return RING_CHANNEL_IDS.last()
    }

    /** One line naming every state that can suppress the ring
     *  alert, logged at service start and at ring start so a
     *  Send-log after a silent ring says exactly which gate
     *  closed (and which build rang). */
    fun logAlertState(ctx: Context, phase: String) {
        try {
            val nm = ctx.getSystemService(Context.NOTIFICATION_SERVICE) as NotificationManager
            val channelId = ensureRingChannel(ctx)
            val ch = if (Build.VERSION.SDK_INT >= 26)
                nm.getNotificationChannel(channelId) else null
            val pm = ctx.getSystemService(Context.POWER_SERVICE)
                as android.os.PowerManager
            val km = ctx.getSystemService(Context.KEYGUARD_SERVICE)
                as android.app.KeyguardManager
            DiagLog.log(ctx, "find-phone: alert-state phase=$phase " +
                "version=${Updater.VERSION} code=${BuildConfig.VERSION_CODE} " +
                "sdk=${Build.VERSION.SDK_INT} " +
                "dndFilter=${nm.currentInterruptionFilter} " +
                "policyAccess=${nm.isNotificationPolicyAccessGranted} " +
                "canUseFullScreen=${canUseFullScreenIntent(ctx)} " +
                "canDrawOverlays=${canDrawOverlays(ctx)} " +
                "notificationsEnabled=${nm.areNotificationsEnabled()} " +
                "postNotifications=${postNotificationsGranted(ctx)} " +
                "ringChannel=$channelId " +
                "channelImportance=${ch?.importance} " +
                "channelBypassDnd=${ch?.canBypassDnd()} " +
                "screenOn=${pm.isInteractive} " +
                "keyguardLocked=${km.isKeyguardLocked} " +
                // What Android will do with the FSI: full-screen
                // launch only off/locked; on+unlocked downgrades
                // to heads-up/shade and the direct start has to
                // carry the Stop screen.
                "expectedFsi=" + when {
                    !canUseFullScreenIntent(ctx) -> "downgraded-no-grant"
                    !pm.isInteractive || km.isKeyguardLocked ->
                        "full-screen-launch"
                    else -> "downgraded-unlocked"
                } + " ringing=$isRinging")
        } catch (e: Exception) {
            DiagLog.log(ctx, "find-phone: alert-state log failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
    }

    /** Address desktop should ring. Prefer the Wi-Fi IPv4: the UDP
     *  default-route trick returns the VPN address when OpenVPN is
     *  up (desktop often cannot route back to it) and the cellular
     *  address off Wi-Fi, either of which strands registration. */
    fun lanIp(): String? {
        // Wi-Fi networks only, via ConnectivityManager: the
        // interface scan picked up the OpenVPN tunnel address
        // (172.20.x) on 5G and registered that as the "LAN"
        // target, stranding Ring on an address the desktop
        // cannot route to. Tunnel/hotspot/CGNAT ranges are
        // never a home-LAN address.
        fun usable(host: String): Boolean {
            val o = host.split(".").mapNotNull { it.toIntOrNull() }
            if (o.size != 4) return false
            if (o[0] == 172 && o[1] == 20) return false
            if (o[0] == 100 && o[1] in 64..127) return false
            return o[0] == 192 && o[1] == 168 || o[0] == 10 ||
                o[0] == 172 && o[1] in 16..31
        }
        try {
            val cm = appContext?.getSystemService(ConnectivityManager::class.java)
            if (cm != null) {
                for (net in cm.allNetworks) {
                    val caps = cm.getNetworkCapabilities(net) ?: continue
                    if (!caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) continue
                    if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
                    val lp = cm.getLinkProperties(net) ?: continue
                    for (la in lp.linkAddresses) {
                        val addr = la.address
                        if (addr is java.net.Inet4Address && !addr.isLoopbackAddress) {
                            val host = addr.hostAddress ?: continue
                            if (usable(host)) return host
                        }
                    }
                }
                return null
            }
        } catch (e: Exception) {}
        try {
            for (iface in java.net.NetworkInterface.getNetworkInterfaces()) {
                if (!iface.isUp || iface.isLoopback) continue
                val name = iface.name.lowercase()
                if (!name.startsWith("wlan")) continue
                for (addr in iface.inetAddresses) {
                    if (addr !is java.net.Inet4Address || addr.isLoopbackAddress) continue
                    val host = addr.hostAddress ?: continue
                    if (usable(host)) return host
                }
            }
        } catch (e: Exception) {}
        return null
    }
}

class FindPhoneService : Service() {
    private var server: ServerSocket? = null
    @Volatile private var ringing = false
    private var ringPlayer: MediaPlayer? = null
    private var savedAlarmVolume: Int? = null
    private var savedInterruptionFilter: Int? = null
    private var flashThread: Thread? = null
    @Volatile private var destroyed = false
    private var wifiLock: android.net.wifi.WifiManager.WifiLock? = null

    override fun onBind(intent: Intent?): IBinder? = null

    private var netCallback: android.net.ConnectivityManager.NetworkCallback? = null
    @Volatile private var lastRegisterMs = 0L

    override fun onCreate() {
        super.onCreate()
        DiagLog.installCrashHandler(this)
        DiagLog.log(this, "find-phone: service created")
        FindPhone.logAlertState(this, "service-start")
        try {
            if (Build.VERSION.SDK_INT >= 34) {
                // specialUse for the ring listener + location so a
                // location request is still answered with the app
                // closed/swiped away. With specialUse alone Android
                // treats the service as background for location:
                // permission granted + device location on, yet every
                // provider returned null — the false "grant location
                // permission / enable device location" message.
                // The location type may only be claimed while the
                // permission is actually held (Android 14 throws
                // otherwise, which would kill the ring listener for
                // anyone who hasn't granted location yet). Granting
                // it later restarts the service via ensureListening.
                val hasLocation =
                    checkSelfPermission(android.Manifest.permission.ACCESS_FINE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED ||
                    checkSelfPermission(android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
                        android.content.pm.PackageManager.PERMISSION_GRANTED
                DiagLog.log(this, "find-phone: FGS types specialUse" +
                    if (hasLocation) "+location" else " (no location permission yet)")
                startForeground(NOTIF_ID,
                    notification("Listening for desktop Homestead"),
                    android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE or
                        if (hasLocation)
                            android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_LOCATION
                        else 0)
            } else {
                startForeground(NOTIF_ID, notification("Listening for desktop Homestead"))
            }
        } catch (e: SecurityException) {
            // Location type refused (permission state changed
            // under us): the ring listener must still come up.
            if (Build.VERSION.SDK_INT < 34) throw e
            DiagLog.log(this, "find-phone: startForeground with location " +
                "type refused (${e.message}) — retrying specialUse only")
            startForeground(NOTIF_ID,
                notification("Listening for desktop Homestead"),
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE)
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: startForeground FAILED ${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        NotifDiag.cancelLegacySummary(this)
        NotifDiag.dump(this, "service-start")
        // Keep Wi-Fi reachable with screen off so the LAN ring
        // packet is not delayed by radio power-save.
        try {
            val wm = applicationContext.getSystemService(WIFI_SERVICE)
                as android.net.wifi.WifiManager
            val mode = if (Build.VERSION.SDK_INT >= 29)
                android.net.wifi.WifiManager.WIFI_MODE_FULL_LOW_LATENCY
            else @Suppress("DEPRECATION") android.net.wifi.WifiManager.WIFI_MODE_FULL
            wifiLock = wm.createWifiLock(mode, "homestead:find-phone").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: wifi lock failed ${e.javaClass.simpleName}: ${e.message}")
        }
        thread(name = "find-phone-server") { serve() }
        // Outside routes: mailbox subscription so a desktop
        // ring/stop/location offer reaches this phone away
        // from home; requests then ride a direct HS1 session
        // and dispatch through the same handlers as LAN.
        OutsideDispatch.handler = { method, path, reqBody ->
            when {
                method == "POST" && path == "/find/ring" -> {
                    startRinging()
                    200 to org.json.JSONObject().put("ok", true).put("ringing", true)
                }
                method == "POST" && path == "/find/stop" -> {
                    stopRinging("desktop-outside")
                    200 to org.json.JSONObject().put("ok", true).put("ringing", false)
                }
                method == "GET" && path == "/find/status" ->
                    200 to org.json.JSONObject().put("ok", true).put("ringing", ringing)
                method == "GET" && path == "/find/location" -> {
                    val (loc, locError) = currentLocation()
                    if (loc == null) 404 to org.json.JSONObject()
                        .put("error", locError ?: "location unavailable")
                    else 200 to org.json.JSONObject()
                        .put("lat", loc.latitude).put("lon", loc.longitude)
                        .put("accuracy_m", loc.accuracy.toDouble())
                        .put("time_ms", loc.time).put("provider", loc.provider ?: "")
                }
                method == "POST" && path == "/find/app-install" ->
                    PhoneInstall.receive(this, reqBody)
                else -> 404 to org.json.JSONObject().put("error", "not found")
            }
        }
        OutsideMailbox.start(this)
        ReverseChannel.start(this)
        // Re-register when the network changes (Wi-Fi join, VPN up/down,
        // DHCP move) so desktop never holds a stale address.
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            val cb = object : android.net.ConnectivityManager.NetworkCallback() {
                override fun onAvailable(network: android.net.Network) {
                    ReverseChannel.kick(this@FindPhoneService, "network available")
                    maybeRegister("network available")
                }
                override fun onLost(network: android.net.Network) {
                    ReverseChannel.kick(this@FindPhoneService, "network lost")
                    maybeRegister("network lost")
                }
            }
            cm.registerDefaultNetworkCallback(cb)
            netCallback = cb
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: network callback failed ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun maybeRegister(why: String) {
        val now = System.currentTimeMillis()
        if (now - lastRegisterMs < 5_000) return
        lastRegisterMs = now
        DiagLog.log(this, "find-phone: re-registering ($why)")
        thread { FindPhone.register(this) }
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        DiagLog.log(this, "find-phone: onStartCommand action=${intent?.action} flags=$flags")
        when (intent?.action) {
            ACTION_STOP_RING -> stopRinging(
                intent.getStringExtra(EXTRA_STOP_SOURCE) ?: "phone-button")
            ACTION_TEST_RING -> startRinging()
        }
        return START_STICKY
    }

    override fun onTaskRemoved(rootIntent: Intent?) {
        // Swiping Companion away must not stop ringing: FGS keeps
        // running (stopWithTask=false); watchdog covers OEM kills.
        DiagLog.log(this, "find-phone: task removed (swiped away) — listener stays up")
        FindPhone.scheduleRestart(this)
        super.onTaskRemoved(rootIntent)
    }

    override fun onDestroy() {
        destroyed = true
        OutsideMailbox.stop()
        ReverseChannel.stop()
        DiagLog.log(this, "find-phone: service destroyed")
        try { wifiLock?.release() } catch (e: Exception) {}
        // User toggle-off clears the flag before stopping, so this
        // only fires for OS kills — bring the listener back.
        FindPhone.scheduleRestart(this, 2_000)
        try {
            val cm = getSystemService(CONNECTIVITY_SERVICE) as android.net.ConnectivityManager
            netCallback?.let { cm.unregisterNetworkCallback(it) }
        } catch (e: Exception) {}
        stopRinging()
        try { server?.close() } catch (e: Exception) {}
        super.onDestroy()
    }

    private fun serve() {
        while (!destroyed && FindPhone.isListening(this)) {
            try {
                server = ServerSocket(FindPhone.PORT).apply { reuseAddress = true }
                DiagLog.log(this, "find-phone: listening on port ${FindPhone.PORT} at ${FindPhone.lanIp()}")
                while (!destroyed) {
                    val client = server?.accept() ?: break
                    thread { handle(client) }
                }
            } catch (e: Exception) {
                if (destroyed) break
                DiagLog.log(this, "find-phone: listener error ${e.javaClass.simpleName}: ${e.message} — rebinding in 2s")
                try { server?.close() } catch (ignored: Exception) {}
                Thread.sleep(2_000)
            }
        }
        DiagLog.log(this, "find-phone: listener loop ended destroyed=$destroyed")
    }

    private fun handle(client: Socket) {
        try { handleInner(client) } catch (e: Exception) {
            DiagLog.log(this, "find-phone: request handler FAILED ${e.javaClass.simpleName}: ${e.message}")
            try {
                val body = """{"error":"phone listener error"}"""
                client.getOutputStream().write(
                    ("HTTP/1.1 500 Error\r\nContent-Type: application/json\r\n" +
                     "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body")
                        .toByteArray(Charsets.UTF_8))
            } catch (ignored: Exception) {}
            try { client.close() } catch (ignored: Exception) {}
        }
    }

    private fun handleInner(client: Socket) {
        client.use { sock ->
            sock.soTimeout = 5000
            val reader = BufferedReader(InputStreamReader(sock.getInputStream()))
            val first = reader.readLine() ?: return
            var auth = ""
            var contentLength = 0
            while (true) {
                val line = reader.readLine() ?: break
                if (line.isEmpty()) break
                if (line.startsWith("Authorization:", ignoreCase = true))
                    auth = line.substringAfter(':').trim().removePrefix("Bearer ").trim()
                if (line.startsWith("Content-Length:", ignoreCase = true))
                    contentLength = line.substringAfter(':').trim()
                        .toIntOrNull() ?: 0
            }
            val reqBody = if (contentLength in 1..65536) {
                val buf = CharArray(contentLength)
                var read = 0
                while (read < contentLength) {
                    val n = reader.read(buf, read,
                        contentLength - read)
                    if (n < 0) break
                    read += n
                }
                try { org.json.JSONObject(String(buf, 0, read)) }
                catch (e: Exception) { org.json.JSONObject() }
            } else org.json.JSONObject()
            // Any paired computer may ring/stop/locate the phone.
            val ok = auth.isNotEmpty() && Pcs.list(this)
                .any { Pcs.token(this, it) == auth }
            DiagLog.log(this, "find-phone: request $first auth=${if (ok) "ok" else "REFUSED"}")
            val (status, body) = when {
                !ok -> 401 to """{"error":"unauthorized"}"""
                first.startsWith("POST /find/ring") -> { startRinging(); 200 to """{"ok":true,"ringing":true}""" }
                first.startsWith("POST /find/stop") -> { stopRinging("desktop-lan"); 200 to """{"ok":true,"ringing":false}""" }
                first.startsWith("POST /find/app-install") -> {
                    val (st, b) = PhoneInstall.receive(this, reqBody)
                    st to b.toString()
                }
                first.startsWith("GET /find/status") -> 200 to """{"ok":true,"ringing":$ringing}"""
                first.startsWith("GET /find/location") -> {
                    val (loc, locError) = currentLocation()
                    if (loc == null) 404 to org.json.JSONObject()
                        .put("error", locError ?: "location unavailable").toString()
                    else 200 to org.json.JSONObject()
                        .put("lat", loc.latitude).put("lon", loc.longitude)
                        .put("accuracy_m", loc.accuracy.toDouble())
                        .put("time_ms", loc.time).put("provider", loc.provider ?: "")
                        .toString()
                }
                else -> 404 to """{"error":"not found"}"""
            }
            val resp = "HTTP/1.1 $status OK\r\nContent-Type: application/json\r\n" +
                "Content-Length: ${body.length}\r\nConnection: close\r\n\r\n$body"
            sock.getOutputStream().write(resp.toByteArray(Charsets.UTF_8))
            sock.getOutputStream().flush()
        }
    }

    /** Best available fix, or the honest distinct reason there
     *  is none. The old code returned null for every failure and
     *  the endpoint blamed permission/device-location even when
     *  both were on — the real causes were last-known being null
     *  (nothing had asked for a fix in a while) and the
     *  background location restriction with the app closed.
     *  Now: permission, device-location-off, and no-fix-yet are
     *  told apart, and a fresh fix is actively requested with a
     *  bounded wait (desktop reads for 12s; stay well inside).
     *  LAN + token only; location never leaves the home network. */
    private fun currentLocation(): Pair<android.location.Location?, String?> {
        val fine = checkSelfPermission(
            android.Manifest.permission.ACCESS_FINE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        val coarse = checkSelfPermission(
            android.Manifest.permission.ACCESS_COARSE_LOCATION) ==
            android.content.pm.PackageManager.PERMISSION_GRANTED
        if (!fine && !coarse) {
            DiagLog.log(this, "find-phone: location refused — permission not granted")
            return null to "location permission not granted — in Companion, " +
                "Settings tab, Find My Phone, tap Grant location"
        }
        val lm = getSystemService(LOCATION_SERVICE) as android.location.LocationManager
        if (Build.VERSION.SDK_INT >= 28 && !lm.isLocationEnabled) {
            DiagLog.log(this, "find-phone: location refused — device location off")
            return null to "device location is turned off on the phone — " +
                "turn Location on in Android quick settings"
        }
        val providers = lm.getProviders(true)
            .filter { it != android.location.LocationManager.PASSIVE_PROVIDER }
        if (providers.isEmpty()) {
            DiagLog.log(this, "find-phone: location refused — no enabled provider")
            return null to "no location provider is enabled on the phone " +
                "(GPS/network location off in Android settings)"
        }
        var best: android.location.Location? = null
        for (provider in providers) {
            try {
                @Suppress("MissingPermission")
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || loc.time > best!!.time) best = loc
            } catch (e: SecurityException) {
                DiagLog.log(this, "find-phone: last-known $provider SecurityException")
            } catch (e: Exception) {}
        }
        val ageMs = best?.let { System.currentTimeMillis() - it.time }
        DiagLog.log(this, "find-phone: location last-known=" +
            (best?.let { "${it.provider} age=${ageMs}ms acc=${it.accuracy}m" } ?: "none") +
            " providers=$providers fine=$fine")
        if (best != null && ageMs != null && ageMs <= 120_000) return best to null

        // Ask for a fresh fix and actually wait for the callback
        // (the old code fired requestSingleUpdate with an empty
        // listener and polled last-known, which often never
        // updated in the background). Fused first when present.
        val ordered = providers.sortedBy {
            when (it) {
                "fused" -> 0
                android.location.LocationManager.NETWORK_PROVIDER -> 1
                android.location.LocationManager.GPS_PROVIDER -> 2
                else -> 3
            }
        }
        val latch = java.util.concurrent.CountDownLatch(1)
        val fresh = java.util.concurrent.atomic.AtomicReference<android.location.Location?>()
        val cancel = android.os.CancellationSignal()
        var requested = 0
        for (provider in ordered) {
            try {
                if (Build.VERSION.SDK_INT >= 30) {
                    @Suppress("MissingPermission")
                    lm.getCurrentLocation(provider, cancel,
                        { r -> Thread(r, "find-location").apply { isDaemon = true }.start() },
                        { loc ->
                            if (loc != null) {
                                fresh.set(loc); latch.countDown()
                            }
                        })
                } else {
                    @Suppress("MissingPermission", "DEPRECATION")
                    lm.requestSingleUpdate(provider,
                        { loc -> fresh.set(loc); latch.countDown() }, mainLooper)
                }
                requested++
            } catch (e: SecurityException) {
                DiagLog.log(this, "find-phone: fresh-fix $provider SecurityException — " +
                    "background location restriction?")
            } catch (e: Exception) {
                DiagLog.log(this, "find-phone: fresh-fix $provider failed " +
                    "${e.javaClass.simpleName}: ${e.message}")
            }
        }
        if (requested > 0) {
            val got = latch.await(8, java.util.concurrent.TimeUnit.SECONDS)
            cancel.cancel()
            val loc = fresh.get()
            DiagLog.log(this, "find-phone: fresh fix " +
                if (got && loc != null)
                    "${loc.provider} acc=${loc.accuracy}m"
                else "none within 8s (requested=$requested)")
            if (loc != null) return loc to null
        }
        // No fresh fix: a stale last-known still beats nothing —
        // desktop shows its age from time_ms.
        if (best != null) {
            DiagLog.log(this, "find-phone: returning stale fix age=${ageMs}ms")
            return best to null
        }
        val background = checkSelfPermission(
            android.Manifest.permission.ACCESS_BACKGROUND_LOCATION) !=
            android.content.pm.PackageManager.PERMISSION_GRANTED
        return null to if (background)
            "no location fix yet — permission is granted and device " +
                "location is on, but Android only lets Companion use " +
                "location while open. In Companion, Accounts tab, " +
                "Find My Phone, allow location all the time; then " +
                "desktop can pull it with the app closed"
        else
            "no location fix yet — permission and device location are " +
                "on, but no provider produced a fix in 8s (indoors / " +
                "weak GPS). Try again near a window"
    }

    private fun startRinging() {
        if (ringing) { DiagLog.log(this, "find-phone: ring requested, already ringing"); return }
        ringing = true
        FindPhone.isRinging = true
        val ringStartMs = System.currentTimeMillis()
        DiagLog.log(this, "find-phone: RING start version=${Updater.VERSION}")
        // Before the DND lift below, so the line shows the state
        // the alert actually had to fight through.
        FindPhone.logAlertState(this, "ring-start")
        // Bypass Do Not Disturb when the user granted policy access:
        // lift DND for the ring, restore it on stop. Without the
        // grant, the alarm stream still rings through silent mode
        // and through DND if alarms are excepted.
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            if (nm.isNotificationPolicyAccessGranted) {
                savedInterruptionFilter = nm.currentInterruptionFilter
                nm.setInterruptionFilter(NotificationManager.INTERRUPTION_FILTER_ALL)
                DiagLog.log(this, "find-phone: DND lifted (was filter $savedInterruptionFilter)")
            } else {
                DiagLog.log(this, "find-phone: DND bypass NOT granted, filter=${nm.currentInterruptionFilter} — alarm stream only")
            }
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: DND lift failed ${e.javaClass.simpleName}: ${e.message}")
        }
        // Alarm stream at max: rings through silent mode; DND depends
        // on the user's alarm exceptions, which the OS controls.
        try {
            val audio = getSystemService(AUDIO_SERVICE) as AudioManager
            savedAlarmVolume = audio.getStreamVolume(AudioManager.STREAM_ALARM)
            audio.setStreamVolume(
                AudioManager.STREAM_ALARM,
                audio.getStreamMaxVolume(AudioManager.STREAM_ALARM), 0,
            )
            // Title only in the log, never the sound's URI/path.
            DiagLog.log(this, "find-phone: alarm volume $savedAlarmVolume->${audio.getStreamMaxVolume(AudioManager.STREAM_ALARM)} sound='${FindPhone.ringTitle(this)}' kind=${FindPhone.ringKind(this) ?: "default"} ringerMode=${audio.ringerMode}")
            // Chosen sound (system picker / custom file), looping
            // on the alarm stream; unreadable choice falls back
            // to the default alarm inside startRingSound.
            ringPlayer = FindPhone.startRingSound(this)
            DiagLog.log(this, "find-phone: ring sound ${if (ringPlayer == null) "NULL (no sound!)" else "playing=${ringPlayer?.isPlaying}"}")
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: ring sound failed ${e.javaClass.simpleName}")
        }
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(VIBRATOR_SERVICE) as Vibrator
            vibrator.vibrate(
                VibrationEffect.createWaveform(longArrayOf(0, 600, 300, 600, 300), 0)
            )
            DiagLog.log(this, "find-phone: vibrating (hasVibrator=${vibrator.hasVibrator()})")
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: vibrate failed ${e.javaClass.simpleName}: ${e.message}")
        }
        flashThread = thread(name = "find-phone-flash") {
            try {
                val camera = getSystemService(CAMERA_SERVICE) as CameraManager
                val id = camera.cameraIdList.firstOrNull {
                    camera.getCameraCharacteristics(it)
                        .get(android.hardware.camera2.CameraCharacteristics.FLASH_INFO_AVAILABLE) == true
                } ?: run {
                    DiagLog.log(this, "find-phone: torch mode=none (no flash camera)")
                    return@thread
                }
                // Least-bouncy strobe: on/off toggling posts and
                // removes Samsung's system flashlight notification
                // every cycle, making the whole shade bounce
                // (field report 2026-12-28). Instead keep the
                // torch ON for the whole ring and pulse its
                // strength level (Android 13+) between low and
                // max — the system notification posts once and
                // stays. No strength levels: steady on. Either
                // way the torch turns off exactly once, on stop.
                val maxStrength = if (Build.VERSION.SDK_INT >= 33) {
                    try {
                        camera.getCameraCharacteristics(id).get(
                            android.hardware.camera2.CameraCharacteristics
                                .FLASH_INFO_STRENGTH_MAXIMUM_LEVEL) ?: 1
                    } catch (e: Exception) { 1 }
                } else 1
                if (Build.VERSION.SDK_INT >= 33 && maxStrength > 1) {
                    DiagLog.log(this, "find-phone: torch mode=strength-pulse " +
                        "maxStrength=$maxStrength (torch stays on, no " +
                        "notification bounce)")
                    var high = false
                    while (ringing) {
                        high = !high
                        try {
                            camera.turnOnTorchWithStrengthLevel(
                                id, if (high) maxStrength else 1)
                        } catch (e: Exception) {
                            DiagLog.log(this, "find-phone: torch strength " +
                                "set failed ${e.javaClass.simpleName}: " +
                                "${e.message}; falling back to steady")
                            try { camera.setTorchMode(id, true) } catch (_: Exception) {}
                            break
                        }
                        Thread.sleep(350)
                    }
                    while (ringing) Thread.sleep(250)
                } else {
                    DiagLog.log(this, "find-phone: torch mode=steady-on " +
                        "maxStrength=$maxStrength sdk=${Build.VERSION.SDK_INT}")
                    try { camera.setTorchMode(id, true) } catch (e: Exception) {
                        DiagLog.log(this, "find-phone: torch on failed " +
                            "${e.javaClass.simpleName}: ${e.message}")
                    }
                    while (ringing) Thread.sleep(250)
                }
                try { camera.setTorchMode(id, false) } catch (e: Exception) {}
                DiagLog.log(this, "find-phone: torch off (ring ended)")
            } catch (e: Exception) {
                DiagLog.log(this, "find-phone: torch thread failed " +
                    "${e.javaClass.simpleName}: ${e.message}")
            }
        }
        // Safety stop after 3 minutes if nobody finds it.
        thread {
            Thread.sleep(180_000)
            if (ringing) stopRinging("safety-timeout")
        }
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        // Separate id from the listening FGS notification: updating
        // the FGS notification in place buried the Stop action in a
        // low-importance ongoing notification nobody saw. The ring
        // gets its own high-importance, full-screen notification.
        nm.notify(RING_NOTIF_ID, notification("Find My Phone — ringing!", stopAction = true, urgent = true))
        // Did Android keep it, or suppress it on the spot
        // (notifications off, channel blocked)? And with what
        // channel state? A downgraded full-screen intent still
        // posts, so absence here means a harder gate.
        try {
            val active = nm.activeNotifications
            val mine = active.firstOrNull { it.id == RING_NOTIF_ID }
            val ch = if (Build.VERSION.SDK_INT >= 26)
                nm.getNotificationChannel(FindPhone.ensureRingChannel(this)) else null
            DiagLog.log(this, "find-phone: ring notification posted " +
                "active=${mine != null} activeCount=${active.size} " +
                "channelImportance=${ch?.importance} " +
                "channelBypassDnd=${ch?.canBypassDnd()} " +
                "canUseFullScreen=${FindPhone.canUseFullScreenIntent(this)} " +
                "notificationsEnabled=${nm.areNotificationsEnabled()}" +
                if (mine == null) " SUPPRESSED — " + when {
                    !nm.areNotificationsEnabled() -> "notifications disabled for the app"
                    !FindPhone.postNotificationsGranted(this) ->
                        "POST_NOTIFICATIONS not granted"
                    ch != null && ch.importance == NotificationManager.IMPORTANCE_NONE ->
                        "ring channel blocked"
                    else -> "reason unknown, see alert-state line"
                } else "")
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: ring notification check failed " +
                "${e.javaClass.simpleName}: ${e.message}")
        }
        // Always start the Stop screen directly, in addition to
        // the notification's full-screen intent. The FSI alone
        // is not enough: Android fires it as a full-screen
        // launch only when the screen is off/locked — screen on
        // and unlocked it downgrades to heads-up/shade by
        // design, grant or no grant (field report 2026-12-28:
        // shade notification, no pop-up). The direct start is
        // what carries the unlocked case; background-activity-
        // launch rules may silently swallow it (no exception),
        // which is why the overlay grant matters and why the
        // verify loop below checks the overlay actually showed.
        launchStopScreen("direct-1")
        thread(name = "find-phone-fsi-verify") {
            for (attempt in 1..2) {
                Thread.sleep(1_500)
                if (!ringing) return@thread
                val shown = FindPhone.stopScreenShownAtMs >= ringStartMs
                val pm = getSystemService(POWER_SERVICE)
                    as android.os.PowerManager
                val km = getSystemService(KEYGUARD_SERVICE)
                    as android.app.KeyguardManager
                DiagLog.log(this, "find-phone: fsi-result attempt=$attempt " +
                    "stopScreenShown=$shown " +
                    "shownAgeMs=${if (shown) FindPhone.stopScreenShownAtMs - ringStartMs else -1} " +
                    "screenOn=${pm.isInteractive} " +
                    "keyguardLocked=${km.isKeyguardLocked} " +
                    "canUseFullScreen=${FindPhone.canUseFullScreenIntent(this)} " +
                    "canDrawOverlays=${FindPhone.canDrawOverlays(this)}" +
                    if (shown) "" else " — Stop screen did NOT appear: " +
                        when {
                            pm.isInteractive && !km.isKeyguardLocked &&
                                !FindPhone.canDrawOverlays(this) ->
                                "FSI downgraded (unlocked) and direct " +
                                "start blocked by background-activity-" +
                                "launch rules; grant Display over " +
                                "other apps in Accounts"
                            !FindPhone.canUseFullScreenIntent(this) ->
                                "full-screen grant missing and direct " +
                                "start blocked"
                            else -> "direct start blocked (BAL) or " +
                                "activity launch suppressed"
                        })
                if (shown) return@thread
                if (attempt == 1 && ringing) launchStopScreen("direct-2-retry")
            }
        }
    }

    /** Direct Stop-screen launch. No exception does not mean
     *  it landed — BAL blocks silently — so every attempt is
     *  logged with the gates and the verify loop checks the
     *  overlay timestamp. */
    private fun launchStopScreen(source: String) {
        try {
            // Stop activity only, never MainActivity: it lives
            // in its own task, so finishing it returns to the
            // lock screen / previous app instead of revealing
            // Companion (2026-12-28).
            startActivity(
                Intent(this, FindPhoneStopActivity::class.java)
                    .putExtra("find_ring", true)
                    .putExtra("find_ring_source", source)
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            )
            DiagLog.log(this, "find-phone: direct Stop-screen start " +
                "attempted source=$source target=FindPhoneStopActivity " +
                "canDrawOverlays=${FindPhone.canDrawOverlays(this)} — " +
                "watch for Stop activity + fsi-result lines")
        } catch (e: Exception) {
            DiagLog.log(this, "find-phone: direct Stop-screen start FAILED " +
                "source=$source ${e.javaClass.simpleName}: ${e.message}")
        }
    }

    private fun stopRinging(source: String = "service") {
        if (!ringing) {
            DiagLog.log(this, "find-phone: stop requested ($source), not ringing")
            return
        }
        ringing = false
        FindPhone.isRinging = false
        DiagLog.log(this, "find-phone: ring stopped via $source")
        try {
            val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
            savedInterruptionFilter?.let { nm.setInterruptionFilter(it) }
        } catch (e: Exception) {}
        savedInterruptionFilter = null
        try { ringPlayer?.stop() } catch (e: Exception) {}
        try { ringPlayer?.release() } catch (e: Exception) {}
        ringPlayer = null
        try {
            val audio = getSystemService(AUDIO_SERVICE) as AudioManager
            savedAlarmVolume?.let { audio.setStreamVolume(AudioManager.STREAM_ALARM, it, 0) }
        } catch (e: Exception) {}
        savedAlarmVolume = null
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                (getSystemService(VIBRATOR_MANAGER_SERVICE) as VibratorManager).defaultVibrator
            else @Suppress("DEPRECATION") getSystemService(VIBRATOR_SERVICE) as Vibrator
            vibrator.cancel()
        } catch (e: Exception) {}
        // Torch off now, not whenever the flash thread wakes.
        try {
            val camera = getSystemService(CAMERA_SERVICE) as CameraManager
            for (id in camera.cameraIdList) {
                try { camera.setTorchMode(id, false) } catch (e: Exception) {}
            }
        } catch (e: Exception) {}
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        nm.cancel(RING_NOTIF_ID)
        nm.notify(NOTIF_ID, notification("Listening for desktop Homestead"))
        NotifDiag.cancelLegacySummary(this)
        NotifDiag.dump(this, "ring-stopped")
    }

    private fun notification(text: String, stopAction: Boolean = false, urgent: Boolean = false): Notification {
        val nm = getSystemService(NOTIFICATION_SERVICE) as NotificationManager
        if (Build.VERSION.SDK_INT >= 26 && !urgent) {
            // Listening notification as quiet as Android allows:
            // IMPORTANCE_MIN collapses it into the minimized/
            // silent section. Existing channels can't be lowered
            // by re-creating them, so this is a fresh channel id
            // and the old IMPORTANCE_LOW one is deleted. The
            // ring alert uses its own HIGH channel, unaffected.
            // MIN alone was not enough: Android promotes
            // foreground-service notifications (MIN is below
            // the FGS floor, so it renders at LOW), and this
            // sat big on the lock screen at importance=1
            // (2026-12-28 10:07). SECRET lock-screen visibility
            // on channel and builder keeps it off the lock
            // screen entirely; the shade keeps it minimized.
            // Channel settings are immutable once created:
            // re-creating find_phone_listen_min with
            // lockscreenVisibility=SECRET changed nothing (only
            // name/description update), and it still rendered
            // prominent at 10:32. So this is a fresh channel id
            // created with SECRET from birth, and both older ids
            // are deleted. The log carries the old channel's
            // actual visibility so the migration is provable.
            val migratedFrom = OLD_CHANNELS.firstNotNullOfOrNull { old ->
                nm.getNotificationChannel(old)?.let {
                    "$old(importance=${it.importance}," +
                        "lockscreen_visibility=${it.lockscreenVisibility})"
                }
            }
            val ch = NotificationChannel(CHANNEL, "Find My Phone",
                NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(ch)
            OLD_CHANNELS.forEach { nm.deleteNotificationChannel(it) }
            val actual = nm.getNotificationChannel(CHANNEL)
            DiagLog.log(this, "find-phone: listen notification posted " +
                "id=$NOTIF_ID channel=$CHANNEL " +
                "importance=${actual?.importance} " +
                "(MIN=${NotificationManager.IMPORTANCE_MIN}) " +
                "channel_lockscreen_visibility=" +
                "${actual?.lockscreenVisibility} " +
                "(SECRET=${Notification.VISIBILITY_SECRET}) " +
                "builder_visibility=${Notification.VISIBILITY_SECRET} " +
                "category=service badge=false " +
                "migrated_from=${migratedFrom ?: "none"}")
        }
        // Fresh channel id if the old one's importance/bypass was
        // lowered — re-creating an existing channel cannot raise
        // it back (see FindPhone.ensureRingChannel).
        val ringChannel = FindPhone.ensureRingChannel(this)
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, if (urgent) ringChannel else CHANNEL)
            // No title duplication: the system already heads
            // the card with the app name, so the listen title
            // names the feature and the text stays one line.
            .setContentTitle(if (urgent) "Find My Phone — ringing!" else "Find My Phone")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setOngoing(true)
            .setShowWhen(false)
        if (!urgent) {
            // Every quieting knob that exists (single card, no
            // group/summary, SECRET, deferred, local-only);
            // see NotifDiag for why channel SECRET never worked.
            NotifDiag.quiet(builder)
        }
        if (urgent) {
            // Alarm-style alert: heads-up/full-screen over the
            // lock screen, landing on FindPhoneStopActivity
            // (own task; Stop returns to lock screen / previous
            // app, never opens MainActivity).
            val full = PendingIntent.getActivity(
                this, 2,
                Intent(this, FindPhoneStopActivity::class.java)
                    .putExtra("find_ring", true)
                    .putExtra("find_ring_source", "full-screen-intent")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            // Separate pending intent for the tap, so the log
            // can tell an FSI launch from a shade tap.
            val tap = PendingIntent.getActivity(
                this, 3,
                Intent(this, FindPhoneStopActivity::class.java)
                    .putExtra("find_ring", true)
                    .putExtra("find_ring_source", "notification-tap")
                    .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.setCategory(Notification.CATEGORY_ALARM)
                .setVisibility(Notification.VISIBILITY_PUBLIC)
                .setFullScreenIntent(full, true)
                // Tapping the notification lands on the Stop
                // screen too, and logs as a find_ring launch.
                .setContentIntent(tap)
                .setOnlyAlertOnce(false)
                .setAutoCancel(false)
                .setTimeoutAfter(0)
            @Suppress("DEPRECATION")
            builder.setPriority(Notification.PRIORITY_MAX)
        }
        if (stopAction) {
            val stop = PendingIntent.getService(
                this, 1,
                Intent(this, FindPhoneService::class.java)
                    .setAction(ACTION_STOP_RING)
                    .putExtra(EXTRA_STOP_SOURCE, "notification-action"),
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
            )
            builder.addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(
                    this, android.R.drawable.ic_media_pause),
                "Stop ringing", stop).build())
        }
        return builder.build()
    }

    companion object {
        // v2: created with lockscreenVisibility=SECRET; the
        // _min channel predated that setting and channels are
        // immutable after creation, so it could never gain it.
        private const val CHANNEL = "find_phone_listen_v2"
        private val OLD_CHANNELS = listOf("find_phone_listen_min", "find_phone")
        private const val NOTIF_ID = 18782
        private const val RING_NOTIF_ID = 18784
        const val ACTION_STOP_RING = "com.shawnrodis.homesteadcompanion.STOP_RING"
        const val EXTRA_STOP_SOURCE = "stop_source"
        const val ACTION_TEST_RING = "com.shawnrodis.homesteadcompanion.TEST_RING"
    }
}

/** Bring the listener back after reboot / app update (both kill the
 *  foreground service; nothing restarted it before). */
class FindPhoneBootReceiver : android.content.BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        DiagLog.installCrashHandler(context)
        DiagLog.log(context, "find-phone: ${intent.action} received")
        FindPhone.ensureListening(context)
        Updater.schedule(context)
    }
}
