package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.net.wifi.WifiManager
import org.json.JSONArray
import org.json.JSONObject
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.InetAddress
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Wake-on-LAN targets for the 1x1 widget. A target is a name, a MAC
 *  address, and optionally a host/IP (used for a directed broadcast
 *  and an online check) and UDP port (default 9). Each placed widget
 *  is assigned one target, so several machines can each have their
 *  own 1x1 button. */
data class WolTarget(
    val id: String,
    val name: String,
    val mac: String,
    val host: String = "",
    val port: Int = 9,
    /** Use the paired desktop's power endpoint for awake status +
     *  sleep/hibernate (this target is that computer). */
    val power: Boolean = false,
    /** Paired PC this target is (multi-computer pairing), if known. */
    val pcId: String = "",
) {
    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("mac", mac)
        put("host", host); put("port", port); put("power", power); put("pc_id", pcId)
    }

    companion object {
        fun fromJson(o: JSONObject) = WolTarget(
            id = o.optString("id"),
            name = o.optString("name", "PC"),
            mac = o.optString("mac"),
            host = o.optString("host"),
            port = o.optInt("port", 9).takeIf { it in 1..65535 } ?: 9,
            power = o.optBoolean("power"),
            pcId = o.optString("pc_id"),
        )
    }
}

object Wol {
    /** Parse "AA:BB:CC:DD:EE:FF" (also - or . separators, or bare hex). */
    fun parseMac(raw: String): ByteArray? {
        val hex = raw.trim().replace(Regex("[:\\-.]"), "")
        if (hex.length != 12 || hex.any { it !in '0'..'9' && it !in 'a'..'f' && it !in 'A'..'F' })
            return null
        return ByteArray(6) { hex.substring(it * 2, it * 2 + 2).toInt(16).toByte() }
    }

    fun normalizeMac(raw: String): String? =
        parseMac(raw)?.joinToString(":") { "%02X".format(it) }

    /** Standard magic packet: 6x 0xFF, then the MAC repeated 16 times. */
    fun magicPacket(mac: ByteArray): ByteArray {
        val packet = ByteArray(6 + 16 * 6) { 0xFF.toByte() }
        for (i in 0 until 16) mac.copyInto(packet, 6 + i * 6)
        return packet
    }

    // Parsed-targets cache keyed by the stored JSON, same
    // reason as Pcs.list: polling re-parsed it every second.
    @Volatile private var cachedTargetsRaw: String? = null
    @Volatile private var cachedTargets: List<WolTarget>? = null

    fun targets(ctx: Context): List<WolTarget> {
        val raw = Store(ctx).get("wol_targets") ?: return emptyList()
        if (raw == cachedTargetsRaw)
            cachedTargets?.let { return it }
        return try {
            val arr = JSONArray(raw)
            val parsed = (0 until arr.length())
                .map { WolTarget.fromJson(arr.getJSONObject(it)) }
                .filter { it.id.isNotEmpty() }
            cachedTargetsRaw = raw
            cachedTargets = parsed
            parsed
        } catch (e: Exception) { emptyList() }
    }

    fun saveTargets(ctx: Context, list: List<WolTarget>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        Store(ctx).put("wol_targets", arr.toString())
    }

    fun upsert(ctx: Context, target: WolTarget): List<WolTarget> {
        val list = targets(ctx).toMutableList()
        val i = list.indexOfFirst { it.id == target.id }
        if (i >= 0) list[i] = target else list += target
        saveTargets(ctx, list)
        return list
    }

    /** Targets surviving removal of paired computer [pcId]:
     *  its linked target (explicit pcId, or power-linked by
     *  host) goes with it — removing a computer removes it
     *  entirely, it must not resurface in the Wake-on-LAN
     *  section (field 2026-12-26). Manually added machines
     *  (no pcId, not power-linked) stay. Pure. */
    fun targetsAfterPcRemoval(targets: List<WolTarget>,
                              pcId: String, host: String)
        : List<WolTarget> = targets.filter { t ->
            t.pcId != pcId &&
                !(t.power && host.isNotEmpty() && t.host == host)
        }

    fun remove(ctx: Context, id: String): List<WolTarget> {
        val list = targets(ctx).filter { it.id != id }
        saveTargets(ctx, list)
        return list
    }

    fun targetForWidget(ctx: Context, widgetId: Int): WolTarget? {
        val id = Store(ctx).get("wol_widget_$widgetId") ?: return null
        return targets(ctx).firstOrNull { it.id == id }
    }

    fun assignWidget(ctx: Context, widgetId: Int, targetId: String) {
        Store(ctx).put("wol_widget_$widgetId", targetId)
    }

    fun unassignWidget(ctx: Context, widgetId: Int) {
        Store(ctx).put("wol_widget_$widgetId", null)
        Store(ctx).put("wol_status_$widgetId", null)
    }

    /** Last wake result per target: "ok|<ms>" or "err|<message>". */
    fun recordResult(ctx: Context, targetId: String, error: String?) {
        Store(ctx).put(
            "wol_last_$targetId",
            if (error == null) "ok|${System.currentTimeMillis()}" else "err|$error",
        )
    }

    fun lastResult(ctx: Context, targetId: String): Pair<Boolean, String>? {
        val raw = Store(ctx).get("wol_last_$targetId") ?: return null
        return when {
            raw.startsWith("ok|") -> {
                val ms = raw.removePrefix("ok|").toLongOrNull() ?: return null
                val time = SimpleDateFormat("h:mm a", Locale.US).format(Date(ms))
                true to "Sent $time"
            }
            raw.startsWith("err|") -> false to raw.removePrefix("err|")
            else -> null
        }
    }

    /** Send the magic packet. Blocking; call off-main. Returns an
     *  error message, or null on success. Sends to the limited
     *  broadcast, plus the directed subnet broadcast and the host
     *  itself when a host/IP is configured — some routers/APs drop
     *  one form but pass another. Repeated 3x; UDP is fire-and-forget. */
    fun wake(ctx: Context, target: WolTarget): String? {
        val mac = parseMac(target.mac) ?: return "Bad MAC address"
        val payload = magicPacket(mac)
        val destinations = mutableListOf("255.255.255.255")
        val host = target.host.trim()
        if (host.isNotEmpty()) {
            destinations += host
            // Directed broadcast for a plain IPv4 host: a.b.c.255.
            val parts = host.split(".")
            if (parts.size == 4 && parts.all { it.toIntOrNull() in 0..255 })
                destinations += "${parts[0]}.${parts[1]}.${parts[2]}.255"
        }
        // Broadcasts can be filtered without a multicast lock on Wi-Fi.
        val lock = try {
            val wifi = ctx.applicationContext
                .getSystemService(Context.WIFI_SERVICE) as WifiManager
            wifi.createMulticastLock("homestead-wol").apply {
                setReferenceCounted(false); acquire()
            }
        } catch (e: Exception) { null }
        return try {
            DatagramSocket().use { socket ->
                socket.broadcast = true
                var sent = 0
                var lastError: String? = null
                for (dest in destinations.distinct()) {
                    try {
                        val addr = InetAddress.getByName(dest)
                        repeat(3) {
                            socket.send(DatagramPacket(payload, payload.size, addr, target.port))
                        }
                        sent++
                    } catch (e: Exception) {
                        lastError = e.message ?: "Send failed"
                    }
                }
                if (sent == 0) lastError ?: "Send failed" else null
            }
        } catch (e: Exception) {
            e.message ?: "Send failed"
        } finally {
            try { if (lock?.isHeld == true) lock.release() } catch (e: Exception) {}
        }
    }

    /** Best-effort online check for a configured host. Blocking. */
    fun isOnline(target: WolTarget): Boolean? {
        val host = target.host.trim()
        if (host.isEmpty()) return null
        return try {
            InetAddress.getByName(host).isReachable(1200)
        } catch (e: Exception) { false }
    }
}

/** Paired desktop power endpoint (from QR pairing): awake status,
 *  CPU/GPU/RAM stats, sleep/hibernate. Token-authorized; the token
 *  lives in the Keystore-encrypted secret store. */
object Power {
    data class Endpoint(
        val host: String, val port: Int, val hostname: String,
        val fallbackHost: String = "", val fallbackPort: Int = 0,
    ) {
        /** LAN first, then the manual public fallback if set. */
        val routes: List<Pair<String, Int>>
            get() = listOf(host to port) +
                if (fallbackHost.isNotEmpty() && fallbackHost != host)
                    listOf(fallbackHost to
                        if (fallbackPort in 1..65535) fallbackPort else port)
                else emptyList()
    }

    data class Drive(val name: String, val readMbps: Double, val writeMbps: Double,
                     val activePct: Double? = null) {
        val totalMbps get() = readMbps + writeMbps
    }
    data class WakeAssertion(
        val process: String, val pid: Int?, val type: String,
        val name: String, val ageSecs: Long?,
    )

