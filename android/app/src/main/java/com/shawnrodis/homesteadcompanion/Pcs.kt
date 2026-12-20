package com.shawnrodis.homesteadcompanion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One paired desktop Homestead. Companion can pair any number of
 *  PCs (main rig, server, …) — there is no cap. Each keeps its own
 *  power endpoint, token (Keystore secret `power_token_<id>`), PC
 *  stats opt-in and cached stats; one is "selected" and drives the
 *  PC tab, Home card and PC stats widget. */
data class PairedPc(
    val id: String,
    val name: String,
    val host: String,
    val port: Int = 18781,
    val statsEnabled: Boolean = false,
    /** Manual public IP/hostname fallback (DDNS etc.), tried when
     *  the LAN address is unreachable. Empty = none. Port 0 = same
     *  port as the LAN endpoint. */
    val fallbackHost: String = "",
    val fallbackPort: Int = 0,
) {
    val fallbackDisplay: String
        get() = when {
            fallbackHost.isEmpty() -> ""
            fallbackPort in 1..65535 && fallbackPort != port ->
                if (fallbackHost.contains(':')) "[$fallbackHost]:$fallbackPort"
                else "$fallbackHost:$fallbackPort"
            else -> fallbackHost
        }

    fun toJson() = JSONObject().apply {
        put("id", id); put("name", name); put("host", host)
        put("port", port); put("stats", statsEnabled)
        if (fallbackHost.isNotEmpty()) {
            put("fallback_host", fallbackHost)
            put("fallback_port", fallbackPort)
        }
    }

    companion object {
        fun fromJson(o: JSONObject) = PairedPc(
            id = o.optString("id"),
            name = o.optString("name", "Desktop").ifEmpty { "Desktop" },
            host = o.optString("host"),
            port = o.optInt("port", 18781).takeIf { it in 1..65535 } ?: 18781,
            statsEnabled = o.optBoolean("stats"),
            fallbackHost = o.optString("fallback_host")
                .takeIf { it.isNotEmpty() && it != "null" } ?: "",
            fallbackPort = o.optInt("fallback_port", 0)
                .takeIf { it in 1..65535 } ?: 0,
        )
    }
}

object Pcs {
    /** All paired PCs, migrating the pre-multi-PC single endpoint
     *  (power_host/power_token/…) into the list on first read. */
    fun list(ctx: Context): List<PairedPc> {
        val store = Store(ctx)
        val raw = store.get("paired_pcs")
        if (raw != null) {
            return try {
                val arr = JSONArray(raw)
                (0 until arr.length()).map { PairedPc.fromJson(arr.getJSONObject(it)) }
                    .filter { it.id.isNotEmpty() && it.host.isNotEmpty() }
            } catch (e: Exception) { emptyList() }
        }
        val host = store.get("power_host") ?: return emptyList()
        val token = store.secret("power_token") ?: return emptyList()
        val pc = PairedPc(
            id = slug(store.get("power_hostname") ?: "Desktop"),
            name = store.get("power_hostname") ?: "Desktop",
            host = host,
            port = store.get("power_port")?.toIntOrNull() ?: 18781,
            statsEnabled = store.get("pc_stats_enabled") == "1",
        )
        store.putSecret("power_token_${pc.id}", token)
        save(ctx, listOf(pc))
        store.put("power_selected_id", pc.id)
        DiagLog.log(ctx, "pcs: migrated single paired desktop ${pc.name} to multi-PC list")
        return listOf(pc)
    }

    fun save(ctx: Context, list: List<PairedPc>) {
        val arr = JSONArray()
        list.forEach { arr.put(it.toJson()) }
        Store(ctx).put("paired_pcs", arr.toString())
        syncLegacy(ctx, list)
    }

    fun selected(ctx: Context): PairedPc? {
        val list = list(ctx)
        if (list.isEmpty()) return null
        val id = Store(ctx).get("power_selected_id")
        return list.firstOrNull { it.id == id } ?: list.first()
    }

    fun select(ctx: Context, id: String) {
        val list = list(ctx)
        if (list.none { it.id == id }) return
        Store(ctx).put("power_selected_id", id)
        syncLegacy(ctx, list)
        DiagLog.log(ctx, "pcs: selected ${list.first { it.id == id }.name}")
    }

    fun token(ctx: Context, pc: PairedPc): String? =
        Store(ctx).secret("power_token_${pc.id}")
            ?: if (selected(ctx)?.id == pc.id) Store(ctx).secret("power_token") else null

