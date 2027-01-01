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
import java.security.MessageDigest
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
        // Desktop card details / toggles (null on old
        // desktop builds; UI hides what it cannot prove).
        val description: String? = null,
        val homepage: String? = null,
        val htmlUrl: String? = null,
        val webUrl: String? = null,
        val notes: String? = null,
        val autoUpdate: Boolean? = null,
        // Verified Android asset from the catalog (null on
        // old desktops; phone install then falls back to
        // the browser download, labeled as such).
        val androidUrl: String? = null,
        val androidSize: Long? = null,
        val androidDigest: String? = null,
        // Android asset identity / verification (null on
        // old LR/broker; phone verdicts then degrade to
        // Unknown at equal version, never false Current).
        // androidFingerprint: name|size|updated_at|digest.
        // androidPatchAt / catalogVerifiedAt /
        // catalogFeedAt: epoch secs.
        val androidFingerprint: String? = null,
        val androidPatchAt: Long? = null,
        val catalogVerifiedAt: Long? = null,
        val catalogFeedAt: Long? = null,
        // Platform verdict on that computer (false =
        // Windows-only app on a Mac, etc.; null on old
        // desktops). Install actions hide, reason shows.
        val platformSupported: Boolean? = null,
        val platformReason: String? = null,
        // Every Android APK variant in the release, each
        // "name|size|updated_at|digest" (android_variants;
        // empty on old LR/broker). PhotoCraft ships more
        // than one APK, so the single android_digest can
        // differ from a perfectly current install.
        val androidVariants: List<String> = emptyList(),
        // Log provenance from the broker (null on old
        // desktops): candidate-relative source label,
        // mtime epoch, age secs, stale (>24 h) flag.
        val logSource: String? = null,
        val logMtime: Long? = null,
        val logAgeSecs: Long? = null,
        val logStale: Boolean? = null,
        // How LR acquired the last installer for this app,
        // raw from LR state.json download_path
        // ("delta-applied …" / "full …" /
        // "fallback <reason>; full …" / "cache …"; null
        // on old LR/broker or nothing acquired this
        // session — tile then shows nothing rather than
        // inventing a verdict). Patched 2026-12-31.
        val downloadPath: String? = null,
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
        val alwaysForceUpdate: Boolean? = null,
        // Catalog feed fetch epoch secs, when LR
        // publishes it (per-app verified is preferred).
        val catalogFeedAt: Long? = null,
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
        val logSource: String? = null,
        val logMtime: Long? = null,
        val logAgeSecs: Long? = null,
        val logStale: Boolean? = null,
        // How LR acquired the last installer for this app,
        // raw from LR state.json download_path
        // ("delta-applied …" / "full …" /
        // "fallback <reason>; full …" / "cache …"; null
        // on old LR/broker or nothing acquired this
        // session — tile then shows nothing rather than
        // inventing a verdict). Patched 2026-12-31.
        val downloadPath: String? = null,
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

    /** Epoch secs from a number (secs or ms) or an
     *  ISO-8601 UTC string; null when absent/unparseable.
     *  New LR fields are epoch secs, but degrade honestly
     *  if a broker passes ms or ISO instead. Pure. */
    fun epochSecsOf(raw: Any?): Long? {
        if (raw == null) return null
        if (raw is Number) {
            val n = raw.toLong()
            return if (n <= 0) null
                else if (n > 1_000_000_000_000L) n / 1000
                else n
        }
        val t = raw.toString().trim()
            .takeIf { it.isNotEmpty() && it != "null" }
            ?: return null
        t.toLongOrNull()?.let {
            return if (it <= 0) null
                else if (it > 1_000_000_000_000L) it / 1000
                else it }
        return try {
            val fmt = SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone =
                java.util.TimeZone.getTimeZone("UTC")
            fmt.isLenient = false
            fmt.parse(t)?.time?.div(1000)
        } catch (e: Exception) { null }
    }

    private fun epochOrNull(o: JSONObject?,
                            k: String): Long? =
        if (o == null || o.isNull(k)) null
        else epochSecsOf(o.opt(k))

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

    /** Apps freshness line: "Updated just now", never
     *  "Updated 5s old ago". Singular day included. */
    fun updatedLabel(secs: Long): String {
        val s = secs.coerceAtLeast(0)
        return "Updated " + when {
            s < 60 -> "just now"
            s < 3600 -> "${s / 60} min ago"
            s < 86_400 -> "${s / 3600} hr ago"
            s < 172_800 -> "1 day ago"
            else -> "${s / 86_400} days ago"
        }
    }

    /** Tile badge wording (pure): the full verdict
     *  ("Windows only \u2014 no macOS build") truncates
     *  beside the icon at two-column width; the badge
     *  keeps the head, the expanded panel and logs keep
     *  the full reason. */
    fun tileBadge(verdict: String): String =
        verdict.substringBefore(" \u2014 ").trim()
            .ifEmpty { verdict }

    /** Tile wording for LR download_path (pure):
     *  "delta-applied …" -> delta, "full …" -> full,
     *  "fallback <reason>; full …" -> full with the
     *  fallback reason, "cache …" -> cache (no download
     *  happened — never dressed up as delta or full).
     *  Unknown values pass through capped so a future LR
     *  wording stays visible; null/blank stays null. The
     *  raw value rides diagnostics/Copy-all untouched. */
    fun downloadPathLabel(raw: String?): String? {
        val v = raw?.trim()?.takeIf { it.isNotEmpty() }
            ?: return null
        val low = v.lowercase()
        return when {
            low.startsWith("delta") -> "delta"
            low.startsWith("fallback") -> {
                val reason = v.substringAfter("fallback", "")
                    .trim().trimStart(':', '-', ' ')
                    .substringBefore(';').trim()
                if (reason.isEmpty()) "full (fallback)"
                else "full (fallback: $reason)"
            }
            low.startsWith("full") -> "full"
            low.startsWith("cache") -> "cache"
            else -> v.take(120)
        }
    }

    /** Bundle wording for an absent LR download_path
     *  (pure): explicit reason, never a bare unknown
     *  that reads like missing plumbing. */
    fun downloadPathBundleValue(raw: String?): String =
        raw?.takeIf { it.isNotBlank() }
            ?: "none-recorded (Launching Reality has not recorded a download for this app)"

    /** Bundle wording for an absent log_source (pure). */
    fun logSourceBundleValue(raw: String?): String =
        raw?.takeIf { it.isNotBlank() }
            ?: "unknown (desktop sent no log_source; older build?)"

    fun ageLabel(secs: Long?): String = when {
        secs == null -> "unknown age"
        secs < 90 -> "${secs}s old"
        secs < 5400 -> "${secs / 60}m old"
        secs < 172_800 -> "${secs / 3600}h old"
        else -> "${secs / 86_400}d old"
    }

    /** Honest unreachable wording (pure): asleep is a
     *  guess, never a fact — name the alternatives and
     *  how old the last proof of life is. */
    fun unreachableLabel(pcName: String,
                         proofAgeSecs: Long?): String =
        "$pcName unreachable — asleep, off, or no " +
            "direct route; last proof " +
            (proofAgeSecs?.let { ageLabel(it) + " ago" }
                ?: "none yet")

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
        if (app.platformSupported == false)
            return app.platformReason
                ?: "No build for this computer"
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
            // Latest filled from another computer is
            // the designed merge, not a discrepancy: it
            // only annotates a line another reason
            // already earned. Alone it inflated the
            // mismatch count on every settle.
            if (reasons.isEmpty()) continue
            if (app.latestFromOtherPc)
                reasons += "latest-filled-from-other-pc"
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
                description = str(a, "description"),
                homepage = str(a, "homepage"),
                htmlUrl = str(a, "html_url"),
                webUrl = str(a, "web_url"),
                notes = str(a, "notes"),
                autoUpdate = boolOrNull(a, "auto_update"),
                androidUrl = str(a, "android_url"),
                androidSize = longOrNull(a, "android_size"),
                androidDigest = str(a, "android_digest"),
                androidFingerprint =
                    str(a, "android_fingerprint"),
                androidPatchAt =
                    epochOrNull(a, "android_patch_at"),
                catalogVerifiedAt =
                    epochOrNull(a, "catalog_verified_at"),
                catalogFeedAt =
                    epochOrNull(a, "catalog_feed_at"),
                platformSupported =
                    boolOrNull(a, "platform_supported"),
                platformReason =
                    str(a, "platform_reason"),
                androidVariants =
                    parseAndroidVariants(
                        a.opt("android_variants")),
                logSource = str(a, "log_source"),
                logMtime = epochOrNull(a, "log_mtime"),
                logAgeSecs = longOrNull(a, "log_age_secs"),
                logStale = boolOrNull(a, "log_stale"),
                downloadPath = str(a, "download_path"),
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
            alwaysForceUpdate =
                boolOrNull(lr, "always_force_update"),
            catalogAgeSecs = longOrNull(catalog, "age_secs"),
            rateLimitUntil = if (catalog == null
                || catalog.isNull("rate_limit_until")) null
                else catalog.opt("rate_limit_until")?.toString(),
            nextCheckAt = if (catalog == null
                || catalog.isNull("next_check_at")) null
                else catalog.opt("next_check_at")?.toString(),
            catalogFeedAt = epochOrNull(catalog,
                "catalog_feed_at")
                ?: epochOrNull(catalog, "feed_at")
                ?: epochOrNull(lr, "catalog_feed_at"),
            apps = apps,
        )
    }

    /** Latest is a global fact (the newest release), so a
     *  computer without Launching Reality must not blank
     *  it to Unknown when another paired computer's LR
     *  catalog already knows it. Fill null latest versions
     *  from any catalog in the sweep; installed versions
     *  stay strictly per-computer. The asset identity
     *  (fingerprint / Android digest / patch time) fills
     *  with it: a latest version without its digest left
     *  the Companion tile unable to prove a same-version
     *  patch either way. Pure. */
    fun withKnownLatest(fleets: List<PcFleet>): List<PcFleet> {
        fun verKey(v: String): List<Long> =
            v.trim().trimStart('v').split('.')
                .map { it.takeWhile { c -> c.isDigit() }
                    .toLongOrNull() ?: 0L }
        fun cmpVer(a: String, b: String): Int {
            val x = verKey(a); val y = verKey(b)
            for (i in 0 until maxOf(x.size, y.size)) {
                val d = x.getOrElse(i) { 0L } -
                    y.getOrElse(i) { 0L }
                if (d != 0L) return if (d > 0) 1 else -1
            }
            return 0
        }
        fun verifiedOf(a: FleetApp): Long =
            listOfNotNull(a.catalogVerifiedAt,
                a.catalogFeedAt).maxOrNull()
                ?: Long.MIN_VALUE / 4
        // Best entry per app: highest latest, then
        // freshest verified knowledge, then asset
        // identity (digest / fingerprint / variants),
        // then newest Android asset epoch.
        val known = mutableMapOf<String, FleetApp>()
        for (f in fleets) {
            for (app in f.catalog?.apps ?: emptyList()) {
                val lv = app.latestVersion ?: continue
                val cur = known[app.id]
                val better = cur == null || run {
                    val c = cmpVer(lv, cur.latestVersion!!)
                    fun ident(a: FleetApp) =
                        if (a.androidDigest != null ||
                            a.androidFingerprint != null ||
                            a.androidVariants
                                .isNotEmpty() ||
                            a.latestFingerprint != null) 1
                        else 0
                    c > 0 || (c == 0 &&
                        (verifiedOf(app) >
                                verifiedOf(cur) ||
                            (verifiedOf(app) ==
                                    verifiedOf(cur) &&
                                (ident(app) >
                                        ident(cur) ||
                                    (ident(app) ==
                                            ident(cur) &&
                                        (androidAssetEpoch(
                                                app)
                                            ?: 0L) >
                                            (androidAssetEpoch(
                                                    cur)
                                                ?: 0L))))))
                }
                if (better) known[app.id] = app
            }
        }
        if (known.isEmpty()) return fleets
        return fleets.map { f ->
            val c = f.catalog ?: return@map f
            f.copy(catalog = c.copy(apps = c.apps.map { app ->
                val k = known[app.id]
                if (k == null || k === app) app
                else if (app.latestVersion == null ||
                    cmpVer(app.latestVersion,
                        k.latestVersion!!) == 0) {
                    // Fresher verified identity replaces
                    // a stale entry's identity wholesale
                    // (digest + verified stamp together —
                    // never a fresh digest judged by a
                    // stale verified stamp, or the
                    // reverse); missing fields fill from
                    // the known entry either way.
                    val fresher = verifiedOf(k) >
                        verifiedOf(app)
                    fun <T> pick(mine: T?, theirs: T?): T? =
                        if (fresher) theirs ?: mine
                        else mine ?: theirs
                    val filled = app.copy(
                        latestVersion =
                            app.latestVersion
                                ?: k.latestVersion,
                        latestFingerprint = pick(
                            app.latestFingerprint,
                            k.latestFingerprint),
                        patchAt = app.patchAt ?: k.patchAt,
                        androidUrl = pick(app.androidUrl,
                            k.androidUrl),
                        androidSize = pick(
                            app.androidSize,
                            k.androidSize),
                        androidDigest = pick(
                            app.androidDigest,
                            k.androidDigest),
                        androidFingerprint = pick(
                            app.androidFingerprint,
                            k.androidFingerprint),
                        androidPatchAt = pick(
                            app.androidPatchAt,
                            k.androidPatchAt),
                        androidVariants =
                            if (fresher &&
                                k.androidVariants
                                    .isNotEmpty())
                                k.androidVariants
                            else app.androidVariants
                                .ifEmpty {
                                    k.androidVariants },
                        catalogVerifiedAt = pick(
                            app.catalogVerifiedAt,
                            k.catalogVerifiedAt),
                        catalogFeedAt = pick(
                            app.catalogFeedAt,
                            k.catalogFeedAt),
                        latestFromOtherPc = true)
                    if (filled == app.copy(
                            latestFromOtherPc = true))
                        app else filled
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
                // Plain fallback only when actually present;
                // a corrupt gzip body must read as a named
                // failure, never as an empty log.
                val plain = o.optString("log")
                if (plain.isNotEmpty()) return plain
                throw ApiException("log gzip decode failed " +
                    "(${e.javaClass.simpleName}) and no plain " +
                    "log body was sent")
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
        // Manifest accounting: every expected section is
        // exactly one of included / missing / failed, so
        // expected = included + missing + failed always
        // reconciles. Missing = explicit placeholder
        // (not installed, no log, phone/web only,
        // unreachable, empty log), never a silent omission.
        val status: String = "included",
        val reason: String? = null,
        // Computer name, or "this phone", for per-group
        // manifest counts.
        val group: String? = null,
        // Total lines at the source when the fetch itself
        // returned a newest tail (server-side truncation
        // counts in the manifest too).
        val sourceLines: Int? = null,
    )

    /** The 12 catalog apps (mirrors the desktop registry):
     *  the expected app sections per computer, so an
     *  unreachable computer or a short catalog still
     *  accounts for every app explicitly. */
    val EXPECTED_FLEET_APPS = listOf(
        "homestead" to "Homestead",
        "picket" to "Picket",
        "launching-reality" to "Launching Reality",
        "utilitycloset" to "Utility Closet",
        "masteringreality" to "Mastering Reality",
        "papertrail" to "PaperTrail",
        "filenamerai" to "File Namer AI",
        "levelingreality" to "Leveling Reality",
        "photocraft" to "PhotoCraft",
        "toolbox" to "Toolbox",
        "lumpiacraft" to "Lumpiacraft",
        "companion" to "Homestead Companion")

    /** True when a section body loses lines/chars to its
     *  bound, or the fetch already returned a tail of a
     *  longer source log. Pure. */
    fun sectionTruncated(section: BundleSection,
                         maxLines: Int = 120,
                         maxChars: Int = 6000): Boolean {
        val body = section.body ?: return false
        if (body.isBlank()) return false
        val lines = body.lines()
        if (section.sourceLines != null &&
            section.sourceLines > lines.size) return true
        if (lines.size > (section.maxLines ?: maxLines))
            return true
        val kept = lines.takeLast(
            section.maxLines ?: maxLines)
            .joinToString("\n")
        return kept.length > (section.maxChars ?: maxChars)
    }

    /** Manifest block for the bundle header (pure):
     *  expected/included/missing/failed/truncated counts,
     *  per-group app counts, and every missing/failed
     *  section named with its reason. Counts reconcile
     *  by construction; a mismatch is stated, not hidden. */
    fun bundleManifest(sections: List<BundleSection>,
                       expected: Int): String {
        fun n(status: String) =
            sections.count { it.status == status }
        val included = n("included")
        val missing = n("missing")
        val failed = n("failed")
        val truncated = sections.count {
            sectionTruncated(it) }
        val accounted = included + missing + failed
        val reconcile = if (expected == sections.size &&
            accounted == sections.size) "ok"
            else "MISMATCH expected=$expected " +
                "sections=${sections.size} " +
                "accounted=$accounted"
        val groups = sections.groupBy {
            it.group ?: "ungrouped" }
        val perGroup = groups.entries.joinToString("; ") {
            (group, gs) ->
            "$group sections=${gs.size} " +
                "included=${gs.count {
                    it.status == "included" }} " +
                "missing=${gs.count {
                    it.status == "missing" }} " +
                "failed=${gs.count {
                    it.status == "failed" }} " +
                "truncated=${gs.count {
                    sectionTruncated(it) }}"
        }
        val absent = sections.filter {
            it.status != "included" }
        // Dedupe (field 2026-12-31): one unreachable
        // computer repeated its full route error on
        // all 13 sections, bloating the bundle. A long
        // reason shared by 2+ sections of one group is
        // printed once as that group's manifest error;
        // each section keeps a short pointer. Short
        // reasons (asleep/off naming) stay per section.
        // Counts above are untouched.
        fun reasonOf(s: BundleSection) =
            s.reason ?: s.error ?: "no reason recorded"
        val shared = absent.groupBy {
            (it.group ?: "ungrouped") to reasonOf(it) }
            .filter { (key, gs) ->
                gs.size >= 2 && key.second.length > 120 }
        return buildString {
            append("manifest: expected=$expected " +
                "included=$included missing=$missing " +
                "failed=$failed truncated=$truncated " +
                "sections=${sections.size} " +
                "reconcile=$reconcile\n")
            append("manifest per-group: $perGroup\n")
            if (absent.isEmpty())
                append("manifest missing: none")
            else {
                append("manifest missing/failed: " +
                    absent.joinToString("; ") {
                        val key = (it.group
                            ?: "ungrouped") to reasonOf(it)
                        val shown = if (key in shared)
                            "see manifest error " +
                                (it.group ?: "ungrouped")
                        else reasonOf(it)
                        "${it.title} [${it.status}: $shown]"
                    })
                for ((key, gs) in shared) {
                    append("\nmanifest error ${key.first}: " +
                        "${key.second} (shared by " +
                        "${gs.size} sections)")
                }
            }
        }
    }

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
                sb.append("(empty — no lines returned; " +
                    "status=${section.status}" +
                    (section.reason?.let { ", $it" } ?: "") +
                    ")")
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
            val sourceTotal = section.sourceLines
            if (kept.size < lines.size || charTruncated ||
                (sourceTotal != null &&
                    sourceTotal > lines.size)) {
                sb.append("[truncated: newest ${kept.size} of " +
                    "${sourceTotal ?: lines.size} lines" +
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
                       val error: String? = null,
                       // When this catalog was actually fetched
                       // from the computer (epoch ms). Cached
                       // copies keep their original stamp so
                       // the UI can label their age and never
                       // present them as fresh.
                       val fetchedAtMs: Long? = null,
                       val fromCache: Boolean = false,
                       // No answer yet this refresh (and no
                       // cache to show): still checking.
                       val pending: Boolean = false)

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
    fun health(pcs: List<PcFleet>,
               nowEpochSecs: Long =
                   System.currentTimeMillis() / 1000)
        : Health {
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
            // Per-app verification present but stale for
            // a phone app: its tile cannot prove Current.
            // Absent fields (old LR) log in the stale
            // summary instead of warning here forever.
            val verifiedStale = c.apps.filter { app ->
                phoneWeb(app)?.androidPackage != null &&
                    (app.catalogVerifiedAt != null ||
                        app.catalogFeedAt != null ||
                        c.catalogFeedAt != null) &&
                    !catalogVerifiedFresh(
                        app.catalogVerifiedAt,
                        app.catalogFeedAt
                            ?: c.catalogFeedAt,
                        nowEpochSecs)
            }.map { it.label }
            if (verifiedStale.isNotEmpty()) {
                stale += "${pc.pcName}: catalog verification " +
                    "stale for " +
                    verifiedStale.joinToString(", ") +
                    " — phone verdicts unproven until " +
                    "re-checked"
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
                // Name what actually differs: identical
                // versions with different same-OS patch
                // stamps is patch drift, not version drift
                // (field 2027-01-01: "differs" listing
                // v2.11.0 three times).
                drift += if (versions.size > 1)
                    "$label version differs: " +
                        entries.joinToString(", ") { (pc, _, app) ->
                            "$pc v${app.installedVersion}" }
                else
                    "$label patch differs (same version): " +
                        entries.joinToString(", ") { (pc, _, app) ->
                            "$pc v${app.installedVersion} patch " +
                            timeLabel(app.installedPatchAt) }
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
        val repo: String? = null,
        val apkSize: Long? = null,
        val apkDigest: String? = null,
    )

    fun phoneWeb(app: FleetApp): PhoneWeb? {
        val v = app.latestVersion
        return when (app.id) {
            // Catalog asset wins (verified size/digest);
            // the constructed URL is only the fallback for
            // old desktops that do not publish it.
            "photocraft" -> PhoneWeb(
                "com.shawnrodis.photocraftexpress",
                app.androidUrl ?: v?.let {
                    "https://github.com/shawnrodis/" +
                    "PhotoCraftExpress/releases/download/" +
                    "v$it/PhotoCraftExpress_v$it.apk" },
                null, "PhotoCraftExpress",
                app.androidSize, app.androidDigest)
            "toolbox" -> PhoneWeb(
                "com.shawnrodis.toolbox",
                app.androidUrl ?: v?.let {
                    "https://github.com/shawnrodis/" +
                    "Toolbox/releases/download/" +
                    "v$it/Toolbox_v$it.apk" },
                "https://shawnrodis.github.io/Toolbox/",
                "Toolbox", app.androidSize,
                app.androidDigest)
            "lumpiacraft" -> PhoneWeb(
                null, null,
                "https://shawnrodis.github.io/Lumpiacraft/")
            "companion" -> PhoneWeb(
                "com.shawnrodis.homesteadcompanion",
                null, null)
            else -> null
        }
    }

    /** Installed Android copy of a phone/web fleet app,
     *  detected via the manifest <queries> packages only.
     *  apkDigest is the SHA-256 of the installed APK
     *  file(s), filled asynchronously (hashing must never
     *  run on composition); digestPending marks that gap
     *  so the verdict says pending, not unproven. */
    data class PhoneInstall(
        val packageName: String?,
        val installed: Boolean,
        val versionName: String?,
        val versionCode: Long?,
        val launchable: Boolean,
        val lastUpdateTimeMs: Long? = null,
        val apkPaths: List<String> = emptyList(),
        val apkDigest: String? = null,
        val apkDigestSource: String? = null,
        val apkHashMs: Long? = null,
        val apkHashCacheHit: Boolean = false,
        val digestPending: Boolean = false,
    )

    /** Catalog verification freshness line for phone
     *  verdicts: LR re-checks hourly, so per-app
     *  verified (or feed) knowledge up to 65 min old
     *  may prove Current at equal version; older or
     *  absent verification may not (a same-version
     *  patch shipped after the last check would read
     *  false Current — Toolbox v1.3.22, 2026-12-30). */
    const val PHONE_CATALOG_FRESH_SECS = 3900L

    /** Asset-vs-install ordering margin: an Android
     *  asset uploaded this soon after the phone
     *  installed cannot be ordered against that
     *  install (clock skew / install completing). */
    const val PHONE_ASSET_MARGIN_SECS = 120L

    /** True when per-app catalog knowledge is fresh
     *  enough to prove Current. Absent verified/feed
     *  stamps (old LR/broker) are NOT fresh, whatever
     *  the whole-catalog age says: the catalog may
     *  have checked other repos since. Pure. */
    fun catalogVerifiedFresh(verifiedAt: Long?,
                             feedAt: Long?,
                             nowEpochSecs: Long): Boolean {
        val newest = listOfNotNull(verifiedAt, feedAt)
            .maxOrNull() ?: return false
        val age = nowEpochSecs - newest
        return age in -300..PHONE_CATALOG_FRESH_SECS
    }

    fun catalogVerifiedAgeSecs(verifiedAt: Long?,
                               feedAt: Long?,
                               nowEpochSecs: Long): Long? =
        listOfNotNull(verifiedAt, feedAt).maxOrNull()
            ?.let { nowEpochSecs - it }

    /** One Android APK variant from android_variants:
     *  name|size|updated_at|digest, the fingerprint
     *  shape. updated_at may be ISO or epoch. */
    data class AndroidVariant(
        val name: String, val size: Long?,
        val updatedEpochSecs: Long?,
        val digest: String?, val raw: String)

    fun androidVariantOf(raw: String): AndroidVariant? {
        val parts = fingerprintParts(raw.trim())
            ?: return null
        return AndroidVariant(
            name = parts[0],
            size = parts[1].toLongOrNull(),
            updatedEpochSecs =
                fingerprintUpdatedEpoch(raw.trim()),
            digest = digestHex(parts[3]),
            raw = raw.trim())
    }

    fun androidVariantsOf(app: FleetApp):
        List<AndroidVariant> =
        app.androidVariants.mapNotNull {
            androidVariantOf(it) }

    fun androidVariantsOf(raw: List<String>):
        List<AndroidVariant> =
        raw.mapNotNull { androidVariantOf(it) }

    /** Variant whose digest equals the installed APK
     *  digest, else null. Pure. */
    fun matchedVariant(raw: List<String>,
                       installedDigest: String?)
        : AndroidVariant? {
        val own = digestHex(installedDigest)
            ?: return null
        return androidVariantsOf(raw)
            .firstOrNull { it.digest == own }
    }

    fun newestVariantEpoch(raw: List<String>): Long? =
        androidVariantsOf(raw)
            .mapNotNull { it.updatedEpochSecs }
            .maxOrNull()

    /** Parse android_variants however LR/broker sends
     *  it: a JSON list of fingerprint strings, a list
     *  of {name,size,updated_at,digest} objects, or
     *  (degraded) one string with one variant per
     *  line. Absent/unparseable entries are dropped,
     *  never invented; empty = old LR. Pure. */
    fun parseAndroidVariants(raw: Any?): List<String> {
        fun fromObject(o: JSONObject): String? {
            val name = str(o, "name") ?: return null
            val size = o.opt("size")?.toString() ?: ""
            val updated = o.opt("updated_at")
                ?.toString() ?: ""
            val digest = str(o, "digest") ?: ""
            if (digest.isEmpty() && updated.isEmpty())
                return null
            return "$name|$size|$updated|$digest"
        }
        val out = mutableListOf<String>()
        when (raw) {
            is org.json.JSONArray -> {
                for (i in 0 until raw.length()) {
                    when (val item = raw.opt(i)) {
                        is String ->
                            if (androidVariantOf(item)
                                    != null)
                                out += item.trim()
                        is JSONObject ->
                            fromObject(item)?.let {
                                out += it }
                    }
                }
            }
            is JSONObject -> fromObject(raw)?.let {
                out += it }
            is String -> raw.lines().map { it.trim() }
                .filter { androidVariantOf(it) != null }
                .forEach { out += it }
            is List<*> -> raw.forEach { item ->
                if (item is String &&
                    androidVariantOf(item) != null)
                    out += item.trim() }
        }
        return out.distinct()
    }

    /** Generic This-phone verdict for every Android
     *  fleet app (pure). Version orders first; at equal
     *  version only asset identity decides — installed
     *  APK digest vs catalog digest, asset upload epoch
     *  vs installed lastUpdateTime, and how fresh the
     *  per-app catalog verification is. Never a
     *  version-only Current, never owed on stale or
     *  unorderable knowledge. Companion keeps its
     *  recorded-fingerprint / build-stamp logic (see
     *  companionVerdict) merged in: its owed/ahead
     *  calls stand, its digest-match Current still
     *  needs fresh verification, and the installed-APK
     *  digest can decide what the record could not. */
    fun phoneVerdictPure(
        appId: String,
        packageName: String?,
        installed: Boolean,
        installedVersion: String?,
        latestVersion: String?,
        installedDigest: String? = null,
        catalogDigest: String? = null,
        assetEpochSecs: Long? = null,
        installedLastUpdateEpochSecs: Long? = null,
        catalogVerifiedAt: Long? = null,
        catalogFeedAt: Long? = null,
        catalogAgeSecs: Long? = null,
        catalogStale: Boolean = false,
        nowEpochSecs: Long = 0L,
        digestPending: Boolean = false,
        companionFingerprint: String? = null,
        companionFingerprintSource: String? = null,
        companionCatalogFingerprint: String? = null,
        companionBuildStamp: String? = null,
        // android_variants fingerprint strings; empty
        // on old LR (variant-or-ahead then stays
        // Unknown and queues a targeted re-check).
        androidVariants: List<String> = emptyList(),
    ): OwnVerdict {
        fun v(verdict: String, reason: String) =
            OwnVerdict(verdict, reason)
        if (packageName == null)
            return v("Web only", "web-only")
        if (!installed)
            return v("Not installed", "not-installed")
        val iv = installedVersion
            ?: return v("Unknown", "no-installed-version")
        val lv = latestVersion
            ?: return v("Unknown", "no-catalog-latest")
        fun parts(s: String) = s.trim().trimStart('v')
            .split('.').map {
                it.takeWhile { c -> c.isDigit() }
                    .toLongOrNull() ?: 0L }
        val a = parts(iv); val b = parts(lv)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x < y) return v("Update owed",
                "version-older")
            if (x > y) return v("Current",
                "version-ahead-of-catalog")
        }
        // Equal version from here.
        val fresh = catalogVerifiedFresh(
            catalogVerifiedAt, catalogFeedAt, nowEpochSecs)
        val ownDigest = digestHex(installedDigest)
        val catDigest = digestHex(catalogDigest)
        if (appId == "companion") {
            val own = companionVerdict(
                iv, lv, companionFingerprint,
                companionFingerprintSource,
                companionCatalogFingerprint,
                catalogDigest, companionBuildStamp,
                catalogAgeSecs = catalogAgeSecs,
                catalogStale = catalogStale,
                nowEpochSecs =
                    nowEpochSecs.takeIf { it > 0 })
            when {
                own.verdict == "Update owed" -> return own
                own.verdict == "Current" &&
                    own.reason != "digest-match" &&
                    own.reason !=
                        "fingerprint-not-older" ->
                    return own
                own.reason == "digest-match" ||
                    own.reason ==
                        "fingerprint-not-older" ->
                    return if (fresh) own else v(
                        "Unknown",
                        "stale-catalog-digest-match")
                // Companion record unproven: fall through
                // to the installed-APK digest below; if
                // that cannot decide either, its reason
                // (asset window etc.) is kept at the end.
                else -> {
                    val generic = phoneDigestVerdict(
                        ownDigest, catDigest, assetEpochSecs,
                        installedLastUpdateEpochSecs,
                        catalogVerifiedAt, catalogFeedAt,
                        catalogAgeSecs, fresh,
                        nowEpochSecs, digestPending,
                        androidVariants)
                    return generic ?: own.copy(
                        variantsPresent =
                            androidVariants.isNotEmpty())
                }
            }
        }
        return phoneDigestVerdict(
            ownDigest, catDigest, assetEpochSecs,
            installedLastUpdateEpochSecs,
            catalogVerifiedAt, catalogFeedAt,
            catalogAgeSecs, fresh, nowEpochSecs,
            digestPending, androidVariants)
            ?: OwnVerdict("Unknown",
                "same-version-unproven",
                variantsPresent =
                    androidVariants.isNotEmpty())
    }

    /** Equal-version digest decision, or null when it
     *  has nothing to say (caller keeps its own
     *  unproven reason). Pure. */
    private fun phoneDigestVerdict(
        ownDigest: String?, catDigest: String?,
        assetEpochSecs: Long?,
        installedLastUpdateEpochSecs: Long?,
        catalogVerifiedAt: Long?, catalogFeedAt: Long?,
        catalogAgeSecs: Long?, fresh: Boolean,
        nowEpochSecs: Long, digestPending: Boolean,
        androidVariants: List<String> = emptyList(),
    ): OwnVerdict? {
        val variantsPresent =
            androidVariants.isNotEmpty()
        fun v(verdict: String, reason: String,
              variantName: String? = null) =
            OwnVerdict(verdict, reason, variantName,
                variantsPresent)
        if (digestPending && ownDigest == null)
            return v("Unknown", "installed-digest-pending")
        // Variant match first: PhotoCraft ships several
        // APKs per release, so matching ANY published
        // variant digest is a digest-match (subject to
        // the same verified-freshness line), even when
        // the single catalog digest names another
        // variant. The matched variant name rides the
        // verdict into every log line.
        val matched = matchedVariant(androidVariants,
            ownDigest)
        if (matched != null)
            return if (fresh) v("Current",
                    "digest-match", matched.name)
                else v("Unknown",
                    "stale-catalog-digest-match",
                    matched.name)
        if (variantsPresent && ownDigest != null &&
            ownDigest != catDigest) {
            // No variant matches. Only variant asset
            // epoch ordering may owe: the newest
            // variant uploaded after this install
            // cannot be what is installed. Variants
            // all predating the install read
            // variant-or-ahead (phone ahead of the
            // catalog, or an unlisted build) — never
            // owed on knowledge time alone, because
            // the variant list is the identity proof
            // and it does not order this install.
            val newest = newestVariantEpoch(
                androidVariants)
            if (newest != null &&
                installedLastUpdateEpochSecs != null)
                return if (newest >
                        installedLastUpdateEpochSecs +
                            PHONE_ASSET_MARGIN_SECS)
                    v("Update owed",
                        "patch-digest-differs")
                    else v("Unknown",
                        "variant-or-ahead-digest-differs")
            if (catDigest == null ||
                ownDigest != catDigest)
                return v("Unknown",
                    "variant-or-ahead-digest-differs")
        }
        if (ownDigest != null && catDigest != null) {
            if (ownDigest == catDigest)
                return if (fresh) v("Current",
                        "digest-match")
                    else v("Unknown",
                        "stale-catalog-digest-match")
            // Digests differ. Asset upload vs install
            // time orders them when both are known: an
            // asset uploaded after this install cannot
            // be what is installed, however stale the
            // catalog carrying it is.
            if (assetEpochSecs != null &&
                installedLastUpdateEpochSecs != null) {
                return if (assetEpochSecs >
                        installedLastUpdateEpochSecs +
                            PHONE_ASSET_MARGIN_SECS)
                    v("Update owed",
                        "patch-digest-differs")
                else v("Unknown",
                    "variant-or-ahead-digest-differs")
            }
            // No asset epoch: catalog knowledge time vs
            // install time. A fresh catalog that checked
            // well after this install and still knows a
            // different digest proves a patch; knowledge
            // predating the install may just lag it.
            val knowledge = listOfNotNull(
                catalogVerifiedAt, catalogFeedAt)
                .maxOrNull() ?: catalogAgeSecs?.let {
                    nowEpochSecs - it }
            if (knowledge != null &&
                installedLastUpdateEpochSecs != null) {
                return when {
                    knowledge <=
                        installedLastUpdateEpochSecs ->
                        v("Unknown",
                            "variant-or-ahead-" +
                                "digest-differs")
                    fresh && knowledge >
                        installedLastUpdateEpochSecs +
                            PATCH_UPLOAD_MARGIN_SECS ->
                        v("Update owed",
                            "patch-digest-differs")
                    else -> v("Unknown",
                        "digest-differs-unproven")
                }
            }
            return v("Unknown", "digest-differs-unproven")
        }
        // A digest is missing. An asset uploaded after
        // this install still proves a same-version
        // patch exists that this install predates.
        if (assetEpochSecs != null &&
            installedLastUpdateEpochSecs != null &&
            assetEpochSecs >
                installedLastUpdateEpochSecs +
                    PHONE_ASSET_MARGIN_SECS)
            return v("Update owed",
                "asset-newer-than-install")
        return null
    }

    /** Verdict reasons that queue a targeted catalog
     *  re-check for that app (throttled, rate-limit
     *  aware). Variant-or-ahead queues only when the
     *  verification is stale — a fresh catalog knowing
     *  a different digest than a newer install is a
     *  variant (arm64 vs universal), and re-checking
     *  cannot change it. Pure. */
    fun phoneRefreshNeeded(verdict: OwnVerdict,
                           verifiedFresh: Boolean,
                           variantsPresent: Boolean =
                               verdict.variantsPresent)
        : Boolean = when (verdict.reason) {
        "stale-catalog-digest-match",
        "digest-differs-unproven",
        "same-version-unproven",
        "no-catalog-latest",
        "catalog-stale-digest-differs",
        "catalog-knowledge-in-upload-window",
        "asset-in-upload-window",
        "ahead-of-catalog-digest",
        "build-newer-than-catalog-asset",
        "catalog-predates-build",
        "version-ahead-of-catalog" -> true
        // Fresh + variants published: a true variant,
        // re-checking cannot change it. Fresh but no
        // variants (old LR): queue the targeted
        // re-check so LR publishes android_variants
        // and the tile can prove Current.
        "variant-or-ahead-digest-differs" ->
            !verifiedFresh || !variantsPresent
        else -> false
    }

    /** Phone verdict from an install snapshot + catalog
     *  entry (pure wrapper; logging lives in
     *  phoneVerdictFor). */
    fun phoneVerdict(install: PhoneInstall?,
                     latestVersion: String?): String =
        phoneVerdictPure(
            appId = "", packageName =
                install?.packageName,
            installed = install?.installed == true,
            installedVersion = install?.versionName,
            latestVersion = latestVersion,
            installedDigest = install?.apkDigest,
            installedLastUpdateEpochSecs =
                install?.lastUpdateTimeMs?.div(1000),
            digestPending =
                install?.digestPending == true).verdict

    /** Tile version line (pure). Phone/web tiles judge
     *  the phone copy: the catalog entry's installed
     *  fields describe the computer (phone_web entries
     *  carry installed=false / no version), so reading
     *  them showed "Not installed · —" on tiles whose
     *  phone copy was installed and current (field
     *  2026-12-30). Web-only stays Web only. Computer
     *  tiles keep the presence line. */
    fun tileInstalledLine(app: FleetApp,
                          phoneInstall: PhoneInstall?)
        : String {
        val latest = "latest " +
            versionLabel(app.latestVersion)
        if (app.logState == "phone_web_only") {
            if (phoneWeb(app)?.androidPackage == null)
                return "Web only · $latest"
            val install = phoneInstall ?: return when {
                app.installed == true ->
                    "Installed · " +
                        versionLabel(app.installedVersion) +
                        " · $latest"
                else -> "Not installed · — · $latest"
            }
            return if (install.installed)
                "Installed · " +
                    versionLabel(install.versionName) +
                    " · $latest"
            else "Not installed · — · $latest"
        }
        return (when (presenceVerdict(app)) {
            true -> "Installed"
            false -> "Not installed"
            null -> "Installed: —"
        }) + " · ${versionLabel(app.installedVersion)}" +
            " · $latest"
    }

    // ---- Companion's own tile verdict ----

    /** Asset upload lag allowance: an APK is compiled
     *  (build stamp) minutes before it is uploaded
     *  (asset updated_at), so updated_at alone never
     *  proves a patch until it is this far past the
     *  running build's stamp. CI runs ~5 min; an hour
     *  is generous without swallowing real patches,
     *  which the digest check catches regardless. */
    const val PATCH_UPLOAD_MARGIN_SECS = 3600L

    data class OwnVerdict(val verdict: String,
                          val reason: String,
                          // Android variant whose digest the
                          // installed APK matched, when the
                          // catalog published variants.
                          val variantName: String? = null,
                          val variantsPresent: Boolean =
                              false)

    /** Normalized SHA-256 hex from a catalog digest or
     *  fingerprint part ("sha256:…" or bare), else null. */
    fun digestHex(raw: String?): String? {
        val d = raw?.trim()?.lowercase()
            ?.removePrefix("sha256:") ?: return null
        return d.takeIf {
            it.length == 64 &&
                it.all { c -> c in '0'..'9' ||
                    c in 'a'..'f' } }
    }

    /** Fingerprint parts (name|size|updated_at|digest),
     *  the shape Updater records and LR publishes. */
    fun fingerprintParts(fp: String?): List<String>? =
        fp?.split("|")?.takeIf { it.size == 4 }

    fun fingerprintDigest(fp: String?): String? =
        digestHex(fingerprintParts(fp)?.get(3))

    /** Asset updated_at (ISO-8601 UTC) as epoch secs. */
    fun fingerprintUpdatedEpoch(fp: String?): Long? {
        val raw = fingerprintParts(fp)?.get(2)
            ?.takeIf { it.isNotEmpty() } ?: return null
        raw.toLongOrNull()?.let {
            return if (it > 1_000_000_000_000L) it / 1000
                else it }
        return try {
            val fmt = SimpleDateFormat(
                "yyyy-MM-dd'T'HH:mm:ss'Z'", Locale.US)
            fmt.timeZone =
                java.util.TimeZone.getTimeZone("UTC")
            fmt.isLenient = false
            fmt.parse(raw)?.time?.div(1000)
        } catch (e: Exception) { null }
    }

    /** Build-stamp epoch ("<epoch>-<shortsha>"). */
    fun buildStampEpoch(stamp: String?): Long? =
        stamp?.substringBefore('-')?.toLongOrNull()
            ?.takeIf { it > 0 }

    /** True when an asset fingerprint's updated_at is
     *  far enough past this build's stamp that the
     *  asset cannot be this build (pure). */
    fun assetNewerThanBuild(fp: String?,
                            buildStamp: String?): Boolean {
        val updated = fingerprintUpdatedEpoch(fp)
            ?: return false
        val built = buildStampEpoch(buildStamp)
            ?: return false
        return updated > built + PATCH_UPLOAD_MARGIN_SECS
    }

    /** Companion's own This-phone verdict (pure).
     *  Version alone cannot tell same-version patches
     *  apart, so at equal version the catalog asset
     *  identity decides: digest match = this exact
     *  build is the catalog build (Current). A differing
     *  digest is only owed when the catalog side is
     *  provably newer — its asset uploaded after the
     *  recorded installed asset, or a fresh catalog that
     *  checked well after this build/asset existed and
     *  still knows a different digest. A stale catalog,
     *  or one whose knowledge predates this build, can
     *  lag a phone that already took the patch (field
     *  2026-12-30: catalog digest from a computer that
     *  had not refreshed false-owed the newest build):
     *  that reads Current/Unknown with a catalog
     *  re-check queued, never Update owed. The recorded
     *  installed fingerprint is cross-checked against
     *  the running build stamp: a baseline-recorded
     *  fingerprint (assumed, not install-confirmed)
     *  naming an asset uploaded long after this build
     *  was compiled cannot describe this build — that
     *  was a false Current after a hand install. With
     *  no digest proof, asset updated_at vs build
     *  stamp orders the builds; with neither, the
     *  honest answer is Unknown, never Current.
     *  patch_at is deliberately not used: for
     *  Companion the catalog carries the release
     *  publish time there, which does not move when
     *  the asset is patched in place. */
    fun companionVerdict(
        installedVersion: String?,
        latestVersion: String?,
        installedFingerprint: String?,
        fingerprintSource: String?,
        catalogFingerprint: String?,
        catalogDigest: String?,
        buildStamp: String?,
        catalogAgeSecs: Long? = null,
        catalogStale: Boolean = false,
        nowEpochSecs: Long? = null,
    ): OwnVerdict {
        fun v(verdict: String, reason: String) =
            OwnVerdict(verdict, reason)
        val iv = installedVersion
            ?: return v("Unknown", "no-installed-version")
        val lv = latestVersion
            ?: return v("Unknown", "no-catalog-latest")
        fun parts(s: String) = s.trim().trimStart('v')
            .split('.').map {
                it.takeWhile { c -> c.isDigit() }
                    .toLongOrNull() ?: 0L }
        val a = parts(iv); val b = parts(lv)
        for (i in 0 until maxOf(a.size, b.size)) {
            val x = a.getOrElse(i) { 0L }
            val y = b.getOrElse(i) { 0L }
            if (x < y) return v("Update owed",
                "version-older")
            if (x > y) return v("Current",
                "version-ahead-of-catalog")
        }
        // Same version: patch identity decides. A
        // recorded fingerprint naming another version's
        // APK is stale and proves nothing here.
        val ownFp = installedFingerprint?.takeIf {
            fingerprintParts(it)?.get(0) ==
                "Homestead-Companion-v$iv.apk" }
        val ownDigest = fingerprintDigest(ownFp)
        val ownUpdated = fingerprintUpdatedEpoch(ownFp)
        val catDigest = digestHex(catalogDigest)
            ?: fingerprintDigest(catalogFingerprint)
        val catUpdated =
            fingerprintUpdatedEpoch(catalogFingerprint)
        val built = buildStampEpoch(buildStamp)
        if (ownDigest != null && catDigest != null) {
            if (ownDigest == catDigest) {
                // Exact asset match — unless the record
                // was only assumed (baseline) and the
                // asset postdates this build by far
                // more than upload lag: then the record
                // describes the patch, not this build.
                return if (fingerprintSource !=
                        "confirmed" &&
                    assetNewerThanBuild(ownFp, buildStamp))
                    v("Update owed",
                        "recorded-fingerprint-" +
                            "newer-than-build")
                else v("Current", "digest-match")
            }
            // Digests differ. An assumed (baseline)
            // record naming an asset far newer than this
            // build describes a patch this build is not.
            if (fingerprintSource != "confirmed" &&
                assetNewerThanBuild(ownFp, buildStamp))
                return v("Update owed",
                    "recorded-fingerprint-" +
                        "newer-than-build")
            // Asset upload order decides when both are
            // known: uploads are sequential, so a
            // recorded asset uploaded at/after the
            // catalog asset means the catalog lags this
            // phone, however close the uploads were.
            if (ownUpdated != null && catUpdated != null)
                return if (ownUpdated >= catUpdated)
                    v("Current", "ahead-of-catalog-digest")
                else v("Update owed",
                    "patch-digest-differs")
            if (catUpdated != null && built != null)
                return when {
                    catUpdated <= built -> v("Current",
                        "build-newer-than-catalog-asset")
                    catUpdated > built +
                        PATCH_UPLOAD_MARGIN_SECS ->
                        v("Update owed",
                            "asset-newer-than-build")
                    else -> v("Unknown",
                        "asset-in-upload-window")
                }
            // No asset-time ordering (digest only): the
            // catalog's knowledge time (now - age) vs
            // this build/asset decides. Knowledge from
            // before this build existed cannot owe it.
            val knowledge = if (nowEpochSecs != null &&
                catalogAgeSecs != null)
                nowEpochSecs - catalogAgeSecs else null
            val ownEpoch = ownUpdated ?: built
            if (knowledge != null && ownEpoch != null) {
                return when {
                    built != null && knowledge <= built ->
                        v("Current",
                            "catalog-predates-build")
                    knowledge <= ownEpoch +
                        PATCH_UPLOAD_MARGIN_SECS ->
                        v("Unknown",
                            "catalog-knowledge-" +
                                "in-upload-window")
                    catalogStale ||
                        (catalogAgeSecs ?: 0) >
                            CATALOG_RECHECK_AGE_SECS ->
                        v("Unknown",
                            "catalog-stale-digest-differs")
                    // Fresh catalog, checked well after
                    // this build/asset existed, knows a
                    // different digest: a patch is owed.
                    else -> v("Update owed",
                        "patch-digest-differs")
                }
            }
            return v("Unknown",
                if (catalogStale)
                    "catalog-stale-digest-differs"
                else "digest-differs-unproven")
        }
        if (catUpdated != null && built != null) {
            return when {
                catUpdated > built +
                    PATCH_UPLOAD_MARGIN_SECS ->
                    v("Update owed",
                        "asset-newer-than-build")
                catUpdated <= built ->
                    // Uploaded before this build was even
                    // compiled: running build is that
                    // asset's successor or newer.
                    v("Current",
                        "build-newer-than-asset")
                else -> v("Unknown",
                    "asset-in-upload-window")
            }
        }
        if (ownUpdated != null && catUpdated != null) {
            return if (ownUpdated >= catUpdated)
                v("Current", "fingerprint-not-older")
            else v("Update owed",
                "fingerprint-older-than-catalog")
        }
        return v("Unknown", "same-version-unproven")
    }

    /** Verdict reasons that mean the catalog side may
     *  be behind this phone: queue a catalog re-check
     *  (rate-limit aware) instead of owing on stale
     *  knowledge. */
    val COMPANION_REFRESH_REASONS = setOf(
        "stale-catalog-digest-match",
        "variant-or-ahead-digest-differs",
        "ahead-of-catalog-digest",
        "build-newer-than-catalog-asset",
        "catalog-predates-build",
        "catalog-knowledge-in-upload-window",
        "catalog-stale-digest-differs",
        "digest-differs-unproven",
        "asset-in-upload-window",
        "same-version-unproven",
        "no-catalog-latest")

    /** True once per app + installed/catalog digest
     *  pair per 30 min: the targeted re-check ask for
     *  a lagging catalog must not re-queue on every
     *  tab open while LR is rate-limited or still
     *  catching up. Records the ask when it returns
     *  true; the skip is logged by the caller with
     *  its reason. */
    fun phoneRefreshDue(ctx: Context, app: FleetApp,
                        installedDigest: String?,
                        reason: String,
                        computer: String = ""): Boolean {
        val store = Store(ctx)
        // Per computer: a stale computer queueing its
        // re-check must not throttle the freshest
        // computer's variant-publishing re-check.
        val key = computer + "|" + app.id + "|" +
            (digestHex(installedDigest)?.take(12)
                ?: "none") + "|" +
            (digestHex(app.androidDigest)?.take(12)
                ?: fingerprintDigest(
                    app.androidFingerprint)?.take(12)
                ?: "none")
        val now = System.currentTimeMillis()
        val last = store.get(
            "phone_catalog_refresh_ask_${app.id}")
            ?.split("|")?.let {
                if (it.size == 5 &&
                    it.take(4).joinToString("|") == key)
                    it[4].toLongOrNull() else null }
        if (last != null && now - last < 30 * 60_000L)
            return false
        store.put("phone_catalog_refresh_ask_${app.id}",
            "$key|$now")
        DiagLog.log(ctx, "fleet phone refresh: queued " +
            "app=${app.id} computer=$computer " +
            "reason=$reason " +
            "installed_digest=" +
            "${key.split("|")[2]} catalog_digest=" +
            "${key.split("|")[3]} " +
            "throttle=30m-per-app-digest-pair")
        return true
    }

    /** Companion-only name kept for older callers. */
    fun companionRefreshDue(ctx: Context,
                            app: FleetApp): Boolean =
        phoneRefreshDue(ctx, app, null,
            "companion-digest-differs")

    // Last phone verdict logged per app+computer, so
    // recompositions/refreshes do not spam the log; a
    // changed verdict/reason/identity logs once. Ages
    // ride in the line but not in the dedupe key.
    private val phoneVerdictLogged =
        mutableMapOf<String, String>()

    /** Transition key for a phone verdict (pure):
     *  verdict + reason + installed/catalog identity.
     *  Deliberately excludes catalog_verified_at, asset
     *  epoch, variant count, latest version text, ages
     *  and refresh wording — those move on every
     *  catalog refresh and re-logged an unchanged
     *  verdict each settle. A new catalog digest (a
     *  patch) or a verdict/reason change is a real
     *  transition and logs once. */
    fun phoneVerdictTransitionKey(
        app: FleetApp, install: PhoneInstall?,
        verdict: OwnVerdict): String =
        "${verdict.verdict}|${verdict.reason}|" +
            "${install?.versionName}|" +
            "${digestHex(install?.apkDigest)?.take(12)}|" +
            "${androidCatalogDigest(app)?.take(12)}|" +
            "${verdict.variantName}"

    /** Transition key for the merged phone verdict
     *  (pure): final verdict/reason/variant + installed
     *  identity + disagreement flag. Excludes chosen
     *  computer, candidate list, patch epoch/source
     *  and ages — the freshest computer flapping
     *  between two catalogs that agree on the verdict
     *  is not a transition worth a log line. */
    fun phoneMergeTransitionKey(
        result: PhoneMergeResult,
        install: PhoneInstall?): String =
        "${result.verdict.verdict}|" +
            "${result.verdict.reason}|" +
            "${result.verdict.variantName}|" +
            "${install?.versionName}|" +
            "${digestHex(install?.apkDigest)?.take(12)}|" +
            "${result.app?.let {
                androidCatalogDigest(it)?.take(12) }}|" +
            "disagreement=${result.disagreement}"

    /** Strip volatile age/epoch fields from a log line
     *  for transition dedupe (pure): the same
     *  discrepancy with older ages is the same
     *  discrepancy. */
    fun stripVolatileLogFields(line: String): String =
        line.replace(
            Regex("""\b\w*(?:_age_s|_age_secs|age_s|_epoch|_at)=\S+"""),
            "")
            .replace(Regex("""\s+"""), " ").trim()

    /** Transition key for one computer's discrepancy
     *  + stale-catalog settle lines (pure). */
    fun discrepancyTransitionKey(
        summary: String, lines: List<String>,
        staleSummary: String,
        phoneLines: List<String>): String =
        (listOf(summary) + lines + staleSummary +
            phoneLines)
            .joinToString("\n") {
                stripVolatileLogFields(it) }

    /** Catalog Android asset epoch: android_fingerprint
     *  updated_at, else android_patch_at, else (for
     *  Companion only, whose latest fingerprint IS the
     *  Android asset) latest_fingerprint. Pure. */
    fun androidAssetEpoch(app: FleetApp): Long? =
        fingerprintUpdatedEpoch(app.androidFingerprint)
            ?: app.androidPatchAt
            ?: newestVariantEpoch(app.androidVariants)
            ?: if (app.id == "companion")
                fingerprintUpdatedEpoch(
                    app.latestFingerprint)
            else null

    fun androidCatalogDigest(app: FleetApp): String? =
        digestHex(app.androidDigest)
            ?: fingerprintDigest(app.androidFingerprint)
            ?: if (app.id == "companion")
                fingerprintDigest(app.latestFingerprint)
            else null

    /** Patch date for a phone tile/panel: the Android
     *  asset's own date, never the platform patch_at
     *  (which stayed old when an Android patch shipped
     *  — Toolbox 2026-12-30). Null = unknown, shown
     *  as an em dash. Pure. */
    fun phonePatchEpoch(app: FleetApp): Long? =
        phonePatch(app).first

    /** Phone patch epoch + which field supplied it
     *  (pure): android_patch_at, else the Android
     *  fingerprint's updated_at, else the newest
     *  android_variants epoch, else (Companion only)
     *  the latest fingerprint. Never blank when any
     *  of those fields is present; the source name
     *  rides the verdict/merge log lines so a blank
     *  tile can be told from missing catalog data. */
    fun phonePatch(app: FleetApp): Pair<Long?, String> {
        app.androidPatchAt?.let {
            return it to "android_patch_at" }
        fingerprintUpdatedEpoch(app.androidFingerprint)
            ?.let { return it to
                "android_fingerprint" }
        newestVariantEpoch(app.androidVariants)
            ?.let { return it to "android_variant" }
        if (app.id == "companion")
            fingerprintUpdatedEpoch(
                app.latestFingerprint)
                ?.let { return it to
                    "latest_fingerprint" }
        return null to "none"
    }

    /** True when a phone entry carries any patch-date
     *  field at all (even unparseable), for the
     *  blank-despite-fields log. Pure. */
    fun phonePatchFieldsPresent(app: FleetApp): Boolean =
        app.androidPatchAt != null ||
            !app.androidFingerprint.isNullOrEmpty() ||
            app.androidVariants.isNotEmpty() ||
            (app.id == "companion" &&
                !app.latestFingerprint.isNullOrEmpty())

    /** One phone verdict line with every identity the
     *  decision used (pure). */
    fun phoneVerdictLine(
        app: FleetApp, catalog: Catalog?,
        install: PhoneInstall?, verdict: OwnVerdict,
        computer: String, nowEpochSecs: Long,
        refresh: String,
    ): String {
        val verifiedAt = app.catalogVerifiedAt
        val feedAt = app.catalogFeedAt
            ?: catalog?.catalogFeedAt
        val verifiedAge = catalogVerifiedAgeSecs(
            verifiedAt, feedAt, nowEpochSecs)
        val assetEpoch = androidAssetEpoch(app)
        val lastUpdate = install?.lastUpdateTimeMs
            ?.div(1000)
        return "fleet phone verdict app=${app.id} " +
            "computer=$computer " +
            "verdict=${verdict.verdict} " +
            "reason=${verdict.reason} " +
            "installed=" +
            "${install?.versionName ?: "unknown"} " +
            "build=${install?.versionCode ?: "unknown"} " +
            "last_update_epoch=" +
            "${lastUpdate ?: "unknown"} " +
            "last_update_age_s=" +
            "${lastUpdate?.let { nowEpochSecs - it }
                ?: "unknown"} " +
            "installed_digest=" +
            "${digestHex(install?.apkDigest)?.take(12)
                ?: "none"} " +
            "installed_digest_source=" +
            "${install?.apkDigestSource ?: "none"} " +
            "latest=${app.latestVersion ?: "unknown"} " +
            "catalog_digest=" +
            "${androidCatalogDigest(app)?.take(12)
                ?: "none"} " +
            "asset_epoch=${assetEpoch ?: "unknown"} " +
            "asset_age_s=" +
            "${assetEpoch?.let { nowEpochSecs - it }
                ?: "unknown"} " +
            "android_patch_at=" +
            "${app.androidPatchAt ?: "unknown"} " +
            "catalog_verified_at=" +
            "${verifiedAt ?: "unknown"} " +
            "catalog_verified_age_s=" +
            "${verifiedAge ?: "unknown"} " +
            "catalog_feed_at=${feedAt ?: "unknown"} " +
            "verified_fresh=" +
            "${catalogVerifiedFresh(verifiedAt, feedAt,
                nowEpochSecs)} " +
            "catalog_age_s=" +
            "${catalog?.catalogAgeSecs ?: "unknown"} " +
            "catalog_stale=" +
            "${catalog?.catalogStale ?: "unknown"} " +
            "latest_from_other_pc=" +
            "${app.latestFromOtherPc} " +
            "variants=" +
            "${app.androidVariants.size} " +
            "variant_matched=" +
            "${verdict.variantName ?: "none"} " +
            "patch_epoch=" +
            "${phonePatch(app).first ?: "unknown"} " +
            "patch_source=${phonePatch(app).second} " +
            "refresh=$refresh"
    }

    /** Verdict for one phone app against one
     *  computer's catalog entry, transition-logged.
     *  [refresh] names what the caller did about a
     *  re-check need (queued / skipped-… / none /
     *  not-evaluated); callers that only render pass
     *  the default and the queue decision logs its
     *  own line when it happens. */
    fun phoneVerdictFor(ctx: Context, app: FleetApp,
                        catalog: Catalog?,
                        install: PhoneInstall?,
                        computer: String =
                            catalog?.computer ?: "unknown",
                        refresh: String = "not-evaluated")
        : OwnVerdict {
        val store = Store(ctx)
        val now = System.currentTimeMillis() / 1000
        val result = phoneVerdictPure(
            appId = app.id,
            packageName = install?.packageName
                ?: phoneWeb(app)?.androidPackage,
            installed = install?.installed == true,
            installedVersion = if (app.id == "companion")
                Updater.VERSION
                else install?.versionName,
            latestVersion = app.latestVersion,
            installedDigest = install?.apkDigest,
            catalogDigest = androidCatalogDigest(app),
            assetEpochSecs = androidAssetEpoch(app),
            installedLastUpdateEpochSecs =
                install?.lastUpdateTimeMs?.div(1000),
            catalogVerifiedAt = app.catalogVerifiedAt,
            catalogFeedAt = app.catalogFeedAt
                ?: catalog?.catalogFeedAt,
            catalogAgeSecs = catalog?.catalogAgeSecs,
            catalogStale = catalog?.catalogStale == true,
            nowEpochSecs = now,
            digestPending =
                install?.digestPending == true,
            companionFingerprint = store.get(
                "update_installed_fingerprint"),
            companionFingerprintSource = store.get(
                "update_installed_fingerprint_source"),
            companionCatalogFingerprint =
                app.latestFingerprint,
            companionBuildStamp =
                BuildConfig.BUILD_STAMP,
            androidVariants = app.androidVariants)
        val line = phoneVerdictLine(app, catalog,
            install, result, computer, now, refresh)
        // Transition-only dedupe (see
        // phoneVerdictTransitionKey).
        val key = phoneVerdictTransitionKey(
            app, install, result)
        synchronized(phoneVerdictLogged) {
            if (phoneVerdictLogged["${app.id}|$computer"]
                    != key) {
                phoneVerdictLogged["${app.id}|$computer"] =
                    key
                DiagLog.log(ctx, line)
            }
        }
        return result
    }


    // ---- device-global phone merge across computers ----

    /** One computer's catalog entry for a phone app.
     *  [reachable] false = cached copy / failed refresh:
     *  its entry may still be shown, but it can never
     *  downgrade a proven verdict from a computer that
     *  answered. */
    data class PhoneEntry(
        val pcName: String, val app: FleetApp,
        val catalog: Catalog?,
        val fetchedAtMs: Long? = null,
        val fromCache: Boolean = false,
        val reachable: Boolean = true,
    )

    data class PhoneCandidate(
        val entry: PhoneEntry,
        val verdict: OwnVerdict,
        val verifiedAt: Long?,
        val verifiedAgeSecs: Long?,
        val verifiedFresh: Boolean,
        val discardReason: String? = null,
    )

    /** Merged device-global phone verdict: the chosen
     *  computer's entry (missing patch/variant/digest
     *  fields filled from other computers so Patch is
     *  never blank when any catalog knows it), the
     *  final verdict, and every candidate for logging. */
    data class PhoneMergeResult(
        val appId: String,
        val chosenPc: String?,
        val app: FleetApp?,
        val catalog: Catalog?,
        val verdict: OwnVerdict,
        val candidates: List<PhoneCandidate>,
        val disagreement: Boolean,
        val verifiedAgeSecs: Long?,
        val patchEpoch: Long?,
        val patchSource: String,
    )

    /** Verified-knowledge epoch for an entry: per-app
     *  catalog_verified_at / catalog_feed_at, else the
     *  catalog-level feed stamp. Pure. */
    fun phoneVerifiedAt(entry: PhoneEntry): Long? =
        listOfNotNull(entry.app.catalogVerifiedAt,
            entry.app.catalogFeedAt,
            entry.catalog?.catalogFeedAt).maxOrNull()

    /** Merge ranking (pure): freshest verified
     *  knowledge first, then reachable over cached,
     *  then catalog age (younger first) / not stale,
     *  then newest Android asset epoch, then fetch
     *  recency. Higher list = better; compare
     *  lexicographically. */
    fun phoneEntryRank(entry: PhoneEntry,
                       nowEpochSecs: Long): List<Long> {
        val verified = phoneVerifiedAt(entry)
        val catalogAge = entry.catalog?.catalogAgeSecs
        return listOf(
            verified ?: Long.MIN_VALUE / 4,
            if (entry.reachable) 1L else 0L,
            if (entry.catalog?.catalogStale == true)
                0L else 1L,
            -(catalogAge ?: Long.MAX_VALUE / 4),
            androidAssetEpoch(entry.app)
                ?: Long.MIN_VALUE / 4,
            entry.fetchedAtMs ?: 0L,
        )
    }

    private fun rankCmp(a: List<Long>,
                        b: List<Long>): Int {
        for (i in a.indices) {
            if (a[i] != b[i])
                return if (a[i] > b[i]) 1 else -1
        }
        return 0
    }

    /** Device-global phone verdict merge (pure).
     *  The phone section is not the selected
     *  computer's section: every paired computer's
     *  catalog entry for the app is judged, and the
     *  freshest verified entry wins — a stale or
     *  unreachable computer's Unknown never downgrades
     *  a proven Update owed / Current from a fresh
     *  verified catalog (field 2026-12-30 21:59:
     *  SERVER proved Toolbox owed + Companion current
     *  while the selected stale BOSS MAC catalog read
     *  Unknown on every phone tile). Selection pools,
     *  best-ranked inside each: (1) proven verdict
     *  (owed/current) from fresh verified knowledge,
     *  (2) any proven verdict (version/asset ordering
     *  proves owed even from a stale catalog),
     *  (3) best-ranked entry overall. */
    fun mergePhoneVerdictPure(
        appId: String,
        entries: List<PhoneEntry>,
        install: PhoneInstall?,
        nowEpochSecs: Long,
        companionFingerprint: String? = null,
        companionFingerprintSource: String? = null,
        companionBuildStamp: String? = null,
        installedVersionOverride: String? = null,
    ): PhoneMergeResult {
        val judged = entries.map { entry ->
            val app = entry.app
            val verifiedAt = phoneVerifiedAt(entry)
            val verdict = phoneVerdictPure(
                appId = appId,
                packageName = install?.packageName
                    ?: phoneWeb(app)?.androidPackage,
                installed = install?.installed == true,
                installedVersion =
                    installedVersionOverride
                        ?: install?.versionName,
                latestVersion = app.latestVersion,
                installedDigest = install?.apkDigest,
                catalogDigest =
                    androidCatalogDigest(app),
                assetEpochSecs =
                    androidAssetEpoch(app),
                installedLastUpdateEpochSecs =
                    install?.lastUpdateTimeMs?.div(1000),
                catalogVerifiedAt =
                    app.catalogVerifiedAt,
                catalogFeedAt = app.catalogFeedAt
                    ?: entry.catalog?.catalogFeedAt,
                catalogAgeSecs =
                    entry.catalog?.catalogAgeSecs,
                catalogStale =
                    entry.catalog?.catalogStale == true,
                nowEpochSecs = nowEpochSecs,
                digestPending =
                    install?.digestPending == true,
                companionFingerprint =
                    companionFingerprint,
                companionFingerprintSource =
                    companionFingerprintSource,
                companionCatalogFingerprint =
                    app.latestFingerprint,
                companionBuildStamp =
                    companionBuildStamp,
                androidVariants = app.androidVariants)
            PhoneCandidate(
                entry, verdict, verifiedAt,
                verifiedAt?.let { nowEpochSecs - it },
                catalogVerifiedFresh(
                    app.catalogVerifiedAt,
                    app.catalogFeedAt
                        ?: entry.catalog?.catalogFeedAt,
                    nowEpochSecs))
        }
        fun proven(c: PhoneCandidate) =
            c.verdict.verdict == "Update owed" ||
                c.verdict.verdict == "Current"
        fun best(pool: List<PhoneCandidate>) =
            pool.maxWithOrNull { a, b ->
                rankCmp(
                    phoneEntryRank(a.entry,
                        nowEpochSecs),
                    phoneEntryRank(b.entry,
                        nowEpochSecs)) }
        val chosen = best(judged.filter {
                it.verifiedFresh && proven(it) })
            ?: best(judged.filter { proven(it) })
            ?: best(judged)
        val disagreement = judged
            .map { it.verdict.verdict }.distinct()
            .size > 1
        // Fill missing identity/patch fields on the
        // chosen entry from the best-ranked other
        // entries: Patch must never read blank when
        // any computer's catalog knows the date.
        val ranked = judged.sortedWith { a, b ->
            rankCmp(phoneEntryRank(b.entry,
                    nowEpochSecs),
                phoneEntryRank(a.entry, nowEpochSecs)) }
        var mergedApp = chosen?.entry?.app
        if (mergedApp != null) {
            for (c in ranked) {
                val o = c.entry.app
                val cur = mergedApp!!
                mergedApp = cur.copy(
                    latestVersion =
                        cur.latestVersion
                            ?: o.latestVersion,
                    androidUrl = cur.androidUrl
                        ?: o.androidUrl,
                    androidSize = cur.androidSize
                        ?: o.androidSize,
                    androidDigest =
                        cur.androidDigest
                            ?: o.androidDigest,
                    androidFingerprint =
                        cur.androidFingerprint
                            ?: o.androidFingerprint,
                    androidPatchAt =
                        cur.androidPatchAt
                            ?: o.androidPatchAt,
                    androidVariants =
                        cur.androidVariants
                            .ifEmpty {
                                o.androidVariants },
                    latestFingerprint =
                        cur.latestFingerprint
                            ?: o.latestFingerprint,
                    latestFromOtherPc =
                        cur.latestFromOtherPc ||
                            c.entry.pcName !=
                                chosen.entry.pcName)
            }
        }
        val candidates = judged.map { c ->
            if (c === chosen) c else c.copy(
                discardReason = when {
                    chosen != null && proven(chosen) &&
                        c.verdict.verdict == "Unknown" ->
                        "unknown-does-not-downgrade-" +
                            "proven"
                    !c.entry.reachable ->
                        "unreachable-or-cached"
                    !c.verifiedFresh &&
                        chosen?.verifiedFresh == true ->
                        "stale-verified"
                    c.verifiedAt != null &&
                        chosen?.verifiedAt != null &&
                        c.verifiedAt < chosen.verifiedAt ->
                        "older-verified"
                    else -> "lower-rank"
                })
        }
        val patch = mergedApp?.let { phonePatch(it) }
            ?: (null to "none")
        return PhoneMergeResult(
            appId = appId,
            chosenPc = chosen?.entry?.pcName,
            app = mergedApp,
            catalog = chosen?.entry?.catalog,
            verdict = chosen?.verdict
                ?: OwnVerdict("Unknown",
                    "no-catalog-entry"),
            candidates = candidates,
            disagreement = disagreement,
            verifiedAgeSecs =
                chosen?.verifiedAgeSecs,
            patchEpoch = patch.first,
            patchSource = patch.second)
    }

    /** Merge decision line (pure): chosen computer,
     *  verified age, every discarded computer's
     *  verdict/reason/verified age/discard reason,
     *  final verdict, variant + patch provenance. */
    fun phoneMergeLine(result: PhoneMergeResult): String {
        val discarded = result.candidates
            .filter { it.discardReason != null }
            .joinToString(";") { c ->
                "${c.entry.pcName}:" +
                    "${c.verdict.verdict}/" +
                    "${c.verdict.reason}" +
                    ":verified_age_s=" +
                    "${c.verifiedAgeSecs ?: "unknown"}" +
                    ":reachable=${c.entry.reachable}" +
                    ":discard=${c.discardReason}" }
            .ifEmpty { "none" }
        return "fleet phone merge app=${result.appId} " +
            "chosen_pc=${result.chosenPc ?: "none"} " +
            "verified_age_s=" +
            "${result.verifiedAgeSecs ?: "unknown"} " +
            "final_verdict=${result.verdict.verdict} " +
            "final_reason=${result.verdict.reason} " +
            "variant_matched=" +
            "${result.verdict.variantName ?: "none"} " +
            "variants=" +
            "${result.app?.androidVariants?.size ?: 0} " +
            "patch_epoch=" +
            "${result.patchEpoch ?: "unknown"} " +
            "patch_source=${result.patchSource} " +
            "disagreement=${result.disagreement} " +
            "discarded=[$discarded]"
    }

    /** Discrepancy line when computers disagree on
     *  the phone verdict, else null. Pure. */
    fun phoneMergeDiscrepancyLine(
        result: PhoneMergeResult): String? {
        if (!result.disagreement) return null
        val sides = result.candidates.joinToString(";") {
            "${it.entry.pcName}=${it.verdict.verdict}/" +
                "${it.verdict.reason}" +
                "(verified_age_s=" +
                "${it.verifiedAgeSecs ?: "unknown"})" }
        return "fleet phone merge discrepancy " +
            "app=${result.appId} sides=[$sides] " +
            "chosen_pc=${result.chosenPc ?: "none"} " +
            "final=${result.verdict.verdict}/" +
            result.verdict.reason
    }

    private val phoneMergeLogged =
        mutableMapOf<String, String>()
    private val phonePatchBlankLogged =
        mutableMapOf<String, String>()

    /** Merged phone verdict across every computer in
     *  [fleets] (transition-logged merge + discrepancy
     *  + chosen verdict lines). [fallbackApp] covers
     *  the no-catalog-anywhere case (synthesized
     *  Companion tile / selected entry). */
    fun phoneVerdictMerged(ctx: Context, appId: String,
                           fleets: List<PcFleet>,
                           install: PhoneInstall?,
                           fallbackApp: FleetApp? = null,
                           refresh: String =
                               "not-evaluated")
        : PhoneMergeResult {
        val store = Store(ctx)
        val now = System.currentTimeMillis() / 1000
        val entries = fleets.mapNotNull { f ->
            val app = f.catalog?.apps
                ?.firstOrNull { it.id == appId }
                ?: return@mapNotNull null
            PhoneEntry(f.pcName, app, f.catalog,
                fetchedAtMs = f.fetchedAtMs,
                fromCache = f.fromCache,
                reachable = !f.fromCache &&
                    f.error == null && !f.pending)
        }.ifEmpty {
            fallbackApp?.let {
                listOf(PhoneEntry("none", it, null,
                    reachable = false)) }
                ?: emptyList()
        }
        val result = mergePhoneVerdictPure(
            appId, entries, install, now,
            companionFingerprint = store.get(
                "update_installed_fingerprint"),
            companionFingerprintSource = store.get(
                "update_installed_fingerprint_source"),
            companionBuildStamp =
                BuildConfig.BUILD_STAMP,
            installedVersionOverride =
                if (appId == "companion")
                    Updater.VERSION else null)
        val line = phoneMergeLine(result)
        // Transition-only (see
        // phoneMergeTransitionKey): chosen-PC flaps
        // and candidate/age churn do not re-log an
        // unchanged final verdict.
        val key = phoneMergeTransitionKey(result, install)
        synchronized(phoneMergeLogged) {
            if (phoneMergeLogged[appId] != key) {
                phoneMergeLogged[appId] = key
                DiagLog.log(ctx, line)
                phoneMergeDiscrepancyLine(result)?.let {
                    DiagLog.log(ctx, it) }
                result.app?.let { app ->
                    // The chosen verdict line shares the
                    // per-computer dedupe map: settle
                    // already logged this exact verdict
                    // for the chosen computer, so do not
                    // log it a second time as the merge
                    // copy (and vice versa).
                    val vKey = phoneVerdictTransitionKey(
                        app, install, result.verdict)
                    val mapKey = "$appId|" +
                        (result.chosenPc ?: "none")
                    val first = synchronized(
                        phoneVerdictLogged) {
                        if (phoneVerdictLogged[mapKey]
                                == vKey) false
                        else {
                            phoneVerdictLogged[mapKey] =
                                vKey
                            true
                        }
                    }
                    if (first) DiagLog.log(ctx,
                        phoneVerdictLine(
                            app, result.catalog, install,
                            result.verdict,
                            result.chosenPc ?: "none",
                            now, refresh) +
                            " merge_chosen_pc=" +
                            "${result.chosenPc ?: "none"}" +
                            " merge_disagreement=" +
                            "${result.disagreement}")
                }
            }
        }
        // Patch blank despite catalog fields present:
        // name it once per change, never silently.
        val fieldsPresent = entries.any {
            phonePatchFieldsPresent(it.app) }
        if (result.patchEpoch == null &&
            fieldsPresent) {
            val blankKey = entries.joinToString(",") {
                "${it.pcName}:" +
                    "${it.app.androidPatchAt}:" +
                    "${it.app.androidFingerprint}:" +
                    it.app.androidVariants.size
                        .toString() }
            synchronized(phonePatchBlankLogged) {
                if (phonePatchBlankLogged[appId] !=
                        blankKey) {
                    phonePatchBlankLogged[appId] =
                        blankKey
                    DiagLog.log(ctx,
                        "fleet phone patch app=$appId " +
                            "patch=blank-despite-fields " +
                            "chosen_pc=" +
                            "${result.chosenPc} " +
                            "fields=[" + entries
                                .joinToString(";") {
                                    "${it.pcName}:" +
                                    "android_patch_at=" +
                                    "${it.app.androidPatchAt}" +
                                    ":fingerprint=" +
                                    "${it.app.androidFingerprint != null}" +
                                    ":variants=" +
                                    "${it.app.androidVariants.size}" } +
                            "]")
                }
            }
        }
        return result
    }

    /** Companion verdict (older callers): same generic
     *  path, install snapshot detected without hashing
     *  (composition-safe); the tile passes its async
     *  snapshot through phoneVerdictFor instead. */
    fun companionVerdictFor(ctx: Context,
                            app: FleetApp,
                            catalog: Catalog? = null)
        : OwnVerdict = phoneVerdictFor(ctx, app, catalog,
            detectPhoneApp(ctx, app))

    /** Package snapshot only — no file hashing, safe
     *  on composition. digestPending is set when the
     *  app is installed so verdicts say pending until
     *  phoneInstallWithDigest lands. */
    fun detectPhoneApp(ctx: Context, app: FleetApp)
        : PhoneInstall? {
        val pkg = phoneWeb(app)?.androidPackage
            ?: return null
        return try {
            val pm = ctx.packageManager
            val info = if (android.os.Build.VERSION
                    .SDK_INT >= 33)
                pm.getPackageInfo(pkg,
                    android.content.pm.PackageManager
                        .PackageInfoFlags.of(0))
            else @Suppress("DEPRECATION")
                pm.getPackageInfo(pkg, 0)
            val paths = listOfNotNull(
                info.applicationInfo?.sourceDir) +
                (info.applicationInfo?.splitSourceDirs
                    ?.toList() ?: emptyList())
            PhoneInstall(pkg, true, info.versionName,
                if (android.os.Build.VERSION.SDK_INT >= 28)
                    info.longVersionCode
                else @Suppress("DEPRECATION")
                    info.versionCode.toLong(),
                pm.getLaunchIntentForPackage(pkg) != null,
                lastUpdateTimeMs =
                    info.lastUpdateTime.takeIf { it > 0 },
                apkPaths = paths,
                digestPending = paths.isNotEmpty())
        } catch (e: Exception) {
            PhoneInstall(pkg, false, null, null, false)
        }
    }

    // Installed-APK digest cache: memory + Store,
    // keyed by path|size|mtime|versionCode per file,
    // so a 60 MB hash runs once per install, off the
    // main thread, and never on recomposition.
    private val apkDigestMem =
        java.util.concurrent.ConcurrentHashMap<
            String, String>()
    private val apkHashLogged = mutableSetOf<String>()

    /** SHA-256 of the installed APK file(s). Blocking —
     *  call off the main thread. Split APKs hash as
     *  one stream in path order (sourceDir first);
     *  that digest will not match a single-APK catalog
     *  digest, which the verdict reads honestly as
     *  variant-or-ahead, never owed on that alone. */
    private val apkHashLocks =
        java.util.concurrent.ConcurrentHashMap<String, Any>()

    fun phoneInstallWithDigest(ctx: Context,
                               app: FleetApp)
        : PhoneInstall? {
        // One hash per app at a time: Copy-all pre-warm
        // and the phone section coalesce instead of
        // hashing the same 60 MB APK twice.
        val lock = apkHashLocks.getOrPut(app.id) { Any() }
        return synchronized(lock) {
            phoneInstallWithDigestLocked(ctx, app)
        }
    }

    private fun phoneInstallWithDigestLocked(
        ctx: Context, app: FleetApp): PhoneInstall? {
        val base = detectPhoneApp(ctx, app) ?: return null
        if (!base.installed || base.apkPaths.isEmpty())
            return base.copy(digestPending = false)
        val files = base.apkPaths.map { File(it) }
        val keyParts = files.map {
            "${it.absolutePath}|${it.length()}|" +
                "${it.lastModified()}" }
        val cacheKey = (keyParts +
            "code=${base.versionCode}").joinToString(";")
        val storeKey = "apk_digest_${app.id}"
        val started = System.currentTimeMillis()
        var source = "hashed"
        var digest = apkDigestMem[cacheKey]
        if (digest != null) source = "memory-cache"
        if (digest == null) {
            val stored = Store(ctx).get(storeKey)
                ?.split("|", limit = 2)
            if (stored != null && stored.size == 2 &&
                stored[0] == cacheKey &&
                digestHex(stored[1]) != null) {
                digest = digestHex(stored[1])
                source = "store-cache"
                apkDigestMem[cacheKey] = digest!!
            }
        }
        if (digest == null) {
            digest = try {
                val md = MessageDigest
                    .getInstance("SHA-256")
                val buf = ByteArray(64 * 1024)
                for (f in files) {
                    f.inputStream().use { input ->
                        while (true) {
                            val n = input.read(buf)
                            if (n < 0) break
                            md.update(buf, 0, n)
                        }
                    }
                }
                md.digest().joinToString("") {
                    "%02x".format(it) }
            } catch (e: Exception) {
                DiagLog.log(ctx, "fleet phone digest " +
                    "app=${app.id} FAILED " +
                    "(${e.javaClass.simpleName}) — " +
                    "verdict stays unproven")
                return base.copy(digestPending = false,
                    apkDigestSource = "hash-failed")
            }
            apkDigestMem[cacheKey] = digest
            Store(ctx).put(storeKey, "$cacheKey|$digest")
        }
        val ms = System.currentTimeMillis() - started
        val hit = source != "hashed"
        val logKey = "${app.id}|${digest.take(12)}|$source"
        synchronized(apkHashLogged) {
            if (apkHashLogged.add(logKey))
                DiagLog.log(ctx, "fleet phone digest " +
                    "app=${app.id} digest=" +
                    "${digest.take(12)} source=$source " +
                    "cache_hit=$hit hash_ms=$ms " +
                    "files=${files.size} bytes=" +
                    "${files.sumOf { it.length() }} " +
                    "version=${base.versionName} " +
                    "build=${base.versionCode}")
        }
        return base.copy(apkDigest = digest,
            apkDigestSource = source, apkHashMs = ms,
            apkHashCacheHit = hit, digestPending = false)
    }

    /** Stale-catalog summary for one computer (pure):
     *  every app whose per-app verification is older
     *  than the freshness line or absent, named. Always
     *  emitted at settle so a clean log proves the
     *  check ran. */
    fun staleCatalogSummary(pcName: String,
                            c: Catalog,
                            nowEpochSecs: Long): String {
        val stale = mutableListOf<String>()
        var fresh = 0
        for (app in c.apps) {
            val feedAt = app.catalogFeedAt
                ?: c.catalogFeedAt
            if (catalogVerifiedFresh(
                    app.catalogVerifiedAt, feedAt,
                    nowEpochSecs)) fresh++
            else {
                val age = catalogVerifiedAgeSecs(
                    app.catalogVerifiedAt, feedAt,
                    nowEpochSecs)
                stale += "${app.id}:" +
                    (age?.let { "${it}s" } ?: "unknown")
            }
        }
        return "fleet stale-catalog $pcName " +
            "verified_fresh=$fresh/${c.apps.size} " +
            "threshold_s=$PHONE_CATALOG_FRESH_SECS " +
            "catalog_age_s=" +
            "${c.catalogAgeSecs ?: "unknown"} " +
            "catalog_stale=${c.catalogStale} " +
            "stale_or_unknown=" +
            stale.joinToString(",").ifEmpty { "none" }
    }

    /** Phone-vs-catalog discrepancy lines for one
     *  computer (pure): equal version but verdict not
     *  Current, digest mismatch, or stale verification
     *  behind a Current-looking version pair. */
    fun phoneDiscrepancyLines(
        pcName: String, c: Catalog,
        installs: Map<String, PhoneInstall?>,
        verdicts: Map<String, OwnVerdict>,
        nowEpochSecs: Long,
    ): List<String> {
        val out = mutableListOf<String>()
        for (app in c.apps) {
            if (phoneWeb(app)?.androidPackage == null)
                continue
            val verdict = verdicts[app.id] ?: continue
            val install = installs[app.id]
            val reasons = mutableListOf<String>()
            val equalVersion =
                install?.installed == true &&
                    install.versionName != null &&
                    install.versionName ==
                        app.latestVersion
            val own = digestHex(install?.apkDigest)
            val cat = androidCatalogDigest(app)
            // A matched Android variant IS the installed
            // asset: its digest differing from the single
            // catalog digest (another variant) is not a
            // discrepancy. Same for a version-older/ahead
            // install, where digests differ by design.
            val variantMatched =
                verdict.variantName != null ||
                    matchedVariant(app.androidVariants,
                        own) != null
            if (equalVersion && !variantMatched &&
                own != null && cat != null && own != cat)
                reasons += "digest-differs"
            // Stale verification only matters when it is
            // what blocks an equal-version Current; a
            // not-installed / version-older tile with an
            // old verification stamp is not a mismatch.
            if (equalVersion &&
                verdict.verdict != "Current" &&
                !catalogVerifiedFresh(
                    app.catalogVerifiedAt,
                    app.catalogFeedAt ?: c.catalogFeedAt,
                    nowEpochSecs))
                reasons += "verified-stale-or-unknown"
            if (equalVersion &&
                verdict.verdict != "Current" &&
                reasons.isEmpty())
                reasons += "equal-version-not-current"
            // Latest-filled annotates, never earns a
            // line on its own (designed merge).
            if (reasons.isEmpty()) continue
            if (app.latestFromOtherPc)
                reasons += "latest-filled-from-other-pc"
            if (variantMatched)
                reasons += "variant-matched"
            out += "fleet phone discrepancy $pcName " +
                phoneVerdictLine(app, c, install,
                    verdict, pcName, nowEpochSecs,
                    "settle-check") +
                " discrepancy=" +
                reasons.joinToString(",")
        }
        return out
    }

    /** Phone section for Copy-all-logs: package,
     *  version, build, digest identity, verdict +
     *  reason vs catalog, per phone app. Blocking
     *  (hashing is cached); call off the main thread. */
    fun phoneSection(ctx: Context,
                     catalogs: List<Catalog>): String =
        phoneSectionMerged(ctx, catalogs.map {
            PcFleet(it.computer, it) })

    /** Phone section from per-computer fleets: the
     *  verdict is the device-global merge across all
     *  computers (freshest verified wins), with the
     *  merge line, variant match, and patch
     *  epoch/source named per app. */
    fun phoneSectionMerged(ctx: Context,
                           fleets: List<PcFleet>)
        : String {
        val rows = listOf(
            "companion" to "Homestead Companion",
            "toolbox" to "Toolbox",
            "photocraft" to "PhotoCraft",
            "lumpiacraft" to "Lumpiacraft")
        val now = System.currentTimeMillis() / 1000
        return buildString {
            append("phone fleet apps (this phone; " +
                "<queries> packages only; verdicts " +
                "merged across computers, freshest " +
                "verified wins)")
            for ((id, label) in rows) {
                val fallback = FleetApp(
                    id = id, label = label,
                    logState = "phone_web_only",
                    installed = null,
                    installedVersion = null,
                    latestVersion = null,
                    patchAt = null,
                    lastUpdatedAt = null,
                    updateState = null)
                val install =
                    phoneInstallWithDigest(ctx, fallback)
                val merge = phoneVerdictMerged(ctx, id,
                    fleets, install,
                    fallbackApp = fallback,
                    refresh = "copy-all-check")
                val entry = merge.app ?: fallback
                val verdict = merge.verdict
                append("\n$id: package=" +
                    "${install?.packageName ?: "none (web)"} " +
                    "installed=${install?.installed ?: false} " +
                    "version=${install?.versionName ?: "—"} " +
                    "build=${install?.versionCode ?: "—"} " +
                    "latest=${entry.latestVersion
                        ?: "unknown"} " +
                    "verdict=${verdict.verdict} " +
                    "reason=${verdict.reason} " +
                    "chosen_pc=${merge.chosenPc ?: "none"} " +
                    "verified_age_s=" +
                    "${merge.verifiedAgeSecs ?: "unknown"} " +
                    "variant_matched=" +
                    "${verdict.variantName ?: "none"} " +
                    "variants=${entry.androidVariants.size} " +
                    "patch_epoch=" +
                    "${merge.patchEpoch ?: "unknown"} " +
                    "patch_source=${merge.patchSource} " +
                    "updated_epoch=" +
                    "${install?.lastUpdateTimeMs
                        ?.div(1000) ?: "unknown"} " +
                    "disagreement=${merge.disagreement} " +
                    "launchable=${install?.launchable ?: false}")
                append("\n  " + phoneMergeLine(merge))
                phoneMergeDiscrepancyLine(merge)?.let {
                    append("\n  $it") }
                append("\n  " + phoneVerdictLine(entry,
                    merge.catalog, install, verdict,
                    merge.chosenPc ?: "none", now,
                    "copy-all-check"))
                if (id == "companion") append(
                    "\n  build_stamp=" +
                        "${BuildConfig.BUILD_STAMP}")
                if (id == "lumpiacraft") append(
                    "\n  note=web shortcut not detectable " +
                        "without broad launcher access")
            }
            for (f in fleets) {
                val c = f.catalog ?: continue
                append("\n" + staleCatalogSummary(
                    f.pcName, c, now))
            }
        }
    }

    // ---- tile icons (broker-served, phone-cached) ----

    private val iconMem = mutableMapOf<String, Bitmap>()
    // Icons proven absent/unreachable this session, by
    // pc|app|fingerprint: a refresh must not re-climb the
    // route ladder for every tile that has no icon.
    // Negative cache with expiry, persisted on disk:
    // session-only misses re-fetched (and re-logged) on
    // every app start — 42 icon lines in errors_recent
    // (field 2026-12-31). A miss now backs off for
    // ICON_MISS_TTL_MS; a changed fingerprint is a new
    // key and retries at once.
    private val iconMiss = mutableMapOf<String, Long>()
    private var iconMissLoaded = false
    private val iconMissLoggedPcs = mutableSetOf<String>()

    const val ICON_MISS_TTL_MS = 6L * 60 * 60 * 1000

    /** Negative-cache verdict (pure): retry only once
     *  the recorded expiry has passed. */
    fun iconMissActive(expiryMs: Long?, nowMs: Long): Boolean =
        expiryMs != null && nowMs < expiryMs

    /** One summary line per computer per session (pure
     *  wording): a missing tile icon is decoration, so
     *  the line carries no error/failed wording for the
     *  health line to count. */
    fun iconMissLogLine(pcName: String, appId: String,
                        status: Int?): String =
        "fleet icons $pcName: tile icon not cached there " +
            "(first: $appId" +
            (status?.let { ", status $it" } ?: "") +
            ") — initial-letter tiles, backed off " +
            "${ICON_MISS_TTL_MS / 3600000}h, further " +
            "misses on this computer not logged"

    private fun iconMissFile(ctx: Context): File =
        File(File(ctx.cacheDir, "fleet-icons"), "misses.txt")

    private fun iconMissLoad(ctx: Context) {
        synchronized(iconMiss) {
            if (iconMissLoaded) return
            iconMissLoaded = true
            try {
                val f = iconMissFile(ctx)
                if (f.isFile) for (line in f.readLines()) {
                    val parts = line.split("\t")
                    val expiry = parts.getOrNull(1)
                        ?.toLongOrNull() ?: continue
                    if (parts[0].isNotEmpty())
                        iconMiss[parts[0]] = expiry
                }
            } catch (_: Exception) {}
        }
    }

    private fun iconMissRecord(ctx: Context, pc: PairedPc,
                               app: FleetApp, key: String,
                               status: Int?) {
        val now = System.currentTimeMillis()
        val firstForPc: Boolean
        synchronized(iconMiss) {
            iconMiss[key] = now + ICON_MISS_TTL_MS
            // Prune expired entries so the file stays small.
            iconMiss.entries.removeAll { it.value <= now }
            firstForPc = iconMissLoggedPcs.add(pc.id)
            try {
                val f = iconMissFile(ctx)
                f.parentFile?.mkdirs()
                f.writeText(iconMiss.entries.joinToString("\n") {
                    "${it.key}\t${it.value}" })
            } catch (_: Exception) {}
        }
        if (firstForPc) DiagLog.log(ctx,
            iconMissLogLine(pc.name, app.id, status))
    }

    private fun iconMissed(ctx: Context, key: String): Boolean {
        iconMissLoad(ctx)
        return synchronized(iconMiss) {
            iconMissActive(iconMiss[key],
                System.currentTimeMillis()) }
    }
    // One network fetch per icon at a time; duplicate
    // tiles (grid + expanded card) share the result.
    private val iconInFlight =
        java.util.concurrent.ConcurrentHashMap<String, Any>()

    private fun iconKey(pc: PairedPc, app: FleetApp): String? =
        app.iconFingerprint?.let { "${pc.id}|${app.id}|$it" }

    private fun iconFile(ctx: Context, key: String): File =
        File(File(ctx.cacheDir, "fleet-icons"),
            key.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".png")

    /** Memory/disk icon only — no network. Lets tiles
     *  render their real icon in the first frame instead
     *  of flashing the initial tile while a thread loads. */
    fun iconCached(ctx: Context, pc: PairedPc,
                   app: FleetApp): Bitmap? {
        val key = iconKey(pc, app) ?: return null
        synchronized(iconMem) { iconMem[key]?.let { return it } }
        val file = iconFile(ctx, key)
        if (!file.isFile || file.length() == 0L) return null
        val bmp = try {
            val bytes = file.readBytes()
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
        } catch (e: Exception) { null } ?: return null
        synchronized(iconMem) { iconMem[key] = bmp }
        return bmp
    }

    /** Real app icon from the computer's Launching
     *  Reality icon cache, cached on the phone by the
     *  catalog fingerprint so repeat opens fetch nothing.
     *  Null = no icon cached there (initial tile instead);
     *  never throws. Blocking. */
    fun icon(ctx: Context, pc: PairedPc, app: FleetApp): Bitmap? {
        val key = iconKey(pc, app) ?: return null
        iconCached(ctx, pc, app)?.let { return it }
        if (iconMissed(ctx, key)) return null
        val lock = iconInFlight.getOrPut(key) { Any() }
        synchronized(lock) {
            // Another tile may have fetched it while we waited.
            iconCached(ctx, pc, app)?.let { return it }
            if (iconMissed(ctx, key)) return null
            return iconFetch(ctx, pc, app, key)
        }
    }

    private fun iconFetch(ctx: Context, pc: PairedPc,
                          app: FleetApp, key: String): Bitmap? {
        val dir = File(ctx.cacheDir, "fleet-icons")
        val file = iconFile(ctx, key)
        val bytes = try {
            run {
                // Short timeout: an icon is decoration, and
                // the route was just proven by the catalog
                // fetch — never hold a tile (or the per-PC
                // route lock) for a full ladder climb.
                val iconTimeout = fleetTimeoutMs(
                    Power.lastRouteLabel(pc))
                val o = Power.call(ctx, "GET",
                    "/power/lr-icon?app=${app.id}",
                    timeoutMs = iconTimeout,
                    pc = pc, body = peerBody(),
                    ladderCapMs =
                        fleetLadderCapMs(iconTimeout))
                val b64 = str(o, "icon_png_b64") ?: run {
                    iconMissRecord(ctx, pc, app, key, null)
                    return null
                }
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
            // 404 icon_not_found and transport trouble
            // alike: back off, one summary line per
            // computer, no per-tile error spam.
            iconMissRecord(ctx, pc, app, key,
                (e as? ApiException)?.status)
            return null
        }
        val bmp = BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
            ?: return null
        synchronized(iconMem) { iconMem[key] = bmp }
        return bmp
    }

    // ---- refresh speed: timeouts, cache, merge ----

    /** Catalog timeout by route knowledge (pure). A route
     *  that already answered this session goes first in
     *  the ladder, so fleet data needs only a short wait;
     *  an unknown route still gets room to climb. Either
     *  way the old flat 15 s (40 s ladder budget) is gone:
     *  a dead computer must not hold the tab hostage, and
     *  progressive rendering means it no longer blocks
     *  the computers that did answer. */
    fun fleetTimeoutMs(knownRoute: String?): Int =
        if (knownRoute != null) 6_000 else 12_000

    /** Whole-ladder cap for a catalog fetch (pure):
     *  an awake LAN/Mapped computer answers in under a
     *  second, so the catalog ladder gets the caller
     *  timeout plus 3 s for extra rungs, hard-capped
     *  at 15 s — never the manual timeout+25 s that
     *  let an Apps fetch run 51 s (2026-12-30). Manual
     *  actions and Test routes keep their budgets. */
    fun fleetLadderCapMs(timeoutMs: Int): Long =
        minOf(timeoutMs.toLong() + 3_000L, 15_000L)

    /** "cached copy, 5m old" wording (pure): cached
     *  data is always labeled with its age. */
    fun cachedLabel(fetchedAtMs: Long?, nowMs: Long): String =
        if (fetchedAtMs == null) "cached copy, age unknown"
        else "cached copy, " +
            ageLabel(((nowMs - fetchedAtMs) / 1000)
                .coerceAtLeast(0))

    /** Merge one computer's refresh result over what is
     *  on screen (pure). A failed refresh never blanks a
     *  cached catalog: the cache stays, labeled, with the
     *  failure named beside it. */
    fun mergeFleetResult(existing: PcFleet?,
                         incoming: PcFleet): PcFleet =
        if (incoming.catalog != null) incoming
        else if (existing?.catalog != null)
            existing.copy(error = incoming.error,
                pending = false)
        else incoming

    /** Catalog re-check threshold: the desktop marks a
     *  catalog stale past one hour (or when its age is
     *  unknown / LR names a stale reason); Companion uses
     *  the same line to decide whether opening Apps or
     *  pulling down should ask Launching Reality to
     *  re-check, instead of a manual Refresh catalog
     *  button. A fresh catalog is left alone so tab opens
     *  do not burn GitHub rate limit, and a catalog LR
     *  already says is rate-limited is not asked again
     *  until that window passes. Pure. */
    const val CATALOG_RECHECK_AGE_SECS = 3600L

    data class CatalogRecheck(val ask: Boolean,
                              val reason: String)

    fun catalogRecheck(c: Catalog?,
                       nowMs: Long,
                       companionRefresh: Boolean = false,
                       phoneRefreshApps: List<String> =
                           emptyList())
        : CatalogRecheck {
        if (c == null)
            return CatalogRecheck(false, "unreachable")
        if (!c.lrInstalled)
            return CatalogRecheck(false, "lr-not-installed")
        val rateUntilMs = c.rateLimitUntil?.toLongOrNull()
            ?.let { if (it > 1_000_000_000_000L) it
                    else it * 1000 }
        if (rateUntilMs != null && rateUntilMs > nowMs)
            return CatalogRecheck(false, "rate-limited")
        // Companion's own digest differs from a catalog
        // that may lag this phone: re-check even when
        // the catalog is otherwise fresh, so the tile
        // heals to digest-match instead of owing (or
        // sitting Unknown) on stale knowledge. The
        // caller throttles asks per digest pair.
        if (phoneRefreshApps.isNotEmpty())
            return CatalogRecheck(true,
                "phone-verdict-recheck:" +
                    phoneRefreshApps.joinToString(","))
        if (companionRefresh)
            return CatalogRecheck(true,
                "companion-digest-differs")
        val age = c.catalogAgeSecs
        return when {
            age == null -> CatalogRecheck(true,
                "catalog-age-unknown")
            age > CATALOG_RECHECK_AGE_SECS ->
                CatalogRecheck(true,
                    "catalog-age-over-threshold")
            c.catalogStale -> CatalogRecheck(true,
                "catalog-stale")
            else -> CatalogRecheck(false, "catalog-fresh")
        }
    }

    /** Per-computer verdict counts for one log line (pure),
     *  so a refresh log shows the outcome per computer
     *  without a screenshot of the tiles. */
    fun verdictSummary(c: Catalog?): String {
        if (c == null) return "verdict=unreachable"
        fun n(v: String) = c.apps.count { updateVerdict(it) == v }
        return "owed=${n("Update owed")} " +
            "current=${n("Current")} " +
            "unknown=${n("Unknown")} " +
            "not_installed=${n("Not installed")} " +
            "phone_web=${n("Phone/web only")} " +
            "crash=${c.apps.count { it.crashSuspected }}"
    }

    /** One-shot refresh signals (pull-down): the app shell
     *  mints a signal, the Apps tab claims it once. A tab
     *  remount (leaving and returning, a refreshTick bump)
     *  replays the same signal value into its effect, and
     *  the claim is what stops that replay from counting
     *  as a second pull. Process-wide, so values stay
     *  unique across activity recreations too. */
    object RefreshSignals {
        private val seq = java.util.concurrent.atomic
            .AtomicInteger(0)
        private val handled = mutableSetOf<Int>()
        fun next(): Int = seq.incrementAndGet()
        @Synchronized fun claim(signal: Int): Boolean {
            if (signal <= 0) return false
            handled.removeIf { it < signal - 64 }
            return handled.add(signal)
        }
    }

    // Last good catalog per computer, memory + disk, so
    // the Apps tab renders instantly and refreshes in
    // place. Raw broker JSON is stored with its fetch
    // stamp; parsing reuses parseCatalog unchanged.
    private val catalogMem =
        java.util.concurrent.ConcurrentHashMap<String, PcFleet>()

    private fun catalogCacheFile(ctx: Context, pcId: String): File =
        File(File(ctx.filesDir, "fleet-cache-v1"),
            pcId.replace(Regex("[^A-Za-z0-9._-]"), "_") + ".json")

    private fun saveCatalogCache(ctx: Context, pc: PairedPc,
                                 raw: JSONObject) {
        val now = System.currentTimeMillis()
        val fleet = PcFleet(pc.name,
            parseCatalog(raw, pc.name),
            fetchedAtMs = now, fromCache = false)
        catalogMem[pc.id] = fleet
        try {
            val file = catalogCacheFile(ctx, pc.id)
            file.parentFile?.mkdirs()
            file.writeText(JSONObject()
                .put("fetched_at_ms", now)
                .put("catalog", raw).toString())
        } catch (e: Exception) {
            DiagLog.log(ctx, "fleet cache ${pc.name}: " +
                "save failed (${e.message}) — memory only")
        }
    }

    /** Cached catalog for instant render, or null when
     *  this computer has never answered. Always flagged
     *  fromCache with its original fetch stamp. */
    fun cachedFleet(ctx: Context, pc: PairedPc): PcFleet? {
        catalogMem[pc.id]?.let {
            return it.copy(fromCache = true, pending = false) }
        val file = catalogCacheFile(ctx, pc.id)
        if (!file.isFile) return null
        return try {
            val o = JSONObject(file.readText())
            val fetchedAt = o.optLong("fetched_at_ms", 0L)
                .takeIf { it > 0 }
            val fleet = PcFleet(pc.name,
                parseCatalog(o.getJSONObject("catalog"),
                    pc.name),
                fetchedAtMs = fetchedAt, fromCache = true)
            catalogMem[pc.id] = fleet
            fleet
        } catch (e: Exception) {
            DiagLog.log(ctx, "fleet cache ${pc.name}: " +
                "unreadable (${e.message}) — ignoring")
            null
        }
    }

    // ---- broker calls (blocking) ----

    private fun peerBody(): JSONObject =
        JSONObject().put("_peer", Power.peerJson())

    fun catalog(ctx: Context, pc: PairedPc,
                timeoutOverrideMs: Int? = null,
                ladderCapOverrideMs: Long? = null): Catalog {
        try {
            val timeout = timeoutOverrideMs ?: fleetTimeoutMs(
                Power.lastRouteLabel(pc))
            val o = Power.call(ctx, "GET",
                "/power/logs?catalog=1",
                timeoutMs = timeout,
                pc = pc, body = peerBody(),
                ladderCapMs = ladderCapOverrideMs
                    ?: fleetLadderCapMs(timeout))
            saveCatalogCache(ctx, pc, o)
            val result = parseCatalog(o, pc.name)
            val downloadPaths = result.apps
                .mapNotNull { a -> a.downloadPath
                    ?.let { "${a.id}=$it" } }
            DiagLog.log(ctx, "fleet catalog ${pc.name}: " +
                "apps=${result.apps.size} " +
                "lr_installed=${result.lrInstalled} " +
                "lr_version=${result.lrVersion ?: "unknown"} " +
                "stale=${result.lrStale} " +
                "catalog_stale=${result.catalogStale}" +
                (if (downloadPaths.isEmpty()) ""
                 else " download_path[" +
                     downloadPaths.joinToString("; ") +
                     "]") + "; " +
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
            val timeout = fleetTimeoutMs(
                Power.lastRouteLabel(pc))
            val o = Power.call(ctx, "GET", "/power/lr-state",
                timeoutMs = timeout,
                pc = pc, body = peerBody(),
                ladderCapMs = fleetLadderCapMs(timeout))
            saveCatalogCache(ctx, pc, o)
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
                lines: Int = 300, offset: Long? = null,
                timeoutMs: Int = 20000,
                ladderCapMs: Long? = null,
                parallelReadOnly: Boolean = false)
        : AppLogs {
        val bounded = lines.coerceIn(1, 1000)
        val path = "/power/logs?app=${app.id}&lines=$bounded" +
            "&gzip=1" + (offset?.let { "&offset=$it" } ?: "")
        try {
            val o = Power.call(ctx, "GET", path,
                timeoutMs = timeoutMs, pc = pc,
                body = peerBody(),
                ladderCapMs = ladderCapMs,
                parallelReadOnly = parallelReadOnly)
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
                logSource = str(o, "log_source"),
                logMtime = epochOrNull(o, "log_mtime"),
                logAgeSecs = longOrNull(o, "log_age_secs"),
                logStale = boolOrNull(o, "log_stale"),
                downloadPath = str(o, "download_path"),
            )
            DiagLog.log(ctx, "fleet logs ${pc.name}/${app.id}: " +
                "fetched ${result.linesReturned}/" +
                "${result.totalLines} lines " +
                "installed=${result.installedVersion ?: "unknown"} " +
                "latest=${result.latestVersion ?: "unknown"} " +
                "log_source=${logSourceBundleValue(result.logSource)} " +
                "log_mtime_epoch=${result.logMtime ?: "unknown"} " +
                "log_age_s=${result.logAgeSecs ?: "unknown"} " +
                "log_stale=${result.logStale ?: "unknown"} " +
                "download_path=" +
                "${downloadPathBundleValue(result.downloadPath)}; " +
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

    // uac_needed/needs_uac stay terminal only so a result
    // from an older Launching Reality still unlocks the
    // button; current versions raise UAC on the target
    // desktop and report landed/failed instead.
    val terminalStates = setOf(
        "done", "ok", "success", "succeeded", "landed",
        "failed", "error", "uac_needed", "needs_uac",
        "cancelled", "canceled", "unknown")

    /** How long to poll one action to terminal (pure).
     *  Install-class actions can wait on administrator
     *  approval on the target desktop, then download and
     *  install — the old flat 180s gave up mid-approval
     *  and unlocked the button while work continued. */
    fun actionTimeoutMs(action: String): Long =
        when (action.lowercase()) {
            "force", "update", "install", "update-all",
            "rollback", "uninstall", "reinstall",
            "check-updates" -> 1_200_000
            else -> 300_000
        }

    /** The one primary action on a tile (pure); the rest
     *  live in the overflow panel. Install when absent,
     *  Update when owed, Open when installed/current,
     *  null for phone/web (its panel has the links). */
    fun primaryAction(app: FleetApp): String? = when {
        app.platformSupported == false -> null
        app.logState == "phone_web_only" -> null
        // LR explicitly says not installed (a leftover
        // log alone must not hide Install).
        app.installed == false ||
            presenceVerdict(app) == false -> "install"
        updateVerdict(app) == "Update owed" -> "update"
        presenceVerdict(app) == true -> "open"
        else -> null
    }

    fun isTerminal(state: String): Boolean =
        state.lowercase() in terminalStates

    /** Poll one action to a terminal state (bounded).
     *  Returns the last status seen; progress callback
     *  fires on each poll for the UI list. */
    fun awaitAction(ctx: Context, pc: PairedPc, id: String,
                    timeoutMs: Long = 300_000,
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

    /** Copy-all budgets (pure-tested): computers run
     *  in parallel under one per-computer deadline;
     *  every network call inside carries the fleet
     *  ladder cap (15 s max) further bounded by the
     *  time left, so an asleep/off computer costs one
     *  ladder climb (~15 s), never a hang, and the
     *  whole bundle is produced inside the total
     *  budget plus assembly/delivery. */
    const val COPY_ALL_PC_BUDGET_MS = 60_000L
    const val COPY_ALL_PHONE_BUDGET_MS = 15_000L
    // Gentle bounded parallelism: at most this many
    // app-log sections fetch at once per computer
    // (Routes enforces the same cap on the wire).
    // A busy desktop (streaming/game) is never hit
    // with a dozen simultaneous log reads.
    const val COPY_ALL_SECTION_CONCURRENCY = 3

    fun copyAllRemainingMs(deadlineMs: Long,
                           nowMs: Long): Long =
        (deadlineMs - nowMs).coerceAtLeast(0)

    /** Per-call timeout inside Copy-all (pure): the
     *  fleet timeout, never past the budget left. */
    fun copyAllCallTimeoutMs(remainingMs: Long,
                             knownRoute: String?): Int =
        minOf(fleetTimeoutMs(knownRoute).toLong(),
            remainingMs.coerceAtLeast(1))
            .toInt().coerceAtLeast(1)

    /** Per-call ladder cap inside Copy-all (pure). */
    fun copyAllLadderCapMs(remainingMs: Long,
                           knownRoute: String?): Long =
        minOf(fleetLadderCapMs(
                fleetTimeoutMs(knownRoute)),
            remainingMs.coerceAtLeast(1))

    /** One computer's Copy-all outcome for the
     *  manifest: outcome, timing, last proof age. */
    data class CopyAllComputer(
        val name: String, val outcome: String,
        val elapsedMs: Long,
        val proofAgeSecs: Long?,
        val sections: Int, val included: Int,
        val missing: Int, val failed: Int,
    )

    fun copyAllComputerLine(c: CopyAllComputer): String =
        "manifest computer ${c.name}: " +
            "outcome=${c.outcome} " +
            "elapsed_ms=${c.elapsedMs} " +
            "last_proof_age_s=" +
            "${c.proofAgeSecs ?: "unknown"} " +
            "sections=${c.sections} " +
            "included=${c.included} " +
            "missing=${c.missing} failed=${c.failed}"

    /** Bundle manifest + per-computer outcome/timing
     *  lines (pure). Reconcile stays in the first
     *  line so logs can carry it verbatim. */
    fun copyAllManifest(sections: List<BundleSection>,
                        expected: Int,
                        computers: List<CopyAllComputer>,
                        totalElapsedMs: Long): String =
        bundleManifest(sections, expected) +
            "\nmanifest timing: total_elapsed_ms=" +
                "$totalElapsedMs pc_budget_ms=" +
                "$COPY_ALL_PC_BUDGET_MS " +
                "section_concurrency_per_pc=" +
                "$COPY_ALL_SECTION_CONCURRENCY" +
            computers.joinToString("") {
                "\n" + copyAllComputerLine(it) }

    private data class PcSections(
        val sections: List<BundleSection>,
        val catalog: Catalog?,
        val outcome: String = "ok",
        val elapsedMs: Long = 0)

    /** Explicit placeholder sections for a computer that
     *  could not be cataloged: inventory failed + every
     *  expected app missing with the reason. Nothing is
     *  silently omitted. [homestead] optionally carries
     *  the old-desktop Homestead-log fallback result. */
    private fun unreachableSections(pc: PairedPc,
                                    reason: String,
                                    homestead: BundleSection?
                                        = null,
                                    // Short per-section
                                    // reason; the full
                                    // error lives once,
                                    // on the inventory
                                    // section (field
                                    // 2026-12-31: 13 copies
                                    // bloated the bundle).
                                    shortReason: String =
                                        "computer unreachable " +
                                        "— asleep, off, or " +
                                        "no direct route " +
                                        "(full error in " +
                                        "version inventory)")
        : List<BundleSection> {
        val sections = mutableListOf<BundleSection>()
        sections += BundleSection(
            "${pc.name} — version inventory", null,
            reason, status = "failed", reason = reason,
            group = pc.name)
        for ((id, label) in EXPECTED_FLEET_APPS) {
            if (id == "homestead" && homestead != null) {
                sections += homestead
                continue
            }
            sections += BundleSection(
                "$label logs — ${pc.name}",
                "(not fetched — $shortReason)",
                status = "missing",
                reason = shortReason,
                group = pc.name)
        }
        return sections
    }

    /** Sections for one computer under a deadline:
     *  inventory + one section per expected app
     *  (catalog apps union the canonical 12);
     *  missing/phone-only/not-installed apps are
     *  explicit placeholders, failures named per
     *  section. An unreachable computer (asleep/off/
     *  no route) gets ONE ladder-capped catalog climb
     *  and named missing sections — the old-desktop
     *  fallback only runs when the computer answered
     *  (HTTP status present), never as a second climb
     *  against a sleeping machine. */
    private fun pcSections(ctx: Context, pc: PairedPc,
                           deadlineMs: Long)
        : PcSections {
        val started = System.currentTimeMillis()
        fun elapsed() =
            System.currentTimeMillis() - started
        // Catalog bounded by the per-computer deadline
        // too (2027-01-01: BOSS MAC elapsed 70 s against
        // the 60 s budget — the catalog call carried no
        // deadline at all, and lock queueing was in no
        // budget; Routes now charges queueing to the cap).
        val catalog = try {
            val remaining = copyAllRemainingMs(
                deadlineMs, System.currentTimeMillis())
            if (remaining <= 0) throw ApiException(
                "copy-all budget exhausted before catalog")
            val route = Power.lastRouteLabel(pc)
            catalog(ctx, pc,
                timeoutOverrideMs =
                    copyAllCallTimeoutMs(remaining, route),
                ladderCapOverrideMs =
                    copyAllLadderCapMs(remaining, route))
        } catch (e: Throwable) {
            val status = (e as? ApiException)?.status
            val proof = Power.proofAgeSecs(ctx, pc)
            val unreachable = unreachableLabel(
                pc.name, proof)
            val reason = (e.message ?: "unreachable") +
                " — $unreachable; elapsed_ms=" +
                "${elapsed()}"
            // Old-desktop fallback only when the
            // computer answered but has no catalog
            // endpoint (404): Homestead logs may still
            // answer there. Bounded by the same
            // deadline + fleet ladder cap.
            val homestead = if (status == null) null
            else try {
                val remaining = copyAllRemainingMs(
                    deadlineMs,
                    System.currentTimeMillis())
                if (remaining <= 0) throw ApiException(
                    "copy-all budget exhausted before " +
                        "fallback logs")
                val route = Power.lastRouteLabel(pc)
                val logs = Power.desktopLogs(ctx, pc,
                    lines = 120,
                    timeoutMs = copyAllCallTimeoutMs(
                        remaining, route),
                    ladderCapMs = copyAllLadderCapMs(
                        remaining, route))
                if (logs.text.isBlank()) BundleSection(
                    "Homestead logs — ${pc.name}",
                    "(log empty — 0 lines returned)",
                    status = "missing",
                    reason = "empty log",
                    group = pc.name,
                    sourceLines = logs.totalLines)
                else BundleSection(
                    "Homestead logs — ${pc.name}",
                    logs.text, group = pc.name,
                    sourceLines = logs.totalLines)
            } catch (e2: Throwable) {
                BundleSection(
                    "Homestead logs — ${pc.name}", null,
                    e2.message ?: "unreachable",
                    status = "failed",
                    reason = e2.message ?: "unreachable",
                    group = pc.name)
            }
            val sections = unreachableSections(pc,
                reason, homestead,
                shortReason = if (status == null)
                    "computer unreachable — asleep, off, " +
                        "or no direct route (full error " +
                        "in version inventory)"
                else "catalog failed — computer " +
                    "answered but sent no catalog " +
                    "(full error in version inventory)")
            logSectionCounts(ctx, pc.name, sections)
            DiagLog.log(ctx, "copy-all-logs: ${pc.name} " +
                "outcome=" +
                (if (status == null) "unreachable"
                    else "catalog-failed") +
                " elapsed_ms=${elapsed()} " +
                "last_proof_age_s=${proof ?: "unknown"} " +
                "status=${status ?: "none"} — $reason")
            return PcSections(sections, null,
                outcome = if (status == null)
                    "unreachable" else "catalog-failed",
                elapsedMs = elapsed())
        }
        val sections = mutableListOf<BundleSection>()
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
                    "log=${app.logState} " +
                    "log_source=" +
                    "${logSourceBundleValue(app.logSource)} " +
                    "log_mtime_epoch=" +
                    "${app.logMtime ?: "unknown"} " +
                    "log_age_s=" +
                    "${app.logAgeSecs ?: "unknown"} " +
                    "log_stale=" +
                    "${app.logStale ?: "unknown"} " +
                    "download_path=" +
                    "${downloadPathBundleValue(app.downloadPath)}" +
                    if (app.crashSuspected)
                        " CRASH-SUSPECTED" else "")
            }
        }
        val inventoryFull = inventory + "\n" +
            staleCatalogSummary(pc.name, catalog,
                System.currentTimeMillis() / 1000) +
            "\n" +
            discrepancySummary(pc.name, catalog) +
            discrepancyLines(pc.name, catalog)
                .joinToString("") { "\n$it" }
        sections += BundleSection(
            "${pc.name} — version inventory", inventoryFull,
            group = pc.name)
        val byId = catalog.apps.associateBy { it.id }
        // Canonical order first, then any catalog extras.
        val ordered = EXPECTED_FLEET_APPS.map { (id, label) ->
            byId[id] ?: FleetApp(
                id = id, label = label,
                logState = "not_in_catalog",
                installed = null, installedVersion = null,
                latestVersion = null, patchAt = null,
                lastUpdatedAt = null, updateState = null)
        } + catalog.apps.filter {
            it.id !in EXPECTED_FLEET_APPS.map { e -> e.first } }
        // Available sections fetch in parallel under a
        // gentle bound (COPY_ALL_SECTION_CONCURRENCY
        // per computer; Routes shares its route lock
        // only for these read-only log GETs). Order is
        // preserved; placeholders fill instantly; a
        // section that misses the deadline is named
        // missing, never silently dropped.
        val fetched = arrayOfNulls<BundleSection>(
            ordered.size)
        fun placeholder(app: FleetApp): BundleSection =
            when (app.logState) {
                "phone_web_only" -> BundleSection(
                    "${app.label} logs — ${pc.name}",
                    "(${app.label} is phone/web only — no " +
                        "desktop log exists)",
                    status = "missing",
                    reason = "phone/web only",
                    group = pc.name)
                "not_in_catalog" -> BundleSection(
                    "${app.label} logs — ${pc.name}",
                    "(${app.label} was not in ${pc.name}'s " +
                        "catalog — older desktop build?)",
                    status = "missing",
                    reason = "not in catalog",
                    group = pc.name)
                else -> {
                    val notInstalled =
                        presenceVerdict(app) == false
                    BundleSection(
                        "${app.label} logs — ${pc.name}",
                        if (notInstalled)
                            "(${app.label} is not installed " +
                                "on ${pc.name})"
                        else "(no ${app.label} log found " +
                            "on ${pc.name}; " +
                            "log_state=${app.logState})",
                        status = "missing",
                        reason = if (notInstalled)
                            "not installed"
                        else "log not found " +
                            "(log_state=${app.logState})",
                        group = pc.name)
                }
            }
        fun budgetSection(app: FleetApp): BundleSection =
            BundleSection(
                "${app.label} logs — ${pc.name}",
                "(not fetched — copy-all per-computer " +
                    "budget exhausted after " +
                    "${elapsed()}ms)",
                status = "missing",
                reason = "copy-all budget exhausted",
                group = pc.name)
        val pool = java.util.concurrent.Executors
            .newFixedThreadPool(
                COPY_ALL_SECTION_CONCURRENCY) { r ->
                Thread(r, "copy-all-${pc.name}")
                    .apply { isDaemon = true } }
        try {
            val futures = ordered.mapIndexed { i, app ->
                if (app.logState != "available") {
                    fetched[i] = placeholder(app)
                    null
                } else pool.submit<BundleSection> {
                    val remaining = copyAllRemainingMs(
                        deadlineMs,
                        System.currentTimeMillis())
                    if (remaining <= 0)
                        return@submit budgetSection(app)
                    try {
                        val route =
                            Power.lastRouteLabel(pc)
                        val logs = appLogs(ctx, pc, app,
                            lines = 120,
                            timeoutMs =
                                copyAllCallTimeoutMs(
                                    remaining, route),
                            ladderCapMs =
                                copyAllLadderCapMs(
                                    remaining, route),
                            parallelReadOnly = true)
                        if (logs.text.isBlank())
                            BundleSection(
                                "${app.label} logs — " +
                                    pc.name,
                                "(log empty — 0 lines " +
                                    "returned of " +
                                    "${logs.totalLines} " +
                                    "total)",
                                status = "missing",
                                reason = "empty log",
                                group = pc.name,
                                sourceLines =
                                    logs.totalLines)
                        else BundleSection(
                            "${app.label} logs — " +
                                pc.name,
                            logs.text, group = pc.name,
                            sourceLines = logs.totalLines)
                    } catch (e: Throwable) {
                        BundleSection(
                            "${app.label} logs — " +
                                pc.name,
                            null,
                            e.message ?: "fetch failed",
                            status = "failed",
                            reason = e.message
                                ?: "fetch failed",
                            group = pc.name)
                    }
                }
            }
            futures.forEachIndexed { i, future ->
                if (future == null) return@forEachIndexed
                val app = ordered[i]
                val wait = copyAllRemainingMs(
                    deadlineMs,
                    System.currentTimeMillis())
                fetched[i] = try {
                    if (wait <= 0) budgetSection(app)
                    else future.get(wait,
                        java.util.concurrent
                            .TimeUnit.MILLISECONDS)
                } catch (e: java.util.concurrent
                        .TimeoutException) {
                    future.cancel(true)
                    budgetSection(app)
                } catch (e: Throwable) {
                    BundleSection(
                        "${app.label} logs — ${pc.name}",
                        null, e.message ?: "fetch failed",
                        status = "failed",
                        reason = e.message
                            ?: "fetch failed",
                        group = pc.name)
                }
            }
        } finally {
            pool.shutdownNow()
        }
        sections += fetched.mapIndexed { i, section ->
            section ?: budgetSection(ordered[i]) }
        DiagLog.log(ctx, "copy-all-logs: ${pc.name} " +
            "sections_parallel_concurrency=" +
            "$COPY_ALL_SECTION_CONCURRENCY " +
            Routes.parallelReadCounters())
        logSectionCounts(ctx, pc.name, sections)
        DiagLog.log(ctx, "copy-all-logs: ${pc.name} " +
            "outcome=ok elapsed_ms=${elapsed()} " +
            "last_proof_age_s=" +
            "${Power.proofAgeSecs(ctx, pc) ?: "unknown"}")
        return PcSections(sections, catalog,
            outcome = "ok", elapsedMs = elapsed())
    }

    /** One summary line per computer per copy-all-logs
     *  run: fetch outcome counts, no per-section spam. */
    private fun logSectionCounts(ctx: Context,
                                 pcName: String,
                                 sections: List<BundleSection>) {
        DiagLog.log(ctx, "copy-all-logs: $pcName sections=" +
            "${sections.size} included=" +
            "${sections.count { it.status == "included" }} " +
            "missing=" +
            "${sections.count { it.status == "missing" }} " +
            "failed=" +
            "${sections.count { it.status == "failed" }} " +
            "truncated=" +
            "${sections.count { sectionTruncated(it) }}")
    }

    /** ONE-PRESS Copy all logs: health line + manifest,
     *  Companion diagnostics + phone fleet section +
     *  every paired computer (parallel, one bounded
     *  per-computer budget, fleet ladder cap on every
     *  call) with inventory + every expected app
     *  section. A partial bundle is ALWAYS produced:
     *  asleep/off/no-route computers are named missing
     *  with last-proof age and timing in the manifest,
     *  one computer hanging or failing never blocks
     *  or fails the rest, and delivery is a verified
     *  clipboard copy or a byte-verified Downloads
     *  file + share sheet — never an unverified
     *  "copied". Blocking. */
    fun copyAllLogs(ctx: Context, pcs: List<PairedPc>): String {
        val started = System.currentTimeMillis()
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss",
            Locale.US).format(Date())
        val expectedPerPc = 1 + EXPECTED_FLEET_APPS.size
        DiagLog.log(ctx, "copy-all-logs: start computers=" +
            "${pcs.size} expected_sections=" +
            "${2 + pcs.size * expectedPerPc} " +
            "(+ catalog extras) pc_budget_ms=" +
            "$COPY_ALL_PC_BUDGET_MS " +
            "section_concurrency_per_pc=" +
            "$COPY_ALL_SECTION_CONCURRENCY; " +
            Power.ownLabel())
        // Phone APK hashes pre-warm on one gentle thread
        // while computers fetch, so the phone section
        // after the catalogs is cache-warm instead of
        // serial behind them.
        Thread {
            for ((id, label) in listOf(
                    "companion" to "Homestead Companion",
                    "toolbox" to "Toolbox",
                    "photocraft" to "PhotoCraft",
                    "lumpiacraft" to "Lumpiacraft")) {
                try {
                    phoneInstallWithDigest(ctx, FleetApp(
                        id = id, label = label,
                        logState = "phone_web_only",
                        installed = null,
                        installedVersion = null,
                        latestVersion = null, patchAt = null,
                        lastUpdatedAt = null,
                        updateState = null))
                } catch (e: Throwable) {
                    DiagLog.log(ctx, "copy-all-logs: " +
                        "phone hash pre-warm $id failed " +
                        "(${e.message})")
                }
            }
        }.apply {
            isDaemon = true
            name = "copy-all-phone-prewarm"
            start()
        }
        val pcDeadline = started + COPY_ALL_PC_BUDGET_MS
        val perPc = ConcurrentLinkedQueue<
            Pair<Int, PcSections>>()
        val threads = pcs.mapIndexed { i, pc ->
            Thread {
                // Failure isolation: any throwable from
                // one computer becomes its own named
                // missing sections, nothing more.
                val result = try {
                    pcSections(ctx, pc, pcDeadline)
                } catch (e: Throwable) {
                    val proof =
                        Power.proofAgeSecs(ctx, pc)
                    val reason = (e.message
                        ?: e.javaClass.simpleName) +
                        " — " + unreachableLabel(
                            pc.name, proof)
                    val sections = unreachableSections(pc,
                        reason)
                    logSectionCounts(ctx, pc.name, sections)
                    PcSections(sections, null,
                        outcome = "failed",
                        elapsedMs = System
                            .currentTimeMillis() - started)
                }
                perPc += i to result
            }.apply { isDaemon = true; start() }
        }
        // Bounded wait: a dead computer must not hang
        // the bundle; its sections are named timed out
        // with last-proof age. Late answers are
        // discarded (the thread is a daemon; its log
        // lines still land in diagnostics).
        for (t in threads) {
            val wait = pcDeadline -
                System.currentTimeMillis()
            if (wait > 0) t.join(wait)
        }
        val byIndex = perPc.toMap()
        // Fresh catalogs from this run judge the phone
        // section (merged across computers); cache only
        // fills computers that did not answer, flagged
        // cached so they cannot downgrade a proof.
        val fleets = pcs.mapIndexed { i, pc ->
            val found = byIndex[i]
            when {
                found?.catalog != null -> PcFleet(
                    pc.name, found.catalog,
                    fetchedAtMs =
                        System.currentTimeMillis(),
                    fromCache = false)
                else -> cachedFleet(ctx, pc)
                    ?: PcFleet(pc.name, null,
                        error = found?.outcome
                            ?: "timed out")
            }
        }
        val sections = mutableListOf<BundleSection>()
        sections += try {
            val text = DiagLog.text(ctx)
            if (text.isBlank()) BundleSection(
                "Homestead Companion diagnostics — this " +
                    "phone (newest lines)",
                "(diagnostics log empty)",
                maxLines = 400, maxChars = 24_000,
                status = "missing", reason = "empty log",
                group = "this phone")
            else BundleSection(
                "Homestead Companion diagnostics — this " +
                    "phone (newest lines)",
                text, maxLines = 400, maxChars = 24_000,
                group = "this phone")
        } catch (e: Throwable) {
            BundleSection(
                "Homestead Companion diagnostics — this " +
                    "phone (newest lines)",
                null, e.message ?: "diagnostics failed",
                status = "failed",
                reason = e.message ?: "diagnostics failed",
                group = "this phone")
        }
        // Phone section under its own bound (APK
        // hashing is cached, but a first hash of a
        // 60 MB app must not hang the bundle either).
        val phoneSectionRef = arrayOfNulls<String>(1)
        val phoneErrorRef = arrayOfNulls<String>(1)
        val phoneThread = Thread {
            try {
                phoneSectionRef[0] =
                    phoneSectionMerged(ctx, fleets)
            } catch (e: Throwable) {
                phoneErrorRef[0] = e.message
                    ?: e.javaClass.simpleName
            }
        }.apply { isDaemon = true; start() }
        phoneThread.join(COPY_ALL_PHONE_BUDGET_MS)
        val anyCatalog = fleets.any { it.catalog != null }
        sections += when {
            phoneSectionRef[0] != null -> BundleSection(
                "Phone fleet apps — this phone",
                phoneSectionRef[0] +
                    if (!anyCatalog)
                        "\ncatalog latest unknown: no " +
                            "computer catalog answered or " +
                            "was cached"
                    else "",
                group = "this phone")
            phoneErrorRef[0] != null -> BundleSection(
                "Phone fleet apps — this phone", null,
                phoneErrorRef[0],
                status = "failed",
                reason = phoneErrorRef[0],
                group = "this phone")
            else -> BundleSection(
                "Phone fleet apps — this phone", null,
                "timed out after " +
                    "${COPY_ALL_PHONE_BUDGET_MS}ms",
                status = "failed",
                reason = "phone section timed out " +
                    "after ${COPY_ALL_PHONE_BUDGET_MS}ms",
                group = "this phone")
        }
        var expected = 2
        val computers = mutableListOf<CopyAllComputer>()
        pcs.forEachIndexed { i, pc ->
            val found = byIndex[i]
            val proof = Power.proofAgeSecs(ctx, pc)
            if (found != null) {
                sections += found.sections
                expected += found.sections.size
                computers += CopyAllComputer(
                    pc.name, found.outcome,
                    found.elapsedMs, proof,
                    found.sections.size,
                    found.sections.count {
                        it.status == "included" },
                    found.sections.count {
                        it.status == "missing" },
                    found.sections.count {
                        it.status == "failed" })
            } else {
                val elapsed = System.currentTimeMillis() -
                    started
                val reason = "timed out after " +
                    "${COPY_ALL_PC_BUDGET_MS}ms " +
                    "(asleep, off, or no direct route — " +
                    "relay is not used for logs) — " +
                    unreachableLabel(pc.name, proof) +
                    "; elapsed_ms=$elapsed"
                val timedOut =
                    unreachableSections(pc, reason,
                        shortReason = "computer timed " +
                            "out — asleep, off, or no " +
                            "direct route (full error " +
                            "in version inventory)")
                logSectionCounts(ctx, pc.name, timedOut)
                DiagLog.log(ctx, "copy-all-logs: " +
                    "${pc.name} outcome=timeout " +
                    "elapsed_ms=$elapsed " +
                    "last_proof_age_s=" +
                    "${proof ?: "unknown"}")
                sections += timedOut
                expected += timedOut.size
                computers += CopyAllComputer(
                    pc.name, "timeout", elapsed, proof,
                    timedOut.size,
                    timedOut.count {
                        it.status == "included" },
                    timedOut.count {
                        it.status == "missing" },
                    timedOut.count {
                        it.status == "failed" })
            }
        }
        val totalElapsed = System.currentTimeMillis() -
            started
        val manifest = copyAllManifest(sections,
            expected, computers, totalElapsed)
        val header = DiagLog.healthLine(ctx) + "\n" +
            "Homestead fleet logs (copied $stamp)\n" +
            "${Power.ownLabel()}\n" +
            "computers=${pcs.joinToString(", ") { it.name }}" +
            "\nCompanion section: newest 400 lines / " +
            "24000 chars; other sections: newest 120 " +
            "lines / 6000 chars (newest kept, truncation " +
            "noted with total counts)\n" + manifest
        val bundle = assembleBundle(header, sections)
        val delivery = DiagLog.deliverText(ctx,
            "Homestead fleet logs", bundle,
            "Homestead-Companion-fleet-logs")
        DiagLog.log(ctx, "copy-all-logs: done " +
            manifest.substringBefore("\n") +
            " chars=${delivery.chars} " +
            "bytes=${delivery.bytes} " +
            "delivery_path=${delivery.path} " +
            "clipboard_readback_chars=" +
            "${delivery.readbackChars} " +
            "file=${delivery.fileName ?: "none"} " +
            "verified=${delivery.verified} " +
            "total_elapsed_ms=" +
            "${System.currentTimeMillis() - started} " +
            Routes.parallelReadCounters() + " " +
            ProbeCounters.counters() + " " +
            "discrepancy_suppressed=" +
            "${discrepancySuppressedCount()} " +
            "— ${delivery.message}")
        return delivery.message
    }

    // One in-flight catalog fetch per computer, shared by
    // every refresh that asks while it runs: a re-tap (or
    // the tab reopening) joins the established route
    // session instead of queueing a second ladder climb
    // behind the per-PC route lock.
    // pcId -> (fetch start ms, callbacks): a joined
    // refresh logs how old the fetch it joined is, so
    // a long join is named instead of looking like a
    // fresh 51 s fetch (2026-12-30).
    private val catalogInFlight = java.util.concurrent
        .ConcurrentHashMap<String,
            Pair<Long, MutableList<(PcFleet) -> Unit>>>()
    // Last discrepancy transition key logged per
    // computer: identical discrepancy/stale/phone
    // lines (ages aside) log once, not on every
    // settle. Copy-all inventory always carries the
    // current summary, so suppression loses nothing.
    private val discrepancyLogged =
        mutableMapOf<String, String>()
    private val discrepancySuppressed =
        java.util.concurrent.atomic.AtomicLong(0)
    fun discrepancySuppressedCount(): Long =
        discrepancySuppressed.get()

    /** Parallel, progressive catalog fetch for the Apps
     *  tab. Every computer fetches at once on its own
     *  thread; [onPc] fires (on a worker thread) the
     *  moment that computer lands, so the UI renders it
     *  without waiting for the slowest/dead one.
     *  [onSettled] fires once when all have landed, with
     *  latest-filled results; discrepancy logging runs
     *  there, deduped per fetch. Timing is logged per
     *  computer (route before/after, fetch ms, timeout)
     *  plus one settle summary. Non-blocking. */
    fun refreshCatalogs(ctx: Context, pcs: List<PairedPc>,
                        trigger: String = "unspecified",
                        onPc: (Int, PcFleet) -> Unit,
                        onSettled: (List<PcFleet>) -> Unit) {
        val startMs = System.currentTimeMillis()
        DiagLog.log(ctx, "fleet fetch: start " +
            "trigger=$trigger computers=" +
            pcs.joinToString(",") { pc ->
                val cached = cachedFleet(ctx, pc)
                pc.name + "[route=" +
                    (Power.lastRouteLabel(pc) ?: "unknown") +
                    " cache=" + (cached?.let {
                        cachedLabel(it.fetchedAtMs, startMs) }
                        ?: "none") + " cache_age_s=" +
                    (cached?.fetchedAtMs?.let {
                        ((startMs - it) / 1000).coerceAtLeast(0)
                    } ?: "none") + "]"
            })
        if (pcs.isEmpty()) { onSettled(emptyList()); return }
        val results = arrayOfNulls<PcFleet>(pcs.size)
        val fetchMs = LongArray(pcs.size) { -1 }
        val remaining = java.util.concurrent.atomic
            .AtomicInteger(pcs.size)
        fun landed(i: Int, pc: PairedPc, fleet: PcFleet,
                   ms: Long) {
            results[i] = fleet
            fetchMs[i] = ms
            try { onPc(i, fleet) } catch (e: Exception) {
                DiagLog.log(ctx, "fleet fetch: ${pc.name} " +
                    "render callback failed (${e.message})")
            }
            if (remaining.decrementAndGet() != 0) return
            val filled = withKnownLatest(
                results.map { it!! })
            // Phone installs + digests once per settle
            // (worker thread, hash cached): every phone
            // verdict transition, phone-vs-catalog
            // discrepancy, and stale-catalog summary is
            // logged here even if no tile rendered.
            val nowSecs = System.currentTimeMillis() / 1000
            val phoneInstalls = mutableMapOf<String,
                PhoneInstall?>()
            for (f in filled) {
                for (app in f.catalog?.apps
                        ?: emptyList()) {
                    if (phoneWeb(app)?.androidPackage
                            != null &&
                        app.id !in phoneInstalls)
                        phoneInstalls[app.id] =
                            phoneInstallWithDigest(
                                ctx, app)
                }
            }
            for ((j, f) in filled.withIndex()) {
                if (f.catalog == null) {
                    DiagLog.log(ctx, "fleet fetch: " +
                        unreachableLabel(f.pcName,
                            Power.proofAgeSecs(ctx,
                                pcs[j])) +
                        " fetch_ms=${fetchMs[j]} " +
                        "error=${f.error ?: "unknown"}")
                    continue
                }
                val verdicts = mutableMapOf<String,
                    OwnVerdict>()
                for (app in f.catalog.apps) {
                    if (phoneWeb(app)?.androidPackage
                            == null) continue
                    verdicts[app.id] = phoneVerdictFor(
                        ctx, app, f.catalog,
                        phoneInstalls[app.id],
                        computer = f.pcName,
                        refresh = "settle-check")
                }
                val summary = discrepancySummary(
                    f.pcName, f.catalog)
                val dLines = discrepancyLines(
                    f.pcName, f.catalog)
                val staleLine = staleCatalogSummary(
                    f.pcName, f.catalog, nowSecs)
                val pLines = phoneDiscrepancyLines(
                    f.pcName, f.catalog,
                    phoneInstalls, verdicts, nowSecs)
                val key = discrepancyTransitionKey(
                    summary, dLines, staleLine, pLines)
                val changed = synchronized(
                    discrepancyLogged) {
                    if (discrepancyLogged[pcs[j].id]
                            == key) false
                    else {
                        discrepancyLogged[pcs[j].id] = key
                        true
                    }
                }
                if (!changed) {
                    discrepancySuppressed
                        .incrementAndGet()
                    continue
                }
                DiagLog.log(ctx, summary)
                for (line in dLines)
                    DiagLog.log(ctx, line)
                DiagLog.log(ctx, staleLine)
                for (line in pLines)
                    DiagLog.log(ctx, line)
            }
            // Device-global merged phone verdicts from
            // the RAW per-computer entries (not the
            // latest-filled copies): merge/discrepancy
            // lines name every computer's side, so a
            // stale selected computer overwriting a
            // proven verdict is visible in the log.
            val rawFleets = results.map { it!! }
            for (id in listOf("companion", "toolbox",
                    "photocraft", "lumpiacraft")) {
                if (rawFleets.any { f ->
                        f.catalog?.apps?.any {
                            it.id == id } == true })
                    phoneVerdictMerged(ctx, id,
                        rawFleets, phoneInstalls[id],
                        refresh = "settle-merge")
            }
            val health = health(filled)
            DiagLog.log(ctx, "fleet timing: settled " +
                "trigger=$trigger " +
                "total_ms=${System.currentTimeMillis() - startMs} " +
                "reachable=${health.reachable}/${health.total} " +
                "updates_owed=${health.updatesOwed} " +
                "crash_badges=${health.crashBadges} " +
                "drift=${health.drift.size} " +
                pcs.indices.joinToString(" ") { j ->
                    "${pcs[j].name}=${fetchMs[j]}ms[" +
                        verdictSummary(results[j]?.catalog) +
                        "]"
                })
            try { onSettled(filled) } catch (e: Exception) {
                DiagLog.log(ctx, "fleet fetch: settle " +
                    "callback failed (${e.message})")
            }
        }
        pcs.forEachIndexed { i, pc ->
            val callback: (PcFleet) -> Unit = { fleet ->
                // Joined fetches report the original fetch
                // duration via the stamp delta being ~0;
                // the fetching thread logged the real ms.
                landed(i, pc, fleet,
                    fleet.fetchedAtMs?.let {
                        (it - startMs).coerceAtLeast(0) } ?: -1)
            }
            var joinedAgeMs = -1L
            val joined = synchronized(catalogInFlight) {
                val existing = catalogInFlight[pc.id]
                if (existing != null) {
                    existing.second += callback
                    joinedAgeMs =
                        System.currentTimeMillis() -
                            existing.first
                    true
                } else {
                    catalogInFlight[pc.id] =
                        System.currentTimeMillis() to
                            mutableListOf(callback)
                    false
                }
            }
            if (joined) {
                DiagLog.log(ctx, "fleet fetch: ${pc.name} " +
                    "trigger=$trigger joined in-flight " +
                    "fetch joined_age_ms=$joinedAgeMs " +
                    "ladder_cap_ms=" +
                    "${fleetLadderCapMs(fleetTimeoutMs(
                        Power.lastRouteLabel(pc)))} " +
                    "(no second ladder climb)")
                return@forEachIndexed
            }
            Thread {
                val routeBefore = Power.lastRouteLabel(pc)
                val timeout = fleetTimeoutMs(routeBefore)
                val t0 = System.currentTimeMillis()
                val fleet = try {
                    PcFleet(pc.name, lrState(ctx, pc),
                        fetchedAtMs =
                            System.currentTimeMillis(),
                        fromCache = false)
                } catch (e: Exception) {
                    PcFleet(pc.name, null,
                        e.message ?: "unreachable")
                }
                val ms = System.currentTimeMillis() - t0
                DiagLog.log(ctx, "fleet timing: ${pc.name} " +
                    "route_before=${routeBefore ?: "unknown"} " +
                    "route_after=" +
                    (Power.lastRouteLabel(pc) ?: "unknown") +
                    " fetch_ms=$ms timeout_ms=$timeout " +
                    "ladder_cap_ms=" +
                    "${fleetLadderCapMs(timeout)} " +
                    "proof_age_s=" +
                    "${Power.proofAgeSecs(ctx, pc)
                        ?: "none"} " +
                    if (fleet.catalog != null)
                        "ok apps=${fleet.catalog.apps.size} " +
                            verdictSummary(fleet.catalog) + " " +
                            "lr=${versionLabel(fleet.catalog.lrVersion)} " +
                            "stale=${fleet.catalog.lrStale} " +
                            "catalog_stale=${fleet.catalog.catalogStale}"
                    else "FAILED — ${fleet.error}")
                val callbacks = synchronized(catalogInFlight) {
                    catalogInFlight.remove(pc.id)?.second
                        ?: mutableListOf()
                }
                for (cb in callbacks) try { cb(fleet) }
                    catch (e: Exception) {
                        DiagLog.log(ctx, "fleet fetch: " +
                            "${pc.name} callback failed " +
                            "(${e.message})")
                    }
            }.apply { isDaemon = true }.start()
        }
    }

    /** Blocking wrapper over [refreshCatalogs] for
     *  callers that truly need the whole fleet at once.
     *  Bounded: computers still out at the deadline are
     *  named as timed out (their fetch keeps running and
     *  still updates the cache when it lands). */
    fun allCatalogs(ctx: Context, pcs: List<PairedPc>,
                    deadlineMs: Long = 45_000)
        : List<PcFleet> {
        val latch = java.util.concurrent.CountDownLatch(1)
        var settled: List<PcFleet>? = null
        val partial = arrayOfNulls<PcFleet>(pcs.size)
        refreshCatalogs(ctx, pcs, trigger = "all-catalogs",
            onPc = { i, f -> partial[i] = f },
            onSettled = { settled = it; latch.countDown() })
        latch.await(deadlineMs,
            java.util.concurrent.TimeUnit.MILLISECONDS)
        settled?.let { return it }
        return withKnownLatest(pcs.mapIndexed { i, pc ->
            partial[i] ?: PcFleet(pc.name, null,
                "timed out after ${deadlineMs}ms (asleep, " +
                    "off, or no direct route; per-rung " +
                    "timings in the routes lines)")
        })
    }

}
