package com.shawnrodis.homesteadcompanion

import android.app.NotificationChannel
import android.app.NotificationManager
import android.app.PendingIntent
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.pm.PackageInstaller
import android.content.pm.PackageManager
import android.net.Uri
import android.os.Build
import android.provider.Settings
import androidx.core.app.NotificationCompat
import androidx.work.BackoffPolicy
import androidx.work.Constraints
import androidx.work.ExistingPeriodicWorkPolicy
import androidx.work.NetworkType
import androidx.work.PeriodicWorkRequestBuilder
import androidx.work.WorkManager
import androidx.work.Worker
import androidx.work.WorkerParameters
import java.util.concurrent.TimeUnit
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest

/** Fully automatic updates (v0.9.0): GitHub check on every
 *  opening and hourly in the background (WorkManager), then
 *  download, verify (size + SHA-256 + signer + package), and
 *  install via a PackageInstaller session with no in-app
 *  press. Android 12+ allows a silent self-update under the
 *  conditions in installViaSession; otherwise Android's own
 *  confirmation is surfaced directly and as soon as the
 *  download verifies — no staged-rollout delay, no in-app
 *  press, and no extra deferral anywhere in the fleet;
 *  the one tap on Android's
 *  own prompt is Android's. If Android blocks the prompt
 *  from the background, a high-priority notification is
 *  posted instead and the next opening re-presents it.
 *  Companion releases are full releases (never prereleases)
 *  tagged companion-vX.Y.Z.
 *  Patch detection: same version, different asset fingerprint
 *  (name|size|updated_at|digest) = patched build available.
 *  The fingerprint is only recorded as installed once the
 *  package manager's lastUpdateTime proves the install
 *  happened — a cancelled installer re-offers instead of
 *  silently swallowing the patch forever. Android cannot
 *  roll back a sideloaded app that crashes after install
 *  (downgrades are blocked); verification failure simply
 *  never installs, leaving the current version untouched. */
object Updater {
    val VERSION: String = BuildConfig.VERSION_NAME
    private const val RELEASES =
        "https://api.github.com/repos/shawnrodis/Homestead/releases?per_page=100"
    // 30 min, not 6 h: a same-version patch shipped an hour after
    // install was never offered because the open-check was still
    // throttled with an empty cache (field, 2026-12-21).
    private const val THROTTLE_MS = 30L * 60 * 1000
    private const val PENDING_GRACE_MS = 10L * 60 * 1000
    private val checkLock = Any()
    @Volatile var lastServerDate: String? = null

    data class Update(
        val version: String, val url: String, val fingerprint: String,
        val patched: Boolean, val notes: String = "",
        // delta-manifest.json on the same release, "" when
        // the release carries none (patched 2026-12-31).
        val manifestUrl: String = "",
    )

    fun changelogSnippet(body: String): String {
        for (line in body.lines()) {
            if (line.trimStart().startsWith("#")) continue
            val t = line.trim().trimStart('-', '*', ' ')
                .replace("**", "").replace("`", "").trim()
            if (t.length >= 8) return t.take(160)
        }
        return ""
    }

    /** Hourly background check (WorkManager, network-required,
     *  exponential backoff, jittered start). Survives reboot
     *  and app update; re-armed on open and boot. */
    fun schedule(ctx: Context) {
        val req = PeriodicWorkRequestBuilder<UpdateWorker>(
            1, TimeUnit.HOURS, 15, TimeUnit.MINUTES,
        ).setConstraints(
            Constraints.Builder().setRequiredNetworkType(NetworkType.CONNECTED).build()
        ).setBackoffCriteria(BackoffPolicy.EXPONENTIAL, 15, TimeUnit.MINUTES)
            .setInitialDelay((0..10).random().toLong(), TimeUnit.MINUTES)
            .build()
        WorkManager.getInstance(ctx).enqueueUniquePeriodicWork(
            "companion-update-check", ExistingPeriodicWorkPolicy.KEEP, req)
    }

    /** Short fingerprint (name@updated digest=prefix) for log
     *  lines: identifies the exact build without a huge line. */
    fun fingerprintShort(fp: String?): String {
        if (fp.isNullOrEmpty()) return "none recorded"
        val parts = fp.split("|")
        if (parts.size != 4) return fp.take(80)
        val digest = parts[3].removePrefix("sha256:")
        return "${parts[0]}@${parts[2]} digest=${digest.take(12)}"
    }

