package com.shawnrodis.homesteadcompanion

import android.app.Notification
import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.Context
import android.content.Intent
import android.net.ConnectivityManager
import android.net.NetworkCapabilities
import android.net.VpnService
import android.os.Build
import android.os.Handler
import android.os.Looper
import android.os.ParcelFileDescriptor
import com.tim.basevpn.state.ConnectionState
import com.tim.openvpn.OpenVPNThreadv3
import com.tim.openvpn.model.CIDRIP
import com.tim.openvpn.service.IOpenVPNService
import net.openvpn.ovpn3.ClientAPI_Event
import net.openvpn.ovpn3.ClientAPI_LogInfo
import net.openvpn.ovpn3.ClientAPI_ProvideCreds
import net.openvpn.ovpn3.ClientAPI_Status
import java.lang.ref.WeakReference
import java.net.InetAddress
import kotlin.concurrent.thread

/**
 * Embedded OpenVPN, deliberately narrow: this is a route for
 * Companion itself, not a general-purpose VPN client. The TUN is
 * allow-listed to Companion's package only, so no other app's
 * traffic enters the tunnel. It auto-connects while Companion is
 * in use and disconnects shortly after Companion leaves the
 * foreground, which saves battery and frees Android's single VPN
 * slot for whatever else Shawn runs.
 *
 * The imported .ovpn profile (inline certs/keys included) and the
 * username/password live only in the Keystore-backed secret store.
 * They are never written to backups or diagnostics; diagnostics
 * record state transitions and failure categories only.
 */
enum class VpnState {
    NO_PROFILE, OFF, PERMISSION_NEEDED, CONNECTING, CONNECTED,
    AUTH_FAILED, FAILED, REVOKED,
}

data class VpnSnapshot(
    val state: VpnState,
    val detail: String,
    val profileName: String,
    val server: String,
    val needsAuth: Boolean,
    val hasCredentials: Boolean,
) {
    val hasProfile: Boolean get() = profileName.isNotEmpty()
    val connected: Boolean get() = state == VpnState.CONNECTED
}

data class ParsedProfile(
    val name: String,
    val server: String,
    val needsAuth: Boolean,
    val config: String,
)

object OpenVpnProfile {
    const val MAX_BYTES = 1024 * 1024

    private val inlineTags = setOf(
        "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2",
        "pkcs12", "extra-certs", "crl-verify", "secret", "dh",
    )
    private val externalRefDirectives = setOf(
        "ca", "cert", "key", "tls-auth", "tls-crypt", "tls-crypt-v2",
        "pkcs12", "extra-certs", "crl-verify", "secret",
    )
    // Desktop/script hooks OpenVPN3 on Android cannot honour. They
    // are dropped rather than failing the whole profile obscurely;
    // none of them changes the tunnel's cryptography.
    private val droppedDirectives = setOf(
        "management", "management-query-passwords", "management-hold",
        "management-signal", "management-forget-disconnect",
        "script-security", "up", "down", "route-up", "route-pre-down",
        "ipchange", "learn-address", "client-connect",
        "client-disconnect", "plugin", "log", "log-append", "status",
        "writepid", "daemon", "auth-user-pass", "auth-user-pass-optional",
        "route-nopull", "persist-key", "nobind", "user", "group",
        "chroot", "cd", "setcon", "windows-driver", "block-outside-dns",
        "register-dns", "route-method", "route-delay",
        "explicit-exit-notify",
    )

    private fun tokens(line: String): List<String> {
        val out = mutableListOf<String>()
        var i = 0
        while (i < line.length) {
            while (i < line.length && line[i].isWhitespace()) i++
            if (i >= line.length) break
            if (line[i] == '#' || line[i] == ';') break
            val sb = StringBuilder()
            var quote: Char? = null
            while (i < line.length) {
                val c = line[i]
                if (quote != null) {
                    if (c == quote) quote = null else sb.append(c)
                    i++
                } else if (c == '"' || c == '\'') {
                    quote = c; i++
                } else if (c.isWhitespace()) break
                else { sb.append(c); i++ }
            }
            if (sb.isNotEmpty()) out += sb.toString()
        }
        return out
    }

    /**
     * Validate and adapt an imported profile. Throws
     * IllegalArgumentException with a plain reason Shawn can act
     * on. The returned config is what the engine receives; the
     * original text is never logged.
     */
    fun parse(name: String, raw: String): ParsedProfile {
        val text = raw.removePrefix("\uFEFF")
        if (text.isBlank())
            throw IllegalArgumentException("That profile is empty.")
        if (text.toByteArray(Charsets.UTF_8).size > MAX_BYTES)
            throw IllegalArgumentException("That profile is larger than 1 MB — it does not look like an .ovpn file.")

        var inline: String? = null
        // Pre-scan: a unified profile may put the file reference
        // before its inline block (ca ca.crt ... <ca>...</ca>).
        val inlinePresent = text.lines().mapNotNull { raw ->
            Regex("^<([a-z0-9-]+)>$").matchEntire(raw.trim().lowercase())
                ?.groupValues?.get(1)
        }.filter { it in inlineTags }.toMutableSet()
        var remote: List<String>? = null
        var proto = ""
        var dev = ""
        var hasClient = false
        var needsAuth = false
        val kept = mutableListOf<String>()

        for (rawLine in text.lines()) {
            val line = rawLine.trim()
            val lower = line.lowercase()
            if (inline != null) {
                kept += rawLine
                if (lower == "</$inline>") inline = null
                continue
            }
            val openTag = Regex("^<([a-z0-9-]+)>$").matchEntire(lower)
                ?.groupValues?.get(1)
            if (openTag != null && openTag in inlineTags) {
                inline = openTag
                inlinePresent += openTag
                kept += rawLine
                continue
            }
            val parts = tokens(line)
            if (parts.isEmpty()) { kept += rawLine; continue }
            val directive = parts[0].lowercase().removePrefix("--")
            when (directive) {
                "client", "tls-client" -> { hasClient = true; kept += rawLine }
                "mode" -> if (parts.getOrNull(1)?.lowercase() == "server")
                    throw IllegalArgumentException("That is a server profile — import the client .ovpn for your phone.")
                else kept += rawLine
                "tls-server" ->
                    throw IllegalArgumentException("That is a server profile — import the client .ovpn for your phone.")
                "dev", "dev-type" -> {
                    dev = parts.getOrNull(1)?.lowercase() ?: ""
                    if (dev.startsWith("tap"))
                        throw IllegalArgumentException("That profile uses a TAP device, which Android cannot do. Export it again as TUN (dev tun).")
                    kept += rawLine
                }
                "remote" -> {
                    if (remote == null) remote = parts
                    kept += rawLine
                }
                "proto" -> { proto = parts.getOrNull(1)?.lowercase() ?: ""; kept += rawLine }
                "auth-user-pass", "auth-user-pass-optional" -> needsAuth = true
                in externalRefDirectives -> {
                    val arg = parts.getOrNull(1) ?: ""
                    if (arg == "[inline]") {
                        kept += rawLine
                    } else if (directive !in inlinePresent) {
                        throw IllegalArgumentException(
                            "That profile points at a separate $directive file, which Companion cannot reach. " +
                                "Import a unified .ovpn with the certificates and keys inline."
                        )
                    }
                    // Inline block present: the file reference is
                    // redundant and is dropped.
                }
                "resolv-retry" -> kept += "resolv-retry 5"
                in droppedDirectives -> Unit
                else -> kept += rawLine
            }
        }
        if (inline != null)
            throw IllegalArgumentException("That profile has an unclosed <$inline> block — the file looks truncated.")
        val r = remote
            ?: throw IllegalArgumentException("That profile has no remote server line — it does not look like a client .ovpn.")
        val host = r.getOrNull(1)?.takeIf { it.isNotEmpty() }
            ?: throw IllegalArgumentException("That profile's remote line has no server address.")
        val port = r.getOrNull(2)?.toIntOrNull() ?: 1194
        val remoteProto = r.getOrNull(3)?.lowercase() ?: proto.ifEmpty { "udp" }
        val server = if (host.contains(':') && !host.startsWith("["))
            "[$host]:$port/$remoteProto" else "$host:$port/$remoteProto"

        val config = buildString {
            if (!hasClient) appendLine("client")
            if (dev.isEmpty()) appendLine("dev tun")
            kept.forEach { appendLine(it) }
        }
        val cleanName = name.trim().ifEmpty { "OpenVPN profile" }
            .removeSuffix(".ovpn").removeSuffix(".OVPN")
        return ParsedProfile(cleanName, server, needsAuth, config)
    }
}

