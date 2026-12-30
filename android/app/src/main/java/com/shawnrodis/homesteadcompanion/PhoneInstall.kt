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
import org.json.JSONObject
import java.io.File
import java.security.MessageDigest
import kotlin.concurrent.thread

/** Send to phone: a paired desktop (Launching Reality via
 *  Homestead's authenticated reverse channel) asks this
 *  phone to install/update a fleet app. The command is
 *  allowlisted and re-validated here; it only ever prompts.
 *  Nothing downloads or installs until the user confirms in
 *  Companion, the APK is verified (size + SHA-256 + package
 *  + signer when already installed), and Android's own
 *  installer confirmation is always required — never silent,
 *  including for Companion itself on this path. */
object PhoneInstall {
    private const val KEY = "phone_install_pending"
    val packages = mapOf(
        "Toolbox" to "com.shawnrodis.toolbox",
        "PhotoCraftExpress" to "com.shawnrodis.photocraftexpress",
        "Homestead" to "com.shawnrodis.homesteadcompanion",
    )

    fun valid(cmd: JSONObject): Boolean {
        val repo = cmd.optString("repo")
        val kind = cmd.optString("kind")
        val url = cmd.optString("url")
        if (cmd.optString("id").isEmpty()) return false
        return when {
            kind == "apk" && repo in packages ->
                url.startsWith("https://github.com/shawnrodis/" +
                    "$repo/releases/download/") &&
                url.endsWith(".apk") &&
                cmd.optLong("size") > 0 &&
                cmd.optString("digest")
                    .removePrefix("sha256:").let {
                        it.length == 64 && it.all { c ->
                            c.isDigit() || c in 'a'..'f' ||
                                c in 'A'..'F' } }
            kind == "web" && repo in setOf("Toolbox", "Lumpiacraft") ->
                url.startsWith(
                    "https://shawnrodis.github.io/$repo/")
            // Reverse manage from desktop Launching Reality:
            // open/uninstall prompt on this phone first;
            // status is a read-only fleet report.
            kind in setOf("open", "uninstall") ->
                repo in packages
            kind == "status" ->
                repo in packages || repo == "Lumpiacraft"
            else -> false
        }
    }

    /** Installed fleet apps on this phone (read-only,
     *  <queries> packages only). Lumpiacraft is web-only. */
    fun statusApps(ctx: Context): org.json.JSONArray {
        val pm = ctx.packageManager
        val out = org.json.JSONArray()
        for ((repo, pkg) in packages) {
            val row = JSONObject().put("repo", repo)
                .put("package", pkg)
            try {
                val info = if (Build.VERSION.SDK_INT >= 33)
                    pm.getPackageInfo(pkg,
                        PackageManager.PackageInfoFlags.of(0))
                else @Suppress("DEPRECATION")
                    pm.getPackageInfo(pkg, 0)
                row.put("installed", true)
                    .put("version", info.versionName ?: "")
                    .put("build",
                        if (Build.VERSION.SDK_INT >= 28)
                            info.longVersionCode
                        else @Suppress("DEPRECATION")
                            info.versionCode.toLong())
                    .put("launchable",
                        pm.getLaunchIntentForPackage(pkg)
                            != null)
            } catch (e: Exception) {
                row.put("installed", false)
                    .put("version", "").put("build", 0)
                    .put("launchable", false)
            }
            out.put(row)
        }
        out.put(JSONObject().put("repo", "Lumpiacraft")
            .put("package", "").put("installed", false)
            .put("version", "").put("build", 0)
            .put("launchable", false)
            .put("web_only", true))
        return out
    }

    /** Authenticated command in: store + prompt, never act
     *  (status answers read-only, no prompt). */
    fun receive(ctx: Context, cmd: JSONObject): Pair<Int, JSONObject> {
        if (!valid(cmd)) {
            DiagLog.log(ctx, "phone-install: REFUSED invalid " +
                "command repo=${cmd.optString("repo")} " +
                "kind=${cmd.optString("kind")}")
            return 400 to JSONObject().put("error",
                "not an allowlisted verified phone app")
        }
        if (cmd.optString("kind") == "status") {
            val apps = statusApps(ctx)
            DiagLog.log(ctx, "phone-manage: status report " +
                "for paired desktop: " +
                (0 until apps.length()).joinToString(", ") {
                    val r = apps.optJSONObject(it)
                    "${r?.optString("repo")}=" +
                    if (r?.optBoolean("installed") == true)
                        "v${r.optString("version")}" +
                        " build ${r.optLong("build")}"
                    else "not installed" })
            return 200 to JSONObject().put("ok", true)
                .put("apps", apps)
        }
        Store(ctx).put(KEY, cmd.toString())
        DiagLog.log(ctx, "phone-install: prompt stored " +
            "${cmd.optString("repo")} " +
            "v${cmd.optString("version")} " +
            "kind=${cmd.optString("kind")} — waiting for " +
            "user confirmation on this phone")
        notifyPrompt(ctx, cmd)
        return 200 to JSONObject().put("ok", true)
            .put("prompted", true)
    }

