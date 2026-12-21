package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File
import java.security.MessageDigest

/** Same update system as desktop: GitHub check on open, banner,
 *  in-app APK download, system installer. Companion releases are
 *  prereleases tagged companion-vX.Y.Z so the desktop updater
 *  (which reads /releases/latest) never sees them. Patch
 *  detection: same version, different asset fingerprint
 *  (name|size|updated_at|digest) = patched build available.
 *  A copy with no recorded fingerprint (installed by hand) is
 *  offered the current build once, so patches shipped before its
 *  first check are not missed; dismissing records that
 *  fingerprint. Android always shows the system installer
 *  prompt for sideloaded apps — the download is verified
 *  (size + SHA-256 digest + APK magic) before it is handed over.
 *
 *  Audit fixes (2026-12-19): VERSION comes from BuildConfig
 *  (single source in build.gradle.kts, no stale constant);
 *  the release list is scanned whole (per_page=100, highest
 *  companion version wins — desktop releases can push the
 *  companion prerelease down the list, and list order is not
 *  version order); automatic checks throttle to 6h with the
 *  last result cached so the banner survives reopens without
 *  burning GitHub's unauthenticated rate limit; the SHA-256
 *  digest in the fingerprint is actually verified; install
 *  permission is checked before downloading; and the
 *  fingerprint is only recorded as installed once the package
 *  manager's lastUpdateTime proves the install happened — a
 *  cancelled installer re-offers instead of silently
 *  swallowing the patch forever. */
object Updater {
    val VERSION: String = BuildConfig.VERSION_NAME
    private const val RELEASES =
        "https://api.github.com/repos/shawnrodis/Homestead/releases?per_page=100"
    // 30 min, not 6 h: a same-version patch shipped an hour after
    // install was never offered because the open-check was still
    // throttled with an empty cache (field, 2026-12-21).
    private const val THROTTLE_MS = 30L * 60 * 1000
    private const val PENDING_GRACE_MS = 10L * 60 * 1000

    data class Update(val version: String, val url: String, val fingerprint: String, val patched: Boolean)

    /** Blocking; call off-main. Returns update or null. */
    fun check(ctx: Context, force: Boolean): Update? {
        val store = Store(ctx)
        reconcilePending(ctx, store, force)
        val now = System.currentTimeMillis()
        val last = store.get("update_last_check")?.toLongOrNull() ?: 0L
        if (!force && now - last < THROTTLE_MS) {
            return cachedUpdate(store)
        }
        val newest = try {
            fetchNewest()
        } catch (e: Exception) {
            // Record the attempt so a rate-limited/offline phone
            // does not hammer GitHub on every open; a manual
            // check (force) always retries immediately.
            store.put("update_last_check", now.toString())
            throw e
        }
        store.put("update_last_check", now.toString())
        val found = newest?.let { candidate ->
            val installed = store.get("update_installed_fingerprint")
            val dismissed = store.get("update_dismissed")
            val pending = store.get("update_pending_fingerprint")
            val cmp = compareVersions(candidate.version, VERSION)
            when {
                candidate.fingerprint == dismissed && !force -> null
                candidate.fingerprint == pending && !force -> null // installer in flight
                cmp > 0 -> candidate.copy(patched = false)
                cmp == 0 && installed != candidate.fingerprint ->
                    candidate.copy(patched = true)
                else -> null
            }
        }
        if (found != null) {
            store.put("update_cached", listOf(
                found.version, found.url, found.fingerprint,
                if (found.patched) "1" else "0",
            ).joinToString("\n"))
            DiagLog.log(ctx, "update: ${if (found.patched) "patched build" else "v${found.version}"} available")
        } else {
            store.put("update_cached", null)
        }
        return found
    }