    /** Add or update a PC from pairing (matched by hostname, else
     *  host), select it, and return it. No limit on count. */
    fun upsert(
        ctx: Context, name: String, host: String, port: Int,
        token: String, statsEnabled: Boolean,
    ): PairedPc {
        val list = list(ctx).toMutableList()
        val i = list.indexOfFirst {
            it.name.equals(name, ignoreCase = true) || it.host == host
        }
        val pc = if (i >= 0) {
            list[i].copy(name = name, host = host, port = port, statsEnabled = statsEnabled)
                .also { list[i] = it }
        } else {
            var id = slug(name)
            var n = 2
            while (list.any { it.id == id }) id = "${slug(name)}-${n++}"
            PairedPc(id, name, host, port, statsEnabled).also { list += it }
        }
        Store(ctx).putSecret("power_token_${pc.id}", token)
        save(ctx, list)
        select(ctx, pc.id)
        DiagLog.log(ctx, "pcs: paired ${pc.name} at $host:$port (${list.size} PC(s) total)")
        return pc
    }

    fun remove(ctx: Context, id: String) {
        val list = list(ctx).filter { it.id != id }
        Store(ctx).putSecret("power_token_$id", null)
        Store(ctx).put("pc_stats_json_$id", null)
        save(ctx, list)
        if (Store(ctx).get("power_selected_id") == id) {
            list.firstOrNull()?.let { select(ctx, it.id) }
                ?: Store(ctx).put("power_selected_id", null)
        }
        syncLegacy(ctx, list)
    }

    /** The PC a Wake-on-LAN target belongs to: explicit link from
     *  pairing, else host match, else the selected PC (legacy). */
    fun forTarget(ctx: Context, target: WolTarget): PairedPc? {
        val list = list(ctx)
        return list.firstOrNull { it.id == target.pcId }
            ?: list.firstOrNull { it.host == target.host && target.host.isNotEmpty() }
            ?: selected(ctx)
    }

    /** Set/clear one PC's manual public IP/hostname fallback.
     *  Accepts "host", "host:port", "[ipv6]:port", with an optional
     *  http:// prefix; empty clears. Returns the stored display
     *  form ("" when cleared). Throws on garbage input. */
    fun setFallback(ctx: Context, id: String, raw: String): String {
        var input = raw.trim()
            .removePrefix("http://").removePrefix("https://")
            .substringBefore('/').trim()
        var host = ""
        var port = 0
        if (input.isNotEmpty()) {
            if (input.startsWith("[")) {
                val close = input.indexOf(']')
                require(close > 1) { "Use host, host:port, or [ipv6]:port." }
                host = input.substring(1, close)
                val rest = input.substring(close + 1)
                if (rest.isNotEmpty()) {
                    require(rest.startsWith(":")) { "Use host, host:port, or [ipv6]:port." }
                    port = rest.drop(1).toIntOrNull()
                        ?.takeIf { it in 1..65535 }
                        ?: throw IllegalArgumentException("Port must be 1-65535.")
                }
            } else {
                val parts = input.split(':')
                require(parts.size <= 2) {
                    "Use host or host:port (bracket IPv6: [addr]:port)."
                }
                host = parts[0].trim()
                if (parts.size == 2) {
                    port = parts[1].trim().toIntOrNull()
                        ?.takeIf { it in 1..65535 }
                        ?: throw IllegalArgumentException("Port must be 1-65535.")
                }
            }
            require(host.isNotEmpty() && host.none { it.isWhitespace() }) {
                "Enter a public IP address or hostname, or leave empty to clear."
            }
        }
        val list = list(ctx).map {
            if (it.id == id) it.copy(fallbackHost = host, fallbackPort = port) else it
        }
        save(ctx, list)
        val pc = list.firstOrNull { it.id == id }
        DiagLog.log(ctx, "pcs: fallback for ${pc?.name ?: id} " +
            if (host.isEmpty()) "cleared" else "set")
        return pc?.fallbackDisplay ?: ""
    }

    fun setStatsEnabled(ctx: Context, id: String, on: Boolean) {
        val list = list(ctx).map { if (it.id == id) it.copy(statsEnabled = on) else it }
        save(ctx, list)
    }

    /** Keep the old single-PC keys mirroring the selected PC so
     *  anything still reading them sees the selected machine. */
    private fun syncLegacy(ctx: Context, list: List<PairedPc>) {
        val store = Store(ctx)
        val sel = list.firstOrNull { it.id == store.get("power_selected_id") }
            ?: list.firstOrNull()
        if (sel == null) {
            store.put("power_host", null); store.put("power_port", null)
            store.put("power_hostname", null); store.putSecret("power_token", null)
            store.put("pc_stats_enabled", null)
            return
        }
        store.put("power_host", sel.host)
        store.put("power_port", sel.port.toString())
        store.put("power_hostname", sel.name)
        store.putSecret("power_token", token(ctx, sel))
        store.put("pc_stats_enabled", if (sel.statsEnabled) "1" else null)
    }

    private fun slug(name: String): String =
        name.lowercase().replace(Regex("[^a-z0-9]+"), "-").trim('-')
            .ifEmpty { "desktop" }
}