    fun fleetLine(ctx: Context): String {
        val store = Store(ctx)
        val last = store.get("update_last_check")?.toLongOrNull() ?: 0L
        return "fleet: Homestead Companion v$VERSION role=companion " +
            "fingerprint=${fingerprintShort(store.get("update_installed_fingerprint"))} " +
            "last-update-check=${if (last > 0) java.util.Date(last).toString() else "never"} " +
            "result=${store.get("update_last_result") ?: "none yet"} " +
            "delta=${store.get("update_last_delta") ?: "none yet"}"
    }

    /** Blocking; call off-main. Returns update or null.
     *  force bypasses the Home-tab throttle. clearPending is
     *  only for an explicit manual check: an ordinary app
     *  opening must not cancel the grace period while the
     *  system installer is still in flight. */
    fun check(
        ctx: Context,
        force: Boolean,
        clearPending: Boolean = force,
        trigger: String = "unknown",
    ): Update? = synchronized(checkLock) {
        val store = Store(ctx)
        reconcilePending(ctx, store, clearPending)
        val now = System.currentTimeMillis()
        val last = store.get("update_last_check")?.toLongOrNull() ?: 0L
        if (!force && now - last < THROTTLE_MS) {
            val cached = cachedUpdate(store)
            DiagLog.log(ctx, "update: check ($trigger) throttled " +
                "age_min=${(now - last) / 60000} cached=${cached != null}")
            return@synchronized cached
        }
        val rateUntil = store.get("update_rate_limit_until")
            ?.toLongOrNull() ?: 0L
        if (now < rateUntil) {
            // GitHub said back off: even a manual tap
            // respects it (route cooldowns are the ones a
            // tap bypasses). Cached update still shows.
            val cached = cachedUpdate(store)
            DiagLog.log(ctx, "update: check ($trigger) " +
                "skipped — GitHub rate-limit backoff until " +
                "${java.util.Date(rateUntil)} " +
                "cached=${cached != null}")
            return@synchronized cached
        }
        DiagLog.log(ctx, "update: check started ($trigger)")
        val newest = try {
            fetchNewest(store)
        } catch (e: NotModified) {
            store.put("update_last_check", now.toString())
            store.put("update_last_result", "not-modified (installed v$VERSION)")
            DiagLog.log(ctx, "update: check ($trigger) not modified (ETag)")
            DiagLog.log(ctx, fleetLine(ctx))
            return@synchronized cachedUpdate(store)
        } catch (e: Exception) {
            // Do not record this as a successful check: the next
            // opening retries, as requested. The caller can still
            // show the last known update from cache meanwhile.
            DiagLog.log(ctx, "update: check ($trigger) failed " +
                "error=${e.javaClass.simpleName}: ${e.message}")
            throw e
        }
        store.put("update_last_check", now.toString())
        val found = newest?.let { candidate ->
            val installed = store.get("update_installed_fingerprint")
            val pending = store.get("update_pending_fingerprint")
            val cmp = compareVersions(candidate.version, VERSION)
            // Baseline: no recorded fingerprint, or one naming
            // another version's APK (fresh or hand install of
            // this version) — record it instead of reinstalling
            // the running build once as a phantom patch. But
            // only when the candidate asset could be this
            // build: an asset uploaded long after this build
            // was compiled is a same-version patch this phone
            // does not have, and baselining it swallowed the
            // patch forever (tile said Current on digest
            // match). Offer it as a patch instead; a build
            // whose upload merely lagged >1 h reinstalls
            // once, confirmed, and never again. The same
            // cross-check un-swallows an already-recorded
            // baseline fingerprint naming a newer asset.
            val baselineStale = installed == null ||
                installed.substringBefore("|") !=
                    "Homestead-Companion-v$VERSION.apk"
            val assetNewer = Fleet.assetNewerThanBuild(
                candidate.fingerprint,
                BuildConfig.BUILD_STAMP)
            val recordedNewer = !baselineStale &&
                installed == candidate.fingerprint &&
                store.get(
                    "update_installed_fingerprint_source") !=
                    "confirmed" && assetNewer
            if (cmp == 0 && baselineStale && !assetNewer) {
                store.put("update_installed_fingerprint", candidate.fingerprint)
                store.put("update_installed_fingerprint_source",
                    "baseline")
            }
            if (cmp == 0 && (recordedNewer ||
                    (baselineStale && assetNewer))) {
                DiagLog.log(ctx, "update: same-version " +
                    "asset newer than build " +
                    "${BuildConfig.BUILD_STAMP} — patch " +
                    "offered, not baselined " +
                    "fingerprint=" +
                    fingerprintShort(candidate.fingerprint))
            }
            when {
                candidate.fingerprint == pending && !clearPending -> null
                cmp > 0 -> candidate.copy(patched = false)
                cmp == 0 && recordedNewer ->
                    candidate.copy(patched = true)
                cmp == 0 && baselineStale && assetNewer ->
                    candidate.copy(patched = true)
                cmp == 0 && !baselineStale &&
                    installed != candidate.fingerprint ->
                    candidate.copy(patched = true)
                else -> null
            }
        }
        if (found != null) {
            store.put("update_cached", listOf(
                found.version, found.url, found.fingerprint,
                if (found.patched) "1" else "0",
                found.notes.replace("\n", " "),
                found.manifestUrl,
            ).joinToString("\n"))
            store.put("update_last_result",
                "${if (found.patched) "patched" else "newer"} v${found.version} (installed v$VERSION)")
            DiagLog.log(ctx, "update: ${if (found.patched) "patched build" else "v${found.version}"} available " +
                "fingerprint=${fingerprintShort(found.fingerprint)}")
        } else {
            store.put("update_cached", null)
            store.put("update_last_result", "up-to-date (installed v$VERSION)")
            DiagLog.log(ctx, "update: up to date (v$VERSION) " +
                "fingerprint=${fingerprintShort(newest?.fingerprint)}")
        }
        DiagLog.log(ctx, fleetLine(ctx))
        found
    }

