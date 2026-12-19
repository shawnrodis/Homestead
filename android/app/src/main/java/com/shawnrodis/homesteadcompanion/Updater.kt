package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.content.Intent
import android.net.Uri
import android.provider.Settings
import androidx.core.content.FileProvider
import org.json.JSONArray
import java.io.File

/** Same update system as desktop: GitHub check on every open, banner, in-app APK download, system installer. Companion
 *  releases are prereleases tagged companion-vX.Y.Z so the desktop
 *  updater (which reads /releases/latest) never sees them. Patch
 *  detection: same version, different asset fingerprint
 *  (name|size|updated_at|digest) = patched build available.
 *  Checks on every opening, no throttle. A copy with no recorded
 *  fingerprint (installed by hand) is offered the current build
 *  once, so patches shipped before its first check are not missed;
 *  dismissing records that fingerprint. Android always shows the
 *  system installer prompt for sideloaded apps — the download is
 *  verified (size + APK magic) before it is handed over. */
object Updater {
    const val VERSION = "0.3.3"
    private const val RELEASES =
        "https://api.github.com/repos/shawnrodis/Homestead/releases?per_page=20"

    data class Update(val version: String, val url: String, val fingerprint: String, val patched: Boolean)

    /** Blocking; call off-main. Returns update or null. */
    fun check(ctx: Context, force: Boolean): Update? {
        val store = Store(ctx)
        val r = Http.request("GET", RELEASES, headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "HomesteadCompanion/$VERSION",
        ))
        if (r.status != 200) throw ApiException("Update check failed (HTTP ${r.status}).")
        val releases = JSONArray(r.body)
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            val tag = rel.optString("tag_name")
            if (!tag.startsWith("companion-v")) continue
            val version = tag.removePrefix("companion-v")
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk")) continue
                val fp = listOf(
                    name, a.optLong("size").toString(),
                    a.optString("updated_at"), a.optString("digest"),
                ).joinToString("|")
                val installed = store.get("update_installed_fingerprint")
                val dismissed = store.get("update_dismissed")
                if (fp == dismissed && !force) return null // manual check re-offers
                val cmp = compareVersions(version, VERSION)
                return when {
                    cmp > 0 -> Update(version, a.optString("browser_download_url"), fp, false)
                    cmp == 0 && installed != fp ->
                        Update(version, a.optString("browser_download_url"), fp, true)
                    else -> null
                }
            }
            return null // newest companion release has no APK; stop
        }
        return null
    }

    /** Newest companion build regardless of patch state, for
     *  Reinstall / patch. Null if it would be a downgrade. */
    fun latest(ctx: Context): Update? {
        val r = Http.request("GET", RELEASES, headers = mapOf(
            "Accept" to "application/vnd.github+json",
            "User-Agent" to "HomesteadCompanion/$VERSION",
        ))
        if (r.status != 200) throw ApiException("Update check failed (HTTP ${r.status}).")
        val releases = JSONArray(r.body)
        for (i in 0 until releases.length()) {
            val rel = releases.optJSONObject(i) ?: continue
            val tag = rel.optString("tag_name")
            if (!tag.startsWith("companion-v")) continue
            val version = tag.removePrefix("companion-v")
            if (compareVersions(version, VERSION) < 0) return null
            val assets = rel.optJSONArray("assets") ?: continue
            for (j in 0 until assets.length()) {
                val a = assets.optJSONObject(j) ?: continue
                val name = a.optString("name")
                if (!name.endsWith(".apk")) continue
                val fp = listOf(
                    name, a.optLong("size").toString(),
                    a.optString("updated_at"), a.optString("digest"),
                ).joinToString("|")
                return Update(version, a.optString("browser_download_url"), fp,
                    compareVersions(version, VERSION) == 0)
            }
            return null
        }
        return null
    }

    fun dismiss(ctx: Context, update: Update) {
        Store(ctx).put("update_dismissed", update.fingerprint)
    }

    /** Download APK and hand to the system installer. Blocking. */
    fun downloadAndInstall(ctx: Context, update: Update) {
        val dir = File(ctx.cacheDir, "updates").apply { mkdirs() }
        val file = File(dir, "Homestead-Companion-v${update.version}.apk")
        Http.download(update.url, file)
        val expected = update.fingerprint.split("|").getOrNull(1)?.toLongOrNull()
        val magic = ByteArray(2); val magicLen = file.inputStream().use { it.read(magic) }
        if (file.length() == 0L || (expected != null && expected > 0 && file.length() != expected)
            || magicLen < 2 || magic[0] != 'P'.code.toByte() || magic[1] != 'K'.code.toByte()) {
            file.delete()
            throw ApiException("Download failed verification — try again.")
        }
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES).apply {
                data = Uri.parse("package:" + ctx.packageName)
                addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
            })
            throw ApiException("Allow installing apps from Homestead Companion, then tap Update again.")
        }
        Store(ctx).put("update_installed_fingerprint", update.fingerprint)
        val uri = FileProvider.getUriForFile(ctx, ctx.packageName + ".files", file)
        val intent = Intent(Intent.ACTION_VIEW).apply {
            setDataAndType(uri, "application/vnd.android.package-archive")
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION or Intent.FLAG_ACTIVITY_NEW_TASK)
        }
        ctx.startActivity(intent)
    }

    private fun compareVersions(a: String, b: String): Int {
        val pa = a.split(".").map { it.toIntOrNull() ?: 0 }
        val pb = b.split(".").map { it.toIntOrNull() ?: 0 }
        for (i in 0 until maxOf(pa.size, pb.size)) {
            val d = (pa.getOrElse(i) { 0 }) - (pb.getOrElse(i) { 0 })
            if (d != 0) return d
        }
        return 0
    }
}