object OpenVpn {
    private const val PROFILE = "ovpn_profile"
    private const val USER = "ovpn_user"
    private const val PASS = "ovpn_pass"

    @Volatile private var state = VpnState.NO_PROFILE
    @Volatile private var detail = "No OpenVPN profile imported."
    @Volatile private var foreground = false
    @Volatile private var serviceRef: WeakReference<OpenVpnService>? = null
    @Volatile private var lastFailureCategory = ""
    // Tunnel-not-establishing instrumentation
    // (2027-01-01): when the state began, and the last
    // engine event NAME (never info text — it can carry
    // hosts). A stuck CONNECTING must name where it is
    // stuck (RESOLVE/WAIT/RECONNECTING/...) and for how
    // long, not just "still connecting".
    @Volatile private var stateSinceMs = 0L
    @Volatile private var lastEngineEvent = ""
    @Volatile private var lastEngineEventMs = 0L
    @Volatile private var engineEventCount = 0

    fun connectingAgeMs(): Long =
        if (state == VpnState.CONNECTING && stateSinceMs > 0)
            System.currentTimeMillis() - stateSinceMs else 0L

    /** Named reason the tunnel is not up, for ladder
     *  outcomes and Copy-all. Event names and failure
     *  categories only — no hosts, no profile text. */
    fun notUpReason(): String {
        val now = System.currentTimeMillis()
        val ageS = if (stateSinceMs > 0)
            (now - stateSinceMs) / 1000 else -1
        val eventAgeS = if (lastEngineEventMs > 0)
            (now - lastEngineEventMs) / 1000 else -1
        return "state=${state.name.lowercase()} " +
            "state_age_s=$ageS " +
            "last_engine_event=" +
            "${lastEngineEvent.ifEmpty { "none" }} " +
            "event_age_s=$eventAgeS " +
            "engine_events=$engineEventCount " +
            "auto_started=$autoStarted" +
            if (lastFailureCategory.isNotEmpty())
                " last_failure=$lastFailureCategory" else ""
    }

    internal fun noteEngineEvent(ctx: Context, name: String) {
        val clean = name.uppercase()
            .filter { it.isLetterOrDigit() || it == '_' }
            .take(32)
        if (clean.isEmpty()) return
        val changed = clean != lastEngineEvent
        lastEngineEvent = clean
        lastEngineEventMs = System.currentTimeMillis()
        engineEventCount++
        // Transition-only: a RECONNECTING loop logs its
        // arrival once, not every retry.
        if (changed) DiagLog.log(ctx,
            "openvpn: engine event $clean " +
                "state=${state.name.lowercase()} " +
                "connecting_age_s=${connectingAgeMs() / 1000}")
    }

    private val handler = Handler(Looper.getMainLooper())
    private var disconnectLater: Runnable? = null
    private var lanProbeLater: Runnable? = null
    /** True while an on-Wi-Fi auto-connect is deferred waiting
     *  for the route ladder's LAN verdict. */
    @Volatile private var lanDeferralPending = false
    /** Per-PC probe results for the pending deferral. */
    @Volatile private var lanProbe: LanProbeTracker? = null
    /** True when the current tunnel was auto-started (app
     *  open, LAN verdict, route ladder) rather than by a
     *  manual Accounts Connect / Test routes. An auto-started
     *  tunnel is cancelled if LAN proves home while it is
     *  still connecting; a manual one never is. */
    @Volatile private var autoStarted = false
    @Volatile private var autoStartedMs = 0L
    @Volatile private var lastLanNoActionLogMs = 0L
    @Volatile private var lastDeferBlockLogMs = 0L
    @Volatile private var lastProofSuppressLogMs = 0L