    data class Stats(
        val hostname: String, val cpuPct: Double?, val ramPct: Double?,
        val ramUsedGb: Double?, val ramTotalGb: Double?,
        val gpuPct: Double?, val gpuMemUsedGb: Double?,
        val gpuMemTotalGb: Double?, val gpuName: String?,
        val gpuUtilSource: String? = null,
        val enabled: Boolean? = null, val sampledMs: Long? = null,
        val diskReadMbps: Double? = null, val diskWriteMbps: Double? = null,
        val diskActivePct: Double? = null,
        val diskDrives: List<Drive> = emptyList(),
        val os: String? = null,
        val arch: String? = null,
        val userIdleSecs: Long? = null,
        val wakeAssertions: List<WakeAssertion>? = null,
        // Wattage (v0.8.0): measured CPU package + GPU board
        // watts only; a component with no sensor is null and
        // hides, never estimated.
        val wattsTotal: Double? = null, val wattsMax: Double? = null,
        val wattsCpu: Double? = null, val wattsGpu: Double? = null,
        // Estimated total PC draw (v0.11.0): desktop-computed
        // from measured watts + platform allowance / PSU
        // efficiency; always labeled estimated in the UI.
        val wattsEstTotal: Double? = null,
        val wattsEstMax: Double? = null,
        val wattsEstAllowance: Double? = null,
        val wattsEstEfficiency: Double? = null,
        // Component-sum breakdown (v0.12.0): ram/storage/
        // fans/board/usb/display watts + sources, for the
        // estimate caption. Null on older desktops.
        val wattsEstBreakdown: Map<String, Double>? = null,
        val wattsEstClass: String? = null,
        // Modeled CPU/GPU watts from the estimate breakdown,
        // for when no sensor measured (gauge must not vanish
        // silently; labeled modeled in the UI).
        val wattsEstCpu: Double? = null,
        val wattsEstGpu: Double? = null,
        val wattsSource: String? = null,
        // CPU/GPU temperatures (patched 2026-12-28): measured
        // only, null hides; source names the sensor or the
        // null reason; sampledMs judges staleness.
        val cpuTempC: Double? = null,
        // Intel DTS detail (patched 2026-12-30): package/core
        // temps + thermal-throttling bits from the service.
        // Null = unknown (older desktop / AMD / Mac), never
        // read as "not throttling".
        val cpuPackageTempC: Double? = null,
        val cpuCoreTempC: Double? = null,
        val cpuTjmaxC: Double? = null,
        val cpuThermalThrottling: Boolean? = null,
        val cpuThermalThrottlingLog: Boolean? = null,
        val gpuTempC: Double? = null,
        val gpuVendor: String? = null,
        val gpuSummary: String? = null,
        val cpuTempSource: String? = null,
        val gpuTempSource: String? = null,
        val cpuTempSampledMs: Long? = null,
        val gpuTempSampledMs: Long? = null,
        // Generic sensor catalog (patched 2026-12-28): every
        // sensor the desktop can read, rendered generically —
        // a new desktop gauge needs no Companion update.
        val catalog: List<SensorEntry> = emptyList(),
        val servedBy: String? = null,
        val version: String? = null,
        val buildStamp: String? = null,
        // Version handshake (v0.13.0): GUI build and service
        // build separately; null = unknown (older desktop or
        // that process did not serve/merge this payload).
        val desktopBuild: String? = null,
        val serviceBuild: String? = null,
    )

    data class SensorEntry(
        val id: String, val label: String, val group: String,
        val unit: String, val value: Double,
        val source: String, val sampledMs: Long,
    )

    /** Gauge total/max from whatever components measured.
     *  Field failure 2026-12-24: desktop reported GPU watts but
     *  the gauge hid — total/max must never be the reason a
     *  measured component goes unseen, so derive them here too. */
    fun wattsGauge(total: Double?, cpu: Double?, gpu: Double?,
                   max: Double?): Pair<Double?, Double?> {
        // Total is ALWAYS the sum of the exact components in
        // this payload. Field 2026-12-24: a sampler-thread total
        // went stale against fresher GPU watts (total=375W with
        // cpu=59W gpu=128W). The payload total is ignored when
        // any component measured.
        val t = when {
            cpu != null && gpu != null -> cpu + gpu
            cpu != null -> cpu
            gpu != null -> gpu
            else -> total
        }
        val m = max?.takeIf { it > 0 } ?: t?.let {
            maxOf(50.0, Math.ceil(it * 1.5 / 50.0) * 50.0)
        }
        return t to m
    }

    /** This Companion's identity for the version handshake:
     *  sent as `_peer` body field (every rung) and
     *  X-Homestead-Peer header (LAN/VPN), so the desktop log
     *  names exactly which Companion build it talked to. */
    fun peerJson(): JSONObject = JSONObject()
        .put("app", "HomesteadCompanion")
        .put("version", BuildConfig.VERSION_NAME)
        .put("code", BuildConfig.VERSION_CODE)
        .put("build", BuildConfig.BUILD_STAMP)
        .put("platform", "android")

    fun peerHeader(): String =
        "HomesteadCompanion/${BuildConfig.VERSION_NAME}" +
            "+${BuildConfig.VERSION_CODE} " +
            "(android; build=${BuildConfig.BUILD_STAMP})"

    fun ownLabel(): String =
        "companion v${BuildConfig.VERSION_NAME} " +
            "code=${BuildConfig.VERSION_CODE} " +
            "build=${BuildConfig.BUILD_STAMP}"

    /** One log line proving both ends (pure): unknown is
     *  explicit, never blank, for older desktops. */
    fun desktopVersionLine(
        version: String?, build: String?,
        desktopBuild: String?, serviceBuild: String?,
        servedBy: String?,
    ): String =
        "companion v${BuildConfig.VERSION_NAME} " +
            "code=${BuildConfig.VERSION_CODE} " +
            "build=${BuildConfig.BUILD_STAMP}; " +
            "desktop v${version ?: "unknown"} " +
            "build=${build ?: "unknown"} " +
            "gui_build=${desktopBuild ?: "unknown"} " +
            "service_build=${serviceBuild ?: "unknown"} " +
            "served_by=${servedBy ?: "unknown"}"

    /** Desktop-logs failure wording (pure): a 404 is an old
     *  desktop, distinctly not "unreachable". */
    fun logsErrorMessage(status: Int?, message: String?,
                         pcName: String): String =
        Fleet.logsErrorMessage(status, null, message, pcName,
            "Homestead")

    data class DesktopLogs(
        val computer: String, val text: String,
        val version: String?, val desktopBuild: String?,
        val serviceBuild: String?, val servedBy: String?,
        val linesReturned: Int, val totalLines: Int,
    )

    /** Pull the chosen computer's sanitized desktop logs
     *  (v0.13.0). Explicit pc always — never the
     *  most-recently-active default, so logs from several
     *  computers cannot get mixed up. Blocking. */
    fun desktopLogs(ctx: Context, pc: PairedPc,
                    lines: Int = 300,
                    timeoutMs: Int = 15000,
                    ladderCapMs: Long? = null)
        : DesktopLogs {
        val bounded = lines.coerceIn(1, 1000)
        try {
            val o = call(ctx, "GET",
                "/power/logs?lines=$bounded",
                timeoutMs = timeoutMs, pc = pc,
                body = JSONObject().put("_peer", peerJson()),
                ladderCapMs = ladderCapMs)
            val result = DesktopLogs(
                computer = cleanStr(o, "computer") ?: pc.name,
                text = o.optString("log"),
                version = cleanStr(o, "version"),
                desktopBuild = cleanStr(o, "desktop_build"),
                serviceBuild = cleanStr(o, "service_build"),
                servedBy = cleanStr(o, "served_by"),
                linesReturned = o.optInt("lines_returned"),
                totalLines = o.optInt("total_lines"),
            )
            DiagLog.log(ctx, "desktop-logs ${pc.name}: fetched " +
                "${result.linesReturned}/${result.totalLines} lines; " +
                desktopVersionLine(result.version,
                    cleanStr(o, "build_stamp"), result.desktopBuild,
                    result.serviceBuild, result.servedBy))
            return result
        } catch (e: Exception) {
            val msg = Fleet.logsErrorMessage(
                (e as? ApiException)?.status,
                (e as? ApiException)?.errorCode,
                e.message, pc.name, "Homestead")
            DiagLog.log(ctx, "desktop-logs ${pc.name}: FAILED — $msg; " +
                ownLabel())
            throw ApiException(msg)
        }
    }

    private val wattsLogged =
        mutableMapOf<String, TransitionLogGate>()
    private val tempsLogged =
        mutableMapOf<String, TransitionLogGate>()
    private val versionLogged =
        mutableMapOf<String, TransitionLogGate>()
    private val catalogLogged =
        mutableMapOf<String, TransitionLogGate>()

    /** Which computer (if any) the Home tab shows: the awake
     *  one with the most recent input activity, auto-chosen.
     *  Offline/asleep and still-checking computers get no Home
     *  card; if the most recent goes offline the next most
     *  recent awake one takes over; none awake = no section. */
    fun homeComputer(ids: List<String>, reachable: Set<String>,
                     lastActiveMs: Map<String, Long>): String? =
        ids.filter { it in reachable }
            .maxByOrNull { lastActiveMs[it] ?: 0L }

    /** Seed for Home's awake set: computers proven reachable
     *  within [maxAgeMs]. Field 2026-12-24: Home started from
     *  empty and waited for the slowest (asleep) computer's
     *  route ladder before showing any card, though the awake
     *  ones had answered seconds earlier on Computers tab. */
    fun freshReachable(ctx: Context, pcs: List<PairedPc>,
                       maxAgeMs: Long = 5 * 60_000L): Set<String> {
        val now = System.currentTimeMillis()
        return pcs.filter { pc ->
            lastReachable(ctx, pc) == true &&
                (lastReachableMs(ctx, pc)?.let { now - it in 0..maxAgeMs }
                    ?: false)
        }.map { it.id }.toSet()
    }

