package com.shawnrodis.homesteadcompanion

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** One paired desktop Homestead. Companion can pair any number of
 *  PCs (main rig, server, …) — there is no cap. Each keeps its own
 *  power endpoint, token (Keystore secret `power_token_<id>`), PC
 *  stats opt-in and cached stats; the most recently used one
 *  drives the Home card and Computer stats widget. */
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
    /** Stable identity from the desktop's /power/identity, once
     *  known. This is what makes two records provably the same
     *  computer (a Mac pairs as the generic "This computer" —
     *  macOS GUI apps get no HOSTNAME — and a DHCP move changes
     *  the host, so name+host matching alone duplicated it). */
    val machineId: String = "",
    /** Global IPv6 candidates from pairing (refreshed by
     *  desktop presence) for the IPv6 rung of the ladder. */
    val ipv6: List<String> = emptyList(),
    /** Smart Life plug powering this computer (default none).
     *  The phone's choice is authoritative and takes effect
     *  immediately; telling the PC is best-effort background
     *  sync only, never a requirement. Power-cycled through
     *  another awake paired computer; BIOS
     *  power-on-after-AC-loss boots it when plug returns. */
    val plugId: String = "",
    val plugName: String = "",
    /** Last proven OS/arch from stats (e.g. macos/aarch64).
     *  Persisted so Apple Silicon detection survives sleep,
     *  when fresh stats are exactly what is unavailable. */
    val os: String = "",
    val arch: String = "",
    /** Opt-in: while Companion is foreground and this Apple
     *  Silicon Mac is unreachable/stale, send one rate-limited
     *  Wake-on-LAN magic packet. Default OFF. */
    val autoWakeMac: Boolean = false,
) {
    val isAppleSilicon: Boolean
        get() = os.equals("macos", true) &&
            arch.lowercase() in setOf("aarch64", "arm64")
    /** A name that actually identifies the machine, vs the
     *  generic placeholders a desktop reports when it cannot
     *  read its own hostname. Generic names never match PCs
     *  to each other and never overwrite a real name. */
    val hasRealName: Boolean get() = isRealName(name)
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
        if (machineId.isNotEmpty()) put("machine_id", machineId)
        if (ipv6.isNotEmpty()) put("ipv6", org.json.JSONArray(ipv6))
        if (plugId.isNotEmpty()) { put("plug_id", plugId); put("plug_name", plugName) }
        if (os.isNotEmpty()) put("os", os)
        if (arch.isNotEmpty()) put("arch", arch)
        if (autoWakeMac) put("auto_wake_mac", true)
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
            machineId = o.optString("machine_id")
                .takeIf { it.isNotEmpty() && it != "null" } ?: "",
            ipv6 = o.optJSONArray("ipv6")?.let { arr ->
                (0 until arr.length()).mapNotNull {
                    arr.optString(it).takeIf { v -> v.isNotEmpty() }
                }
            } ?: emptyList(),
            // Legacy "outside_enabled" is ignored: outside-network
            // access is always on once paired (2026-12-30).
            plugId = o.optString("plug_id").takeIf { it.isNotEmpty() && it != "null" } ?: "",
            plugName = o.optString("plug_name").takeIf { it != "null" } ?: "",
            os = o.optString("os").takeIf { it.isNotEmpty() && it != "null" } ?: "",
            arch = o.optString("arch").takeIf { it.isNotEmpty() && it != "null" } ?: "",
            autoWakeMac = o.optBoolean("auto_wake_mac"),
            // Legacy "plug_pending" keys are ignored: the phone's
            // choice was always the one that counted.
        )
    }
}

/** Placeholder names a desktop reports when it cannot read its
 *  own hostname (macOS GUI apps have no HOSTNAME env). */
fun isRealName(name: String): Boolean {
    val n = name.trim()
    return n.isNotEmpty() && !n.equals("This computer", ignoreCase = true) &&
        !n.equals("Desktop", ignoreCase = true) && n != "null"
}