    fun onWifi(ctx: Context): Boolean = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        cm.allNetworks.any { net ->
            val caps = cm.getNetworkCapabilities(net)
            caps?.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) == true &&
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) != true
        }
    } catch (e: Exception) { false }

    /** Transports present, for route-ladder network
     *  classification. No SSID: that needs location
     *  permission and would leak into logs. */
    fun networkKinds(ctx: Context): Set<String> = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        cm.allNetworks.mapNotNull { net ->
            val caps = cm.getNetworkCapabilities(net)
                ?: return@mapNotNull null
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        }.toSet()
    } catch (e: Exception) { emptySet() }

    /** Underlying network kind for decision logs. No SSID:
     *  that needs location permission and would leak into logs. */
    private fun networkType(ctx: Context): String = try {
        val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
        val kinds = cm.allNetworks.mapNotNull { net ->
            val caps = cm.getNetworkCapabilities(net) ?: return@mapNotNull null
            when {
                caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN) -> "vpn"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI) -> "wifi"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR) -> "cellular"
                caps.hasTransport(NetworkCapabilities.TRANSPORT_ETHERNET) -> "ethernet"
                else -> "other"
            }
        }.distinct()
        if (kinds.isEmpty()) "none" else kinds.joinToString("+")
    } catch (e: Exception) { "unknown" }

    /** Decision inputs for logs: network kind, home-proof
     *  ages/sources. Mapped only counts as proof on Wi-Fi. */
    private fun proofInputs(ctx: Context): String {
        val now = System.currentTimeMillis()
        val wifi = onWifi(ctx)
        val lanMs = Routes.lastLanSuccessMs()
        val mappedMs = Routes.lastMappedSuccessMs()
        // Home proof is a LAN answer only (2027-01-01):
        // mapped answering on foreign Wi-Fi is the away
        // route, not evidence of home, and must not hold
        // the tunnel off.
        val source = HomeProof.freshSource(lanMs, 0L, now)
        return "network=${networkType(ctx)} wifi=$wifi " +
            "lan_proof_age_s=${HomeProof.ageSecs(lanMs, now)} " +
            "mapped_proof_age_s=${HomeProof.ageSecs(mappedMs, now)} " +
            "home_proof=${source ?: "none"}"
    }

    private fun clearLanDeferral() {
        lanDeferralPending = false
        lanProbe = null
        lanProbeLater?.let { handler.removeCallbacks(it) }
        lanProbeLater = null
    }

    /** Failure verdict is due: every paired PC failed LAN
     *  (or the max-wait cap hit) and the grace elapsed.
     *  Returns true when the deferral ended (tunnel started
     *  or no longer foreground); false when fresh home proof
     *  holds it — recent LAN reachability and/or desktops
     *  answering via mapped on Wi-Fi — in which case the
     *  deferral stays pending and the caller re-checks as
     *  the proof ages. Direct LAN timing out while mapped
     *  answers (2026-12-28 09:57, home Wi-Fi) must not start
     *  the tunnel: a working direct route already exists. */
    private fun lanVerdictFailed(ctx: Context, why: String): Boolean {
        val probe = lanProbe
        if (foreground && onWifi(ctx)) {
            val now = System.currentTimeMillis()
            val source = HomeProof.freshSource(
                Routes.lastLanSuccessMs(), 0L, now)
            if (source != null) {
                if (now - lastProofSuppressLogMs > 60_000) {
                    lastProofSuppressLogMs = now
                    DiagLog.log(ctx, "openvpn: LAN probe verdict " +
                        "held by home proof source=$source ($why " +
                        "failed=${probe?.failedCount ?: 0}/" +
                        "${probe?.expectedIds?.size ?: 0} " +
                        "${proofInputs(ctx)} " +
                        "vpn_state=${state.name}); tunnel stays off")
                }
                return false
            }
        }
        clearLanDeferral()
        if (foreground) {
            DiagLog.log(ctx, "openvpn: LAN probe verdict=failed " +
                "($why failed=${probe?.failedCount ?: 0}/" +
                "${probe?.expectedIds?.size ?: 0} " +
                "${proofInputs(ctx)} " +
                "vpn_state=${state.name}); starting tunnel now")
            start(ctx, "LAN probe failed")
        }
        return true
    }

    /** One paired PC's LAN attempt failed while a LAN-first
     *  deferral is pending. That alone is NOT a verdict — an
     *  asleep PC refuses in the same second the app opens
     *  while another PC answers via LAN moments later. The
     *  tunnel starts only when every paired PC has failed
     *  and the grace window has elapsed (or the max-wait cap
     *  hits). Called by the route ladder per PC. */
    fun lanProbeFailed(ctx: Context, pcId: String, pcName: String) {
        val probe = lanProbe
        if (!lanDeferralPending || probe == null) return
        val now = System.currentTimeMillis()
        val due = probe.recordFailure(pcId, now)
        DiagLog.log(ctx, "openvpn: lan probe $pcName failed " +
            "after ${now - probe.startedMs}ms " +
            "(${probe.failedCount}/${probe.expectedIds.size} " +
            "paired PCs failed, allFailed=${probe.allFailed})")
        if (due) {
            lanVerdictFailed(ctx, "all paired PCs failed LAN")
        } else if (probe.allFailed) {
            // All refused fast; verdict falls when grace ends
            // unless a LAN success lands first.
            val appCtx = ctx.applicationContext
            DiagLog.log(ctx, "openvpn: lan probe all failed, " +
                "verdict scheduled in " +
                "${probe.msUntilVerdict(now)}ms unless LAN answers")
            handler.postDelayed({
                if (lanDeferralPending && lanProbe === probe &&
                    probe.verdictDue(System.currentTimeMillis()))
                    lanVerdictFailed(appCtx,
                        "all paired PCs failed LAN, grace elapsed")
            }, probe.msUntilVerdict(now) + 50)
        }
    }

    /** A paired computer answered over LAN, or through the
     *  router's mapped port while on Wi-Fi: home proven (or
     *  at least a working direct route, so no tunnel needed).
     *  While deferred, the tunnel simply stays off. If an
     *  auto-started tunnel is already connecting (the answer
     *  arrived late), cancel it. A manual Connect is never
     *  cancelled. Mapped off Wi-Fi is the normal away route
     *  and proves nothing about home, so it never acts.
     *  Called by the route ladder on every LAN/mapped
     *  success; source is "lan" or "mapped". */
    fun homeProofSucceeded(ctx: Context, pcName: String, source: String) {
        // Mapped is an away route, never home proof
        // (2027-01-01): it neither cancels nor holds
        // the tunnel, on any network.
        if (source == "mapped") return
        val probe = lanProbe
        if (lanDeferralPending && probe != null) {
            val elapsed = System.currentTimeMillis() - probe.startedMs
            clearLanDeferral()
            DiagLog.log(ctx, "openvpn: home proof via $source " +
                "($pcName) after ${elapsed}ms " +
                "(${probe.failedCount}/${probe.expectedIds.size} " +
                "had failed LAN, ${proofInputs(ctx)}); " +
                "tunnel stays off")
            if (state == VpnState.OFF)
                setState(ctx, VpnState.OFF,
                    "Tunnel off — home network reachable; starts " +
                        "automatically if needed.")
            return
        }
        if (autoStarted && foreground && onWifi(ctx) &&
            (state == VpnState.CONNECTING ||
                state == VpnState.CONNECTED)) {
            val elapsed = System.currentTimeMillis() - autoStartedMs
            DiagLog.log(ctx, "openvpn: home proof via $source " +
                "($pcName) ${elapsed}ms after auto-start " +
                "(vpn_state=${state.name} ${proofInputs(ctx)}); " +
                "cancelling tunnel")
            autoStarted = false
            stop(ctx, "home proof via $source ($pcName)")
            DiagLog.log(ctx, "openvpn: tunnel cancel issued " +
                "reason=home-proof source=$source pc=$pcName " +
                "state_after=${state.name}")
            if (state == VpnState.OFF || state == VpnState.CONNECTING)
                setState(ctx, VpnState.OFF,
                    "Tunnel off — home network reachable; starts " +
                        "automatically if needed.")
            return
        }
        // Home proof but no cancel: say why, at most once
        // a minute, so a future log never leaves it ambiguous.
        // Mapped successes repeat every poll, so the throttle
        // matters here.
        val nowMs = System.currentTimeMillis()
        if (nowMs - lastLanNoActionLogMs > 60_000) {
            lastLanNoActionLogMs = nowMs
            DiagLog.log(ctx, "openvpn: home proof via $source " +
                "($pcName), no tunnel action " +
                "(autoStarted=$autoStarted foreground=$foreground " +
                "vpn_state=${state.name} " +
                "deferralPending=$lanDeferralPending " +
                "${proofInputs(ctx)})")
        }
    }

    fun snapshot(ctx: Context): VpnSnapshot {
        val store = Store(ctx)
        val name = store.get("ovpn_name") ?: ""
        if (name.isEmpty()) {
            return VpnSnapshot(
                VpnState.NO_PROFILE, "No OpenVPN profile imported (Accounts).",
                "", "", false, false,
            )
        }
        // Reconcile a stale in-memory state after process death:
        // if nothing is running, the tunnel is simply off.
        if ((state == VpnState.CONNECTED || state == VpnState.CONNECTING) &&
            serviceRef?.get() == null
        ) {
            state = VpnState.OFF
            stateSinceMs = System.currentTimeMillis()
            detail = "Tunnel is off."
        }
        if (state == VpnState.NO_PROFILE) {
            state = VpnState.OFF
            stateSinceMs = System.currentTimeMillis()
            detail = "Tunnel is off."
        }
        return VpnSnapshot(
            state, detail, name, store.get("ovpn_server") ?: "",
            store.get("ovpn_needs_auth") == "1",
            store.get("s_$USER") != null,
        )
    }

    internal fun setState(ctx: Context, next: VpnState, why: String) {
        if (state != next || detail != why) {
            DiagLog.log(ctx, "openvpn: ${state.name} -> ${next.name} ($why)")
        }
        if (state != next) {
            // Capture the connecting spell before the
            // clock resets: how long establishment took
            // and the last engine event before CONNECTED.
            if (next == VpnState.CONNECTED)
                DiagLog.log(ctx, "openvpn: tunnel up " +
                    "after_connecting=(${notUpReason()})")
            stateSinceMs = System.currentTimeMillis()
            if (next == VpnState.CONNECTING) {
                engineEventCount = 0
                lastEngineEvent = ""
                lastEngineEventMs = 0L
            }
        }
        state = next
        detail = why
        if (next == VpnState.FAILED || next == VpnState.AUTH_FAILED)
            lastFailureCategory = why
        // Card only while the tunnel is connecting/up; every
        // other state (off at home, failed, revoked, no
        // profile) cancels it so it can never linger stale.
        if (next != VpnState.CONNECTING && next != VpnState.CONNECTED)
            NotifDiag.cancelVpnCard(ctx, "state=${next.name}")
    }

    /** Import (or replace) the profile. Credentials may be null
     *  when the profile needs none, or supplied by the prompt. */
    fun importProfile(
        ctx: Context, name: String, text: String,
        username: String?, password: String?,
    ): ParsedProfile {
        val parsed = OpenVpnProfile.parse(name, text)
        stop(ctx, "profile replaced")
        val store = Store(ctx)
        store.putSecret(PROFILE, parsed.config)
        store.put("ovpn_name", parsed.name)
        store.put("ovpn_server", parsed.server)
        store.put("ovpn_needs_auth", if (parsed.needsAuth) "1" else "0")
        store.put("ovpn_auto", null) // legacy toggle, removed: imported profile always auto-connects
        if (username != null) store.putSecret(USER, username.ifEmpty { null })
        if (password != null) store.putSecret(PASS, password.ifEmpty { null })
        if (!parsed.needsAuth && username == null && password == null) {
            // Keep any existing credentials: re-importing the same
            // server profile should not force re-entry.
        }
        setState(ctx, VpnState.OFF, "Profile imported; tunnel is off.")
        DiagLog.log(ctx, "openvpn: profile imported (needsAuth=${parsed.needsAuth})")
        return parsed
    }

    fun updateCredentials(ctx: Context, username: String, password: String?) {
        stop(ctx, "credentials changed")
        val store = Store(ctx)
        store.putSecret(USER, username.ifEmpty { null })
        if (password != null) store.putSecret(PASS, password.ifEmpty { null })
        if (snapshot(ctx).hasProfile)
            setState(ctx, VpnState.OFF, "Credentials saved; tunnel is off.")
        DiagLog.log(ctx, "openvpn: credentials updated")
    }

    fun clearCredentials(ctx: Context) {
        stop(ctx, "credentials cleared")
        val store = Store(ctx)
        store.putSecret(USER, null)
        store.putSecret(PASS, null)
        if (snapshot(ctx).hasProfile)
            setState(ctx, VpnState.OFF, "Credentials cleared; tunnel is off.")
        DiagLog.log(ctx, "openvpn: credentials cleared")
    }

    fun removeProfile(ctx: Context) {
        stop(ctx, "profile removed")
        val store = Store(ctx)
        store.putSecret(PROFILE, null)
        store.putSecret(USER, null)
        store.putSecret(PASS, null)
        store.put("ovpn_name", null)
        store.put("ovpn_server", null)
        store.put("ovpn_needs_auth", null)
        setState(ctx, VpnState.NO_PROFILE, "No OpenVPN profile imported (Accounts).")
        DiagLog.log(ctx, "openvpn: profile removed")
    }

    internal fun storedConfig(ctx: Context): String? = Store(ctx).secret(PROFILE)
    internal fun storedUsername(ctx: Context): String = Store(ctx).secret(USER) ?: ""
    internal fun storedPassword(ctx: Context): String = Store(ctx).secret(PASS) ?: ""

    /** Android's one-time VPN consent intent, or null if granted. */
    fun permissionIntent(ctx: Context): Intent? = VpnService.prepare(ctx)

    fun otherVpnActive(ctx: Context): Boolean {
        if (state == VpnState.CONNECTING || state == VpnState.CONNECTED)
            return false
        return try {
            val cm = ctx.getSystemService(Context.CONNECTIVITY_SERVICE)
                as ConnectivityManager
            cm.allNetworks.any { network ->
                cm.getNetworkCapabilities(network)
                    ?.hasTransport(NetworkCapabilities.TRANSPORT_VPN) == true
            }
        } catch (e: Exception) {
            false
        }
    }

    /**
     * Start the tunnel. Returns a plain reason when it cannot
     * start, or null when connecting/connected. An imported
     * profile always auto-connects when Companion opens;
     * removing the profile is the off switch.
     */
    @Synchronized
    fun start(ctx: Context, reason: String): String? {
        // Any explicit start (manual Connect, ladder VPN rung,
        // LAN-probe failure) ends a pending deferral.
        clearLanDeferral()
        val snap = snapshot(ctx)
        if (!snap.hasProfile) return "no OpenVPN profile imported (Accounts)"
        if (snap.state == VpnState.CONNECTED ||
            snap.state == VpnState.CONNECTING) {
            // A manual Connect on an auto-started tunnel
            // adopts it: LAN success must not cancel it.
            if (reason == "Accounts connect" ||
                reason == "Test routes") autoStarted = false
            return null
        }
        if (snap.needsAuth && !snap.hasCredentials) {
            setState(ctx, VpnState.OFF,
                "This profile needs a username and password (Accounts).")
            return "profile needs a username and password (Accounts)"
        }
        if (serviceRef?.get()?.isStopping() == true)
            return "tunnel is disconnecting — try again in a moment"
        if (otherVpnActive(ctx)) {
            setState(ctx, VpnState.FAILED,
                "Another VPN is active — Android allows only one at a time.")
            return "another VPN is active (Android allows only one)"
        }
        if (permissionIntent(ctx) != null) {
            setState(ctx, VpnState.PERMISSION_NEEDED,
                "Android VPN permission needed — grant it in Accounts.")
            return "VPN permission needed (Accounts)"
        }
        autoStarted = reason != "Accounts connect" &&
            reason != "Test routes"
        autoStartedMs = System.currentTimeMillis()
        setState(ctx, VpnState.CONNECTING, "Connecting…")
        DiagLog.log(ctx, "openvpn: start requested ($reason, " +
            "${proofInputs(ctx)})")
        return try {
            val intent = Intent(ctx, OpenVpnService::class.java)
                .setAction(OpenVpnService.ACTION_START)
            if (Build.VERSION.SDK_INT >= 26) ctx.startForegroundService(intent)
            else ctx.startService(intent)
            null
        } catch (e: Exception) {
            setState(ctx, VpnState.FAILED,
                "Tunnel could not start (${e.javaClass.simpleName}).")
            "tunnel could not start (${e.javaClass.simpleName})"
        }
    }

    @Synchronized
    fun stop(ctx: Context, reason: String) {
        if (autoStartedMs > 0 && (state == VpnState.CONNECTING ||
                state == VpnState.CONNECTED))
            DiagLog.log(ctx, "openvpn: tunnel stopping " +
                "reason=$reason state=${state.name} " +
                "autoStarted=$autoStarted lifetime_ms=" +
                "${System.currentTimeMillis() - autoStartedMs}")
        autoStarted = false
        cancelDisconnectLater()
        val service = serviceRef?.get()
        if (service != null) {
            DiagLog.log(ctx, "openvpn: stop requested ($reason)")
            service.shutdown(reason)
        } else if (snapshot(ctx).hasProfile &&
            state != VpnState.AUTH_FAILED && state != VpnState.FAILED
        ) {
            setState(ctx, VpnState.OFF, "Tunnel is off.")
        }
    }

    internal fun attachService(service: OpenVpnService) {
        serviceRef = WeakReference(service)
    }

    internal fun detachService(service: OpenVpnService) {
        if (serviceRef?.get() === service) serviceRef = null
    }

    fun appForeground(ctx: Context) {
        foreground = true
        cancelDisconnectLater()
        // Foreground transition resets asleep backoffs instantly.
        Routes.resetBackoff(why = "foreground")
        val snap = snapshot(ctx)
        if (snap.hasProfile &&
            snap.state != VpnState.CONNECTED &&
            snap.state != VpnState.CONNECTING &&
            snap.state != VpnState.AUTH_FAILED
        ) {
            // LAN-first: on Wi-Fi, always defer until the
            // route ladder's LAN probe gives a verdict — LAN
            // success keeps the tunnel off, LAN failure starts
            // it. No freshness requirement and no expiry into
            // a start: both raced the first poll and connected
            // at home. Off Wi-Fi (5G) this is START_NOW, the
            // old auto-connect.
            val wifi = onWifi(ctx)
            val lastLan = Routes.lastLanSuccessMs()
            // VPN-centered (2027-01-01): only Wi-Fi
            // with fresh LAN proof defers. Foreign
            // Wi-Fi pre-warms the tunnel now; a later
            // LAN answer cancels the auto-start.
            val prewarm = tunnelPrewarmOnForeground(
                wifi, lastLan, System.currentTimeMillis())
            val decision = LanFirst.decide(
                hasProfile = snap.hasProfile,
                tunnelUpOrConnecting = false,
                authFailed = snap.state == VpnState.AUTH_FAILED,
                permissionNeeded =
                    snap.state == VpnState.PERMISSION_NEEDED,
                onWifi = wifi && !prewarm,
                lastLanSuccessMs = lastLan,
                nowMs = System.currentTimeMillis(),
            )
            DiagLog.log(ctx, "openvpn: auto-connect decision=" +
                "$decision ${proofInputs(ctx)} " +
                "vpn_state=${snap.state.name} " +
                "paired=${Pcs.list(ctx).size} " +
                "autoStarted=$autoStarted)")
            if (decision == LanFirstDecision.DEFER_LAN_PROBE) {
                setState(ctx, VpnState.OFF,
                    "Tunnel off — on Wi-Fi; starts automatically " +
                        "if the home network doesn't answer.")
                lanDeferralPending = true
                val paired = Pcs.list(ctx)
                lanProbe = LanProbeTracker(
                    paired.map { it.id }.toSet(),
                    System.currentTimeMillis())
                DiagLog.log(ctx, "openvpn: lan probe started " +
                    "pcs=${paired.size} " +
                    "grace=${LanFirst.PROBE_GRACE_MS}ms " +
                    "maxWait=${LanFirst.PROBE_MAX_WAIT_MS}ms")
                val appCtx = ctx.applicationContext
                var waitedLogged = false
                lateinit var probe: Runnable
                probe = Runnable {
                    if (!lanDeferralPending || !foreground)
                        return@Runnable
                    if (!onWifi(appCtx)) {
                        // Left Wi-Fi while deferred (walked out
                        // of the house with Companion open):
                        // auto-connect as on 5G.
                        DiagLog.log(appCtx, "openvpn: left Wi-Fi " +
                            "while deferred " +
                            "(network=${networkType(appCtx)}); " +
                            "starting tunnel")
                        start(appCtx, "left Wi-Fi while deferred")
                        return@Runnable
                    }
                    if (lanProbe?.verdictDue(
                            System.currentTimeMillis()) == true) {
                        // Fresh home proof can hold the verdict;
                        // keep re-checking as that proof ages
                        // instead of deferring forever.
                        if (!lanVerdictFailed(appCtx,
                                "max-wait cap, not every PC reported") &&
                            lanDeferralPending)
                            handler.postDelayed(probe,
                                LanFirst.PROBE_WINDOW_MS)
                        return@Runnable
                    }
                    if (!waitedLogged) {
                        waitedLogged = true
                        DiagLog.log(appCtx, "openvpn: still " +
                            "deferred on Wi-Fi, waiting for LAN " +
                            "probe verdict (network=" +
                            "${networkType(appCtx)} " +
                            "vpn_state=${state.name})")
                    }
                    handler.postDelayed(probe,
                        LanFirst.PROBE_WINDOW_MS)
                }
                lanProbeLater?.let { handler.removeCallbacks(it) }
                lanProbeLater = probe
                handler.postDelayed(probe, LanFirst.PROBE_WINDOW_MS)
                return
            }
            val reason = start(ctx, "Companion opened")
            if (reason?.contains("disconnecting") == true) {
                // Reopened while the background disconnect was
                // still finishing: retry once it settles.
                val appCtx = ctx.applicationContext
                handler.postDelayed({
                    if (foreground) start(appCtx, "Companion reopened")
                }, 3_000)
            }
        }
    }

    fun appBackground(ctx: Context) {
        foreground = false
        clearLanDeferral()
        if (state != VpnState.CONNECTED && state != VpnState.CONNECTING)
            return
        cancelDisconnectLater()
        val appCtx = ctx.applicationContext
        val runnable = Runnable {
            disconnectLater = null
            if (!foreground) stop(appCtx, "Companion in background")
        }
        disconnectLater = runnable
        // Grace period: the file picker, VPN consent sheet, and
        // brief app switches must not flap the tunnel.
        handler.postDelayed(runnable, 300_000)
        DiagLog.log(ctx, "openvpn: background disconnect scheduled (300s warm grace)")
    }

    private fun cancelDisconnectLater() {
        disconnectLater?.let { handler.removeCallbacks(it) }
        disconnectLater = null
    }

    /**
     * Route-ladder entry: make sure the tunnel is up (starting it
     * only when allowed) and wait a bounded time. Returns null
     * when connected, else the plain reason for Test routes.
     *
     * Ordinary polling never surprise-starts the VPN from the
     * background and never retries an authentication failure;
     * an explicit Test routes run may start it and retry.
     */
    fun ensureConnected(
        ctx: Context, waitMs: Long, explicitTest: Boolean,
    ): String? {
        val snap = snapshot(ctx)
        if (!snap.hasProfile) return "no OpenVPN profile imported (Accounts)"
        if (snap.state == VpnState.CONNECTED) return null
        // The route ladder's VPN rung must not bypass a
        // pending LAN-first deferral: an asleep PC reaching
        // its VPN rung in the same second the app opens used
        // to start the tunnel before the awake PC's LAN
        // answer landed. Explicit Test routes may.
        if (lanDeferralPending && !explicitTest) {
            val nowMs = System.currentTimeMillis()
            if (nowMs - lastDeferBlockLogMs > 30_000) {
                lastDeferBlockLogMs = nowMs
                val probe = lanProbe
                DiagLog.log(ctx, "openvpn: route ladder VPN " +
                    "rung held by LAN deferral " +
                    "(failed=${probe?.failedCount ?: 0}/" +
                    "${probe?.expectedIds?.size ?: 0} " +
                    "probe_age_ms=" +
                    "${probe?.let { nowMs - it.startedMs } ?: -1} " +
                    "${proofInputs(ctx)})")
            }
            return "waiting for LAN probe verdict (on Wi-Fi)"
        }
        // Fresh home proof = never start, whatever PC the
        // ladder is chasing (2026-12-28 12:44: route ladder
        // started the tunnel at home for the sleeping Mac
        // with lan_proof_age_s=1, cancelled 20 s later).
        // An unreachable target at home is asleep/off, not
        // a reason to tunnel. Explicit Test routes may.
        if (!explicitTest && onWifi(ctx)) {
            val source = HomeProof.freshSource(
                Routes.lastLanSuccessMs(), 0L,
                System.currentTimeMillis())
            if (source != null) {
                val nowMs = System.currentTimeMillis()
                if (nowMs - lastProofSuppressLogMs > 60_000) {
                    lastProofSuppressLogMs = nowMs
                    DiagLog.log(ctx, "openvpn: route ladder VPN " +
                        "rung held by home proof source=$source " +
                        "(${proofInputs(ctx)}); tunnel stays off")
                }
                // Name the proof: "home reachable" while
                // out read as a bug in the 2027-01-01
                // bundle; the age/source shows it was a
                // fresh LAN answer from another computer.
                val proofAgeS = HomeProof.ageSecs(
                    Routes.lastLanSuccessMs(),
                    System.currentTimeMillis())
                return "home network reachable — tunnel " +
                    "not needed (proof=$source " +
                    "lan_proof_age_s=$proofAgeS)"
            }
        }
        if (snap.state == VpnState.AUTH_FAILED && !explicitTest)
            return "authentication failed — check the OpenVPN username/password in Accounts"
        if (snap.state == VpnState.PERMISSION_NEEDED && !explicitTest)
            return "VPN permission needed (Accounts)"
        val mayStart = explicitTest || foreground
        if (snap.state != VpnState.CONNECTING) {
            if (!mayStart) {
                return if (!foreground)
                    "tunnel is off (Companion in background)"
                else "tunnel is off"
            }
            start(ctx, if (explicitTest) "Test routes" else "route ladder")
                ?.let { return it }
        }
        // Cap the wait when the tunnel has already been
        // connecting a long time (2027-01-01): earlier
        // calls paid for this attempt; this one glances
        // and falls through to Mapped. Test routes keep
        // their full wait.
        val effectiveWaitMs = if (explicitTest) waitMs
            else vpnWaitCapMs(connectingAgeMs(), waitMs)
        if (effectiveWaitMs < waitMs)
            logThrottledWait(ctx, waitMs, effectiveWaitMs)
        val deadline = System.currentTimeMillis() +
            effectiveWaitMs
        while (System.currentTimeMillis() < deadline) {
            when (state) {
                VpnState.CONNECTED -> return null
                VpnState.AUTH_FAILED ->
                    return "authentication failed — check the OpenVPN username/password in Accounts"
                VpnState.PERMISSION_NEEDED -> return "VPN permission needed (Accounts)"
                VpnState.REVOKED ->
                    return "another VPN took over (Android allows only one)"
                VpnState.FAILED -> return detail
                VpnState.OFF -> return detail
                VpnState.NO_PROFILE ->
                    return "no OpenVPN profile imported (Accounts)"
                VpnState.CONNECTING -> Thread.sleep(200)
            }
        }
        if (state == VpnState.CONNECTED) return null
        val reason = "still connecting — " + notUpReason()
        DiagLog.log(ctx, "openvpn: wait expired " +
            "waited_ms=$effectiveWaitMs " +
            "requested_ms=$waitMs reason=$reason " +
            "(${proofInputs(ctx)})")
        return reason
    }

    @Volatile private var lastWaitCapLogMs = 0L
    private fun logThrottledWait(ctx: Context,
                                 requestedMs: Long,
                                 cappedMs: Long) {
        val now = System.currentTimeMillis()
        if (now - lastWaitCapLogMs < 30_000) return
        lastWaitCapLogMs = now
        DiagLog.log(ctx, "openvpn: VPN wait capped " +
            "requested_ms=$requestedMs capped_ms=$cappedMs " +
            "reason=${notUpReason()}")
    }

    fun isForeground(): Boolean = foreground
    fun failureCategory(): String = lastFailureCategory
}