    /** When a GitHub rate-limit backoff ends (pure):
     *  Retry-After seconds wins, else X-RateLimit-Reset
     *  epoch seconds, else one hour. Never in the past,
     *  capped at 24 h. */
    fun rateLimitUntilMs(retryAfter: String?,
                         resetEpochSecs: String?,
                         nowMs: Long): Long {
        val retry = retryAfter?.toLongOrNull()
        val reset = resetEpochSecs?.toLongOrNull()
        val until = when {
            retry != null && retry > 0 -> nowMs + retry * 1000
            reset != null && reset > 0 -> reset * 1000
            else -> nowMs + 60 * 60 * 1000L
        }
        return until.coerceIn(nowMs + 60_000L,
            nowMs + 24 * 60 * 60 * 1000L)
    }

    /** Persisted GitHub backoff end, 0 when none/expired. */
    fun rateLimitUntil(ctx: Context): Long {
        val until = Store(ctx).get("update_rate_limit_until")
            ?.toLongOrNull() ?: 0L
        return if (until > System.currentTimeMillis()) until
            else 0L
    }

    /** Last known update, for showing the banner if this
     *  opening's check cannot reach GitHub. */
    fun cached(ctx: Context): Update? = cachedUpdate(Store(ctx))

    /** Last check's result, revalidated against install state,
     *  for throttled Home-tab rechecks and failed open checks. */
    private fun cachedUpdate(store: Store): Update? {
        val parts = store.get("update_cached")?.split("\n") ?: return null
        if (parts.size < 4) return null
        val update = Update(parts[0], parts[1], parts[2], parts[3] == "1",
            parts.getOrNull(4) ?: "", parts.getOrNull(5) ?: "")
        if (update.fingerprint == store.get("update_pending_fingerprint")) return null
        val cmp = compareVersions(update.version, VERSION)
        if (cmp < 0) return null
        val installed = store.get("update_installed_fingerprint")
        // A baseline-recorded fingerprint naming an asset
        // newer than this build does not prove the patch
        // is installed (see check); keep offering it.
        val recordedNewer = cmp == 0 &&
            update.fingerprint == installed &&
            store.get("update_installed_fingerprint_source") !=
                "confirmed" &&
            Fleet.assetNewerThanBuild(update.fingerprint,
                BuildConfig.BUILD_STAMP)
        if (cmp == 0 && !recordedNewer &&
            (update.fingerprint == installed ||
            installed == null ||
            installed.substringBefore("|") !=
                "Homestead-Companion-v$VERSION.apk")) return null
        return update
    }

