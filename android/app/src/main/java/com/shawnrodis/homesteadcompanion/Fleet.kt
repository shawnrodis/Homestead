package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import java.io.File
import org.json.JSONObject
import java.io.ByteArrayInputStream
import java.io.ByteArrayOutputStream
import java.text.SimpleDateFormat
import java.util.Base64
import java.util.Date
import java.util.Locale
import java.util.UUID
import java.util.concurrent.ConcurrentLinkedQueue
import java.util.zip.GZIPInputStream
import java.util.zip.GZIPOutputStream

/** Fleet logs + Launching Reality client (Companion
 *  v0.14.0). Talks to the paired computer's broker
 *  (/power/logs, /power/lr-*) over the existing route
 *  ladder; relay is excluded for these paths in Routes
 *  (size + privacy), so a relay-only computer gets an
 *  honest "direct route needed" failure, never a bare 404
 *  misreported as an old desktop. No GitHub calls here:
 *  fleet status comes from Launching Reality state via
 *  the broker, or it is unknown. */
object Fleet {

    data class FleetApp(
        val id: String, val label: String,
        val logState: String, // available|not_found|phone_web_only|unknown
        val installed: Boolean?,
        val installedVersion: String?,
        val latestVersion: String?,
        val patchAt: String?, val lastUpdatedAt: String?,
        val updateState: String?,
        val crashSuspected: Boolean = false,
        val crashHint: String? = null,
        val rollbackAvailable: Boolean? = null,
        val previousVersion: String? = null,
        val installedPatchAt: String? = null,
        val iconFingerprint: String? = null,
        val busy: String? = null,
        val note: String? = null,
        // Presence verdict from the desktop broker, last
        // with defaults so positional constructors keep
        // working: installed|not_installed|unknown plus
        // where the evidence came from (app_bundle,
        // executable, log, launching_reality, self, none).
        val presence: String? = null,
        val presenceSource: String? = null,
        // Raw Launching Reality side, before broker
        // presence evidence / Companion inference, for
        // discrepancy logging. Null = LR had no entry
        // (or an older desktop did not pass it through).
        val lrInstalled: Boolean? = null,
        val latestFingerprint: String? = null,
        val latestFromOtherPc: Boolean = false,
    )

    data class Catalog(
        val computer: String,
        val homesteadVersion: String?,
        val buildStamp: String?,
        val servedBy: String?,
        val lrInstalled: Boolean,
        val lrVersion: String?,
        val lrAgeSecs: Long?,
        val lrStale: Boolean,
        val lrStaleReason: String?,
        val catalogAgeSecs: Long?,
        val rateLimitUntil: String?,
        val nextCheckAt: String?,
        val apps: List<FleetApp>,
        // Catalog staleness is separate from state/heartbeat
        // staleness: a rate-limited catalog must not mark a
        // live, heartbeating launcher stale. Last, with
        // defaults, so positional constructors keep working.
        val catalogStale: Boolean = false,
        val catalogStaleReason: String? = null,
        val os: String? = null,
        // LR's own owed count from state.json, raw.
        val lrOwedCount: Long? = null,
    )

    data class AppLogs(
        val app: String, val label: String,
        val computer: String, val text: String,
        val installedVersion: String?,
        val latestVersion: String?,
        val crashSuspected: Boolean,
        val linesReturned: Int, val totalLines: Int,
        val nextOffset: Long? = null,
        val rotated: Boolean = false,
    )

    data class LrStatus(
        val id: String, val state: String,
        val detail: String?, val relaunch: Boolean?,
    )

    // ---- pure helpers (unit-tested) ----

    private fun str(o: JSONObject?, k: String): String? {
        if (o == null || o.isNull(k)) return null
        return o.optString(k).takeIf { it.isNotEmpty() }
    }

    private fun boolOrNull(o: JSONObject?, k: String): Boolean? {
        if (o == null || o.isNull(k)) return null
        return o.optBoolean(k)
    }

    private fun longOrNull(o: JSONObject?, k: String): Long? {
        if (o == null || o.isNull(k)) return null
        return o.optLong(k, -1).takeIf { it >= 0 }
    }

    /** Timestamp display: epoch secs/ms -> local date-time,
     *  ISO strings pass through, null stays unknown. */
    /** "v1.3.0", or an em dash when unknown — never
     *  "vunknown" (field 2026-12-28). */
    fun versionLabel(v: String?): String =
        if (v.isNullOrEmpty() || v == "unknown") "—"
        else if (v.startsWith("v")) v else "v$v"

    /** Initials for the fallback tile when no icon is
     *  cached on the computer. */
    fun initials(label: String): String =
        label.split(Regex("[^A-Za-z0-9]+"))
            .filter { it.isNotEmpty() }
            .take(2).joinToString("") { it.first().uppercase() }
            .ifEmpty { "?" }