/** Engine wrapper: credentials in, classified events out. Raw
 *  engine log text is never recorded — it can carry hosts and
 *  addresses; only the failure category is kept. */
private class CompanionOpenVpnEngine(
    service: OpenVpnService,
    config: String,
    private val username: String,
    private val password: String,
    private val onEvent: (String, String, Boolean, Boolean) -> Unit,
    private val onLog: (String) -> Unit,
) : OpenVPNThreadv3(service, config) {

    override fun provide_creds(creds: ClientAPI_ProvideCreds): ClientAPI_Status {
        creds.username = username
        creds.password = password
        creds.cachePassword = false
        return super.provide_creds(creds)
    }

    override fun event(event: ClientAPI_Event) {
        onEvent(event.name ?: "", event.info ?: "", event.error, event.fatal)
    }

    override fun log(info: ClientAPI_LogInfo) {
        onLog(info.text ?: "")
    }

    override fun pause_on_connection_timeout(): Boolean = false
}

class OpenVpnService : VpnService(), IOpenVPNService {
    companion object {
        const val ACTION_START = "com.shawnrodis.homesteadcompanion.OVPN_START"
        const val ACTION_STOP = "com.shawnrodis.homesteadcompanion.OVPN_STOP"
        // v2: created with lockscreenVisibility=SECRET; the
        // _min channel predated that setting and channels are
        // immutable after creation, so it could never gain it.
        private const val CHANNEL = "openvpn_v2"
        private val OLD_CHANNELS = listOf("openvpn_min", "openvpn")
        // Reserved ids: 18782 Find My Phone listen, 18783
        // here, 18784 ring, 18785 update install prompt. The
        // updater once posted its HIGH-importance prompt on
        // 18783 too, replacing this notification on a
        // different channel under the same id.
        private const val NOTIF_ID = 18783
    }

