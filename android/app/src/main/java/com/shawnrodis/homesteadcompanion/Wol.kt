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
    /** Paired PC this target is (multi-PC pairing), if known. */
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

    fun targets(ctx: Context): List<WolTarget> {
        val raw = Store(ctx).get("wol_targets") ?: return emptyList()
        return try {
            val arr = JSONArray(raw)
            (0 until arr.length()).map { WolTarget.fromJson(arr.getJSONObject(it)) }
                .filter { it.id.isNotEmpty() }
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

    // Last route that answered per PC, so polling away from home
    // doesn't pay the LAN timeout every second. In-memory only;
    // a fresh app start tries LAN first again.
    private val preferredRoute = java.util.concurrent.ConcurrentHashMap<String, String>()
    data class Drive(val name: String, val readMbps: Double, val writeMbps: Double,
                     val activePct: Double? = null) {
        val totalMbps get() = readMbps + writeMbps
    }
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
    )

    /** Endpoint for [pc], or the selected paired PC by default. */
    fun endpoint(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Endpoint? {
        if (pc == null || Pcs.token(ctx, pc) == null) return null
        return Endpoint(pc.host, pc.port, pc.name, pc.fallbackHost, pc.fallbackPort)
    }

    private fun call(ctx: Context, method: String, path: String, timeoutMs: Int = 4000,
                     pc: PairedPc? = Pcs.selected(ctx)): org.json.JSONObject {
        val ep = endpoint(ctx, pc) ?: throw ApiException("No paired desktop power endpoint — pair with desktop in Accounts.")
        val token = pc?.let { Pcs.token(ctx, it) } ?: throw ApiException("No paired desktop power endpoint — pair with desktop in Accounts.")
        // LAN first, manual public fallback when LAN is unreachable
        // (network error only — an HTTP answer means we reached the
        // right PC, so 401 etc. never fall through). Whichever route
        // answered last is tried first next time.
        val routes = ep.routes.sortedByDescending {
            pc != null && preferredRoute[pc.id] == "${it.first}:${it.second}"
        }
        var r: HttpResult? = null
        var lastError: Exception? = null
        for ((index, route) in routes.withIndex()) {
            val (host, port) = route
            val attemptMs = if (index < routes.lastIndex)
                minOf(timeoutMs, 1500) else timeoutMs
            try {
                val urlHost = if (host.contains(':')) "[$host]" else host
                r = Http.request(method, "http://$urlHost:$port$path",
                    headers = mapOf("Authorization" to "Bearer $token"),
                    timeoutMs = attemptMs)
                if (pc != null) preferredRoute[pc.id] = "$host:$port"
                if (index > 0 || host != ep.host) {
                    DiagLog.log(ctx, "power: ${ep.hostname} reached via fallback route")
                }
                break
            } catch (e: Exception) {
                lastError = e
                if (pc != null && preferredRoute[pc.id] == "$host:$port")
                    preferredRoute.remove(pc.id)
            }
        }
        val response = r ?: throw ApiException(
            "${ep.hostname} unreachable — asleep, off, or Homestead not running." +
                if (ep.fallbackHost.isNotEmpty()) " (LAN and fallback both failed.)" else "")
        if (response.status == 401) throw ApiException("${ep.hostname} refused the power token — pair with it again.")
        if (response.status != 200) throw ApiException("${ep.hostname} power endpoint error (HTTP ${response.status}).")
        return response.json()
    }

    data class Identity(
        val machineId: String, val hostname: String,
        val os: String?, val version: String?,
        /** Route that answered, so callers know which address
         *  is proven reachable (LAN vs fallback). */
        val host: String = "", val port: Int = 0,
    )
    data class RouteVerification(val message: String, val matches: Boolean?)

    /** Identity over one specific route (no fallback logic), so
     *  LAN and public addresses can be compared head-to-head.
     *  Failures keep their distinct reason — DNS, timeout, and
     *  connection-refused need different fixes, and collapsing
     *  them into "unreachable" hid which one Shawn had. */
    private fun identityOnRoute(ctx: Context, pc: PairedPc,
                                host: String, port: Int,
                                timeoutMs: Int = 4000): Identity {
        val token = Pcs.token(ctx, pc)
            ?: throw ApiException("no power token — pair again")
        return identityWithToken(host, port, token, pc.name, timeoutMs)
    }

    fun identityWithToken(host: String, port: Int, token: String,
                          fallbackName: String = "Desktop",
                          timeoutMs: Int = 4000): Identity {
        val urlHost = if (host.contains(':')) "[$host]" else host
        val r = try {
            Http.request("GET", "http://$urlHost:$port/power/identity",
                headers = mapOf("Authorization" to "Bearer $token"),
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

    /** Identity via whichever route answers (LAN, then fallback).
     *  Blocking; throws the last route's reason. */
    fun identity(ctx: Context, pc: PairedPc, timeoutMs: Int = 3000): Identity {
        val routes = listOf(pc.host to pc.port) +
            if (pc.fallbackHost.isNotEmpty())
                listOf(pc.fallbackHost to
                    if (pc.fallbackPort in 1..65535) pc.fallbackPort else pc.port)
            else emptyList()
        var last: Exception? = null
        for ((host, port) in routes) {
            try {
                return identityOnRoute(ctx, pc, host, port, timeoutMs)
            } catch (e: Exception) { last = e }
        }
        throw last ?: ApiException("unreachable")
    }

    private val reconcileLock = Any()
    @Volatile private var lastReconcileMs = 0L

    /** Self-heal duplicate PCs: ask every paired PC who it is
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
            for (pc in before) {
                // A merge earlier in this sweep may have absorbed it.
                val current = Pcs.list(ctx).firstOrNull { it.id == pc.id }
                    ?: continue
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
            if (changed) DiagLog.log(ctx,
                "pcs: reconcile healed list ${before.size} -> ${after.size} PC(s)")
            return changed
        }
    }

    /** Confirm the LAN address and the public fallback reach the
     *  same computer: ask both routes for the desktop's stable
     *  machine id and compare. Blocking. */
    fun verifyRoutes(ctx: Context, pc: PairedPc): RouteVerification {
        if (pc.fallbackHost.isEmpty())
            return RouteVerification(
                "No fallback address set for ${pc.name} — nothing to compare.", null)
        val fbPort = if (pc.fallbackPort in 1..65535) pc.fallbackPort else pc.port
        val lan = runCatching { identityOnRoute(ctx, pc, pc.host, pc.port) }
        val pub = runCatching { identityOnRoute(ctx, pc, pc.fallbackHost, fbPort) }
        val result = when {
            lan.isSuccess && pub.isSuccess -> {
                val a = lan.getOrThrow(); val b = pub.getOrThrow()
                if (a.machineId == b.machineId) RouteVerification(
                    "✓ Same PC both ways — LAN and fallback both reach " +
                        "${a.hostname}.", true)
                else RouteVerification(
                    "⚠ Different PCs — LAN reaches ${a.hostname}, but the " +
                        "fallback reaches ${b.hostname}. Fix the fallback " +
                        "address before relying on it.", false)
            }
            lan.isFailure && pub.isFailure -> RouteVerification(
                "Neither route answered (${lan.exceptionOrNull()?.message} / " +
                    "${pub.exceptionOrNull()?.message}) — PC asleep, or " +
                    "Homestead not running.", null)
            lan.isFailure -> RouteVerification(
                "Fallback reaches ${pub.getOrThrow().hostname}, but the LAN " +
                    "address didn't answer (${lan.exceptionOrNull()?.message}) " +
                    "— can't confirm they're the same PC. Test again at home.",
                null)
            else -> RouteVerification(
                "LAN reaches ${lan.getOrThrow().hostname}, but the fallback " +
                    "didn't answer (${pub.exceptionOrNull()?.message}) — " +
                    "check the public address / port forward.", null)
        }
        DiagLog.log(ctx, "power: route check ${pc.name} matches=${result.matches}")
        return result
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
    fun isAwake(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Boolean = try {
        call(ctx, "GET", "/power/status", timeoutMs = 2500, pc = pc).optBoolean("awake")
    } catch (e: Exception) { false }

    fun recordAwake(ctx: Context, targetId: String, awake: Boolean) {
        Store(ctx).put("wol_awake_$targetId", if (awake) "awake|${System.currentTimeMillis()}" else "asleep|${System.currentTimeMillis()}")
    }

    fun lastAwake(ctx: Context, targetId: String): Boolean? {
        val raw = Store(ctx).get("wol_awake_$targetId") ?: return null
        return when {
            raw.startsWith("awake|") -> true
            raw.startsWith("asleep|") -> false
            else -> null
        }
    }

    /** Refresh + record awake state for a power-linked target,
     *  asking that target's own paired PC. Blocking. */
    fun refreshAwake(ctx: Context, target: WolTarget): Boolean {
        val awake = isAwake(ctx, Pcs.forTarget(ctx, target))
        recordAwake(ctx, target.id, awake)
        return awake
    }

    /** "hibernate" (primary), "sleep" or "reboot" on [pc]
     *  (selected default). Reboot reaches the desktop only while
     *  Homestead is running in a logged-in session — the Windows
     *  lock screen is fine, logged out / pre-login is not. */
    fun powerAction(ctx: Context, action: String, pc: PairedPc? = Pcs.selected(ctx)): String {
        val body = call(ctx, "POST", "/power/$action", timeoutMs = 6000, pc = pc)
        return body.optString("hostname", pc?.name ?: "Desktop")
    }

    // org.json optString returns the literal "null" for JSON null;
    // that string was showing as the GPU name on integrated PCs.
    private fun cleanStr(o: org.json.JSONObject, k: String): String? =
        o.optString(k).takeIf { it.isNotEmpty() && it != "null" }

    fun stats(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Stats {
        val o = call(ctx, "GET", "/power/stats", timeoutMs = 3000, pc = pc)
        fun d(k: String) = if (o.has(k) && !o.isNull(k)) o.getDouble(k) else null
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
        )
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
        if (stats.diskDrives.isNotEmpty()) {
            val arr = org.json.JSONArray()
            stats.diskDrives.forEach { d -> arr.put(org.json.JSONObject()
                .put("name", d.name).put("read_mbps", d.readMbps)
                .put("write_mbps", d.writeMbps)
                .apply { d.activePct?.let { put("active_pct", it) } }) }
            o.put("disk_drives", arr)
        }
        o.put("ms", System.currentTimeMillis())
        if (pc != null) Store(ctx).put("pc_stats_json_${pc.id}", o.toString())
        if (pc == null || pc.id == Pcs.selected(ctx)?.id)
            Store(ctx).put("pc_stats_json", o.toString())
    }

    fun cachedStats(ctx: Context, pc: PairedPc? = Pcs.selected(ctx)): Pair<Stats, Long>? {
        val raw = (pc?.let { Store(ctx).get("pc_stats_json_${it.id}") })
            ?: Store(ctx).get("pc_stats_json") ?: return null
        return try {
            val o = org.json.JSONObject(raw)
            fun d(k: String) = if (o.has(k)) o.getDouble(k) else null
            Stats(o.optString("hostname", pc?.name ?: "Desktop"), d("cpu"), d("ram"), d("ram_used"),
                d("ram_total"), d("gpu"), d("gpu_used"), d("gpu_total"),
                cleanStr(o, "gpu_name"), cleanStr(o, "gpu_util_source"),
                if (o.has("enabled")) o.optBoolean("enabled") else null,
                o.optLong("sampled_ms").takeIf { it > 0 },
                d("disk_read"), d("disk_write"), d("disk_active"),
                parseDrives(o)) to o.optLong("ms")
        } catch (e: Exception) { null }
    }
}