    fun pending(ctx: Context): JSONObject? =
        Store(ctx).get(KEY)?.let {
            try { JSONObject(it) } catch (e: Exception) { null }
        }?.takeIf { valid(it) }

    fun decline(ctx: Context) {
        val cmd = pending(ctx) ?: return
        Store(ctx).put(KEY, null)
        DiagLog.log(ctx, "phone-install: user declined " +
            cmd.optString("repo"))
        report(ctx, cmd, "declined",
            "declined on the phone")
    }

    /** Install/update pressed on this phone (Apps tab):
     *  same verified path as Send to phone. The caller
     *  already confirmed in a dialog; Android confirms
     *  again. Returns false when the catalog gave no
     *  verified asset (caller falls back to browser). */
    fun installLocal(ctx: Context, repo: String,
                     name: String, version: String?,
                     url: String?, size: Long?,
                     digest: String?): Boolean {
        if (url == null || size == null || digest == null)
            return false
        val cmd = JSONObject()
            .put("id", "local-" +
                System.currentTimeMillis())
            .put("repo", repo).put("kind", "apk")
            .put("name", name)
            .put("version", version ?: "")
            .put("url", url).put("size", size)
            .put("digest", digest)
        if (!valid(cmd)) {
            DiagLog.log(ctx, "phone-install: local install " +
                "refused, catalog asset not verified " +
                "repo=$repo")
            return false
        }
        Store(ctx).put(KEY, cmd.toString())
        DiagLog.log(ctx, "phone-install: local install " +
            "confirmed in Apps tab repo=$repo " +
            "v${version ?: "?"}")
        confirm(ctx)
        return true
    }