    private var engine: CompanionOpenVpnEngine? = null
    private var engineThread: Thread? = null
    private var tun: ParcelFileDescriptor? = null
    @Volatile private var stopping = false
    @Volatile private var sawConnected = false
    @Volatile private var failureDetail: String? = null

    // TUN builder state collected from the engine.
    private var mtu = 1500
    private var localIp: CIDRIP? = null
    private var localIpv6: String? = null
    private val dnsServers = linkedSetOf<String>()
    private var searchDomain: String? = null
    private val includedRoutes = linkedSetOf<Pair<String, Int>>()
    private val excludedRoutes = linkedSetOf<Pair<String, Int>>()

    override fun onCreate() {
        super.onCreate()
        DiagLog.installCrashHandler(this)
        OpenVpn.attachService(this)
    }

    override fun onStartCommand(intent: Intent?, flags: Int, startId: Int): Int {
        when (intent?.action) {
            ACTION_STOP -> {
                shutdown("notification stop")
                return START_NOT_STICKY
            }
            else -> {
                startForegroundCompat("Connecting…")
                startEngine()
            }
        }
        return START_NOT_STICKY
    }

    private fun startEngine() {
        synchronized(this) {
            if (engineThread?.isAlive == true) return
            stopping = false
            sawConnected = false
            failureDetail = null
            resetTunState()
            val config = OpenVpn.storedConfig(this)
            if (config.isNullOrEmpty()) {
                OpenVpn.setState(this, VpnState.NO_PROFILE,
                    "No OpenVPN profile imported (Accounts).")
                stopSelf()
                return
            }
            val created = CompanionOpenVpnEngine(
                this, config,
                OpenVpn.storedUsername(this),
                OpenVpn.storedPassword(this),
                onEvent = { name, info, error, fatal ->
                    handleEvent(name, info, error, fatal)
                },
                onLog = { text -> classifyLog(text) },
            )
            engine = created
            engineThread = thread(name = "homestead-openvpn", isDaemon = true) {
                try {
                    created.run()
                } catch (e: Exception) {
                    if (!stopping) {
                        failureDetail =
                            "OpenVPN engine stopped (${e.javaClass.simpleName})."
                    }
                } finally {
                    engineFinished()
                }
            }
        }
    }