    /** Newest companion build regardless of patch state, for
     *  Reinstall / patch. Null if it would be a downgrade. */
    fun latest(ctx: Context): Update? {
        val newest = fetchNewest(Store(ctx)) ?: return null
        if (compareVersions(newest.version, VERSION) < 0) return null
        return newest.copy(patched = compareVersions(newest.version, VERSION) == 0)
    }

    /** Highest companion-v* release with an APK asset, scanning
     *  the whole list. Drafts are skipped; desktop tags never
     *  match the prefix, so prerelease/full-release flag on the
     *  companion release itself does not matter here. */
    class NotModified : Exception()

    private fun fetchNewest(store: Store): Update? {
        val headers = mutableMapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "HomesteadCompanion/$VERSION",
        )
        store.get("update_etag")?.takeIf { it.isNotEmpty() }
            ?.let { headers["If-None-Match"] = it }
        val r = Http.request("GET", RELEASES, headers = headers)
        lastServerDate = r.header("Date")
        if (r.status == 304) throw NotModified()
        if (r.status == 403 || r.status == 429) {
            // Honest backoff: honor GitHub's reset, persist
            // it, and stop hammering on every open/hour.
            val until = rateLimitUntilMs(
                r.header("Retry-After"),
                r.header("X-RateLimit-Reset"),
                System.currentTimeMillis())
            store.put("update_rate_limit_until", until.toString())
            store.put("update_last_result",
                "GitHub rate limit (HTTP ${r.status}) — " +
                    "backing off until ${java.util.Date(until)}")
            throw ApiException("GitHub rate limit " +
                "(HTTP ${r.status}) — backing off until " +
                "${java.util.Date(until)}.")
        }
        if (r.status != 200) throw ApiException("Update check failed (HTTP ${r.status}).")
        r.header("ETag")?.let { store.put("update_etag", it) }
        val releases = JSONArray(r.body)
        var best: Update? = null
        var bestUpdated = ""
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            if (rel.optBoolean("draft")) continue
            val tag = rel.optString("tag_name")
            if (!tag.startsWith("companion-v")) continue
            val version = tag.removePrefix("companion-v")
            val assets = rel.optJSONArray("assets") ?: continue
            var apk: org.json.JSONObject? = null
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk")) continue
                if (name == "Homestead-Companion-v$version.apk") { apk = a; break }
                if (apk == null) apk = a
            }
            val a = apk ?: continue
            var manifestUrl = ""
            for (j in 0 until assets.length()) {
                val m = assets.optJSONObject(j) ?: continue
                if (m.optString("name") == "delta-manifest.json") {
                    manifestUrl = m.optString("browser_download_url")
                    break
                }
            }
            val updated = a.optString("updated_at")
            val better = best == null ||
                compareVersions(version, best!!.version) > 0 ||
                (compareVersions(version, best!!.version) == 0 && updated > bestUpdated)
            if (!better) continue
            val fp = listOf(
                a.optString("name"), a.optLong("size").toString(),
                updated, a.optString("digest"),
            ).joinToString("|")
            best = Update(version, a.optString("browser_download_url"), fp, false,
                changelogSnippet(rel.optString("body")), manifestUrl)
            bestUpdated = updated
        }
        return best
    }

    /** A pending install is confirmed only when the package
     *  manager says the app was updated after we handed the APK
     *  to the installer. Otherwise (cancelled, failed) the
     *  pending record expires and the build is offered again. */
    private fun reconcilePending(ctx: Context, store: Store, force: Boolean) {
        val pending = store.get("update_pending_fingerprint") ?: return
        val pendingVersion = store.get("update_pending_version") ?: ""
        val pendingAt = store.get("update_pending_at")?.toLongOrNull() ?: 0L
        val lastUpdate = try {
            ctx.packageManager.getPackageInfo(ctx.packageName, 0).lastUpdateTime
        } catch (e: Exception) { 0L }
        when {
            compareVersions(VERSION, pendingVersion) > 0 || lastUpdate > pendingAt -> {
                store.put("update_installed_fingerprint", pending)
                // Install-confirmed, unlike a baseline
                // assumption: the tile verdict trusts
                // this record over build-stamp ordering.
                store.put("update_installed_fingerprint_source",
                    "confirmed")
                // Changelog toast, once, on the next open.
                store.put("update_changelog_version", pendingVersion)
                store.put("update_changelog_notes",
                    store.get("update_pending_notes") ?: "")
                store.put("update_pending_reoffers", null)
                clearPending(store)
                DiagLog.log(ctx, "update: install of v$pendingVersion confirmed")
            }
            force || System.currentTimeMillis() - pendingAt > PENDING_GRACE_MS -> {
                clearPending(store)
                val reoffers = (store.get("update_pending_reoffers")
                    ?.toIntOrNull() ?: 0) + 1
                store.put("update_pending_reoffers",
                    reoffers.toString())
                DiagLog.log(ctx, "update: pending install of v$pendingVersion not confirmed, will re-offer (reoffers=$reoffers)")
                if (reoffers >= 3) {
                    DiagLog.log(ctx, "update: update-loop-suspected — $reoffers unconfirmed installs in a row")
                }
            }
        }
    }

    private fun clearPending(store: Store) {
        store.put("update_pending_fingerprint", null)
        store.put("update_pending_version", null)
        store.put("update_pending_at", null)
        store.put("update_pending_notes", null)
    }

    /** Post-update changelog, consumed once by the UI. */
    fun consumeChangelog(ctx: Context): String? {
        val store = Store(ctx)
        // Reconcile first so a just-installed build counts.
        reconcilePending(ctx, store, false)
        val v = store.get("update_changelog_version") ?: return null
        if (v != VERSION) return null
        if (store.get("update_changelog_shown") == v) return null
        store.put("update_changelog_shown", v)
        val notes = store.get("update_changelog_notes") ?: ""
        return if (notes.isEmpty()) "Updated to v$v automatically"
            else "Updated to v$v: $notes"
    }

    /** Automatic install entry: download, verify, and present
     *  Android's install prompt (or silent self-update) as
     *  soon as a build is detected — opening check and hourly
     *  background worker alike, no in-app press. Only a
     *  quarantined (rolled-back) build is held; manual
     *  bypasses that too. A background re-prompt of a build
     *  whose prompt was waved off waits 6 h so it cannot nag
     *  hourly, but the next app opening (fromOpening)
     *  re-presents it immediately. Returns true if installing. */
    fun autoInstall(ctx: Context, update: Update, manual: Boolean = false,
                    fromOpening: Boolean = false): Boolean {
        val store = Store(ctx)
        if (!manual) {
            if (store.get("update_quarantined") == update.fingerprint) {
                DiagLog.log(ctx, "update: v${update.version} quarantined — not auto-installing")
                return false
            }
            val lastAttempt = store.get("update_auto_attempt_at")?.toLongOrNull() ?: 0L
            if (!fromOpening &&
                store.get("update_auto_attempt_fp") == update.fingerprint &&
                System.currentTimeMillis() - lastAttempt < 6 * 3600_000L) {
                DiagLog.log(ctx, "update: v${update.version} prompt already shown recently — re-presents on next opening")
                return false
            }
        }
        if (!manual && !ctx.packageManager.canRequestPackageInstalls()) {
            DiagLog.log(ctx, "update: install permission not granted — " +
                "open Companion once and allow installing apps; will retry automatically after")
            return false
        }
        if (!manual) {
            store.put("update_auto_attempt_fp", update.fingerprint)
            store.put("update_auto_attempt_at", System.currentTimeMillis().toString())
        }
        try {
            downloadAndInstall(ctx, update)
        } catch (e: Exception) {
            // A failed download/verify never presented a
            // prompt, so it must not arm the 6 h re-prompt
            // guard — the worker's backoff retries untouched.
            if (!manual) {
                store.put("update_auto_attempt_fp", null)
                store.put("update_auto_attempt_at", null)
            }
            throw e
        }
        return true
    }

    /** Download APK and hand to the system installer. Blocking.
     *  Delta first (patched 2026-12-31), full on any
     *  mismatch/missing/error — never partial. The verified
     *  APK stays in filesDir/updates as the next delta's
     *  base (newest two kept); in-flight bytes carry a
     *  .download suffix and only take the real .apk name
     *  after size + SHA-256 + signer verification. */
    fun downloadAndInstall(ctx: Context, update: Update) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:" + ctx.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            throw ApiException("Allow installing apps from Homestead Companion, then tap Update again.")
        }
        val dir = File(ctx.filesDir, "updates").apply { mkdirs() }
        // Older builds cached in cacheDir; a base there still
        // counts, then everything lives in filesDir (the
        // system may clear cacheDir under storage pressure).
        val legacyDir = File(ctx.cacheDir, "updates")
        val file = File(dir, "Homestead-Companion-v${update.version}.apk")
        val partial = File(dir, file.name + ".download")
        DiagLog.noteServerDate(lastServerDate)
        DiagLog.logUpdatePreflight(ctx, file.name,
            update.fingerprint.split("|").getOrNull(1)
                ?.toLongOrNull() ?: 0L, dir)
        DiagLog.log(ctx, "update: downloading v${update.version} " +
            "(patched=${update.patched})")
        val downloadStarted = System.currentTimeMillis()
        var verifyStarted = 0L
        val store = Store(ctx)
        try {
            val outcome = try {
                tryDeltaDownload(ctx, update, dir, legacyDir, partial)
            } catch (e: Exception) {
                val reason = e.message ?: e.javaClass.simpleName
                DiagLog.log(ctx, "update: delta fallback — " +
                    "full reason=$reason; downloading full " +
                    "${file.name}")
                Http.download(ctx, update.url, partial)
                "full reason=$reason"
            }
            store.put("update_last_delta", outcome)
            DiagLog.log(ctx, "update: download complete " +
                "bytes=${partial.length()} " +
                "ms=${System.currentTimeMillis() - downloadStarted}")
            verifyStarted = System.currentTimeMillis()
            val parts = update.fingerprint.split("|")
            val expectedSize = parts.getOrNull(1)?.toLongOrNull()
            val expectedDigest = parts.getOrNull(3)
                ?.removePrefix("sha256:")?.takeIf { it.length == 64 }
            val magic = ByteArray(2)
            val magicLen = partial.inputStream().use { it.read(magic) }
            val digestOk = expectedDigest != null &&
                sha256(partial).equals(expectedDigest, ignoreCase = true)
            if (partial.length() == 0L ||
                expectedSize == null || expectedSize <= 0 ||
                partial.length() != expectedSize ||
                magicLen < 2 || magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte() ||
                !digestOk
            ) {
                DiagLog.log(ctx, "update: download of v${update.version} failed verification — not installing, current version untouched")
                throw ApiException("Download failed verification — try again.")
            }
            verifySignerAndPackage(ctx, partial, update)
            file.delete()
            check(partial.renameTo(file)) {
                "verified APK rename failed"
            }
            Delta.pruneCache(dir, 2, file)
        } catch (e: Exception) {
            partial.delete()
            throw e
        }
        DiagLog.log(ctx, "update: v${update.version} verified (size + SHA-256 + signer) in ${System.currentTimeMillis() - verifyStarted}ms — installing automatically")
        store.put("update_pending_fingerprint", update.fingerprint)
        store.put("update_pending_version", update.version)
        store.put("update_pending_at", System.currentTimeMillis().toString())
        store.put("update_pending_notes", update.notes)
        store.put("update_cached", null)
        installViaSession(ctx, file, update)
    }

    /** Delta path: manifest -> cached base -> delta ->
     *  reconstruct into [partial], every hash verified.
     *  Returns the outcome line; throws with the fallback
     *  reason on anything missing or mismatched. */
    private fun tryDeltaDownload(
        ctx: Context, update: Update, dir: File,
        legacyDir: File, partial: File,
    ): String {
        if (update.manifestUrl.isEmpty()) {
            throw IllegalStateException("no-manifest")
        }
        val parts = update.fingerprint.split("|")
        val assetName = parts.getOrNull(0)
            ?: throw IllegalStateException("fingerprint malformed")
        val fullSize = parts.getOrNull(1)?.toLongOrNull()
            ?: throw IllegalStateException("fingerprint malformed")
        val fullSha = parts.getOrNull(3)?.removePrefix("sha256:")
            ?.takeIf { it.length == 64 }
            ?: throw IllegalStateException(
                "release provides no SHA-256 digest")
        val r = Http.request("GET", update.manifestUrl, headers = mapOf(
            "Accept" to "application/json",
            "User-Agent" to "HomesteadCompanion/$VERSION"))
        if (r.status != 200) {
            throw IllegalStateException(
                "manifest fetch HTTP ${r.status}")
        }
        require(r.body.length <= 1_000_000) { "manifest implausibly large" }
        val deltas = Delta.selectDeltas(
            r.body, "homestead-companion", update.version,
            "android", assetName, fullSha, fullSize)
        val (base, delta) = Delta.findCachedBase(
            listOf(dir, legacyDir), deltas)
            ?: throw IllegalStateException(
                "no cached previous installer matching manifest")
        DiagLog.log(ctx, "update: delta base ${base.name} " +
            "(${delta.fromSize} bytes) matches manifest; " +
            "downloading delta ${delta.deltaAsset} " +
            "(${delta.deltaSize} bytes vs $fullSize full)")
        val deltaUrl = update.manifestUrl
            .substringBeforeLast('/') + "/" + delta.deltaAsset
        val deltaFile = File(dir, delta.deltaAsset + ".download")
        try {
            Http.download(ctx, deltaUrl, deltaFile)
            val deltaBytes = deltaFile.readBytes()
            require(deltaBytes.size.toLong() == delta.deltaSize &&
                Delta.sha256(deltaBytes)
                    .equals(delta.deltaSha256, ignoreCase = true)) {
                "delta size/SHA-256 mismatch"
            }
            val old = base.readBytes()
            require(Delta.sha256(old)
                .equals(delta.fromSha256, ignoreCase = true)) {
                "cached base changed under us"
            }
            val new = Delta.applyBsdiff(old, deltaBytes)
            require(new.size.toLong() == fullSize &&
                Delta.sha256(new).equals(fullSha, ignoreCase = true)) {
                "reconstructed installer hash mismatch"
            }
            partial.writeBytes(new)
        } finally {
            deltaFile.delete()
        }
        val outcome = "delta-applied delta_bytes=${delta.deltaSize} " +
            "full_bytes=$fullSize saved=${fullSize - delta.deltaSize}"
        DiagLog.log(ctx, "update: $outcome")
        return outcome
    }

    /** The APK must be this package, not a downgrade, and
     *  signed with the same certificate as the installed app. */
    private fun verifySignerAndPackage(ctx: Context, file: File, update: Update) {
        val pm = ctx.packageManager
        val flags = PackageManager.GET_SIGNING_CERTIFICATES
        val archive = pm.getPackageArchiveInfo(file.absolutePath, flags)
            ?: throw ApiException("Downloaded file is not a readable APK — not installing.")
        if (archive.packageName != ctx.packageName) {
            throw ApiException("Downloaded APK is a different app — not installing.")
        }
        val installed = pm.getPackageInfo(ctx.packageName, flags)
        if (archive.longVersionCode < installed.longVersionCode) {
            throw ApiException("Downloaded APK is older than the installed app — not installing.")
        }
        fun certs(info: android.content.pm.PackageInfo): Set<String> =
            (info.signingInfo?.apkContentsSigners ?: emptyArray())
                .map { MessageDigest.getInstance("SHA-256").digest(it.toByteArray())
                    .joinToString("") { b -> "%02x".format(b) } }.toSet()
        val a = certs(archive); val b = certs(installed)
        if (a.isEmpty() || b.isEmpty() || a.intersect(b).isEmpty()) {
            DiagLog.log(ctx, "update: signer mismatch for v${update.version} — not installing")
            throw ApiException("Downloaded APK signer does not match — not installing.")
        }
    }

    /** PackageInstaller session. On Android 12+ an app
     *  updating ITSELF, holding REQUEST_INSTALL_PACKAGES and
     *  declaring UPDATE_PACKAGES_WITHOUT_USER_ACTION, may ask
     *  for no user action — a legitimate silent self-update.
     *  Android may still demand confirmation (older OS,
     *  permission not granted); the receiver then surfaces
     *  the system prompt directly, no in-app press first. */
    private fun installViaSession(ctx: Context, file: File, update: Update) {
        val installStarted = System.currentTimeMillis()
        val installer = ctx.packageManager.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(ctx.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(
                PackageInstaller.SessionParams.USER_ACTION_NOT_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            file.inputStream().use { input ->
                session.openWrite("update.apk", 0, file.length()).use { out ->
                    input.copyTo(out)
                    session.fsync(out)
                }
            }
            val intent = Intent(ctx, UpdateInstallReceiver::class.java)
                .setAction("com.shawnrodis.homesteadcompanion.UPDATE_INSTALL")
            val pending = PendingIntent.getBroadcast(
                ctx, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_MUTABLE)
            session.commit(pending.intentSender)
        }
        DiagLog.log(ctx, "update: install session committed for v${update.version} in ${System.currentTimeMillis() - installStarted}ms (bytes=${file.length()})")
    }

    private fun sha256(file: File): String {
        val md = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buf = ByteArray(64 * 1024)
            while (true) {
                val n = input.read(buf)
                if (n < 0) break
                md.update(buf, 0, n)
            }
        }
        return md.digest().joinToString("") { "%02x".format(it) }
    }

    private fun compareVersions(a: String, b: String): Int {
        fun parts(v: String) = v.split(".").map {
            it.takeWhile { c -> c.isDigit() }.toIntOrNull() ?: 0
        }
        val pa = parts(a)
        val pb = parts(b)
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}