    /** User confirmed in Companion. Blocking download/verify
     *  runs on a thread; Android installer then confirms. */
    fun confirm(ctx: Context) {
        val cmd = pending(ctx) ?: return
        Store(ctx).put(KEY, null)
        DiagLog.log(ctx, "phone-install: user confirmed " +
            "${cmd.optString("repo")} " +
            "v${cmd.optString("version")}")
        val kind = cmd.optString("kind")
        if (kind == "open" || kind == "uninstall") {
            confirmManage(ctx, cmd, kind)
            return
        }
        report(ctx, cmd, "confirmed",
            "confirmed on the phone; downloading")
        if (kind == "web") {
            ctx.startActivity(Intent(Intent.ACTION_VIEW,
                Uri.parse(cmd.optString("url")))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK))
            report(ctx, cmd, "installed",
                "web version opened on the phone")
            return
        }
        thread(name = "phone-install") {
            try {
                downloadVerifyInstall(ctx, cmd)
            } catch (e: Exception) {
                DiagLog.log(ctx, "phone-install: FAILED " +
                    "${cmd.optString("repo")}: ${e.message}")
                report(ctx, cmd, "failed",
                    e.message ?: "download failed")
            }
        }
    }

    /** Open/uninstall confirmed on this phone. Open uses
     *  the launch intent; uninstall goes through
     *  PackageInstaller so Android confirms and the result
     *  is reported. Unsupported/not-installed is honest. */
    private fun confirmManage(ctx: Context,
                              cmd: JSONObject, kind: String) {
        val repo = cmd.optString("repo")
        val pkg = packages[repo]
        if (pkg == null) {
            report(ctx, cmd, "failed",
                "unsupported: $repo has no Android app")
            return
        }
        DiagLog.log(ctx, "phone-manage: user confirmed " +
            "$kind $repo ($pkg) on this phone")
        try {
            if (kind == "open") {
                val intent = ctx.packageManager
                    .getLaunchIntentForPackage(pkg)
                    ?: throw ApiException(
                        "$repo is not installed or has " +
                        "no launchable screen on this phone")
                intent.addFlags(
                    Intent.FLAG_ACTIVITY_NEW_TASK)
                ctx.startActivity(intent)
                DiagLog.log(ctx, "phone-manage: opened " +
                    "$repo on this phone")
                report(ctx, cmd, "opened",
                    "opened on the phone")
            } else {
                Store(ctx).put("phone_install_inflight",
                    cmd.toString())
                val intent = Intent(ctx,
                    PhoneInstallReceiver::class.java)
                    .setAction("com.shawnrodis." +
                        "homesteadcompanion.PHONE_INSTALL")
                val pending = PendingIntent.getBroadcast(
                    ctx, pkg.hashCode(), intent,
                    PendingIntent.FLAG_UPDATE_CURRENT or
                        PendingIntent.FLAG_MUTABLE)
                ctx.packageManager.packageInstaller
                    .uninstall(pkg, pending.intentSender)
                DiagLog.log(ctx, "phone-manage: uninstall " +
                    "$repo waiting for Android " +
                    "confirmation on this phone")
                report(ctx, cmd, "uninstall-prompted",
                    "Android uninstall confirmation " +
                    "shown on the phone")
            }
        } catch (e: Exception) {
            DiagLog.log(ctx, "phone-manage: $kind $repo " +
                "FAILED: ${e.message}")
            report(ctx, cmd, "failed",
                e.message ?: "$kind failed on the phone")
        }
    }

    private fun downloadVerifyInstall(ctx: Context,
                                      cmd: JSONObject) {
        if (!ctx.packageManager.canRequestPackageInstalls()) {
            ctx.startActivity(Intent(
                Settings.ACTION_MANAGE_UNKNOWN_APP_SOURCES)
                .apply {
                    data = Uri.parse("package:" + ctx.packageName)
                    addFlags(Intent.FLAG_ACTIVITY_NEW_TASK)
                })
            throw ApiException("Allow installing apps from " +
                "Homestead Companion, then Send to phone again.")
        }
        val repo = cmd.optString("repo")
        val dir = File(ctx.cacheDir, "phone-install")
            .apply { mkdirs() }
        dir.listFiles()?.forEach { it.delete() }
        val file = File(dir, "$repo.apk")
        val started = System.currentTimeMillis()
        DiagLog.log(ctx, "phone-install: downloading $repo " +
            "v${cmd.optString("version")} " +
            "bytes=${cmd.optLong("size")}")
        Http.download(ctx, cmd.optString("url"), file)
        val expected = cmd.optString("digest")
            .removePrefix("sha256:")
        val digestOk = sha256(file)
            .equals(expected, ignoreCase = true)
        if (file.length() != cmd.optLong("size") || !digestOk) {
            file.delete()
            throw ApiException("Download failed verification " +
                "(size/SHA-256) — not installing.")
        }
        val pm = ctx.packageManager
        val archive = pm.getPackageArchiveInfo(
            file.absolutePath,
            PackageManager.GET_SIGNING_CERTIFICATES)
            ?: throw ApiException(
                "Downloaded file is not a readable APK.")
        if (archive.packageName != packages[repo]) {
            throw ApiException("Downloaded APK is a " +
                "different app — not installing.")
        }
        // Signer must match the installed copy when present.
        try {
            val installed = pm.getPackageInfo(
                archive.packageName,
                PackageManager.GET_SIGNING_CERTIFICATES)
            fun certs(info: android.content.pm.PackageInfo) =
                (info.signingInfo?.apkContentsSigners
                    ?: emptyArray()).map {
                    MessageDigest.getInstance("SHA-256")
                        .digest(it.toByteArray())
                        .joinToString("") { b -> "%02x".format(b) }
                }.toSet()
            if (certs(archive).intersect(certs(installed))
                    .isEmpty()) {
                throw ApiException("Downloaded APK signer " +
                    "does not match — not installing.")
            }
        } catch (e: PackageManager.NameNotFoundException) {
            DiagLog.log(ctx, "phone-install: $repo not " +
                "installed yet; signer check skipped")
        }
        DiagLog.log(ctx, "phone-install: $repo verified " +
            "(size + SHA-256 + package) in " +
            "${System.currentTimeMillis() - started}ms — " +
            "Android installer confirmation required")
        Store(ctx).put("phone_install_inflight", cmd.toString())
        val installer = pm.packageInstaller
        val params = PackageInstaller.SessionParams(
            PackageInstaller.SessionParams.MODE_FULL_INSTALL)
        params.setAppPackageName(archive.packageName)
        if (Build.VERSION.SDK_INT >= 31) {
            params.setRequireUserAction(
                PackageInstaller.SessionParams
                    .USER_ACTION_REQUIRED)
        }
        val sessionId = installer.createSession(params)
        installer.openSession(sessionId).use { session ->
            file.inputStream().use { input ->
                session.openWrite("app.apk", 0, file.length())
                    .use { out ->
                        input.copyTo(out); session.fsync(out)
                    }
            }
            val intent = Intent(ctx,
                PhoneInstallReceiver::class.java)
                .setAction(
                    "com.shawnrodis.homesteadcompanion.PHONE_INSTALL")
            val pending = PendingIntent.getBroadcast(
                ctx, sessionId, intent,
                PendingIntent.FLAG_UPDATE_CURRENT or
                    PendingIntent.FLAG_MUTABLE)
            session.commit(pending.intentSender)
        }
        DiagLog.log(ctx, "phone-install: install session " +
            "committed for $repo; waiting for Android " +
            "confirmation on this phone")
    }

    fun report(ctx: Context, cmd: JSONObject,
               state: String, detail: String) {
        thread(name = "phone-install-report") {
            for (pc in Pcs.list(ctx)) {
                try {
                    Power.call(ctx, "POST",
                        "/power/phone-app-result",
                        timeoutMs = 8000, pc = pc,
                        body = JSONObject()
                            .put("id", cmd.optString("id"))
                            .put("repo", cmd.optString("repo"))
                            .put("state", state)
                            .put("detail", detail))
                    DiagLog.log(ctx, "phone-install: outcome " +
                        "$state reported to ${pc.name}")
                } catch (e: Exception) {
                    DiagLog.log(ctx, "phone-install: outcome " +
                        "$state report to ${pc.name} failed: " +
                        "${e.message}")
                }
            }
        }
    }

    private fun notifyPrompt(ctx: Context, cmd: JSONObject) {
        val nm = ctx.getSystemService(
            NotificationManager::class.java) ?: return
        nm.createNotificationChannel(NotificationChannel(
            "phone_install", "Send to phone",
            NotificationManager.IMPORTANCE_HIGH))
        val open = PendingIntent.getActivity(ctx, 18786,
            Intent(ctx, MainActivity::class.java)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK),
            PendingIntent.FLAG_UPDATE_CURRENT or
                PendingIntent.FLAG_IMMUTABLE)
        val name = cmd.optString("name")
            .ifEmpty { cmd.optString("repo") }
        val verb = when (cmd.optString("kind")) {
            "open" -> "Open"
            "uninstall" -> "Uninstall"
            else -> if (cmd.optString("action") ==
                "reinstall") "Reinstall" else "Install"
        }
        val notif = NotificationCompat.Builder(
            ctx, "phone_install")
            .setSmallIcon(android.R.drawable.stat_sys_download)
            .setContentTitle("$verb $name on this phone?")
            .setContentText("Your paired computer asked. " +
                "Tap to confirm or decline — nothing " +
                "happens without you.")
            .setContentIntent(open)
            .setAutoCancel(true)
            .build()
        try { nm.notify(18786, notif) }
        catch (e: Exception) { /* no notif permission */ }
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
        return md.digest()
            .joinToString("") { "%02x".format(it) }
    }
}