    private fun handleEvent(name: String, info: String, error: Boolean, fatal: Boolean) {
        OpenVpn.noteEngineEvent(this, name)
        val combined = "$name $info".uppercase()
        when {
            name == "CONNECTED" -> {
                sawConnected = true
                failureDetail = null
                OpenVpn.setState(this, VpnState.CONNECTED,
                    "Connected — only Companion traffic uses this tunnel.")
                updateNotification("Connected (Companion only)")
                NotifDiag.dump(this, "vpn-connected")
            }
            "AUTH_FAILED" in combined || "AUTHENTICATION FAILED" in combined -> {
                failureDetail = "Authentication failed — check the OpenVPN username/password in Accounts."
                OpenVpn.setState(this, VpnState.AUTH_FAILED, failureDetail!!)
            }
            name == "INFO" && (info.startsWith("OPEN_URL:") ||
                info.startsWith("CR_TEXT:") || info.startsWith("WEB_AUTH:")) -> {
                failureDetail = "This profile needs web/challenge sign-in, which Companion cannot do."
                OpenVpn.setState(this, VpnState.FAILED, failureDetail!!)
            }
            name in setOf("RESOLVE", "WAIT", "RECONNECTING", "CONNECTING",
                "GET_CONFIG", "ASSIGN_IP", "ADD_ROUTES") -> {
                if (!stopping && !sawConnected)
                    OpenVpn.setState(this, VpnState.CONNECTING, "Connecting…")
            }
            name == "DISCONNECTED" -> {
                if (!stopping && failureDetail == null)
                    failureDetail = "Server closed the connection."
            }
            error || fatal -> {
                if (failureDetail == null)
                    failureDetail = classifyFailure(combined)
            }
            else -> {
                // State names only in diagnostics, never info text.
                DiagLog.log(this, "openvpn: engine event $name")
            }
        }
    }