    /** Endpoint for [pc], or the most recently active paired computer by default. */
    fun endpoint(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Endpoint? {
        if (pc == null || Pcs.token(ctx, pc) == null) return null
        return Endpoint(pc.host, pc.port, pc.name, pc.fallbackHost, pc.fallbackPort)
    }

    /** Every power call climbs the route ladder (Routes):
     *  LAN HTTP, then IPv6 / mapped / punch / manual over
     *  encrypted HS1. Outside rungs are skipped when the
     *  per-computer refusal toggle is off. */
    fun call(ctx: Context, method: String, path: String, timeoutMs: Int = 4000,
             pc: PairedPc? = Pcs.selected(ctx),
             body: org.json.JSONObject? = null,
             urgency: RouteUrgency = RouteUrgency.MANUAL,
             ladderCapMs: Long? = null,
             parallelReadOnly: Boolean = false)
        : org.json.JSONObject {
        val target = pc ?: throw ApiException(
            "No paired desktop power endpoint — pair with desktop in Accounts.")
        return Routes.call(ctx, target, method, path, body,
            timeoutMs, urgency, ladderCapMs,
            parallelReadOnly)
    }

    /** Seconds since this computer last proved reachable
     *  (any route), or null when never. For honest
     *  unreachable wording — asleep is a guess. */
    fun proofAgeSecs(ctx: Context, pc: PairedPc): Long? =
        Routes.proofAgeSecs(ctx, pc.id)

    // Shared stats sampler: Computers card (1 s), Home card,
    // Home activity check (5 s) and the widget all subscribe
    // through one coalescer per computer — one in-flight
    // request, TTL reuse at the fastest subscriber's rate.
    private val statsCoalescer = StatsCoalescer<Stats>()
    fun statsCounters(): String = statsCoalescer.counters()
    // Delta-stats base per computer: last full payload + its
    // sequence + desktop version. Any mismatch -> full snapshot.
    private class DeltaBase(
        val payload: org.json.JSONObject, val seq: Long,
        val version: String, val fields: String? = null,
    )
    private val deltaBases =
        java.util.concurrent.ConcurrentHashMap<String, DeltaBase>()
    private val carDiscrepancyLogged =
        java.util.concurrent.ConcurrentHashMap<String, String>()
    private val staleStatsLogged =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    val deltaBytes = java.util.concurrent.atomic.AtomicLong(0)
    val fullBytesEstimate = java.util.concurrent.atomic.AtomicLong(0)

    /** Route-in-use label for the Computers tab chip. */
    fun lastRouteLabel(pc: PairedPc): String? = Routes.lastRouteLabel(pc.id)

    /** Test routes popup rows: one per ladder rung. */
    fun testRoutes(ctx: Context, pc: PairedPc): List<Routes.RouteRow> =
        Routes.testRoutes(ctx, pc)

    data class Identity(
        val machineId: String, val hostname: String,
        val os: String?, val version: String?,
        /** Route that answered, so callers know which address
         *  is proven reachable (LAN vs fallback). */
        val host: String = "", val port: Int = 0,
    )

    fun identityWithToken(host: String, port: Int, token: String,
                          fallbackName: String = "Desktop",
                          timeoutMs: Int = 4000): Identity {
        val urlHost = if (host.contains(':')) "[$host]" else host
        val r = try {
            Http.request("GET", "http://$urlHost:$port/power/identity",
                headers = mapOf("Authorization" to "Bearer $token",
                    "X-Homestead-Peer" to peerHeader()),
                timeoutMs = timeoutMs)
        } catch (e: java.net.UnknownHostException) {
            throw ApiException("hostname \"$host\" doesn't resolve (DNS)")
        } catch (e: java.net.SocketTimeoutException) {
            throw ApiException("timed out after ${timeoutMs / 1000}s " +
                "(PC asleep/off, or port $port not forwarded)")
        } catch (e: java.net.ConnectException) {
            throw ApiException("connection refused at $host:$port " +
                "(Homestead not running, or wrong port)")
        } catch (e: Exception) {
            throw ApiException("unreachable (${e.javaClass.simpleName}" +
                (e.message?.let { ": $it" } ?: "") + ")")
        }
        when (r.status) {
            200 -> Unit
            401 -> throw ApiException(
                "refused the power token (a different PC, or re-pair)")
            404 -> throw ApiException(
                "answered without identity — update desktop Homestead")
            else -> throw ApiException("HTTP ${r.status}")
        }
        val o = r.json()
        val id = cleanStr(o, "machine_id")
            ?: throw ApiException("answered without a machine id — update desktop Homestead")
        return Identity(id, cleanStr(o, "hostname") ?: fallbackName,
            cleanStr(o, "os"), cleanStr(o, "version"), host, port)
    }

    // Last identity probe per computer (success or
    // failure), for the reconcile throttle/cache.
    private val lastIdentityProbeMs =
        java.util.concurrent.ConcurrentHashMap<String, Long>()
    fun probeCounters(): String = ProbeCounters.counters()

    /** Identity via whichever ladder rung answers. Blocking. */
    fun identity(ctx: Context, pc: PairedPc, timeoutMs: Int = 3000): Identity {
        ProbeCounters.identityProbes.incrementAndGet()
        lastIdentityProbeMs[pc.id] =
            System.currentTimeMillis()
        val o = try {
            call(ctx, "GET", "/power/identity",
                timeoutMs = timeoutMs, pc = pc)
        } catch (e: Exception) {
            ProbeCounters.identityFailures
                .incrementAndGet()
            throw e
        }
        val id = cleanStr(o, "machine_id")
            ?: throw ApiException("answered without a machine id — update desktop Homestead")
        return Identity(id, cleanStr(o, "hostname") ?: pc.name,
            cleanStr(o, "os"), cleanStr(o, "version"), pc.host, pc.port)
    }

    private val reconcileLock = Any()
    @Volatile private var lastReconcileMs = 0L

    /** Self-heal duplicate PCs: ask every paired computer who it is
     *  (/power/identity), record machine id + real hostname, and
     *  merge records that prove to be one computer — the Mac
     *  that paired as a third "This computer" card beside the
     *  two Windows PCs. Asleep PCs are skipped (logged), never
     *  deleted. Blocking; throttled unless [force]. Returns
     *  true when the PC list changed. */
    fun reconcilePcs(ctx: Context, force: Boolean = false): Boolean {
        synchronized(reconcileLock) {
            val now = System.currentTimeMillis()
            if (!force && now - lastReconcileMs < 10 * 60_000) return false
            lastReconcileMs = now
            val before = Pcs.list(ctx)
            if (before.isEmpty()) return false
            var probed = 0
            var cached = 0
            for (pc in before) {
                // A merge earlier in this sweep may have absorbed it.
                val current = Pcs.list(ctx).firstOrNull { it.id == pc.id }
                    ?: continue
                // Known identity + recent probe = cache
                // hit, even when forced: pull-to-refresh
                // must not identity-probe every computer
                // (each probe can climb the ladder).
                val known = current.machineId.isNotEmpty()
                if (!identityProbeDue(
                        lastIdentityProbeMs[current.id]
                            ?: 0L,
                        System.currentTimeMillis(), force,
                        known)) {
                    cached++
                    if (known) ProbeCounters
                        .identityCacheHits.incrementAndGet()
                    else ProbeCounters.identityThrottled
                        .incrementAndGet()
                    continue
                }
                probed++
                try {
                    val id = identity(ctx, current, timeoutMs = 2500)
                    // A Mac's desktop may still report the generic
                    // "This computer"; the router/mDNS often knows
                    // its real name by reverse lookup.
                    val hostname = if (isRealName(id.hostname)) id.hostname
                        else reverseDnsName(current.host) ?: id.hostname
                    Pcs.recordIdentity(ctx, current.id, id.machineId, hostname,
                        provenHost = if (id.host == current.host) id.host else "",
                        provenPort = if (id.host == current.host) id.port else 0)
                } catch (e: Exception) {
                    DiagLog.log(ctx, "pcs: identity check ${current.name} " +
                        "skipped — ${e.message}")
                }
            }
            Pcs.mergeDuplicates(ctx)
            val after = Pcs.list(ctx)
            val changed = after != before
            DiagLog.log(ctx, "pcs: reconcile " +
                "force=$force probed=$probed " +
                "cached_or_throttled=$cached " +
                "changed=$changed " +
                ProbeCounters.counters())
            if (changed) DiagLog.log(ctx,
                "pcs: reconcile healed list ${before.size} -> ${after.size} PC(s)")
            return changed
        }
    }

    /** Best-effort reverse-DNS name for a LAN host, bounded.
     *  Accepts only a plausible hostname (not the IP echoed
     *  back, not "unknown"); strips .local/.lan-style suffixes. */
    private fun reverseDnsName(host: String): String? {
        if (host.isEmpty() || host.contains(':')) return null
        val future = java.util.concurrent.Executors
            .newSingleThreadExecutor { r ->
                Thread(r, "reverse-dns").apply { isDaemon = true }
            }
            .submit(java.util.concurrent.Callable {
                java.net.InetAddress.getByName(host).canonicalHostName
            })
        val name = try {
            future.get(2, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: Exception) { future.cancel(true); return null }
        val first = name.trim().trimEnd('.').substringBefore('.')
        return first.takeIf {
            isRealName(it) && it != host &&
                !it.equals("unknown", ignoreCase = true) &&
                !it.equals("localhost", ignoreCase = true) &&
                it.any { c -> c.isLetter() } &&
                it.all { c -> c.isLetterOrDigit() || c == '-' || c == '_' }
        }
    }

    /** True = that PC answered (awake), false = unreachable. Blocking. */
    fun isAwake(ctx: Context, pc: PairedPc? = Pcs.selected(ctx),
                urgency: RouteUrgency = RouteUrgency.POLL_BACKGROUND): Boolean = try {
        call(ctx, "GET", "/power/status", timeoutMs = 2500, pc = pc,
            urgency = urgency).optBoolean("awake")
    } catch (e: Exception) { false }

    fun recordAwake(ctx: Context, targetId: String, awake: Boolean) {
        // Batched: written every stats poll, read back
        // through getBatched so pending values are visible.
        Store(ctx).putBatched("wol_awake_$targetId", if (awake) "awake|${System.currentTimeMillis()}" else "asleep|${System.currentTimeMillis()}")
    }

    fun lastAwake(ctx: Context, targetId: String): Boolean? {
        val raw = Store(ctx).getBatched("wol_awake_$targetId") ?: return null
        return when {
            raw.startsWith("awake|") -> true
            raw.startsWith("asleep|") -> false
            else -> null
        }
    }

    /** Route-ladder failures are the unreachable case: every rung
     *  failed to get an answer. Definitive answers (401, HTTP
     *  errors, pairing problems) are not offline/asleep. */
    fun isUnreachable(error: String?): Boolean =
        error?.contains(" unreachable") == true

    /** Last proven reachability for a paired computer. Recording
     *  unreachable also drops its cached stats, so no tile or
     *  widget can resurrect a stale reading afterwards. */
    fun recordReachable(ctx: Context, pc: PairedPc?, reachable: Boolean) {
        val target = pc ?: Pcs.selected(ctx) ?: return
        Store(ctx).putBatched(
            "pc_reachable_${target.id}",
            if (reachable) "reachable|${System.currentTimeMillis()}"
            else "unreachable|${System.currentTimeMillis()}",
        )
        if (!reachable) clearCachedStats(ctx, target)
    }

    /** When reachability was last proven either way (ms), or
     *  null if never. Capture-all waits for a timestamp newer
     *  than the tab switch so no card is still "Checking". */
    fun lastReachableMs(ctx: Context, pc: PairedPc): Long? =
        Store(ctx).getBatched("pc_reachable_${pc.id}")
            ?.substringAfter('|', "")?.toLongOrNull()

    fun lastReachable(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Boolean? {
        val target = pc ?: return null
        val raw = Store(ctx).getBatched("pc_reachable_${target.id}") ?: return null
        return when {
            raw.startsWith("reachable|") -> true
            raw.startsWith("unreachable|") -> false
            else -> null
        }
    }

    /** Refresh + record awake state for a power-linked target,
     *  asking that target's own paired computer. Blocking. */
    fun refreshAwake(ctx: Context, target: WolTarget): Boolean {
        val pc = Pcs.forTarget(ctx, target)
        val awake = isAwake(ctx, pc)
        recordAwake(ctx, target.id, awake)
        if (pc != null) recordReachable(ctx, pc, awake)
        return awake
    }

    /** "hibernate" (primary), "sleep" or "reboot" on [pc]
     *  (most recently active by default). Reboot reaches the desktop only while
     *  Homestead is running in a logged-in session — the Windows
     *  lock screen is fine, logged out / pre-login is not. */

    data class SmartPlug(val id: String, val name: String,
                         val state: Boolean?, val viaPc: String)

    /** Known Smart Life plugs from one paired computer (its
     *  desktop publishes the list; no Tuya credentials on phone). */
    fun plugs(ctx: Context, pc: PairedPc): List<SmartPlug> {
        val o = call(ctx, "GET", "/power/plugs", timeoutMs = 6000, pc = pc)
        val arr = o.optJSONArray("plugs") ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i ->
            val d = arr.optJSONObject(i) ?: return@mapNotNull null
            val id = d.optString("id").takeIf { it.isNotEmpty() }
                ?: return@mapNotNull null
            SmartPlug(id, d.optString("name", "Plug"),
                if (d.has("state") && !d.isNull("state"))
                    d.optBoolean("state") else null, pc.name)
        }
    }

    /** Phone's cached Smart Life plugs — instant, no network.
     *  The picker shows these immediately on open. */
    fun phonePlugsCached(ctx: Context): List<SmartPlug> =
        if (Tuya.signedIn(ctx)) Tuya.cachedPlugs(ctx).map {
            SmartPlug(it.id, it.name, it.state, "this phone (cached)")
        } else emptyList()

    /** Phone's Smart Life plugs, live discovery with cached
     *  fallback. Blocking; empty when not signed in. */
    fun phonePlugs(ctx: Context): List<SmartPlug> {
        if (!Tuya.signedIn(ctx)) return emptyList()
        return try {
            Tuya.plugs(ctx).map {
                SmartPlug(it.id, it.name, it.state, "this phone")
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "plug: direct Tuya discovery failed: ${e.message}")
            phonePlugsCached(ctx)
        }
    }

    /** Plugs from paired computers, queried in parallel with a
     *  hard overall deadline — an offline/asleep PC (long route
     *  timeouts) must never hold the picker hostage. Answers
     *  arriving after [timeoutMs] are dropped and logged.
     *  Blocking up to [timeoutMs]. */
    fun pcPlugs(ctx: Context, timeoutMs: Long = 10_000): List<SmartPlug> {
        val pcs = Pcs.list(ctx)
        if (pcs.isEmpty()) return emptyList()
        val byId = java.util.concurrent.ConcurrentHashMap<String, SmartPlug>()
        val latch = java.util.concurrent.CountDownLatch(pcs.size)
        for (pc in pcs) {
            Thread {
                try {
                    plugs(ctx, pc).forEach { byId.putIfAbsent(it.id, it) }
                    DiagLog.log(ctx, "plug: list via ${pc.name} ok")
                } catch (e: Exception) {
                    DiagLog.log(ctx, "plug: list via ${pc.name} failed: ${e.message}")
                } finally {
                    latch.countDown()
                }
            }.apply { isDaemon = true }.start()
        }
        val done = latch.await(timeoutMs,
            java.util.concurrent.TimeUnit.MILLISECONDS)
        if (!done) DiagLog.log(ctx, "plug: paired-computer query " +
            "timed out after ${timeoutMs / 1000}s — using " +
            "${byId.size} plug(s) found so far")
        return byId.values.sortedBy { it.name.lowercase() }
    }

    /** All plugs: phone account first, then paired computers
     *  (deadline-capped), deduped. */
    fun allPlugs(ctx: Context): List<SmartPlug> {
        val byId = LinkedHashMap<String, SmartPlug>()
        phonePlugs(ctx).forEach { byId.putIfAbsent(it.id, it) }
        pcPlugs(ctx).forEach { byId.putIfAbsent(it.id, it) }
        return byId.values.sortedBy { it.name.lowercase() }
    }

    /** Assign/clear [pc]'s plug. The phone's choice is
     *  authoritative and saved immediately — Wake / Power on
     *  uses it right away. Telling that PC is best-effort
     *  background sync only: silent, no pending state, and
     *  nothing waits on it. */
    fun setPlug(ctx: Context, pc: PairedPc, plugId: String, plugName: String) {
        Pcs.setPlug(ctx, pc.id, plugId, plugName)
        syncPlugInBackground(ctx, pc.copy(plugId = plugId, plugName = plugName), force = true)
    }

    // Last background plug-sync attempt per PC (in-memory only),
    // so stats polls don't re-push to an unreachable/old desktop
    // every refresh. Not a pending state: a missed sync is
    // simply retried opportunistically, and the phone's choice
    // works regardless.
    private val plugSyncAt = java.util.concurrent.ConcurrentHashMap<String, Long>()

    /** Best-effort, silent: tell [pc] the phone's plug choice.
     *  Failure is logged and forgotten — no UI, no pending. */
    private fun syncPlugInBackground(ctx: Context, pc: PairedPc,
                                     force: Boolean = false) {
        val now = System.currentTimeMillis()
        val last = plugSyncAt[pc.id] ?: 0L
        if (!force && now - last < 5 * 60_000L) return
        plugSyncAt[pc.id] = now
        Thread {
            try {
                call(ctx, "POST", "/power/plug-association", timeoutMs = 6000,
                    pc = pc, body = org.json.JSONObject()
                        .put("plug_id", pc.plugId).put("plug_name", pc.plugName))
                DiagLog.log(ctx, "plug: association synced to ${pc.name} (background)")
            } catch (e: Exception) {
                // 404 here is by design on a current build: the
                // plug is not in that computer's known Smart
                // Life plugs (its GUI never listed them), so
                // retrying every 5 min only spams the log.
                // Back off 6 h; phone choice stands regardless.
                val unknownPlug = e.message?.contains("404") == true
                if (unknownPlug) plugSyncAt[pc.id] =
                    System.currentTimeMillis() + 6 * 3_600_000L -
                        5 * 60_000L
                DiagLog.log(ctx, "plug: background sync to ${pc.name} " +
                    "skipped (${e.message}" +
                    (if (unknownPlug)
                        "; plug not in that computer's known plugs" +
                            ", retrying in 6h" else "") +
                    ") — phone choice stands")
            }
        }.apply { isDaemon = true }.start()
    }

    /** Power-cycle [target]'s associated plug (off, 5 s, on)
     *  through another awake paired computer — never the target
     *  itself, which would die before turning the plug back on.
     *  Blocking; polls the executor for the result. */
    /** True only on a fresh answer from the PC itself. */
    fun isAwakeNow(ctx: Context, pc: PairedPc): Boolean = try {
        stats(ctx, pc); true
    } catch (e: Exception) { false }

    fun cyclePlug(ctx: Context, target: PairedPc,
                  fromLadder: Boolean = false): String {
        require(target.plugId.isNotEmpty()) {
            "No smart plug associated with ${target.name}."
        }
        // Anti-spam: no manual cycle while this PC's wake ladder
        // is running — the ladder owns the one allowed cycle.
        if (!fromLadder && isWaking(target.id)) {
            DiagLog.log(ctx, "plug: manual cycle ignored — wake " +
                "ladder already running for ${target.name}")
            throw ApiException("Wake already in progress for " +
                "${target.name} — plug fallback runs automatically " +
                "if it stays offline.")
        }
        // Never cycle a computer that is already awake/online.
        if (isAwakeNow(ctx, target)) {
            DiagLog.log(ctx, "plug: cycle refused — ${target.name} is already awake")
            throw ApiException(
                "${target.name} is already awake — not power-cycling its plug.")
        }
        // Direct from the phone when signed in to Smart Life —
        // works even with every computer off. Exactly one cycle
        // per Wake press: if the direct cycle fails partway the
        // plug may already have turned off, so never follow it
        // with a second cycle via another computer.
        if (Tuya.signedIn(ctx)) {
            try {
                return Tuya.cyclePlug(ctx, target.plugId, target.plugName)
            } catch (e: Exception) {
                DiagLog.log(ctx, "plug: direct cycle failed " +
                    "(${e.message}) — not retrying (one cycle per Wake)")
                throw e
            }
        }
        val executors = Pcs.list(ctx).filter { it.id != target.id }
        if (executors.isEmpty()) throw ApiException(
            "Power-cycling ${target.plugName} needs another awake " +
            "paired computer to run it — ${target.name} can't turn " +
            "its own plug back on. Sign in to Smart Life in " +
            "Accounts, pair another computer, or use the Smart " +
            "Life app.")
        var lastError: String? = null
        for (executor in executors) {
            // Exactly one cycle per Wake press: falling through
            // to the next executor is only allowed while no
            // cycle has started anywhere.
            var cycleStarted = false
            try {
                DiagLog.log(ctx, "plug: power-cycle ${target.plugName} " +
                    "for ${target.name} via ${executor.name} — off, 5s, on")
                val started = call(ctx, "POST", "/power/plug-cycle",
                    timeoutMs = 8000, pc = executor,
                    body = org.json.JSONObject()
                        .put("plug_id", target.plugId)
                        .put("plug_name", target.plugName)
                        .put("target_name", target.name))
                cycleStarted = true
                val cycleId = started.optString("id")
                // Poll executor until done/error (~40 s cap: off +
                // 5 s + on + Tuya retries).
                repeat(40) {
                    Thread.sleep(1000)
                    val st = try {
                        call(ctx, "GET", "/power/plug-cycle",
                            timeoutMs = 6000, pc = executor)
                    } catch (e: Exception) { return@repeat }
                    if (st.optString("id") != cycleId) return@repeat
                    when (st.optString("status")) {
                        "done" -> {
                            DiagLog.log(ctx, "plug: cycle ${target.plugName} done via ${executor.name}")
                            return st.optString("message",
                                "${target.plugName} cycled — plug is back on")
                        }
                        "error" -> throw ApiException(st.optString("message",
                            "Power cycle failed on ${executor.name}"))
                    }
                }
                throw ApiException(
                    "Power cycle via ${executor.name} didn't finish — " +
                    "check Homestead is running there, then look at " +
                    "its diagnostics log.")
            } catch (e: ApiException) {
                // A definite executor answer (unknown plug, cycle
                // error) won't change on another PC with the same
                // account; only unreachable executors fall through,
                // and only if their cycle never started — one
                // cycle per Wake press, never a retry loop.
                if (cycleStarted || !isUnreachable(e.message)) throw e
                lastError = e.message
                DiagLog.log(ctx, "plug: executor ${executor.name} " +
                    "unreachable (${e.message}) — trying next")
            }
        }
        throw ApiException(
            "No other paired computer answered to cycle " +
            "${target.plugName} (${lastError ?: "all unreachable"}). " +
            "Wake one first, or use the Smart Life app.")
    }

    /** Wake with automatic plug fallback: WoL, wait up to
     *  [waitSecs] checking online (forgiving 3 minutes — a slow
     *  N100 can take that long to boot and answer), and if
     *  still offline and a plug is associated, power-cycle it
     *  (off, 5 s, on). Blocking; logs every step with a
     *  countdown. Returns a human note. */
    // Anti-spam: PCs whose wake ladder (WoL wait + plug cycle)
    // is currently running. Repeat Wake presses for the same
    // PC — app or widget — are ignored until it finishes.
    private val waking =
        java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    fun isWaking(pcId: String): Boolean = waking.contains(pcId)

    fun wakeWithPlugFallback(ctx: Context, target: WolTarget,
                             waitSecs: Int = 180,
                             onStatus: (String) -> Unit = {}): String {
        val key = Pcs.forTarget(ctx, target)?.id ?: target.id
        // Wake press: asleep backoff ends instantly so the
        // first post-wake poll climbs the ladder immediately.
        Routes.resetBackoff(key, "wake press")
        if (!waking.add(key)) {
            DiagLog.log(ctx, "wake: repeat press ignored — ladder " +
                "already running for ${target.name}")
            onStatus("Already waking…")
            return "${target.name} is already waking — " +
                "repeat press ignored"
        }
        try {
            return wakeLadder(ctx, target, waitSecs, onStatus)
        } finally {
            waking.remove(key)
            DiagLog.log(ctx, "wake: ladder finished for " +
                "${target.name} — Wake re-enabled")
        }
    }

    private fun wakeLadder(ctx: Context, target: WolTarget,
                           waitSecs: Int,
                           onStatus: (String) -> Unit): String {
        val pc = Pcs.forTarget(ctx, target)
        // Already awake? No WoL, and certainly no plug cycle.
        if (pc != null && isAwakeNow(ctx, pc)) {
            DiagLog.log(ctx, "wake: ${pc.name} already awake — skipping WoL and plug")
            return "${pc.name} is already awake ✓"
        }
        DiagLog.log(ctx, "wake: WoL to ${target.name}")
        val send = wakePacket(ctx, target)
        Wol.recordResult(ctx, target.id, send.error)
        if (send.error != null)
            throw ApiException("Wake ${target.name} failed: ${send.error}")
        onStatus("Waking… (${send.note})")
        val hasPlug = pc != null && pc.plugId.isNotEmpty()
        onStatus(if (hasPlug) "Waking… (plug fallback in " +
            "${waitSecs / 60} min if it stays offline)" else "Waking…")
        DiagLog.log(ctx, "wake: waiting up to ${waitSecs}s for " +
            "${target.name} to answer" +
            if (hasPlug) " before plug fallback" else "")
        val start = System.currentTimeMillis()
        val deadline = start + waitSecs * 1000L
        var nextLogAt = start + 30_000L
        while (System.currentTimeMillis() < deadline) {
            val online = if (pc != null) try {
                stats(ctx, pc); true
            } catch (e: Exception) { false }
            else Wol.isOnline(target) == true
            if (online) {
                val took = (System.currentTimeMillis() - start) / 1000
                DiagLog.log(ctx, "wake: ${target.name} online after " +
                    "WoL (${took}s, ${send.note}) — wake confirmed")
                return "${target.name} is awake ✓"
            }
            val now = System.currentTimeMillis()
            if (now >= nextLogAt && now < deadline) {
                val remain = ((deadline - now) / 1000).toInt()
                DiagLog.log(ctx, "wake: ${target.name} still offline, " +
                    "${remain}s left" +
                    if (hasPlug) " before plug fallback" else "")
                onStatus("Waking… ${remain}s left" +
                    if (hasPlug) " before plug fallback" else "")
                nextLogAt = now + 30_000L
            }
            Thread.sleep(5000)
        }
        DiagLog.log(ctx, "wake: ${target.name} still offline after " +
            "${waitSecs}s WoL wait")
        if (pc == null || pc.plugId.isEmpty()) {
            return "Wake packet sent (${send.note}) — ${target.name} " +
                "not answering yet. Possible causes: the " +
                "relaying computer is not on the same network " +
                "as the target (moved away?), Wake-on-LAN is " +
                "disabled in the target's BIOS/OS, its MAC " +
                "address changed (new adapter/dock), or it is " +
                "fully off with no standby power." +
                if (pc != null) " (no smart plug associated for fallback)" else ""
        }
        // Final recheck right before the plug step.
        if (isAwakeNow(ctx, pc)) {
            DiagLog.log(ctx, "wake: ${pc.name} came online — plug cycle cancelled")
            return "${pc.name} is awake ✓"
        }
        onStatus("Cycling ${pc.plugName}…")
        DiagLog.log(ctx, "wake: falling back to plug cycle " +
            "${pc.plugName} for ${pc.name} (exactly once for this " +
            "Wake press — no retry loop)")
        // One cycle, then return — never loop until online.
        val msg = cyclePlug(ctx, pc, fromLadder = true)
        return "$msg ${pc.name} should boot now (BIOS power-on after AC loss)."
    }


    /** Relay candidates for a wake, best first (pure):
     *  every paired computer except the target itself —
     *  any awake Homestead can relay for any other, no
     *  machine is assumed always-on or always home.
     *  Ordered by reachability recency only: proven
     *  reachable most recently first, never-proven last.
     *  [reachableMs] maps pc id to when reachability was
     *  last proven (null = never). */
    fun relayCandidates(pcs: List<PairedPc>, targetPcId: String?,
                        reachableMs: Map<String, Long?>): List<PairedPc> =
        pcs.filter { it.id != targetPcId }
            .sortedByDescending { reachableMs[it.id] ?: 0L }

    /** Outcome of sending a wake packet: [note] names the
     *  path that sent it; [error] non-null only when no
     *  path could send at all. Packet sent != wake proven. */
    data class WakeSend(val note: String, val error: String?)

    /** Send a wake packet for [target]: relay through an
     *  awake paired Homestead first (works from cellular —
     *  the executor broadcasts on the home LAN), fall back
     *  to the phone's own broadcast (home Wi-Fi / VPN path)
     *  when no relay answers. Blocking; logs every attempt. */
    fun wakePacket(ctx: Context, target: WolTarget): WakeSend {
        val targetPc = Pcs.forTarget(ctx, target)
        val pcs = Pcs.list(ctx)
        val candidates = relayCandidates(pcs, targetPc?.id,
            pcs.associate { it.id to lastReachableMs(ctx, it) })
        DiagLog.log(ctx, "wake: relay candidates for " +
            "${target.name}: " + if (candidates.isEmpty())
                "none (no other paired computer)" else
                candidates.joinToString(", ") { c ->
                    val at = lastReachableMs(ctx, c)
                    val age = if (at == null) "reachability never proven"
                        else "reachable proven " +
                            "${(System.currentTimeMillis() - at) / 1000}s ago"
                    "${c.name} ($age)"
                } + if (targetPc != null)
                    "; ${targetPc.name} skipped (it is the target)"
                    else "")
        for (executor in candidates) {
            try {
                val body = org.json.JSONObject()
                    .put("mac", target.mac)
                    .put("host", target.host)
                    .put("port", target.port)
                    .put("target_name", target.name)
                val r = call(ctx, "POST", "/power/wol",
                    timeoutMs = 6000, pc = executor, body = body)
                if (r.optBoolean("sent")) {
                    val via = r.optString("executor")
                        .takeIf { it.isNotEmpty() && it != "null" }
                        ?: executor.name
                    DiagLog.log(ctx, "wake: magic packet for " +
                        "${target.name} relayed via $via to " +
                        "${r.optInt("destinations")} destination(s) " +
                        "on its LAN — packet sent, wake proven " +
                        "only when the target answers")
                    return WakeSend(
                        "packet sent via $via (relay)", null)
                }
                DiagLog.log(ctx, "wake: relay via ${executor.name} " +
                    "answered without sending — trying next")
            } catch (e: Exception) {
                DiagLog.log(ctx, "wake: relay via ${executor.name} " +
                    "failed (${e.message ?: e.javaClass.simpleName})" +
                    " — trying next")
            }
        }
        // No relay reachable: phone broadcast (home/VPN only).
        DiagLog.log(ctx, "wake: no relay computer reachable for " +
            "${target.name} — falling back to phone broadcast " +
            "(works on home Wi-Fi / VPN, not cellular)")
        val err = Wol.wake(ctx, target)
        return if (err == null) {
            DiagLog.log(ctx, "wake: magic packet for ${target.name} " +
                "sent by phone broadcast")
            WakeSend("packet sent by phone broadcast " +
                "(home Wi-Fi / VPN path)", null)
        } else {
            WakeSend("", "relay unreachable and phone " +
                "broadcast failed: $err")
        }
    }

    fun powerAction(ctx: Context, action: String, pc: PairedPc? = Pcs.selected(ctx)): String {
        val body = call(ctx, "POST", "/power/$action", timeoutMs = 6000, pc = pc)
        return body.optString("hostname", pc?.name ?: "Desktop")
    }

    // org.json optString returns the literal "null" for JSON null;
    // that string was showing as the GPU name on integrated PCs.
    private fun cleanStr(o: org.json.JSONObject, k: String): String? =
        o.optString(k).takeIf { it.isNotEmpty() && it != "null" }

    private fun parseWakeAssertions(
        o: org.json.JSONObject, key: String,
    ): List<WakeAssertion>? {
        if (!o.has(key) || o.isNull(key)) return null
        val arr = o.optJSONArray(key) ?: return null
        return (0 until arr.length()).mapNotNull { i ->
            val a = arr.optJSONObject(i) ?: return@mapNotNull null
            WakeAssertion(
                process = a.optString("process", "?"),
                pid = if (a.has("pid") && !a.isNull("pid")) a.optInt("pid") else null,
                type = a.optString("type", ""),
                name = a.optString("name", ""),
                ageSecs = if (a.has("age_secs") && !a.isNull("age_secs"))
                    a.optLong("age_secs") else a.optLong("ageSecs")
                        .takeIf { a.has("ageSecs") },
            )
        }
    }

    fun stats(ctx: Context, pc: PairedPc? = Pcs.selected(ctx),
              urgency: RouteUrgency = RouteUrgency.POLL_FOREGROUND,
              ttlMs: Long = 900L,
              fields: String? = null): Stats {
        val target = pc ?: Pcs.selected(ctx)
        if (target == null)
            return statsUncoalesced(ctx, pc, urgency, fields)
        // Manual refresh always fetches fresh (ttl 0) and resets
        // the asleep backoff; polling subscribers coalesce.
        val effectiveTtl = if (urgency == RouteUrgency.MANUAL) 0L else ttlMs
        if (urgency == RouteUrgency.MANUAL) Routes.resetBackoff(target.id)
        return statsCoalescer.get(target.id + "|" + (fields ?: ""),
            effectiveTtl, { System.currentTimeMillis() }) {
            statsUncoalesced(ctx, target, urgency, fields)
        }
    }

    /** A 404 answer to delta stats, however the rung phrased
     *  it: LAN HTTP carries "(HTTP 404)", HS1/relay used to
     *  throw only the desktop's bare "not found" error text,
     *  which slipped past the fallback and left gauges blank
     *  over Mapped/Punch (field 2026-12-24). */
    /** Pure sensor age relative to payload sampled_ms. The GPU
     *  thread updates faster (1 s) than the main sampler (3 s),
     *  so a fresher GPU reading yields a negative raw delta —
     *  clamp to 0 instead of logging misleading negative ages. */
    fun tempAgeMs(sampledMs: Long?, sensorAtMs: Long): Long? =
        if (sampledMs != null && sensorAtMs > 0)
            (sampledMs - sensorAtMs).coerceAtLeast(0)
        else null

    /** CPU thermal warning for the Computers card health
     *  summary (pure, patched 2026-12-30): active thermal
     *  throttling, or package temp at/above 90 C. No % is
     *  shown — the MSR status/log bits are boolean; HWiNFO's
     *  % is its own duty estimate. Log-bit alone (latched,
     *  maybe historical) does not warn. */
    fun thermalWarning(cpuTempC: Double?,
                       packageTempC: Double?,
                       throttling: Boolean?): String? {
        val pkg = packageTempC ?: cpuTempC
        val temp = pkg?.let { "%.0f\u00b0C".format(it) }
        return when {
            throttling == true ->
                "CPU thermal throttling" +
                    (temp?.let { " \u00b7 package $it" } ?: "")
            pkg != null && pkg >= 90.0 ->
                "CPU package hot \u00b7 $temp"
            else -> null
        }
    }

    /** GPU temp source label for the card (pure): proxy and
     *  WMI sources are named honestly, measured NVML/smi
     *  needs no caption. */
    fun gpuTempSourceLabel(vendor: String?,
                           source: String?): String? {
        val src = source ?: return null
        return when {
            src.contains("proxy") ->
                "GPU temp: Intel package DTS proxy " +
                    "(not measured iGPU)"
            src.contains("libre") || src.contains("wmi") ->
                "GPU temp: LibreHardwareMonitor/WMI" +
                    (vendor?.let { " ($it)" } ?: "")
            else -> null
        }
    }

    /** Multi-GPU summary lines (pure): name (vendor) temp
     *  or unavailable; null when fewer than two GPUs. */
    fun gpuSummaryLines(
        gpus: List<Triple<String, String, Double?>>): String? {
        // Same adapter can arrive twice; one line each.
        val distinct = gpus.distinctBy { it.first to it.second }
        if (distinct.size < 2) return null
        return distinct.joinToString("\n") { (name, vendor, temp) ->
            "$name ($vendor) " + (temp?.let {
                "%.0f\u00b0C".format(it) } ?: "temp unavailable")
        }
    }

    fun isStats404(e: Exception): Boolean =
        (e as? ApiException)?.status == 404 ||
            e.message?.contains("404") == true ||
            e.message?.trim()?.equals("not found", true) == true

    private fun statsUncoalesced(ctx: Context, pc: PairedPc?,
                                 urgency: RouteUrgency,
                                 fields: String? = null): Stats {
        // Delta request: name the base sequence we hold; the
        // desktop replies changed-fields-only when it still
        // holds that base, full snapshot otherwise (connect,
        // version change, reconnect, periodic backstop).
        val base = pc?.let { deltaBases[it.id] }
            ?.takeIf { it.fields == fields }
        // _peer rides every stats request (version
        // handshake); POST always, GET fallback on 404 from
        // a desktop too old for POST stats.
        val reqBody = org.json.JSONObject()
            .put("_peer", peerJson())
            .apply {
                if (base != null && urgency != RouteUrgency.MANUAL) {
                    put("_delta_base_seq", base.seq)
                    put("_delta_version", base.version)
                }
                if (fields != null) put("fields", fields)
            }
        // Explicit POST when a delta body rides along:
        // HttpURLConnection silently rewrites GET+body to POST
        // on the LAN/VPN rungs, and older desktops 404 that.
        // On a 404 (desktop not yet patched) drop the delta
        // base and refetch full with a plain GET, so stats
        // recover immediately instead of erroring every poll.
        var o = try {
            call(ctx, "POST",
                "/power/stats", timeoutMs = 3000, pc = pc,
                body = reqBody, urgency = urgency)
        } catch (e: Exception) {
            if (!isStats404(e)) throw e
            DiagLog.log(ctx, "stats: delta POST 404 from " +
                "${pc?.name} (older desktop) — refetching full")
            pc?.let { deltaBases.remove(it.id) }
            call(ctx, "GET", "/power/stats", timeoutMs = 3000,
                pc = pc, body = null, urgency = urgency)
        }
        // A delta naming a base we no longer hold (relay cache
        // replay, reconnect race) must never be merged or
        // stored as a base: drop the base and refetch full.
        if (o.optBoolean("_delta", false) &&
            (base == null || o.optLong("_base_seq", -2) != base.seq)) {
            pc?.let { deltaBases.remove(it.id) }
            o = call(ctx, "GET", "/power/stats", timeoutMs = 3000,
                pc = pc, body = null, urgency = urgency)
        }
        if (pc != null) {
            val seq = o.optLong("_seq", -1)
            val version = o.optString("version", base?.version ?: "")
            if (o.optBoolean("_delta", false) && base != null &&
                o.optLong("_base_seq", -2) == base.seq) {
                deltaBytes.addAndGet(o.toString().length.toLong())
                fullBytesEstimate.addAndGet(
                    base.payload.toString().length.toLong())
                o = DeltaStats.merge(base.payload, o)
                o.remove("_delta"); o.remove("_base_seq")
                if (seq >= 0) o.put("_seq", seq)
            }
            if (seq >= 0) {
                deltaBases[pc.id] = DeltaBase(
                    org.json.JSONObject(o.toString()), seq, version,
                    fields)
            } else {
                deltaBases.remove(pc.id)
            }
        }
        // Plug association: the phone's choice is authoritative
        // and already in effect. If this PC reports a different
        // copy, quietly re-tell it in the background (throttled);
        // never adopt the PC's copy over the phone's, and never
        // surface a pending state.
        if (pc != null) {
            val plug = o.optJSONObject("plug")
            if (plug != null) {
                // Re-read: [pc] may be a stale snapshot from
                // before the latest phone-side choice.
                val current = Pcs.list(ctx).firstOrNull { it.id == pc.id } ?: pc
                val id = plug.optString("plug_id")
                    .takeIf { it != "null" } ?: ""
                val name = plug.optString("plug_name")
                    .takeIf { it != "null" } ?: ""
                if (id != current.plugId || name != current.plugName)
                    syncPlugInBackground(ctx, current)
            }
        }
        // Cross-surface car discrepancy + stale-computer warn
        // (2027-01-01 instrumentation): desktop car summary vs
        // this phone's reading; stats sampled long ago means the
        // computer card is presenting old state. Throttled by
        // verdict text so polls do not spam the log.
        if (pc != null) {
            val deskCar = o.optJSONObject("car")
            val mine = Store(ctx).car
            val verdict = if (deskCar != null && mine != null)
                CarDiscrepancy.verdict(
                    mine.voltage, mine.armed, mine.updatedMs,
                    if (deskCar.has("voltage") && !deskCar.isNull("voltage"))
                        deskCar.getDouble("voltage") else null,
                    if (deskCar.has("locked") && !deskCar.isNull("locked"))
                        deskCar.optBoolean("locked") else null,
                    deskCar.optLong("updated_ms").takeIf { it > 0 },
                    System.currentTimeMillis()) else null
            if (verdict != null &&
                carDiscrepancyLogged[pc.id] != verdict) {
                carDiscrepancyLogged[pc.id] = verdict
                DiagLog.log(ctx, "$verdict pc=${pc.name}")
            }
            val sampledMs = o.optLong("sampled_ms").takeIf { it > 0 }
            val sampledAgeMin = sampledMs?.let {
                (System.currentTimeMillis() - it) / 60_000L }
            if (sampledAgeMin != null && sampledAgeMin > 10 &&
                staleStatsLogged[pc.id] != sampledAgeMin / 10) {
                staleStatsLogged[pc.id] = sampledAgeMin / 10
                DiagLog.log(ctx, "stats WARN stale-computer " +
                    "pc=${pc.name} sampled_age_min=$sampledAgeMin")
            }
        }
        fun d(k: String) = if (o.has(k) && !o.isNull(k)) o.getDouble(k) else null
        fun b(k: String) = if (o.has(k) && !o.isNull(k))
            o.optBoolean(k) else null
        val (watts, wattsCpu, wattsGpu, wattsEst) = parseWatts(ctx, pc, o)
        val estBreakdown = o.optJSONObject("watts")
            ?.optJSONObject("est_breakdown")?.let { b ->
                listOf("ram_w", "storage_w", "fans_w", "board_w",
                    "usb_other_w", "display_w")
                    .mapNotNull { k ->
                        if (b.has(k) && !b.isNull(k))
                            k to b.getDouble(k) else null
                    }.toMap().takeIf { it.isNotEmpty() }
            }
        val estClass = o.optJSONObject("watts")
            ?.optJSONObject("est_breakdown")
            ?.optString("class")?.takeIf { it.isNotEmpty() }
        val cpuTemp = d("cpu_temp_c"); val gpuTemp = d("gpu_temp_c")
        val cpuTempSrc = cleanStr(o, "cpu_temp_source")
        val gpuTempSrc = cleanStr(o, "gpu_temp_source")
        val sampled = o.optLong("sampled_ms").takeIf { it > 0 }
        fun tempState(label: String, v: Double?, src: String?,
                      at: Long): String {
            val age = tempAgeMs(sampled, at)
            return when {
                !o.has("${label}_temp_c") ->
                    "$label absent (older desktop, no temp fields)"
                v == null ->
                    "$label null (${src ?: "no source given"})"
                age != null && age > 15_000 ->
                    "$label stale age_ms=$age (${src ?: "?"})"
                else -> "$label measured (${src ?: "?"})" +
                    (age?.let { " age_ms=$it" } ?: "")
            }
        }
        // Who answered decides whether PawnIO temps can exist
        // at all (SYSTEM service yes, desktop GUI maybe not) —
        // log it with every temps transition (2026-12-28 server
        // nulls were undiagnosable without it).
        val servedBy = cleanStr(o, "served_by") ?: "unknown"
        val via = cleanStr(o, "cpu_sensor_via") ?: "unknown"
        val missing = cleanStr(o, "cpu_temp_missing_reason")
        val desktopBuild = cleanStr(o, "desktop_build")
        val serviceBuild = cleanStr(o, "service_build")
        val throttling = b("cpu_thermal_throttling")
        val tempsState = "served_by=$servedBy via=$via " +
            "throttling=${throttling ?: "unknown"} " +
            "gui_build=${desktopBuild ?: "unknown"} " +
            "service_build=${serviceBuild ?: "unknown"} " +
            (missing?.let { "missing=($it) " } ?: "") +
            tempState("cpu", cpuTemp, cpuTempSrc,
            o.optLong("cpu_temp_sampled_ms")) + " " +
            tempState("gpu", gpuTemp, gpuTempSrc,
                o.optLong("gpu_temp_sampled_ms"))
        // Age in the state string would log every poll; log
        // only presence/source/stale transitions.
        val tempsKey = tempsState.replace(
            Regex(" age_ms=\\d+"), "")
        val tName = pc?.name ?: o.optString("hostname", "Desktop")
        synchronized(tempsLogged) {
            val gate = tempsLogged.getOrPut(tName) {
                TransitionLogGate() }
            gate.check(tempsKey,
                System.currentTimeMillis())?.let { suffix ->
                DiagLog.log(ctx,
                    "temps $tName: $tempsState$suffix")
            }
        }
        val verKey = desktopVersionLine(
            cleanStr(o, "version"), cleanStr(o, "build_stamp"),
            desktopBuild, serviceBuild, servedBy)
        synchronized(versionLogged) {
            val gate = versionLogged.getOrPut(tName) {
                TransitionLogGate() }
            gate.check(verKey,
                System.currentTimeMillis())?.let { suffix ->
                DiagLog.log(ctx,
                    "desktop-version $tName: $verKey$suffix")
            }
        }
        val catalog = parseCatalog(o)
        // Catalog fallback (field 2026-12-28 desktop CPU temp/
        // watts blank while GPU showed): if basic fields are
        // null but the generic catalog carries cpu_temp_c /
        // watts.cpu, render those — Companion pulls what it
        // needs from the catalog, per design.
        fun catVal(id: String) = catalog.firstOrNull {
            it.id == id }?.value
        val cpuTempEff = cpuTemp ?: catVal("cpu_temp_c")
        val cpuPkgEff = d("cpu_package_temp_c")
            ?: catVal("cpu_package_temp_c")
        val throttlingEff = throttling
            ?: catVal("cpu_thermal_throttling")?.let { it != 0.0 }
        val wattsCpuEff = wattsCpu ?: catVal("watts.cpu")
        val catState = if (!o.has("sensors_catalog"))
            "absent (older desktop or basic poll)"
        else "${catalog.size} sensors groups=" +
            catalog.map { it.group }.distinct().sorted()
                .joinToString(",")
        // Basic polls carry no catalog by design; logging
        // absent/present alternation was pure noise. Only
        // the present-count transitions log.
        if (o.has("sensors_catalog")) synchronized(catalogLogged) {
            val gate = catalogLogged.getOrPut(tName) {
                TransitionLogGate() }
            gate.check(catState,
                System.currentTimeMillis())?.let { suffix ->
                DiagLog.log(ctx,
                    "catalog $tName: $catState$suffix")
            }
        }
        return Stats(
            hostname = o.optString("hostname", pc?.name ?: "Desktop"),
            cpuPct = d("cpu_pct"), ramPct = d("ram_pct"),
            ramUsedGb = d("ram_used_gb"), ramTotalGb = d("ram_total_gb"),
            gpuPct = d("gpu_pct"), gpuMemUsedGb = d("gpu_mem_used_gb"),
            gpuMemTotalGb = d("gpu_mem_total_gb"),
            gpuName = cleanStr(o, "gpu_name"),
            gpuUtilSource = cleanStr(o, "gpu_util_source"),
            enabled = if (o.has("enabled") && !o.isNull("enabled")) o.optBoolean("enabled") else null,
            sampledMs = o.optLong("sampled_ms").takeIf { it > 0 },
            diskReadMbps = d("disk_read_mbps"), diskWriteMbps = d("disk_write_mbps"),
            diskActivePct = d("disk_active_pct"),
            diskDrives = parseDrives(o),
            os = cleanStr(o, "os"),
            arch = cleanStr(o, "arch"),
            userIdleSecs = if (o.has("user_idle_secs") &&
                !o.isNull("user_idle_secs")) o.optLong("user_idle_secs") else null,
            wakeAssertions = parseWakeAssertions(o, "wake_assertions"),
            wattsTotal = watts.first, wattsMax = watts.second,
            wattsEstTotal = wattsEst[0], wattsEstMax = wattsEst[1],
            wattsEstAllowance = wattsEst[2],
            wattsEstEfficiency = wattsEst[3],
            wattsCpu = wattsCpuEff, wattsGpu = wattsGpu,
            wattsEstBreakdown = estBreakdown,
            wattsEstClass = estClass,
            wattsEstCpu = o.optJSONObject("watts")
                ?.optJSONObject("est_breakdown")?.let { b ->
                    if (b.has("cpu_w") && !b.isNull("cpu_w"))
                        b.getDouble("cpu_w") else null },
            wattsEstGpu = o.optJSONObject("watts")
                ?.optJSONObject("est_breakdown")?.let { b ->
                    if (b.has("gpu_w") && !b.isNull("gpu_w"))
                        b.getDouble("gpu_w") else null },
            wattsSource = o.optJSONObject("watts")
                ?.optString("source")?.takeIf { it.isNotEmpty() },
            cpuTempC = cpuTempEff,
            cpuPackageTempC = cpuPkgEff,
            cpuCoreTempC = d("cpu_core_temp_c")
                ?: catVal("cpu_core_temp_c"),
            cpuTjmaxC = d("cpu_tjmax_c")
                ?: catVal("cpu_tjmax_c"),
            cpuThermalThrottling = throttlingEff,
            cpuThermalThrottlingLog =
                b("cpu_thermal_throttling_log")
                    ?: catVal("cpu_thermal_throttling_log")
                        ?.let { it != 0.0 },
            gpuTempC = gpuTemp,
            gpuVendor = cleanStr(o, "gpu_vendor"),
            gpuSummary = gpuSummaryLines(
                o.optJSONArray("gpus")?.let { arr ->
                    (0 until arr.length()).map { i ->
                        val g = arr.optJSONObject(i)
                        Triple(g?.optString("name") ?: "GPU",
                            g?.optString("vendor") ?: "unknown",
                            if (g?.has("temp_c") == true &&
                                !g.isNull("temp_c"))
                                g.getDouble("temp_c") else null)
                    }
                } ?: emptyList()),
            cpuTempSource = cpuTempSrc, gpuTempSource = gpuTempSrc,
            cpuTempSampledMs = o.optLong("cpu_temp_sampled_ms")
                .takeIf { it > 0 },
            gpuTempSampledMs = o.optLong("gpu_temp_sampled_ms")
                .takeIf { it > 0 },
            catalog = catalog,
            servedBy = servedBy,
            version = cleanStr(o, "version"),
            buildStamp = cleanStr(o, "build_stamp"),
            desktopBuild = desktopBuild,
            serviceBuild = serviceBuild,
        )
    }

    /** Generic catalog parse: unknown ids/groups/units are
     *  kept verbatim — rendering is label + value + unit, so
     *  future desktop sensors just appear. */
    private fun parseCatalog(o: org.json.JSONObject):
        List<SensorEntry> {
        val arr = o.optJSONArray("sensors_catalog")
            ?: return emptyList()
        val out = mutableListOf<SensorEntry>()
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (!e.has("value") || e.isNull("value")) continue
            out += SensorEntry(
                id = e.optString("id", "sensor-$i"),
                label = e.optString("label", e.optString("id")),
                group = e.optString("group", "sensors"),
                unit = e.optString("unit"),
                value = e.optDouble("value"),
                source = e.optString("source"),
                sampledMs = e.optLong("sampled_ms"),
            )
        }
        return out
    }

    // Parsed wattage with derivation + once-per-change log, so a
    // hidden gauge always says why (no watts object, all null,
    // or rendered with values).
    data class Quadruple(
        val gauge: Pair<Double?, Double?>, val cpu: Double?,
        val gpu: Double?, val est: List<Double?>)

    private fun parseWatts(ctx: Context, pc: PairedPc?,
                           o: org.json.JSONObject):
        Quadruple {
        val w = o.optJSONObject("watts")
        fun wd(k: String) = w?.let {
            if (it.has(k) && !it.isNull(k)) it.getDouble(k) else null }
        val cpu = wd("cpu"); val gpu = wd("gpu")
        val gauge = wattsGauge(wd("total"), cpu, gpu, wd("max"))
        val name = pc?.name ?: o.optString("hostname", "Desktop")
        val state = when {
            w == null -> "hidden: no watts object in stats payload"
            gauge.first == null ->
                "hidden: cpu/gpu/total all null (no sensor)"
            // State only, NO values: embedding rounded watts
            // here logged nearly every 1 s poll (the value
            // changes constantly). Rendered/hidden transitions
            // and the hidden reason are the diagnostic signal;
            // values live on the gauge itself.
            else -> "rendered (cpu=%s gpu=%s)".format(
                if (cpu != null) "measured" else "hidden",
                if (gpu != null) "measured" else "hidden")
        }
        synchronized(wattsLogged) {
            val gate = wattsLogged.getOrPut(name) {
                TransitionLogGate() }
            gate.check(state,
                System.currentTimeMillis())?.let { suffix ->
                DiagLog.log(ctx, "wattage $name: $state$suffix")
            }
        }
        return Quadruple(gauge, cpu, gpu,
            listOf(wd("est_total"), wd("est_max"),
                wd("est_allowance"), wd("est_efficiency")))
    }

    data class TopProcess(
        val name: String, val pid: Int, val count: Int, val value: Double,
    )
    data class TopProcesses(
        val label: String, val unit: String, val note: String?,
        val processes: List<TopProcess>,
        val drives: List<Drive> = emptyList(),
        val diskReadMbps: Double? = null, val diskWriteMbps: Double? = null,
        val diskActivePct: Double? = null,
    )

    private fun parseDrives(o: org.json.JSONObject): List<Drive> {
        val arr = o.optJSONArray("disk_drives") ?: o.optJSONArray("drives")
            ?: return emptyList()
        val list = mutableListOf<Drive>()
        for (i in 0 until arr.length()) {
            val d = arr.optJSONObject(i) ?: continue
            list += Drive(d.optString("name", "?"),
                d.optDouble("read_mbps", 0.0), d.optDouble("write_mbps", 0.0),
                if (d.has("active_pct") && !d.isNull("active_pct"))
                    d.getDouble("active_pct") else null)
        }
        return list
    }

    /** Top apps for one stat (long-press in Companion). Desktop
     *  groups same-executable processes; value is percent for
     *  cpu/gpu, GB for ram/vram. Blocking (~600ms sampling). */
    fun topProcesses(ctx: Context, metric: String,
                     pc: PairedPc? = Pcs.selected(ctx)): TopProcesses {
        val o = call(ctx, "GET", "/power/processes?metric=$metric",
            timeoutMs = 8000, pc = pc)
        val arr = o.optJSONArray("processes")
        val list = mutableListOf<TopProcess>()
        if (arr != null) for (i in 0 until arr.length()) {
            val p = arr.optJSONObject(i) ?: continue
            list += TopProcess(
                name = p.optString("name", "?"),
                pid = p.optInt("pid"),
                count = p.optInt("count", 1),
                value = p.optDouble("value", 0.0),
            )
        }
        return TopProcesses(
            label = o.optString("label", metric.uppercase()),
            unit = o.optString("unit", "percent"),
            note = cleanStr(o, "note"),
            processes = list,
            drives = parseDrives(o),
            diskReadMbps = if (o.has("disk_read_mbps") && !o.isNull("disk_read_mbps"))
                o.getDouble("disk_read_mbps") else null,
            diskWriteMbps = if (o.has("disk_write_mbps") && !o.isNull("disk_write_mbps"))
                o.getDouble("disk_write_mbps") else null,
            diskActivePct = if (o.has("disk_active_pct") && !o.isNull("disk_active_pct"))
                o.getDouble("disk_active_pct") else null,
        )
    }

    fun cacheStats(ctx: Context, stats: Stats, pc: PairedPc? = Pcs.selected(ctx)) {
        val o = org.json.JSONObject()
        o.put("hostname", stats.hostname)
        stats.cpuPct?.let { o.put("cpu", it) }; stats.ramPct?.let { o.put("ram", it) }
        stats.ramUsedGb?.let { o.put("ram_used", it) }; stats.ramTotalGb?.let { o.put("ram_total", it) }
        stats.gpuPct?.let { o.put("gpu", it) }
        stats.gpuMemUsedGb?.let { o.put("gpu_used", it) }; stats.gpuMemTotalGb?.let { o.put("gpu_total", it) }
        stats.gpuName?.let { o.put("gpu_name", it) }
        stats.gpuUtilSource?.let { o.put("gpu_util_source", it) }
        stats.enabled?.let { o.put("enabled", it) }
        stats.sampledMs?.let { o.put("sampled_ms", it) }
        stats.diskReadMbps?.let { o.put("disk_read", it) }
        stats.diskWriteMbps?.let { o.put("disk_write", it) }
        stats.diskActivePct?.let { o.put("disk_active", it) }
        stats.wattsTotal?.let { o.put("watts_total", it) }
        stats.wattsMax?.let { o.put("watts_max", it) }
        stats.wattsCpu?.let { o.put("watts_cpu", it) }
        stats.wattsGpu?.let { o.put("watts_gpu", it) }
        stats.cpuTempC?.let { o.put("cpu_temp_c", it) }
        stats.cpuPackageTempC?.let {
            o.put("cpu_package_temp_c", it) }
        stats.cpuCoreTempC?.let { o.put("cpu_core_temp_c", it) }
        stats.cpuTjmaxC?.let { o.put("cpu_tjmax_c", it) }
        stats.cpuThermalThrottling?.let {
            o.put("cpu_thermal_throttling", it) }
        stats.cpuThermalThrottlingLog?.let {
            o.put("cpu_thermal_throttling_log", it) }
        stats.gpuTempC?.let { o.put("gpu_temp_c", it) }
        stats.gpuVendor?.let { o.put("gpu_vendor", it) }
        stats.gpuSummary?.let { o.put("gpu_summary", it) }
        stats.cpuTempSource?.let { o.put("cpu_temp_source", it) }
        stats.gpuTempSource?.let { o.put("gpu_temp_source", it) }
        stats.cpuTempSampledMs?.let { o.put("cpu_temp_sampled_ms", it) }
        stats.gpuTempSampledMs?.let { o.put("gpu_temp_sampled_ms", it) }
        if (stats.diskDrives.isNotEmpty()) {
            val arr = org.json.JSONArray()
            stats.diskDrives.forEach { d -> arr.put(org.json.JSONObject()
                .put("name", d.name).put("read_mbps", d.readMbps)
                .put("write_mbps", d.writeMbps)
                .apply { d.activePct?.let { put("active_pct", it) } }) }
            o.put("disk_drives", arr)
        }
        stats.os?.let { o.put("os", it) }
        stats.arch?.let { o.put("arch", it) }
        if (pc != null) Pcs.notePlatform(ctx, pc.id, stats.os,
            stats.arch, stats.gpuVendor)
        stats.userIdleSecs?.let { o.put("user_idle_secs", it) }
        stats.wakeAssertions?.let { assertions ->
            val arr = org.json.JSONArray()
            assertions.forEach { a -> arr.put(org.json.JSONObject()
                .put("process", a.process)
                .apply { a.pid?.let { put("pid", it) } }
                .put("type", a.type).put("name", a.name)
                .apply { a.ageSecs?.let { put("age_secs", it) } }) }
            o.put("wake_assertions", arr)
        }
        o.put("ms", System.currentTimeMillis())
        if (pc != null) {
            Store(ctx).putBatched("pc_stats_json_${pc.id}", o.toString())
            // Input idle time is the activity signal: an always-on
            // server answering stats must not steal Home from the
            // computer the user is actually sitting at.
            stats.userIdleSecs?.let { idle ->
                Pcs.recordActivity(ctx, pc.id,
                    System.currentTimeMillis() - idle.coerceAtLeast(0) * 1000)
            }
        }
        if (pc == null || pc.id == Pcs.selected(ctx)?.id)
            Store(ctx).putBatched("pc_stats_json", o.toString())
        // A fresh answer proves reachability for tiles/widgets.
        recordReachable(ctx, pc, true)
    }

    fun clearCachedStats(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)) {
        val target = pc ?: Pcs.selected(ctx)
        if (target != null) Store(ctx).putBatched("pc_stats_json_${target.id}", null)
        if (target == null || target.id == Pcs.selected(ctx)?.id)
            Store(ctx).putBatched("pc_stats_json", null)
    }