object Pcs {
    @Volatile private var lastParseFailLogMs = 0L
    // Parsed-list cache keyed by the stored JSON (patched
    // 2026-12-30): stats polling called list() several
    // times a second per computer, re-parsing the same
    // JSON every time. Any save changes the stored string
    // and the next read re-parses.
    @Volatile private var cachedRaw: String? = null
    @Volatile private var cachedList: List<PairedPc>? = null

    /** Canonical computer order: alphabetical by display name,
     *  ignoring case. Host and id only break exact-name ties so
     *  the order stays deterministic. */
    private fun sorted(list: List<PairedPc>): List<PairedPc> =
        list.sortedWith(
            compareBy<PairedPc> { it.name.lowercase() }
                .thenBy { it.host.lowercase() }
                .thenBy { it.id }
        )

    /** All paired computers in alphabetical order, migrating the
     *  pre-multi-computer single endpoint
     *  (power_host/power_token/…) into the list on first read. */
    fun list(ctx: Context): List<PairedPc> {
        val store = Store(ctx)
        val raw = store.get("paired_pcs")
        if (raw != null) {
            if (raw == cachedRaw) cachedList?.let { return it }
            return try {
                val arr = JSONArray(raw)
                val parsed = sorted((0 until arr.length())
                    .map { PairedPc.fromJson(arr.getJSONObject(it)) }
                    .filter { it.id.isNotEmpty() && it.host.isNotEmpty() })
                // Migration (2026-12-30): the per-computer
                // outside-access refusal is gone. Strip any stored
                // off value so no hidden LAN-only restriction can
                // survive the toggle's removal.
                val legacyOff = (0 until arr.length()).count {
                    arr.getJSONObject(it).optBoolean("outside_enabled", true) == false
                }
                if ((0 until arr.length()).any {
                        arr.getJSONObject(it).has("outside_enabled") }) {
                    save(ctx, parsed)
                    DiagLog.log(ctx, "pcs: outside-network access always on; " +
                        "migrated $legacyOff stored off value(s) to on")
                } else {
                    cachedRaw = raw
                    cachedList = parsed
                }
                parsed
            } catch (e: Exception) {
                // Corrupt paired list must not read as "never paired".
                if (System.currentTimeMillis() - lastParseFailLogMs > 60_000) {
                    lastParseFailLogMs = System.currentTimeMillis()
                    DiagLog.log(ctx, "pcs: paired list did not parse " +
                        "(${e.javaClass.simpleName}) — treating as empty")
                }
                emptyList()
            }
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
        DiagLog.log(ctx, "pcs: migrated single paired desktop ${pc.name} to multi-computer list")
        return listOf(pc)
    }

    /** Adopt a proven current LAN address (advertised by
     *  the desktop over an authenticated contact, or the
     *  advertised address that just answered). DHCP moves
     *  otherwise strand the paired address forever. */
    fun adoptHost(ctx: Context, pc: PairedPc, host: String,
                  port: Int): Boolean {
        if (host.isEmpty() || host == pc.host) return false
        val list = list(ctx)
        if (list.none { it.id == pc.id }) return false
        save(ctx, list.map {
            if (it.id == pc.id) it.copy(host = host,
                port = if (port in 1..65535) port else it.port)
            else it
        })
        DiagLog.log(ctx, "pcs: ${pc.name} LAN address updated " +
            "${maskHost(pc.host)} -> ${maskHost(host)} " +
            "(advertised/proven; paired address was stale)")
        return true
    }

    fun save(ctx: Context, list: List<PairedPc>) {
        val ordered = sorted(list)
        val arr = JSONArray()
        ordered.forEach { arr.put(it.toJson()) }
        Store(ctx).put("paired_pcs", arr.toString())
        syncLegacy(ctx, ordered)
    }

    /** Last proven keyboard/mouse/trackpad activity, as epoch ms. */
    fun lastActiveMs(ctx: Context, pc: PairedPc): Long? =
        Store(ctx).getBatched("pc_last_active_${pc.id}")?.toLongOrNull()
            ?.takeIf { it > 0 }

    private fun activeFrom(ctx: Context, list: List<PairedPc>): PairedPc? {
        if (list.isEmpty()) return null
        val byActivity = list.mapNotNull { pc ->
            lastActiveMs(ctx, pc)?.let { pc to it }
        }.maxByOrNull { it.second }?.first
        if (byActivity != null) return byActivity
        // Before any updated desktop reports input idle time,
        // keep the computer that was previously selected.
        val legacyId = Store(ctx).get("power_selected_id")
        return list.firstOrNull { it.id == legacyId } ?: list.first()
    }

    /** The computer the user most recently actually used. There
     *  is deliberately no manual Select control: fresh stats
     *  carry input idle time and [recordActivity] keeps this
     *  current automatically. */
    fun active(ctx: Context): PairedPc? = activeFrom(ctx, list(ctx))

    /** Compatibility name for existing default-target callers;
     *  now means most recently active, not manually selected. */
    fun selected(ctx: Context): PairedPc? = active(ctx)

    fun recordActivity(ctx: Context, id: String, lastActiveMs: Long) {
        if (lastActiveMs <= 0) return
        val store = Store(ctx)
        val previousActiveId = active(ctx)?.id
        val old = store.getBatched("pc_last_active_$id")
            ?.toLongOrNull() ?: 0L
        if (lastActiveMs > old)
            store.putBatched("pc_last_active_$id", lastActiveMs.toString())
        val list = list(ctx)
        val nowActive = activeFrom(ctx, list) ?: return
        if (nowActive.id != previousActiveId) {
            store.put("power_selected_id", nowActive.id)
            syncLegacy(ctx, list)
            DiagLog.log(ctx,
                "pcs: most recently active computer is now ${nowActive.name}")
        }
    }

    /** Pairing implies the user is at that computer now. */
    fun select(ctx: Context, id: String) {
        val list = list(ctx)
        if (list.none { it.id == id }) return
        Store(ctx).put("power_selected_id", id)
        recordActivity(ctx, id, System.currentTimeMillis())
        syncLegacy(ctx, list)
    }

    fun token(ctx: Context, pc: PairedPc): String? =
        Store(ctx).secret("power_token_${pc.id}")
            // Legacy single-PC token only when it provably belongs
            // to this record (selected + same host); otherwise a
            // record missing its token could silently borrow the
            // other PC's and cross the route ladder.
            ?: if (selected(ctx)?.id == pc.id &&
                Store(ctx).get("power_host") == pc.host)
                Store(ctx).secret("power_token") else null

    /** Add or update a computer from pairing, mark it active, and return it.
     *  No limit on count. Matching, strongest first: stable
     *  machine id, then a real hostname, then host. A generic
     *  name ("This computer" from a Mac) matches nothing — two
     *  different Macs must not collapse into one, and the same
     *  Mac at a new DHCP address is reunited by machine id via
     *  [recordIdentity] right after pairing instead. */
    fun upsert(
        ctx: Context, name: String, host: String, port: Int,
        token: String, statsEnabled: Boolean, machineId: String = "",
        ipv6: List<String> = emptyList(),
        plugId: String = "", plugName: String = "",
    ): PairedPc {
        val list = list(ctx).toMutableList()
        val i = when {
            machineId.isNotEmpty() ->
                list.indexOfFirst { it.machineId == machineId }
            else -> -1
        }.takeIf { it >= 0 }
            ?: list.indexOfFirst {
                isRealName(name) && it.name.equals(name, ignoreCase = true)
            }.takeIf { it >= 0 }
            ?: list.indexOfFirst { it.host == host && it.port == port }
        val pc = if (i >= 0) {
            val old = list[i]
            old.copy(
                // A generic incoming name never clobbers a real one.
                name = if (isRealName(name) || !old.hasRealName) name else old.name,
                host = host, port = port, statsEnabled = statsEnabled,
                machineId = machineId.ifEmpty { old.machineId },
                ipv6 = ipv6.ifEmpty { old.ipv6 },
                // The phone's association is authoritative:
                // re-pairing never overwrites it with the
                // desktop's copy. (A brand-new record below
                // still seeds from the desktop's choice.)
                plugId = old.plugId,
                plugName = old.plugName,
            ).also { list[i] = it }
        } else {
            var id = slug(name)
            var n = 2
            while (list.any { it.id == id }) id = "${slug(name)}-${n++}"
            PairedPc(id, name, host, port, statsEnabled,
                machineId = machineId, ipv6 = ipv6,
                plugId = plugId, plugName = plugName).also { list += it }
        }
        Store(ctx).putSecret("power_token_${pc.id}", token)
        save(ctx, list)
        select(ctx, pc.id)
        DiagLog.log(ctx, "pcs: paired ${pc.name} at $host:$port (${list.size} PC(s) total)")
        // The new record may prove an older one is the same PC.
        // If this record merges away, the survivor keeps the
        // just-paired (fresh) token, not a possibly rotated one.
        val merged = mergeDuplicates(ctx)
        val survivor = merged.firstOrNull { it.id == pc.id }
            ?: merged.firstOrNull {
                machineId.isNotEmpty() && it.machineId == machineId
            } ?: selected(ctx) ?: pc
        if (survivor.id != pc.id) {
            Store(ctx).putSecret("power_token_${survivor.id}", token)
            select(ctx, survivor.id)
            // Survivor also takes the just-paired LAN address —
            // its stored one may be the stale DHCP lease that
            // caused the duplicate in the first place.
            save(ctx, Pcs.list(ctx).map {
                if (it.id == survivor.id) it.copy(host = host, port = port) else it
            })
        }
        return survivor
    }

    /** Record a computer's proven identity (from /power/identity) and
     *  merge any other record that turns out to be the same
     *  computer. Returns the surviving record. */
    fun recordIdentity(
        ctx: Context, pcId: String, machineId: String, hostname: String,
        provenHost: String = "", provenPort: Int = 0,
    ): PairedPc? {
        val list = list(ctx)
        val pc = list.firstOrNull { it.id == pcId } ?: return null
        val updated = pc.copy(
            machineId = machineId.ifEmpty { pc.machineId },
            name = if (isRealName(hostname) || !pc.hasRealName)
                hostname.ifEmpty { pc.name } else pc.name,
        )
        if (updated != pc) {
            save(ctx, list.map { if (it.id == pcId) updated else it })
            DiagLog.log(ctx, "pcs: identity for ${updated.name} recorded" +
                if (updated.name != pc.name) " (was ${pc.name})" else "")
        }
        // This record's token just proved itself (identity/stats
        // answered with it); if it merges away, the survivor
        // inherits that proven token over a possibly stale one.
        val provenToken = token(ctx, pc)
        val merged = mergeDuplicates(ctx)
        val survivor = merged.firstOrNull {
            it.machineId == machineId && machineId.isNotEmpty()
        } ?: merged.firstOrNull { it.id == pcId }
        if (survivor != null && survivor.id != pcId) {
            if (provenToken != null)
                Store(ctx).putSecret("power_token_${survivor.id}", provenToken)
            if (provenHost.isNotEmpty())
                save(ctx, Pcs.list(ctx).map {
                    if (it.id == survivor.id)
                        it.copy(host = provenHost,
                            port = if (provenPort in 1..65535) provenPort else it.port)
                    else it
                })
            else save(ctx, Pcs.list(ctx))
        }
        return survivor
    }

    /** A stats reply carries the hostname too: if it is real and
     *  differs from the stored (generic) name, adopt it and merge
     *  duplicates. Returns true when the list changed, so the UI
     *  can reload. Cheap no-op in the steady state. */
    fun noteHostname(ctx: Context, pcId: String, hostname: String): Boolean {
        if (!isRealName(hostname)) return false
        val pc = list(ctx).firstOrNull { it.id == pcId } ?: return false
        if (pc.name == hostname) return false
        DiagLog.log(ctx, "pcs: ${pc.name} reports hostname $hostname — adopting")
        recordIdentity(ctx, pcId, pc.machineId, hostname)
        return true
    }

    /** Self-heal duplicate records of one computer: same machine
     *  id, same real hostname, or same host:port endpoint. The
     *  survivor prefers a real hostname and stats; the loser's
     *  fallback address, machine id, stats flag, cached stats,
     *  token (only if the survivor has none) and Wake-on-LAN
     *  targets carry over — merging never loses a pairing.
     *  Returns the healed list. */
    fun mergeDuplicates(ctx: Context): List<PairedPc> {
        var list = list(ctx)
        var changed = true
        while (changed) {
            changed = false
            outer@ for (a in list.indices) for (b in a + 1 until list.size) {
                val x = list[a]; val y = list[b]
                // Identical pairing token = same desktop, even
                // when the duplicate is asleep/unreachable and has
                // no machine id yet (the leftover generic
                // "This computer" card): identity probes can't
                // heal a record that never answers.
                val tx = token(ctx, x); val ty = token(ctx, y)
                val same = (x.machineId.isNotEmpty() && x.machineId == y.machineId) ||
                    (tx != null && tx == ty) ||
                    (x.hasRealName && x.name.equals(y.name, ignoreCase = true)) ||
                    (x.host == y.host && x.port == y.port)
                if (!same) continue
                val (winner, loser) =
                    if (mergeScore(ctx, x) >= mergeScore(ctx, y)) x to y else y to x
                val merged = winner.copy(
                    name = if (winner.hasRealName) winner.name else loser.name,
                    machineId = winner.machineId.ifEmpty { loser.machineId },
                    fallbackHost = winner.fallbackHost.ifEmpty { loser.fallbackHost },
                    fallbackPort = if (winner.fallbackHost.isNotEmpty())
                        winner.fallbackPort else loser.fallbackPort,
                    statsEnabled = winner.statsEnabled || loser.statsEnabled,
                    ipv6 = winner.ipv6.ifEmpty { loser.ipv6 },
                    plugId = winner.plugId.ifEmpty { loser.plugId },
                    plugName = if (winner.plugId.isNotEmpty()) winner.plugName else loser.plugName,
                    os = winner.os.ifEmpty { loser.os },
                    arch = winner.arch.ifEmpty { loser.arch },
                    autoWakeMac = winner.autoWakeMac || loser.autoWakeMac,
                )
                DiagLog.log(ctx, "pcs: merging duplicate ${loser.name} " +
                    "(${loser.host}) into ${merged.name} (${merged.host})")
                // Token: survivor's wins; loser's only fills a gap.
                if (token(ctx, winner) == null)
                    Store(ctx).putSecret("power_token_${winner.id}", token(ctx, loser))
                Store(ctx).putSecret("power_token_${loser.id}", null)
                // Cached stats: keep whichever exists, winner first.
                if (Store(ctx).getBatched("pc_stats_json_${winner.id}") == null)
                    Store(ctx).getBatched("pc_stats_json_${loser.id}")?.let {
                        Store(ctx).putBatched("pc_stats_json_${winner.id}", it)
                    }
                Store(ctx).putBatched("pc_stats_json_${loser.id}", null)
                val loserActive = Store(ctx).get("pc_last_active_${loser.id}")
                    ?.toLongOrNull() ?: 0L
                val winnerActive = Store(ctx).get("pc_last_active_${winner.id}")
                    ?.toLongOrNull() ?: 0L
                if (loserActive > winnerActive)
                    Store(ctx).put("pc_last_active_${winner.id}",
                        loserActive.toString())
                Store(ctx).put("pc_last_active_${loser.id}", null)
                // Wake-on-LAN targets follow the survivor; same-MAC
                // targets collapse to one (power-linked preferred).
                val targets = Wol.targets(ctx).map {
                    if (it.pcId == loser.id) it.copy(pcId = winner.id) else it
                }
                Wol.saveTargets(ctx, targets
                    .groupBy { Wol.normalizeMac(it.mac)?.lowercase() ?: it.id }
                    .values.map { group ->
                        group.firstOrNull { it.power } ?: group.first()
                    })
                if (Store(ctx).get("power_selected_id") == loser.id)
                    Store(ctx).put("power_selected_id", winner.id)
                list = list.filter { it.id != loser.id }
                    .map { if (it.id == winner.id) merged else it }
                save(ctx, list)
                changed = true
                break@outer
            }
        }
        return list
    }

    private fun mergeScore(ctx: Context, pc: PairedPc): Int =
        (if (pc.hasRealName) 4 else 0) +
            (if (pc.machineId.isNotEmpty()) 2 else 0) +
            (if (pc.fallbackHost.isNotEmpty()) 2 else 0) +
            (if (pc.statsEnabled) 1 else 0) +
            (if (Store(ctx).getBatched("pc_stats_json_${pc.id}") != null) 1 else 0) +
            (if (Store(ctx).get("power_selected_id") == pc.id) 1 else 0)

    fun remove(ctx: Context, id: String) {
        val removed = list(ctx).firstOrNull { it.id == id }
        // Entirely gone: its Wake-on-LAN target goes too, or
        // it resurfaces in the Wake-on-LAN section (the
        // manager only hides targets linked to a paired PC).
        Wol.saveTargets(ctx, Wol.targetsAfterPcRemoval(
            Wol.targets(ctx), id, removed?.host ?: ""))
        val list = list(ctx).filter { it.id != id }
        Store(ctx).putSecret("power_token_$id", null)
        Store(ctx).putBatched("pc_stats_json_$id", null)
        Store(ctx).putBatched("pc_reachable_$id", null)
        Store(ctx).put("pc_last_active_$id", null)
        Store(ctx).put("presence_$id", null)
        save(ctx, list)
        if (Store(ctx).get("power_selected_id") == id) {
            list.firstOrNull()?.let { select(ctx, it.id) }
                ?: Store(ctx).put("power_selected_id", null)
        }
        syncLegacy(ctx, list)
    }

    /** The PC a Wake-on-LAN target belongs to: explicit link from
     *  pairing, else host match, else the most recently active
     *  computer (legacy). */
    fun forTarget(ctx: Context, target: WolTarget): PairedPc? {
        val list = list(ctx)
        return list.firstOrNull { it.id == target.pcId }
            ?: list.firstOrNull { it.host == target.host && target.host.isNotEmpty() }
            ?: selected(ctx)
    }

    /** Parse a fallback address: "host", "host:port",
     *  "[ipv6]:port", optional http:// prefix; empty = clear.
     *  Syntax only — [validateFallback] adds the DNS check.
     *  Throws with the specific reason; nothing is saved here. */
    fun parseFallback(raw: String): Pair<String, Int> {
        val input = raw.trim()
            .removePrefix("http://").removePrefix("https://")
            .substringBefore('/').trim()
        if (input.isEmpty()) return "" to 0
        var host: String
        var port = 0
        fun parsePort(text: String): Int {
            val n = text.trim().toIntOrNull()
                ?: throw IllegalArgumentException(
                    "Port \"$text\" is not a number — use host:port " +
                        "with a port from 1 to 65535.")
            if (n !in 1..65535) throw IllegalArgumentException(
                "Port $n is out of range — ports run 1 to 65535.")
            return n
        }
        if (input.startsWith("[")) {
            val close = input.indexOf(']')
            require(close > 1) {
                "That IPv6 address is missing its closing bracket — " +
                    "use [address] or [address]:port."
            }
            host = input.substring(1, close)
            val rest = input.substring(close + 1)
            if (rest.isNotEmpty()) {
                require(rest.startsWith(":")) {
                    "Use [ipv6] or [ipv6]:port — nothing after the bracket " +
                        "except :port."
                }
                port = parsePort(rest.drop(1))
            }
            // IPv6 literal: hex groups and colons (zone ids no).
            require(host.contains(':') && host.all {
                it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' ||
                    it == ':' || it == '.'
            }) { "\"$host\" is not a valid IPv6 address." }
        } else {
            val parts = input.split(':')
            require(parts.size <= 2) {
                "Too many colons — use host or host:port " +
                    "(bracket IPv6 like [addr]:port)."
            }
            host = parts[0].trim().trimEnd('.')
            if (parts.size == 2) port = parsePort(parts[1])
            require(host.isNotEmpty()) {
                "Enter a public IP address or hostname, or leave empty to clear."
            }
            require(host.none { it.isWhitespace() }) {
                "Hostnames can't contain spaces — check \"$host\"."
            }
            if (host.all { it.isDigit() || it == '.' }) {
                // Digits and dots must be a real IPv4 address,
                // not 999.1.1.1-style nonsense DNS would choke on.
                val octets = host.split('.')
                require(octets.size == 4 && octets.all {
                    it.isNotEmpty() && (it.toIntOrNull() ?: -1) in 0..255
                }) { "\"$host\" is not a valid IPv4 address (four numbers, each 0-255)." }
            } else {
                val labels = host.split('.')
                require(host.length <= 253 && labels.all { label ->
                    label.length in 1..63 &&
                        label.all { it.isLetterOrDigit() || it == '-' } &&
                        !label.startsWith('-') && !label.endsWith('-')
                }) {
                    "\"$host\" is not a valid hostname — letters, digits, " +
                        "hyphens and dots only (like myhome.duckdns.org)."
                }
            }
        }
        return host to port
    }

    /** DNS-check a parsed fallback host. Blocking, bounded:
     *  IP literals pass instantly; a name must actually resolve
     *  ("poop" does not, and must not be saved as if it did).
     *  Returns a human summary of what it resolved to; throws
     *  with the distinct reason (no such name vs DNS timeout). */
    fun validateFallback(host: String): String {
        if (host.isEmpty()) return ""
        // Literal IP: no DNS involved.
        val literal = host.contains(':') ||
            host.all { it.isDigit() || it == '.' }
        if (literal) return host
        val future = java.util.concurrent.Executors
            .newSingleThreadExecutor { r ->
                Thread(r, "fallback-dns").apply { isDaemon = true }
            }
            .submit(java.util.concurrent.Callable {
                java.net.InetAddress.getAllByName(host)
                    .mapNotNull { it.hostAddress }
            })
        val addresses = try {
            future.get(6, java.util.concurrent.TimeUnit.SECONDS)
        } catch (e: java.util.concurrent.TimeoutException) {
            future.cancel(true)
            throw IllegalArgumentException(
                "DNS lookup for \"$host\" timed out — the name may be " +
                    "fine but this network's DNS isn't answering. " +
                    "Nothing was saved; try again.")
        } catch (e: java.util.concurrent.ExecutionException) {
            val cause = e.cause
            if (cause is java.net.UnknownHostException)
                throw IllegalArgumentException(
                    "\"$host\" doesn't resolve — no such hostname in DNS. " +
                        "Check the spelling (a DDNS name looks like " +
                        "myhome.duckdns.org). Nothing was saved.")
            throw IllegalArgumentException(
                "Could not look up \"$host\" " +
                    "(${cause?.javaClass?.simpleName ?: "DNS error"}). " +
                    "Nothing was saved.")
        }
        if (addresses.isEmpty()) throw IllegalArgumentException(
            "\"$host\" resolved to no addresses. Nothing was saved.")
        return addresses.first()
    }

    /** Set/clear one PC's manual public IP/hostname fallback.
     *  Validates syntax AND resolution first (blocking — call
     *  off-main); nonsense is refused, never silently saved.
     *  Returns display form to resolved-address summary. */
    fun setFallback(ctx: Context, id: String, raw: String): Pair<String, String> {
        val (host, port) = parseFallback(raw)
        val resolved = validateFallback(host)
        val list = list(ctx).map {
            if (it.id == id) it.copy(fallbackHost = host, fallbackPort = port) else it
        }
        save(ctx, list)
        val pc = list.firstOrNull { it.id == id }
        DiagLog.log(ctx, "pcs: fallback for ${pc?.name ?: id} " +
            if (host.isEmpty()) "cleared" else "set (resolves)")
        return (pc?.fallbackDisplay ?: "") to resolved
    }

    fun setStatsEnabled(ctx: Context, id: String, on: Boolean) {
        // Called on every stats poll: unchanged is a no-op.
        // Saving anyway re-serialized the whole list and
        // re-encrypted the legacy token once a second.
        val current = list(ctx)
        if (current.none { it.id == id && it.statsEnabled != on })
            return
        save(ctx, current.map {
            if (it.id == id) it.copy(statsEnabled = on) else it })
    }

    fun setPlug(ctx: Context, id: String, plugId: String,
                plugName: String) {
        val list = list(ctx).map {
            if (it.id == id) it.copy(plugId = plugId, plugName = plugName) else it
        }
        save(ctx, list)
        DiagLog.log(ctx, "plug: ${list.firstOrNull { it.id == id }?.name ?: id} " +
            "associated plug " +
            if (plugId.isEmpty()) "cleared" else plugName)
    }

    /** Record proven OS/arch; logs Apple Silicon detection
     *  once per transition. No-op when unchanged (stats poll). */
    fun notePlatform(ctx: Context, id: String, os: String?,
                     arch: String?, gpuVendor: String?) {
        val cleanOs = os?.lowercase()?.takeIf { it.isNotEmpty() } ?: return
        // Older desktops send no arch; an Apple GPU on macOS is
        // Apple Silicon (Intel Macs report intel/amd/nvidia).
        val cleanArch = arch?.lowercase()?.takeIf { it.isNotEmpty() }
            ?: if (cleanOs == "macos" &&
                gpuVendor.equals("apple", true)) "aarch64" else ""
        val current = list(ctx)
        val pc = current.firstOrNull { it.id == id } ?: return
        if (pc.os == cleanOs && (cleanArch.isEmpty() || pc.arch == cleanArch))
            return
        val updated = pc.copy(os = cleanOs,
            arch = cleanArch.ifEmpty { pc.arch })
        save(ctx, current.map { if (it.id == id) updated else it })
        DiagLog.log(ctx, "mac-wake: detected ${updated.name} " +
            "os=${updated.os} arch=${updated.arch.ifEmpty { "unknown" }} " +
            "apple_silicon=${updated.isAppleSilicon} " +
            "auto_wake=${if (updated.autoWakeMac) "on" else "off"}")
    }

    fun setAutoWakeMac(ctx: Context, id: String, on: Boolean) {
        val current = list(ctx)
        val pc = current.firstOrNull { it.id == id } ?: return
        if (pc.autoWakeMac == on) return
        save(ctx, current.map {
            if (it.id == id) it.copy(autoWakeMac = on) else it })
        DiagLog.log(ctx, "mac-wake: toggle ${pc.name} " +
            "auto_wake=${if (on) "on" else "off"} " +
            "apple_silicon=${pc.isAppleSilicon}")
    }

    /** Keep the old single-PC keys mirroring the most recently
     *  active computer so anything still reading them sees it. */
    private fun syncLegacy(ctx: Context, list: List<PairedPc>) {
        val store = Store(ctx)
        val sel = activeFrom(ctx, list)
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