    private fun classifyLog(text: String) {
        val upper = text.uppercase()
        val category = when {
            "AUTH_FAILED" in upper || "AUTHENTICATION FAILED" in upper ->
                "Authentication failed — check the OpenVPN username/password in Accounts."
            "VERIFY ERROR" in upper || "CERTIFICATE VERIFY FAILED" in upper ||
                "TLS ERROR" in upper || "TLS HANDSHAKE FAILED" in upper ->
                "TLS/certificate check failed — the profile may be expired or for another server."
            "RESOLVE" in upper && ("FAILED" in upper || "CANNOT" in upper) ->
                "Server name did not resolve — check the profile's server address."
            "CONNECTION REFUSED" in upper ->
                "Server refused the connection — check the profile's port/protocol."
            "TIMED OUT" in upper || "TIMEOUT" in upper ->
                "Server unreachable — connection timed out."
            "OPTIONS ERROR" in upper || "UNRECOGNIZED OPTION" in upper ||
                "PARSE ERROR" in upper ->
                "The engine rejected this profile — it may use options Companion cannot honour."
            else -> null
        }
        if (category != null && failureDetail == null) {
            failureDetail = category
            DiagLog.log(this, "openvpn: failure category " +
                "recorded: $category (${OpenVpn.notUpReason()})")
        }
    }

    private fun classifyFailure(combined: String): String = when {
        "AUTH" in combined ->
            "Authentication failed — check the OpenVPN username/password in Accounts."
        "CERT" in combined || "TLS" in combined ->
            "TLS/certificate check failed — the profile may be expired or for another server."
        "RESOLVE" in combined || "DNS" in combined ->
            "Server name did not resolve — check the profile's server address."
        "TIMEOUT" in combined || "UNREACHABLE" in combined ->
            "Server unreachable — connection timed out."
        else -> "OpenVPN connection failed."
    }

    private fun engineFinished() {
        synchronized(this) {
            engine = null
            engineThread = null
            closeTun()
        }
        if (stopping) {
            if (OpenVpn.snapshot(this).hasProfile)
                OpenVpn.setState(this, VpnState.OFF, "Tunnel is off.")
        } else {
            val why = failureDetail ?: if (sawConnected)
                "Tunnel disconnected."
            else
                "OpenVPN could not connect — check the profile and server."
            val next = if (why.startsWith("Authentication failed"))
                VpnState.AUTH_FAILED else VpnState.FAILED
            OpenVpn.setState(this, next, why)
        }
        stopForeground(STOP_FOREGROUND_REMOVE)
        NotifDiag.cancelVpnCard(this, "engine-finished")
        NotifDiag.dump(this, "vpn-off")
        stopSelf()
    }

    internal fun isStopping(): Boolean = stopping

    @Synchronized
    fun shutdown(reason: String) {
        if (stopping) return
        stopping = true
        OpenVpn.setState(this,
            if (sawConnected) VpnState.CONNECTED else VpnState.CONNECTING,
            "Disconnecting…")
        DiagLog.log(this, "openvpn: shutting down ($reason)")
        try { engine?.stop() } catch (e: Exception) { /* already down */ }
        closeTun()
        if (engineThread?.isAlive != true) {
            if (OpenVpn.snapshot(this).hasProfile)
                OpenVpn.setState(this, VpnState.OFF, "Tunnel is off.")
            stopForeground(STOP_FOREGROUND_REMOVE)
            NotifDiag.cancelVpnCard(this, "shutdown")
            NotifDiag.dump(this, "vpn-off")
            stopSelf()
        }
        // If the engine thread is alive, engineFinished() posts
        // the final OFF state when native connect() returns.
    }

    override fun onRevoke() {
        DiagLog.log(this, "openvpn: revoked — another VPN took over")
        stopping = true
        try { engine?.stop() } catch (e: Exception) { /* already down */ }
        closeTun()
        OpenVpn.setState(this, VpnState.REVOKED,
            "Another VPN took over — Android allows only one at a time.")
        stopForeground(STOP_FOREGROUND_REMOVE)
        NotifDiag.cancelVpnCard(this, "revoked")
        NotifDiag.dump(this, "vpn-off")
        stopSelf()
        super.onRevoke()
    }

    override fun onDestroy() {
        NotifDiag.cancelVpnCard(this, "service-destroyed")
        OpenVpn.detachService(this)
        closeTun()
        super.onDestroy()
    }

    private fun closeTun() {
        try { tun?.close() } catch (e: Exception) { /* already closed */ }
        tun = null
    }

    private fun resetTunState() {
        mtu = 1500
        localIp = null
        localIpv6 = null
        dnsServers.clear()
        searchDomain = null
        includedRoutes.clear()
        excludedRoutes.clear()
    }

    // ---- IOpenVPNService: collect, then establish in openTun ----

    override fun setMtu(mtu: Int) { if (mtu in 576..9000) this.mtu = mtu }
    override fun addDNS(dns: String?) {
        dns?.takeIf { it.isNotBlank() }?.let { dnsServers += it }
    }
    override fun addRoute(route: CIDRIP?, included: Boolean) {
        if (route == null) return
        val entry = route.ip to route.len
        if (included) includedRoutes += entry else excludedRoutes += entry
    }
    override fun addRoute(
        network: String?, netmask: String?, gateway: String?, device: String?,
    ) {
        // reroute-gw arrives here as 0.0.0.0/0.0.0.0 via tun.
        if (network.isNullOrBlank()) return
        val prefix = netmask?.let { mask ->
            try {
                InetAddress.getByName(mask).address.sumOf {
                    Integer.bitCount(it.toInt() and 0xff)
                }
            } catch (e: Exception) { null }
        } ?: if (network == "0.0.0.0") 0 else 32
        includedRoutes += network to prefix
    }
    override fun addRoutev6(route: String?, device: String?) {
        if (route.isNullOrBlank()) return
        // The library tags excluded IPv6 routes with a placeholder
        // device name; everything else is an included route.
        val parts = route.split("/", limit = 2)
        val prefix = parts.getOrNull(1)?.toIntOrNull() ?: 128
        val entry = parts[0] to prefix
        if (device == "wifi0") excludedRoutes += entry
        else includedRoutes += entry
    }
    override fun setDomain(domain: String?) {
        searchDomain = domain?.takeIf { it.isNotBlank() }
    }
    override fun addHttpProxy(host: String?, port: Int): Boolean = false
    override fun setLocalIP(ip: CIDRIP?) { localIp = ip }
    override fun setLocalIPv6(ip: String?) { localIpv6 = ip }
    override fun protectFd(fd: Int): Boolean = protect(fd)
    override fun trigger_sso(url: String?) {
        failureDetail =
            "This profile needs web/challenge sign-in, which Companion cannot do."
        OpenVpn.setState(this, VpnState.FAILED, failureDetail!!)
    }
    override val ctResolver: android.content.ContentResolver?
        get() = contentResolver
    override val connectivityManager: ConnectivityManager?
        get() = getSystemService(Context.CONNECTIVITY_SERVICE)
            as ConnectivityManager
    override fun openvpnStopped() {
        // shutdown()/engineFinished() own the state transition.
    }
    override fun updateStateThread(state: ConnectionState) {
        // Companion's engine wrapper classifies events itself.
    }