/** Hourly background update check + automatic install. */
class UpdateWorker(ctx: Context, params: WorkerParameters) : Worker(ctx, params) {
    override fun doWork(): Result {
        return try {
            val found = Updater.check(applicationContext, force = true, clearPending = false, trigger = "background")
            if (found != null) {
                DiagLog.log(applicationContext,
                    "update: background check found v${found.version} — auto-installing")
                Updater.autoInstall(applicationContext, found)
            }
            Result.success()
        } catch (e: Exception) {
            DiagLog.log(applicationContext,
                "update: background check/install failed (${e.javaClass.simpleName}: ${e.message}) — WorkManager backoff")
            Result.retry()
        }
    }
}

/** PackageInstaller result: surface the system confirmation
 *  directly when Android demands one; log success/failure. */
class UpdateInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(PackageInstaller.EXTRA_STATUS, -1)
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                DiagLog.log(context, "update: Android requires install confirmation — showing system prompt")
                val confirm = intent.getParcelableExtra<Intent>(Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                    try {
                        context.startActivity(confirm)
                    } catch (e: Exception) {
                        // Background activity-launch restriction:
                        // earliest allowed surface is a
                        // high-priority notification now, and
                        // the next opening re-presents the prompt.
                        DiagLog.log(context, "update: system prompt blocked from background (${e.javaClass.simpleName}) — notification posted; next opening re-presents it")
                        notifyInstallReady(context, confirm)
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS ->
                DiagLog.log(context, "update: install succeeded")
            else -> DiagLog.log(context,
                "update: install failed (status $status: " +
                    intent.getStringExtra(PackageInstaller.EXTRA_STATUS_MESSAGE) + ")")
        }
    }

    private fun notifyInstallReady(context: Context, confirm: Intent) {
        val nm = context.getSystemService(NotificationManager::class.java) ?: return
        // One-time tap-to-confirm install prompt, not persistent
        // status: stays HIGH on purpose so a blocked system
        // prompt isn't buried in the silent section.
        nm.createNotificationChannel(NotificationChannel(
            "updates", "App updates", NotificationManager.IMPORTANCE_HIGH))
        DiagLog.log(context, "update: install-ready channel updates " +
            "importance=${nm.getNotificationChannel("updates")?.importance} " +
            "(HIGH=${NotificationManager.IMPORTANCE_HIGH})")
        val pending = PendingIntent.getActivity(
            context, 7, confirm,
            PendingIntent.FLAG_UPDATE_CURRENT or PendingIntent.FLAG_IMMUTABLE)
        val notif = NotificationCompat.Builder(context, "updates")
            .setSmallIcon(android.R.drawable.stat_sys_download_done)
            .setContentTitle("Homestead Companion update ready")
            .setContentText("Tap to confirm the install Android asked for.")
            .setContentIntent(pending)
            .setAutoCancel(true)
            .build()
        // Own id: 18783 is the OpenVPN foreground-service
        // notification; posting this HIGH prompt on it
        // replaced that notification under a different
        // channel. Reserved: 18782 listen, 18783 OpenVPN,
        // 18784 ring, 18785 here.
        try { nm.notify(18785, notif) } catch (e: Exception) { /* no notif permission */ }
    }
}