    /** Last check's result, revalidated against dismiss/install
     *  state, for throttled opens. */
    private fun cachedUpdate(store: Store): Update? {
        val parts = store.get("update_cached")?.split("\n") ?: return null
        if (parts.size != 4) return null
        val update = Update(parts[0], parts[1], parts[2], parts[3] == "1")
        if (update.fingerprint == store.get("update_dismissed")) return null
        if (update.fingerprint == store.get("update_pending_fingerprint")) return null
        val cmp = compareVersions(update.version, VERSION)
        if (cmp < 0) return null
        if (cmp == 0 && update.fingerprint == store.get("update_installed_fingerprint")) return null
        return update
    }

    /** Newest companion build regardless of patch state, for
     *  Reinstall / patch. Null if it would be a downgrade. */
    fun latest(ctx: Context): Update? {
        val newest = fetchNewest() ?: return null
        if (compareVersions(newest.version, VERSION) < 0) return null
        return newest.copy(patched = compareVersions(newest.version, VERSION) == 0)
    }

    /** Highest companion-v* release with an APK asset, scanning
     *  the whole list. Drafts are skipped; desktop tags never
     *  match the prefix, so prerelease/full-release flag on the
     *  companion release itself does not matter here. */
    private fun fetchNewest(): Update? {
        val r = Http.request("GET", RELEASES, headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "HomesteadCompanion/$VERSION",
        ))
        if (r.status != 200) throw ApiException("Update check failed (HTTP ${r.status}).")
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
            val updated = a.optString("updated_at")
            val better = best == null ||
                compareVersions(version, best!!.version) > 0 ||
                (compareVersions(version, best!!.version) == 0 && updated > bestUpdated)
            if (!better) continue
            val fp = listOf(
                a.optString("name"), a.optLong("size").toString(),
                updated, a.optString("digest"),
            ).joinToString("|")
            best = Update(version, a.optString("browser_download_url"), fp, false)
            bestUpdated = updated
        }
        return best
    }

    fun dismiss(ctx: Context, update: Update) {
        val store = Store(ctx)
        store.put("update_dismissed", update.fingerprint)
        store.put("update_cached", null)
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
                clearPending(store)
                DiagLog.log(ctx, "update: install of v$pendingVersion confirmed")
            }
            force || System.currentTimeMillis() - pendingAt > PENDING_GRACE_MS -> {
                clearPending(store)
                DiagLog.log(ctx, "update: pending install of v$pendingVersion not confirmed, will re-offer")
            }
        }
    }

    private fun clearPending(store: Store) {
        store.put("update_pending_fingerprint", null)
        store.put("update_pending_version", null)
        store.put("update_pending_at", null)
    }

    /** Download APK and hand to the system installer. Blocking. */
    fun downloadAndInstall(ctx: Context, update: Update) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:" + ctx.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            throw ApiException("Allow installing apps from Homestead Companion, then tap Update again.")
        }
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() } // no stale APKs pile up
        val file = File(dir, "Homestead-Companion-v${update.version}.apk")
        try {
            Http.download(ctx, update.url, file)
            val parts = update.fingerprint.split("|")
            val expectedSize = parts.getOrNull(1)?.toLongOrNull()
            val expectedDigest = parts.getOrNull(3)
                ?.removePrefix("sha256:")?.takeIf { it.length == 64 }
            val magic = ByteArray(2)
            val magicLen = file.inputStream().use { it.read(magic) }
            val digestOk = expectedDigest == null ||
                sha256(file).equals(expectedDigest, ignoreCase = true)
            if (file.length() == 0L ||
                (expectedSize != null && expectedSize > 0 && file.length() != expectedSize) ||
                magicLen < 2 || magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte() ||
                !digestOk
            ) {
                DiagLog.log(ctx, "update: download of v${update.version} failed verification")
                throw ApiException("Download failed verification — try again.")
            }
        } catch (e: Exception) {
            file.delete()
            throw e
        }
        val store = Store(ctx)
        store.put("update_pending_fingerprint", update.fingerprint)
        store.put("update_pending_version", update.version)
        store.put("update_pending_at", System.currentTimeMillis().toString())
        store.put("update_cached", null)
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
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