    override fun openTun(): ParcelFileDescriptor? {
        val builder = Builder()
            .setSession("Homestead Companion OpenVPN")
            .setMtu(mtu)
            .setBlocking(false)
        // The whole point: only Companion's own traffic enters.
        try {
            builder.addAllowedApplication(packageName)
        } catch (e: Exception) {
            failureDetail = "Android refused the per-app tunnel setup."
            DiagLog.log(this, "openvpn: addAllowedApplication failed")
            return null
        }
        var addressed = false
        localIp?.let { ip ->
            try {
                builder.addAddress(ip.ip, ip.len)
                addressed = true
            } catch (e: Exception) {
                DiagLog.log(this, "openvpn: IPv4 tunnel address refused")
            }
        }
        localIpv6?.let { raw ->
            val parts = raw.split("/", limit = 2)
            try {
                builder.addAddress(parts[0], parts.getOrNull(1)?.toIntOrNull() ?: 128)
                addressed = true
            } catch (e: Exception) {
                DiagLog.log(this, "openvpn: IPv6 tunnel address refused")
            }
        }
        if (!addressed) {
            failureDetail = "The server gave Companion no tunnel address."
            return null
        }
        for (dns in dnsServers) {
            try { builder.addDnsServer(dns) } catch (e: Exception) { /* skip */ }
        }
        searchDomain?.let { domain ->
            try { builder.addSearchDomain(domain) } catch (e: Exception) { /* skip */ }
        }
        // Routes the server/profile asked for, minus exclusions
        // Android can express directly (API 33+). On older Android
        // an excluded subnet inside an included one stays routed;
        // the per-app allow-list still bounds the blast radius to
        // Companion itself.
        for ((address, prefix) in includedRoutes) {
            try { builder.addRoute(address, prefix) } catch (e: Exception) {
                DiagLog.log(this, "openvpn: one pushed route was refused")
            }
        }
        if (Build.VERSION.SDK_INT >= 33) {
            for ((address, prefix) in excludedRoutes) {
                try { builder.excludeRoute(
                    android.net.IpPrefix(InetAddress.getByName(address), prefix)
                ) } catch (e: Exception) { /* best effort */ }
            }
        }
        // Paired computers must be reachable at their LAN addresses even
        // when the profile pushes no LAN/default route — that is
        // the route this rung exists for.
        for (pc in Pcs.list(this)) {
            val host = pc.host.trim().trim('[', ']')
            if (host.isEmpty()) continue
            try {
                val addr = InetAddress.getByName(host)
                val literal = addr.hostAddress ?: host
                builder.addRoute(literal, if (literal.contains(':')) 128 else 32)
                DiagLog.log(this, "openvpn: paired-PC host route added")
            } catch (e: Exception) {
                DiagLog.log(this, "openvpn: paired-PC host route refused")
            }
        }
        if (Build.VERSION.SDK_INT >= 29) builder.setMetered(false)
        val established = try {
            builder.establish()
        } catch (e: Exception) {
            failureDetail = "Android refused to establish the tunnel."
            DiagLog.log(this, "openvpn: establish failed (${e.javaClass.simpleName})")
            null
        }
        if (established == null && failureDetail == null)
            failureDetail = "Android refused to establish the tunnel."
        tun = established
        return established
    }

    // ---- foreground notification ----

    private fun startForegroundCompat(text: String) {
        val notification = notification(text)
        if (Build.VERSION.SDK_INT >= 34) {
            startForeground(
                NOTIF_ID, notification,
                android.content.pm.ServiceInfo.FOREGROUND_SERVICE_TYPE_SPECIAL_USE,
            )
        } else {
            startForeground(NOTIF_ID, notification)
        }
    }

    private fun updateNotification(text: String) {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        nm.notify(NOTIF_ID, notification(text))
    }

    private fun notification(text: String): Notification {
        val nm = getSystemService(Context.NOTIFICATION_SERVICE)
            as NotificationManager
        if (Build.VERSION.SDK_INT >= 26) {
            // Persistent VPN status as quiet as Android allows,
            // same treatment as the Find My Phone listening
            // notification: IMPORTANCE_MIN collapses it into the
            // minimized/silent section. Existing channels can't
            // be lowered by re-creating them, so this is a fresh
            // channel id and the old IMPORTANCE_LOW one is
            // deleted. Same for lock-screen visibility: channel
            // settings are immutable once created, so adding
            // SECRET to openvpn_min by re-creating it changed
            // nothing (still prominent 2026-12-28 10:32, same as
            // the Find My Phone listening notification). Fresh
            // id created with SECRET from birth; older ids
            // deleted; old values logged to prove migration.
            val migratedFrom = OLD_CHANNELS.firstNotNullOfOrNull { old ->
                nm.getNotificationChannel(old)?.let {
                    "$old(importance=${it.importance}," +
                        "lockscreen_visibility=${it.lockscreenVisibility})"
                }
            }
            val ch = NotificationChannel(CHANNEL, "OpenVPN",
                NotificationManager.IMPORTANCE_MIN).apply {
                setShowBadge(false)
                setSound(null, null)
                enableVibration(false)
                enableLights(false)
                lockscreenVisibility = Notification.VISIBILITY_SECRET
            }
            nm.createNotificationChannel(ch)
            OLD_CHANNELS.forEach { nm.deleteNotificationChannel(it) }
            // Log every post (connecting and connected are the
            // only two, same channel/id): if this ever renders
            // prominent again, the log shows the channel and
            // its actual importance at post time instead of
            // leaving it to guesswork.
            val actual = nm.getNotificationChannel(CHANNEL)
            DiagLog.log(this, "openvpn: status notification posted " +
                "id=$NOTIF_ID channel=$CHANNEL " +
                "importance=${actual?.importance} " +
                "(MIN=${NotificationManager.IMPORTANCE_MIN}) " +
                "channel_lockscreen_visibility=" +
                "${actual?.lockscreenVisibility} " +
                "(SECRET=${Notification.VISIBILITY_SECRET}) " +
                "builder_visibility=${Notification.VISIBILITY_SECRET} " +
                "category=service badge=false " +
                "migrated_from=${migratedFrom ?: "none"} " +
                "text=\"$text\"")
        }
        val open = PendingIntent.getActivity(
            this, 0, Intent(this, MainActivity::class.java),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val stop = PendingIntent.getService(
            this, 1,
            Intent(this, OpenVpnService::class.java).setAction(ACTION_STOP),
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE,
        )
        val builder = Notification.Builder(this, CHANNEL)
            // Android promotes foreground-service notifications
            // (a MIN channel is below the FGS floor, so the
            // system renders it at LOW), which put this
            // expanded on the lock screen despite the MIN
            // channel. VISIBILITY_SECRET keeps it off the lock
            // screen entirely; it still sits minimized in the
            // shade with its Disconnect action.
            // Single card, SECRET/deferred/local-only: see NotifDiag.
            .also { NotifDiag.quiet(it) }
            // System already heads the card with the app name;
            // title names the feature, text stays one line.
            .setContentTitle("OpenVPN")
            .setContentText(text)
            .setSmallIcon(android.R.drawable.ic_dialog_info)
            .setContentIntent(open)
            .setOngoing(true)
            .addAction(Notification.Action.Builder(
                android.graphics.drawable.Icon.createWithResource(
                    this, android.R.drawable.ic_dialog_info),
                "Disconnect", stop).build())
        return builder.build()
    }
}