class PhoneInstallReceiver : BroadcastReceiver() {
    override fun onReceive(context: Context, intent: Intent) {
        val status = intent.getIntExtra(
            PackageInstaller.EXTRA_STATUS, -1)
        val cmd = Store(context).get("phone_install_inflight")
            ?.let { try { JSONObject(it) }
                   catch (e: Exception) { null } }
        when (status) {
            PackageInstaller.STATUS_PENDING_USER_ACTION -> {
                DiagLog.log(context, "phone-install: Android " +
                    "installer confirmation shown")
                val confirm = intent.getParcelableExtra<Intent>(
                    Intent.EXTRA_INTENT)
                if (confirm != null) {
                    confirm.addFlags(
                        Intent.FLAG_ACTIVITY_NEW_TASK)
                    try { context.startActivity(confirm) }
                    catch (e: Exception) {
                        DiagLog.log(context, "phone-install: " +
                            "installer prompt blocked from " +
                            "background (${e.message})")
                    }
                }
            }
            PackageInstaller.STATUS_SUCCESS -> {
                DiagLog.log(context, "phone-install: install " +
                    "succeeded ${cmd?.optString("repo")}")
                Store(context).put("phone_install_inflight", null)
                if (cmd != null) {
                    val uninstalling =
                        cmd.optString("kind") == "uninstall"
                    PhoneInstall.report(context, cmd,
                        if (uninstalling) "uninstalled"
                        else "installed",
                        if (uninstalling)
                            "uninstalled from the phone"
                        else "installed on the phone")
                }
            }
            else -> {
                val msg = intent.getStringExtra(
                    PackageInstaller.EXTRA_STATUS_MESSAGE)
                DiagLog.log(context, "phone-install: install " +
                    "failed status=$status $msg")
                Store(context).put("phone_install_inflight", null)
                if (cmd != null) PhoneInstall.report(context,
                    cmd, "failed",
                    "Android installer: ${msg ?: status}")
            }
        }
    }
}