    fun timeLabel(raw: String?): String {
        if (raw.isNullOrEmpty() || raw == "0" || raw == "null")
            return "—"
        val n = raw.toLongOrNull() ?: return raw
        val ms = if (n > 1_000_000_000_000L) n else n * 1000
        return SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.US)
            .format(Date(ms))
    }

    fun ageLabel(secs: Long?): String = when {
        secs == null -> "unknown age"
        secs < 90 -> "${secs}s old"
        secs < 5400 -> "${secs / 60}m old"
        secs < 172_800 -> "${secs / 3600}h old"
        else -> "${secs / 86_400}d old"
    }

    /** Presence verdict, mirroring the desktop broker:
     *  bundle/exe evidence or LR installed = true; log-only
     *  evidence = unknown (null), never not-installed —
     *  including against an older desktop that still
     *  reports installed=false for a log-available app;
     *  only an explicit not-installed with no log/bundle
     *  evidence is false. */
    fun presenceVerdict(app: FleetApp): Boolean? {
        when (app.presence) {
            "installed" -> return true
            "not_installed" ->
                if (app.logState != "available") return false
                else return null
            "unknown" -> return null
        }
        if (app.presenceSource == "app_bundle" ||
            app.presenceSource == "executable" ||
            app.presenceSource == "self") return true
        if (app.installed == true) return true
        if (app.logState == "available" ||
            app.presenceSource == "log") return null
        return app.installed
    }

    /** Update owed / current / unknown. "Current" is only
     *  claimed when both versions are known and equal (or
     *  LR explicitly says current); missing proof is
     *  unknown, never current. */
    fun updateVerdict(app: FleetApp): String {
        if (app.logState == "phone_web_only")
            return "Phone/web only"
        val state = (app.updateState ?: "").lowercase()
        if (state == "owed" || state.contains("owed")
            || state.contains("available")) return "Update owed"
        if (presenceVerdict(app) == false)
            return "Not installed"
        val iv = app.installedVersion
        val lv = app.latestVersion
        if (iv != null && lv != null && iv != lv)
            return "Update owed"
        // Same version: a patch is owed only when the
        // installed patch is provably older than the
        // latest patch. patch_at alone is just the latest
        // asset's publish time — its presence owed an
        // update on every tile (field 2026-12-28).
        val ip = app.installedPatchAt?.toLongOrNull()
        val lp = app.patchAt?.toLongOrNull()
        if (ip != null && lp != null && ip < lp)
            return "Update owed"
        if (state.contains("current")
            || state.contains("up-to-date")) return "Current"
        if (iv != null && lv != null && iv == lv
            && ip != null && lp != null && ip >= lp)
            return "Current"
        return "Unknown"
    }

    /** Companion-vs-Launching-Reality discrepancies for
     *  one computer (pure). Companion derives its tile
     *  verdict from LR state plus broker presence
     *  evidence plus version/patch inference; every place
     *  that derivation disagrees with LR's raw
     *  update_state / installed flag gets one line naming
     *  both sides, the fingerprint LR judged against,
     *  state/catalog age, and the reason — so a fleet
     *  log shows exactly which side said what. */
    fun discrepancyLines(pcName: String,
                         c: Catalog): List<String> {
        val out = mutableListOf<String>()
        fun fpShort(fp: String?): String =
            fp?.take(80) ?: "unknown"
        for (app in c.apps) {
            if (app.logState == "phone_web_only") continue
            val verdict = updateVerdict(app)
            val presence = presenceVerdict(app)
            val lrState = (app.updateState ?: "")
                .lowercase().ifEmpty { null }
            val reasons = mutableListOf<String>()
            when {
                lrState == "owed" && verdict != "Update owed" ->
                    reasons += "lr-owed-companion-not-owed"
                lrState == "current" &&
                    verdict == "Update owed" ->
                    reasons += "lr-current-companion-owed"
                lrState == "unknown" &&
                    (verdict == "Current" ||
                        verdict == "Update owed") ->
                    reasons += "lr-unknown-companion-decided"
                lrState == null && c.lrInstalled &&
                    app.lrInstalled == null ->
                    reasons += "lr-entry-missing"
            }
            if (app.lrInstalled != null && presence != null &&
                app.lrInstalled != presence)
                reasons += "presence-override" +
                    "(source=${app.presenceSource ?: "unknown"})"
            if (app.latestFromOtherPc)
                reasons += "latest-filled-from-other-pc"
            if (reasons.isEmpty()) continue
            out += "fleet discrepancy $pcName app=${app.id} " +
                "companion_verdict=$verdict " +
                "lr_state=${lrState ?: "none"} " +
                "companion_presence=${presence ?: "unknown"} " +
                "lr_installed=${app.lrInstalled ?: "unknown"} " +
                "installed_version=" +
                "${app.installedVersion ?: "unknown"} " +
                "latest=${app.latestVersion ?: "unknown"} " +
                "patch_at=${app.patchAt ?: "unknown"} " +
                "installed_patch_at=" +
                "${app.installedPatchAt ?: "unknown"} " +
                "fingerprint=${fpShort(app.latestFingerprint)} " +
                "state_age_s=${c.lrAgeSecs ?: "unknown"} " +
                "catalog_age_s=${c.catalogAgeSecs ?: "unknown"} " +
                "reason=${reasons.joinToString(",")}"
        }
        return out
    }

    /** One summary line per computer, always emitted so
     *  a clean fleet log proves the check ran. */
    fun discrepancySummary(pcName: String,
                           c: Catalog): String {
        val mismatches = discrepancyLines(pcName, c).size
        val companionOwed = c.apps.count {
            updateVerdict(it) == "Update owed" }
        val lrOwedApps = c.apps.count {
            (it.updateState ?: "").lowercase() == "owed" }
        return "fleet discrepancy summary $pcName " +
            "mismatches=$mismatches apps=${c.apps.size} " +
            "lr_owed_count=${c.lrOwedCount ?: "unknown"} " +
            "lr_owed_apps=$lrOwedApps " +
            "companion_owed=$companionOwed " +
            "state_age_s=${c.lrAgeSecs ?: "unknown"} " +
            "catalog_age_s=${c.catalogAgeSecs ?: "unknown"}"
    }

    fun parseCatalog(o: JSONObject, fallbackName: String): Catalog {
        val lr = o.optJSONObject("lr")
        val catalog = lr?.optJSONObject("catalog")
        val apps = mutableListOf<FleetApp>()
        val arr = o.optJSONArray("apps")
        if (arr != null) for (i in 0 until arr.length()) {
            val a = arr.optJSONObject(i) ?: continue
            val id = str(a, "id") ?: continue
            apps += FleetApp(
                id = id,
                label = str(a, "label") ?: id,
                logState = str(a, "log_state") ?: "unknown",
                installed = boolOrNull(a, "installed"),
                installedVersion = str(a, "installed_version"),
                latestVersion = str(a, "latest_version"),
                patchAt = if (a.isNull("patch_at")) null
                    else a.opt("patch_at")?.toString(),
                lastUpdatedAt = if (a.isNull("last_updated_at"))
                    null else a.opt("last_updated_at")?.toString(),
                updateState = str(a, "update_state"),
                installedPatchAt = if (a.isNull("installed_patch_at"))
                    null else a.opt("installed_patch_at")?.toString(),
                iconFingerprint = str(a, "icon_fingerprint"),
                busy = str(a, "busy"),
                note = str(a, "note"),
                crashSuspected = a.optBoolean("crash_suspected"),
                crashHint = str(a, "crash_hint"),
                rollbackAvailable = boolOrNull(a, "rollback_available"),
                previousVersion = str(a, "previous_version"),
                presence = str(a, "presence"),
                presenceSource = str(a, "presence_source"),
                lrInstalled = boolOrNull(a, "lr_installed"),
                latestFingerprint =
                    str(a, "latest_fingerprint"),
            )
        }
        return Catalog(
            computer = str(o, "computer") ?: fallbackName,
            homesteadVersion = str(o, "version"),
            buildStamp = str(o, "build_stamp"),
            servedBy = str(o, "served_by"),
            lrInstalled = lr?.optBoolean("installed") ?: false,
            lrVersion = str(lr, "lr_version"),
            lrAgeSecs = longOrNull(lr, "age_secs"),
            lrStale = lr?.optBoolean("stale", true) ?: true,
            lrStaleReason = str(lr, "stale_reason"),
            catalogStale = lr?.optBoolean(
                "catalog_stale", false) ?: false,
            catalogStaleReason = str(catalog, "stale_reason"),
            os = str(o, "os"),
            lrOwedCount = longOrNull(lr, "updates_owed_count"),
            catalogAgeSecs = longOrNull(catalog, "age_secs"),
            rateLimitUntil = if (catalog == null
                || catalog.isNull("rate_limit_until")) null
                else catalog.opt("rate_limit_until")?.toString(),
            nextCheckAt = if (catalog == null
                || catalog.isNull("next_check_at")) null
                else catalog.opt("next_check_at")?.toString(),
            apps = apps,
        )
    }

    /** Latest is a global fact (the newest release), so a
     *  computer without Launching Reality must not blank
     *  it to Unknown when another paired computer's LR
     *  catalog already knows it. Fill null latest versions
     *  from any catalog in the sweep; installed versions
     *  stay strictly per-computer. Pure. */
    fun withKnownLatest(fleets: List<PcFleet>): List<PcFleet> {
        fun verKey(v: String): List<Long> =
            v.trim().trimStart('v').split('.')
                .map { it.takeWhile { c -> c.isDigit() }
                    .toLongOrNull() ?: 0L }
        val known = mutableMapOf<String, String>()
        for (f in fleets) {
            for (app in f.catalog?.apps ?: emptyList()) {
                val lv = app.latestVersion ?: continue
                val cur = known[app.id]
                val newer = cur == null || run {
                    val a = verKey(lv); val b = verKey(cur)
                    var r = false
                    for (i in 0 until maxOf(a.size, b.size)) {
                        val x = a.getOrElse(i) { 0L }
                        val y = b.getOrElse(i) { 0L }
                        if (x != y) { r = x > y; break }
                    }
                    r
                }
                if (newer) known[app.id] = lv
            }
        }
        if (known.isEmpty()) return fleets
        return fleets.map { f ->
            val c = f.catalog ?: return@map f
            f.copy(catalog = c.copy(apps = c.apps.map { app ->
                if (app.latestVersion == null &&
                    known[app.id] != null) {
                    app.copy(latestVersion = known[app.id],
                        latestFromOtherPc = true)
                } else app
            }))
        }
    }

    /** Fleet-log failure wording (pure). The broker's
     *  app_log_not_found is distinct from an old desktop
     *  (404 with no such error code), and relay exclusion
     *  is named instead of looking like a dead computer. */
    fun logsErrorMessage(status: Int?, errorCode: String?,
                         message: String?, pcName: String,
                         appLabel: String): String = when {
        errorCode == "app_log_not_found" ->
            "$appLabel log not found on $pcName — the app may " +
                "not be installed there, or has not written a " +
                "log yet. $pcName answered, so this is not an " +
                "old-desktop problem."
        errorCode == "unknown_app" ->
            "$pcName does not know the app \"$appLabel\"."
        errorCode == "lr_not_found" ->
            "Launching Reality is not installed on $pcName, " +
                "or has never run there."
        message?.contains("relay is not used", ignoreCase = true) == true ->
            "Could not fetch $appLabel logs from $pcName: " +
                "only the relay route answered, and logs / " +
                "Launching Reality never ride relay (size + " +
                "privacy). A direct route is needed."
        status == 404 ->
            "$pcName answered but has no fleet-logs endpoint — " +
                "its Homestead build is too old. Update " +
                "Homestead on $pcName to v2.11.0 or newer, " +
                "then try again."
        else -> "Could not fetch $appLabel logs from $pcName: " +
            (message ?: "unreachable")
    }

    /** gzip transport decode (pure roundtrip-tested). */
    fun gunzipB64(encoded: String): String {
        val gz = Base64.getDecoder().decode(encoded)
        return GZIPInputStream(ByteArrayInputStream(gz))
            .readBytes().toString(Charsets.UTF_8)
    }

    fun gzipB64(text: String): String {
        val out = ByteArrayOutputStream()
        GZIPOutputStream(out).use {
            it.write(text.toByteArray(Charsets.UTF_8)) }
        return Base64.getEncoder().encodeToString(out.toByteArray())
    }

    /** Log text from a broker reply: gzip field when the
     *  broker negotiated it, plain field otherwise. */
    fun logTextOf(o: JSONObject): String {
        val gz = str(o, "log_gzip_b64")
        if (gz != null) {
            try { return gunzipB64(gz) } catch (e: Exception) {
                // Fall through to plain if present.
            }
        }
        return o.optString("log")
    }

    // ---- bundle assembly (Copy all logs) ----

    data class BundleSection(
        val title: String, val body: String?,
        val error: String? = null,
        // Per-section bound overrides (Companion's own log
        // gets a bigger newest tail than fleet sections).
        val maxLines: Int? = null,
        val maxChars: Int? = null,
    )

    /** One clipboard text from many sections, each bounded
     *  to the newest [maxLines] lines / [maxChars] chars
     *  with truncation stated. Failures are named in place,
     *  never silently dropped. Pure. */
    fun assembleBundle(header: String,
                       sections: List<BundleSection>,
                       maxLines: Int = 120,
                       maxChars: Int = 6000): String {
        val sb = StringBuilder(header.trimEnd())
        for (section in sections) {
            sb.append("\n\n===== ").append(section.title)
                .append(" =====\n")
            if (section.error != null) {
                sb.append("[failed: ").append(section.error)
                    .append("]")
                continue
            }
            val body = section.body ?: ""
            if (body.isBlank()) {
                sb.append("(empty)")
                continue
            }
            val lines = body.lines()
            val lineBound = section.maxLines ?: maxLines
            val charBound = section.maxChars ?: maxChars
            var kept = lines.takeLast(lineBound)
            var text = kept.joinToString("\n")
            var charTruncated = false
            if (text.length > charBound) {
                text = text.takeLast(charBound)
                // Whole lines only after the char cut.
                val nl = text.indexOf('\n')
                if (nl >= 0) text = text.substring(nl + 1)
                kept = text.lines()
                charTruncated = true
            }
            if (kept.size < lines.size || charTruncated) {
                sb.append("[truncated: newest ${kept.size} of " +
                    "${lines.size} lines" +
                    (if (charTruncated)
                        ", ${text.length} of ${body.length} chars"
                    else "") + "]\n")
            }
            sb.append(text)
        }
        return sb.toString()
    }

    // ---- fleet health / drift (pure) ----

    data class PcFleet(val pcName: String,
                       val catalog: Catalog?,
                       val error: String? = null)

    data class Health(
        val reachable: Int, val total: Int,
        val updatesOwed: Int,
        val staleWarnings: List<String>,
        val drift: List<String>,
        val crashBadges: Int,
    )

    /** Health header + version drift across computers.
     *  Drift = same app, known installed version (or patch
     *  stamp) differs between two reachable computers. */
    fun health(pcs: List<PcFleet>): Health {
        val reachable = pcs.count { it.catalog != null }
        var owed = 0
        var crashes = 0
        val stale = mutableListOf<String>()
        for (pc in pcs) {
            val c = pc.catalog ?: continue
            owed += c.apps.count { updateVerdict(it) == "Update owed" }
            crashes += c.apps.count { it.crashSuspected }
            if (!c.lrInstalled) {
                stale += "${pc.pcName}: Launching Reality not " +
                    "installed / never run — versions unknown"
            } else if (c.lrStale &&
                (c.lrAgeSecs == null || c.lrAgeSecs > 600)) {
                // Heartbeat is 60 s; a seconds-old state is
                // fresh whatever a stale flag says.
                stale += "${pc.pcName}: Launching Reality state " +
                    "stale (${ageLabel(c.lrAgeSecs)})" +
                    (c.lrStaleReason?.let { " — $it" } ?: "")
            } else if (c.catalogStale &&
                (c.catalogAgeSecs == null ||
                    c.catalogAgeSecs > 3600)) {
                // Rate-limited but recently successful is
                // normal operation, not an orange warning.
                stale += "${pc.pcName}: catalog stale " +
                    "(${ageLabel(c.catalogAgeSecs)})" +
                    (c.catalogStaleReason?.let { " — $it" } ?: "")
            }
            if (c.rateLimitUntil != null &&
                (c.catalogAgeSecs == null ||
                    c.catalogAgeSecs > 3600)) {
                stale += "${pc.pcName}: catalog rate-limited " +
                    "until ${timeLabel(c.rateLimitUntil)}"
            }
        }
        val drift = mutableListOf<String>()
        // (pc, os, app). Patch/build stamps are per-platform
        // asset timestamps: a Mac DMG and a Windows Setup of
        // the same version always differ, so comparing raw
        // stamps across OS flagged every current app as
        // drift (2026-12-30). Version compares everywhere;
        // installed patch stamps only within the same OS.
        val byApp = mutableMapOf<String,
            MutableList<Triple<String, String?, FleetApp>>>()
        for (pc in pcs) {
            val c = pc.catalog ?: continue
            for (app in c.apps) {
                if (app.installedVersion != null) {
                    byApp.getOrPut(app.id) { mutableListOf() } +=
                        Triple(pc.pcName, c.os, app)
                }
            }
        }
        for ((_, entries) in byApp.toSortedMap()) {
            if (entries.size < 2) continue
            val versions = entries.map {
                it.third.installedVersion }.distinct()
            val patchDrift = entries.groupBy { it.second }
                .values.any { sameOs ->
                    sameOs.size > 1 && sameOs.map {
                        it.third.installedPatchAt
                    }.filterNotNull().distinct().size > 1 &&
                    sameOs.any {
                        it.third.updateState == "owed" ||
                        it.third.updateState == "update-owed" }
                }
            if (versions.size > 1 || patchDrift) {
                val label = entries.first().third.label
                drift += "$label differs: " + entries.joinToString(
                    ", ") { (pc, _, app) ->
                    "$pc v${app.installedVersion}" }
            }
        }
        return Health(reachable, pcs.size, owed, stale, drift,
            crashes)
    }

    /** Where a phone/web-only app actually lives (pure).
     *  No desktop Install is ever offered for these:
     *  Companion directs to the Android app (open it if
     *  installed, else the .apk) and/or the web version. */
    data class PhoneWeb(
        val androidPackage: String?,
        val apkUrl: String?,
        val webUrl: String?,
    )

    fun phoneWeb(app: FleetApp): PhoneWeb? {
        val v = app.latestVersion
        return when (app.id) {
            "photocraft" -> PhoneWeb(
                "com.shawnrodis.photocraftexpress",
                v?.let { "https://github.com/shawnrodis/" +
                    "PhotoCraftExpress/releases/download/" +
                    "v$it/PhotoCraftExpress_v$it.apk" },
                null)
            "toolbox" -> PhoneWeb(
                "com.shawnrodis.toolbox",
                v?.let { "https://github.com/shawnrodis/" +
                    "Toolbox/releases/download/" +
                    "v$it/Toolbox_v$it.apk" },
                "https://shawnrodis.github.io/Toolbox/")
            "lumpiacraft" -> PhoneWeb(
                null, null,
                "https://shawnrodis.github.io/Lumpiacraft/")
            "companion" -> PhoneWeb(
                "com.shawnrodis.homesteadcompanion",
                null, null)
            else -> null
        }
    }

    // ---- tile icons (broker-served, phone-cached) ----

    private val iconMem = mutableMapOf<String, Bitmap>()

    /** Real app icon from the computer's Launching
     *  Reality icon cache, cached on the phone by the
     *  catalog fingerprint so repeat opens fetch nothing.
     *  Null = no icon cached there (initial tile instead);
     *  never throws. Blocking. */
    fun icon(ctx: Context, pc: PairedPc, app: FleetApp): Bitmap? {
        val fp = app.iconFingerprint ?: return null
        val key = "${pc.id}|${app.id}|$fp"
        synchronized(iconMem) { iconMem[key]?.let { return it } }
        val dir = File(ctx.cacheDir, "fleet-icons")
        val file = File(dir, key.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png")
        val bytes = try {
            if (file.isFile && file.length() > 0) file.readBytes()
            else {
                val o = Power.call(ctx, "GET",
                    "/power/lr-icon?app=${app.id}",
                    timeoutMs = 15000, pc = pc, body = peerBody())
                val b64 = str(o, "icon_png_b64") ?: return null
                val decoded = Base64.getDecoder().decode(b64)
                dir.mkdirs()
                // Bound the cache: drop this app's old icons.
                dir.listFiles()?.filter {
                    it.name.startsWith(
                        "${pc.id}_${app.id}_".replace(
                            Regex("[^A-Za-z0-9._-]"), "_"))
                        && it != file
                }?.forEach { it.delete() }
                file.writeBytes(decoded)
                decoded
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "fleet icon ${pc.name}/${app.id}: " +
                "unavailable (${e.message}) — initial tile")
            return null
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: return null
        synchronized(iconMem) { iconMem[key] = bmp }
        return bmp
    }

    // ---- broker calls (blocking) ----

    private fun peerBody(): JSONObject =
        JSONObject().put("_peer", Power.peerJson())

    fun catalog(ctx: Context, pc: PairedPc): Catalog {
        try {
            val o = Power.call(ctx, "GET",
                "/power/logs?catalog=1", timeoutMs = 15000,
                pc = pc, body = peerBody())
            val result = parseCatalog(o, pc.name)
            DiagLog.log(ctx, "fleet catalog ${pc.name}: " +
                "apps=${result.apps.size} " +
                "lr_installed=${result.lrInstalled} " +
                "lr_version=${result.lrVersion ?: "unknown"} " +
                "stale=${result.lrStale} " +
                "catalog_stale=${result.catalogStale}; " +
                Power.ownLabel())
            return result
        } catch (e: Exception) {
            val msg = logsErrorMessage(
                (e as? ApiException)?.status,
                (e as? ApiException)?.errorCode,
                e.message, pc.name, "fleet catalog")
            DiagLog.log(ctx, "fleet catalog ${pc.name}: " +
                "FAILED — $msg")
            throw ApiException(msg,
                status = (e as? ApiException)?.status,
                errorCode = (e as? ApiException)?.errorCode)
        }
    }

    fun lrState(ctx: Context, pc: PairedPc): Catalog {
        try {
            val o = Power.call(ctx, "GET", "/power/lr-state",
                timeoutMs = 15000, pc = pc, body = peerBody())
            return parseCatalog(o, pc.name)
        } catch (e: Exception) {
            val msg = logsErrorMessage(
                (e as? ApiException)?.status,
                (e as? ApiException)?.errorCode,
                e.message, pc.name, "Launching Reality state")
            throw ApiException(msg,
                status = (e as? ApiException)?.status,
                errorCode = (e as? ApiException)?.errorCode)
        }
    }

    fun appLogs(ctx: Context, pc: PairedPc, app: FleetApp,
                lines: Int = 300, offset: Long? = null): AppLogs {
        val bounded = lines.coerceIn(1, 1000)
        val path = "/power/logs?app=${app.id}&lines=$bounded" +
            "&gzip=1" + (offset?.let { "&offset=$it" } ?: "")
        try {
            val o = Power.call(ctx, "GET", path,
                timeoutMs = 20000, pc = pc, body = peerBody())
            val returnedApp = str(o, "app")
            if (returnedApp != null && returnedApp != app.id) {
                throw ApiException(
                    "${pc.name} answered with ${returnedApp} logs " +
                        "when ${app.label} logs were asked for — " +
                        "refusing to show the wrong app's log.")
            }
            val result = AppLogs(
                app = app.id,
                label = str(o, "label") ?: app.label,
                computer = str(o, "computer") ?: pc.name,
                text = logTextOf(o),
                installedVersion = str(o, "installed_version"),
                latestVersion = str(o, "latest_version"),
                crashSuspected = o.optBoolean("crash_suspected"),
                linesReturned = o.optInt("lines_returned"),
                totalLines = o.optInt("total_lines"),
                nextOffset = longOrNull(o, "next_offset"),
                rotated = o.optBoolean("rotated"),
            )
            DiagLog.log(ctx, "fleet logs ${pc.name}/${app.id}: " +
                "fetched ${result.linesReturned}/" +
                "${result.totalLines} lines " +
                "installed=${result.installedVersion ?: "unknown"} " +
                "latest=${result.latestVersion ?: "unknown"}; " +
                Power.ownLabel())
            return result
        } catch (e: Exception) {
            if (e is ApiException
                && e.message?.contains("wrong app") == true) throw e
            val msg = logsErrorMessage(
                (e as? ApiException)?.status,
                (e as? ApiException)?.errorCode,
                e.message, pc.name, app.label)
            DiagLog.log(ctx, "fleet logs ${pc.name}/${app.id}: " +
                "FAILED — $msg")
            throw ApiException(msg,
                status = (e as? ApiException)?.status,
                errorCode = (e as? ApiException)?.errorCode)
        }
    }

    /** Queue one LR action. Destructive actions must have
     *  been confirmed in the UI; confirm rides to the
     *  broker, which refuses without it. Audit-logged here
     *  and on the desktop (with peer version). */
    fun lrAction(ctx: Context, pc: PairedPc, action: String,
                 app: String, confirm: Boolean = false,
                 id: String = UUID.randomUUID().toString())
        : LrStatus {
        val body = peerBody()
            .put("action", action).put("app", app)
            .put("id", id).put("confirm", confirm)
        DiagLog.log(ctx, "lr-action ${pc.name}: queue " +
            "action=$action app=${app.ifEmpty { "(catalog)" }} " +
            "id=$id confirm=$confirm; ${Power.ownLabel()}")
        try {
            val o = Power.call(ctx, "POST", "/power/lr-action",
                timeoutMs = 20000, pc = pc, body = body)
            val status = LrStatus(
                id = str(o, "id") ?: id,
                state = str(o, "state") ?: "queued",
                detail = str(o, "detail"),
                relaunch = boolOrNull(o, "relaunch"))
            DiagLog.log(ctx, "lr-action ${pc.name}: $action " +
                "$app id=$id -> ${status.state}")
            return status
        } catch (e: Exception) {
            val msg = logsErrorMessage(
                (e as? ApiException)?.status,
                (e as? ApiException)?.errorCode,
                e.message, pc.name, app.ifEmpty { "catalog" })
            DiagLog.log(ctx, "lr-action ${pc.name}: $action " +
                "$app FAILED — $msg")
            throw ApiException(msg,
                status = (e as? ApiException)?.status,
                errorCode = (e as? ApiException)?.errorCode)
        }
    }

    fun lrStatus(ctx: Context, pc: PairedPc, id: String): LrStatus {
        val o = Power.call(ctx, "GET",
            "/power/lr-status?id=$id", timeoutMs = 15000,
            pc = pc, body = peerBody())
        return LrStatus(
            id = str(o, "id") ?: id,
            state = str(o, "state") ?: "unknown",
            detail = str(o, "detail"),
            relaunch = boolOrNull(o, "relaunch"))
    }

    /** Double-press lock for remote actions: first press
     *  acquires, repeats are refused until the terminal
     *  result releases it. Pure, unit-tested. */
    class ActionLock {
        private val locked = mutableSetOf<String>()
        @Synchronized fun tryAcquire(key: String): Boolean =
            locked.add(key)
        @Synchronized fun release(key: String) {
            locked.remove(key) }
        @Synchronized fun isLocked(key: String): Boolean =
            key in locked
    }

    val terminalStates = setOf(
        "done", "ok", "success", "succeeded", "landed",
        "failed", "error", "uac_needed", "needs_uac",
        "cancelled", "canceled", "unknown")

    fun isTerminal(state: String): Boolean =
        state.lowercase() in terminalStates

    /** Poll one action to a terminal state (bounded).
     *  Returns the last status seen; progress callback
     *  fires on each poll for the UI list. */
    fun awaitAction(ctx: Context, pc: PairedPc, id: String,
                    timeoutMs: Long = 180_000,
                    onProgress: (LrStatus) -> Unit = {}): LrStatus {
        val deadline = System.currentTimeMillis() + timeoutMs
        var last = LrStatus(id, "queued", null, null)
        while (System.currentTimeMillis() < deadline) {
            try {
                last = lrStatus(ctx, pc, id)
                onProgress(last)
                if (isTerminal(last.state)) return last
            } catch (e: Exception) {
                DiagLog.log(ctx, "lr-status ${pc.name} id=$id " +
                    "poll failed: ${e.message}")
            }
            Thread.sleep(2000)
        }
        return last.copy(state = "timed_out",
            detail = "still ${last.state} after " +
                "${timeoutMs / 1000}s — check Launching " +
                "Reality on ${pc.name}")
    }

    // ---- Copy all logs (one press) ----

    /** Sections for one computer: inventory + every fleet
     *  app log the catalog says exists; missing/phone-only
     *  apps named, failures named per section. */
    private fun pcSections(ctx: Context, pc: PairedPc)
        : List<BundleSection> {
        val sections = mutableListOf<BundleSection>()
        val catalog = try {
            catalog(ctx, pc)
        } catch (e: Exception) {
            sections += BundleSection(
                "${pc.name} — fleet catalog", null,
                e.message ?: "unreachable")
            // Old desktop fallback: Homestead logs may still
            // answer even when the catalog endpoint does not.
            try {
                val logs = Power.desktopLogs(ctx, pc, lines = 120)
                sections += BundleSection(
                    "Homestead logs — ${pc.name}", logs.text)
            } catch (e2: Exception) {
                sections += BundleSection(
                    "Homestead logs — ${pc.name}", null,
                    e2.message ?: "unreachable")
            }
            return sections
        }
        val inventory = buildString {
            append("computer=${catalog.computer} " +
                "homestead=${catalog.homesteadVersion ?: "unknown"} " +
                "build=${catalog.buildStamp ?: "unknown"} " +
                "served_by=${catalog.servedBy ?: "unknown"}\n")
            append("launching-reality installed=" +
                "${catalog.lrInstalled} " +
                "version=${catalog.lrVersion ?: "unknown"} " +
                "state=${ageLabel(catalog.lrAgeSecs)} " +
                "stale=${catalog.lrStale} " +
                "catalog_stale=${catalog.catalogStale} " +
                "catalog=${ageLabel(catalog.catalogAgeSecs)}")
            catalog.lrStaleReason?.let { append(" ($it)") }
            catalog.rateLimitUntil?.let {
                append("\nrate-limited until ${timeLabel(it)}") }
            catalog.nextCheckAt?.let {
                append("\nnext scheduled check ${timeLabel(it)}") }
            for (app in catalog.apps) {
                append("\n${app.id}: installed=" +
                    "${app.installed ?: "unknown"} " +
                    "version=${app.installedVersion ?: "unknown"} " +
                    "latest=${app.latestVersion ?: "unknown"} " +
                    "verdict=${updateVerdict(app)} " +
                    "log=${app.logState}" +
                    if (app.crashSuspected)
                        " CRASH-SUSPECTED" else "")
            }
        }
        val inventoryFull = inventory + "\n" +
            discrepancySummary(pc.name, catalog) +
            discrepancyLines(pc.name, catalog)
                .joinToString("") { "\n$it" }
        sections += BundleSection(
            "${pc.name} — version inventory", inventoryFull)
        for (app in catalog.apps) {
            when (app.logState) {
                "available" -> {
                    try {
                        val logs = appLogs(ctx, pc, app, lines = 120)
                        sections += BundleSection(
                            "${app.label} logs — ${pc.name}",
                            logs.text)
                    } catch (e: Exception) {
                        sections += BundleSection(
                            "${app.label} logs — ${pc.name}", null,
                            e.message ?: "fetch failed")
                    }
                }
                "phone_web_only" -> sections += BundleSection(
                    "${app.label} logs — ${pc.name}",
                    "(${app.label} is phone/web only — no " +
                        "desktop log exists)")
                else -> sections += BundleSection(
                    "${app.label} logs — ${pc.name}",
                    "(no ${app.label} log found on ${pc.name})")
            }
        }
        return sections
    }

    /** ONE-PRESS Copy all logs: Companion diagnostics +
     *  every paired computer (parallel, per-computer
     *  timeout) + every fleet app section + inventory.
     *  Readback-verified clipboard copy. Blocking. */
    fun copyAllLogs(ctx: Context, pcs: List<PairedPc>): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
            Locale.US).format(Date())
        DiagLog.log(ctx, "copy-all-logs: start computers=" +
            "${pcs.size}; ${Power.ownLabel()}")
        val perPc = ConcurrentLinkedQueue<Pair<Int, List<BundleSection>>>()
        val threads = pcs.mapIndexed { i, pc ->
            Thread {
                val sections = try {
                    pcSections(ctx, pc)
                } catch (e: Exception) {
                    listOf(BundleSection(pc.name, null,
                        e.message ?: "unreachable"))
                }
                perPc += i to sections
            }.apply { isDaemon = true; start() }
        }
        // Bounded wait: a dead computer must not hang the
        // bundle; its section is named as timed out.
        val deadline = System.currentTimeMillis() + 90_000
        for (t in threads) {
            val wait = deadline - System.currentTimeMillis()
            if (wait > 0) t.join(wait)
        }
        val sections = mutableListOf<BundleSection>()
        // Companion's own log FIRST, with the same newest
        // tail Copy diagnostics uses (400 lines / 24k chars):
        // at the fleet 120/6000 bound only ~40 of its long
        // lines survived, hiding the newest evidence.
        sections += BundleSection(
            "Homestead Companion diagnostics — this phone " +
                "(newest lines)",
            DiagLog.text(ctx),
            maxLines = 400, maxChars = 24_000)
        val byIndex = perPc.toMap()
        pcs.forEachIndexed { i, pc ->
            val found = byIndex[i]
            if (found != null) sections += found
            else sections += BundleSection(pc.name, null,
                "timed out after 90s (asleep, off, or no " +
                    "direct route — relay is not used for logs)")
        }
        val header = DiagLog.healthLine(ctx) + "\n" +
            "Homestead fleet logs (copied $stamp)\n" +
            "${Power.ownLabel()}\n" +
            "computers=${pcs.joinToString(", ") { it.name }}" +
            "\nCompanion section first: newest 400 lines / " +
            "24000 chars; other sections: newest 120 lines / " +
            "6000 chars"
        val bundle = assembleBundle(header, sections)
        val result = DiagLog.copyTextToClipboard(ctx,
            "Homestead fleet logs", bundle)
        DiagLog.log(ctx, "copy-all-logs: done sections=" +
            "${sections.size} chars=${bundle.length} — $result")
        return result
    }

    /** Parallel catalog fetch for the Apps tab health
     *  header / drift check. Blocking; per-PC failures
     *  named, never fatal to the others. */
    fun allCatalogs(ctx: Context, pcs: List<PairedPc>)
        : List<PcFleet> {
        DiagLog.log(ctx, "fleet fetch: start computers=" +
            pcs.joinToString(",") { it.name })
        val results = ConcurrentLinkedQueue<Pair<Int, PcFleet>>()
        val fetchStartMs = System.currentTimeMillis()
        val threads = pcs.mapIndexed { i, pc ->
            Thread {
                val pcStartMs = System.currentTimeMillis()
                results += i to try {
                    PcFleet(pc.name, lrState(ctx, pc))
                } catch (e: Exception) {
                    PcFleet(pc.name, null,
                        e.message ?: "unreachable")
                }
                DiagLog.log(ctx, "fleet fetch: ${pc.name} " +
                    "finished in " +
                    "${System.currentTimeMillis() - pcStartMs}ms")
            }.apply { isDaemon = true; start() }
        }
        val deadline = System.currentTimeMillis() + 45_000
        for (t in threads) {
            val wait = deadline - System.currentTimeMillis()
            if (wait > 0) t.join(wait)
        }
        val byIndex = results.toMap()
        val out = pcs.mapIndexed { i, pc ->
            byIndex[i] ?: PcFleet(pc.name, null,
                "timed out after " +
                    "${System.currentTimeMillis() - fetchStartMs}ms " +
                    "(asleep, off, or no direct route; " +
                    "per-rung timings in the routes lines)")
        }
        val filled = withKnownLatest(out)
        for (f in filled) {
            if (f.catalog != null) {
                DiagLog.log(ctx,
                    "fleet fetch: ${f.pcName} ok apps=" +
                        "${f.catalog.apps.size} lr=" +
                        "${versionLabel(f.catalog.lrVersion)} " +
                        "stale=${f.catalog.lrStale} " +
                        "catalog_stale=${f.catalog.catalogStale}")
                DiagLog.log(ctx,
                    discrepancySummary(f.pcName, f.catalog))
                for (line in discrepancyLines(
                        f.pcName, f.catalog))
                    DiagLog.log(ctx, line)
            }
            else DiagLog.log(ctx,
                "fleet fetch: ${f.pcName} FAILED — ${f.error}")
        }
        return filled
    }
}