    fun cachedStats(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Pair<Stats, Long>? {
        val raw = (pc?.let { Store(ctx).getBatched("pc_stats_json_${it.id}") })
            ?: Store(ctx).getBatched("pc_stats_json") ?: return null
        return try {
            val o = org.json.JSONObject(raw)
            fun d(k: String) = if (o.has(k)) o.getDouble(k) else null
            Stats(o.optString("hostname", pc?.name ?: "Desktop"), d("cpu"), d("ram"), d("ram_used"),
                d("ram_total"), d("gpu"), d("gpu_used"), d("gpu_total"),
                cleanStr(o, "gpu_name"), cleanStr(o, "gpu_util_source"),
                if (o.has("enabled")) o.optBoolean("enabled") else null,
                o.optLong("sampled_ms").takeIf { it > 0 },
                d("disk_read"), d("disk_write"), d("disk_active"),
                parseDrives(o), cleanStr(o, "os"),
                cleanStr(o, "arch"),
                if (o.has("user_idle_secs") && !o.isNull("user_idle_secs"))
                    o.optLong("user_idle_secs") else null,
                parseWakeAssertions(o, "wake_assertions"),
                d("watts_total"), d("watts_max"),
                d("watts_cpu"), d("watts_gpu"),
                cpuTempC = d("cpu_temp_c"),
                cpuPackageTempC = d("cpu_package_temp_c"),
                cpuCoreTempC = d("cpu_core_temp_c"),
                cpuTjmaxC = d("cpu_tjmax_c"),
                cpuThermalThrottling =
                    if (o.has("cpu_thermal_throttling"))
                        o.optBoolean("cpu_thermal_throttling")
                    else null,
                cpuThermalThrottlingLog =
                    if (o.has("cpu_thermal_throttling_log"))
                        o.optBoolean(
                            "cpu_thermal_throttling_log")
                    else null,
                gpuTempC = d("gpu_temp_c"),
                gpuVendor = cleanStr(o, "gpu_vendor"),
                gpuSummary = cleanStr(o, "gpu_summary"),
                cpuTempSource = cleanStr(o, "cpu_temp_source"),
                gpuTempSource = cleanStr(o, "gpu_temp_source"),
                cpuTempSampledMs = o.optLong("cpu_temp_sampled_ms")
                    .takeIf { it > 0 },
                gpuTempSampledMs = o.optLong("gpu_temp_sampled_ms")
                    .takeIf { it > 0 }) to o.optLong("ms")
        } catch (e: Exception) { null }
    }
}
