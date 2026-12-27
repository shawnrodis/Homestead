package com.shawnrodis.homesteadcompanion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import java.io.File
import java.io.PrintWriter
import java.io.StringWriter
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale
import java.util.concurrent.atomic.AtomicBoolean

/** Diagnostics log: always on, copy, share. No secrets, no IP
 *  addresses, no location coordinates, no mailbox topics. */
object DiagLog {
    fun enabled(ctx: Context) = true
    private fun file(ctx: Context) = File(ctx.filesDir, "diagnostics.log")

    // Compiled once: sanitize runs on every log line.
    private val secretRe =
        Regex("(?i)(password|passwd|token|secret|authorization|api[_-]?key)[^\\s]*")
    private val rtspRe = Regex("(?i)rtsp://[^\\s\"']+")
    private val userinfoRe = Regex("://[^/\\s:@]+:[^/\\s@]+@")
    private val ntfyRe = Regex("(?i)ntfy\\.sh/[^\\s\"'?]+")
    private val ipv4Re = Regex("\\b(\\d{1,3}\\.){3}\\d{1,3}\\b")
    private val latLonRe =
        Regex("(?i)\\b(lat|lon|lng|latitude|longitude)[=:]\\s*-?\\d+\\.\\d+")
    private val coordsRe =
        Regex("-?\\d{1,2}\\.\\d{4,}\\s*,\\s*-?\\d{1,3}\\.\\d{4,}")

    /** Central redaction so no call site or error string can
     *  leak credentials, addresses, or coordinates. */
    fun sanitize(msg: String): String {
        var s = msg.replace(secretRe, "$1=<redacted>")
        s = s.replace(rtspRe, "rtsp://[redacted]")
        s = s.replace(userinfoRe, "://[redacted]@")
        s = s.replace(ntfyRe, "ntfy.sh/[redacted]")
        // IPv4 (loopback kept), then bare lat,lon coordinate pairs.
        s = ipv4Re.replace(s) { m ->
            if (m.value == "127.0.0.1" || m.value == "0.0.0.0") m.value else "[ip]"
        }
        s = s.replace(latLonRe, "$1=[redacted]")
        s = s.replace(coordsRe, "[coords]")
        return s
    }

    @Synchronized
    fun log(ctx: Context, msg: String) {
        if (!enabled(ctx)) return
        try {
            val f = file(ctx)
            if (f.exists() && f.length() > 256 * 1024) {
                val tail = f.readText().takeLast(128 * 1024)
                f.writeText(tail)
            }
            val ts = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US).format(Date())
            f.appendText("$ts ${sanitize(msg)}\n")
        } catch (_: Exception) {}
    }

    fun text(ctx: Context): String = try {
        val body = if (file(ctx).exists()) file(ctx).readText() else ""
        "Homestead Companion diagnostics\n" + sanitize(body).ifEmpty { "(log is empty)" }
    } catch (e: Exception) { "Homestead Companion diagnostics\n(could not read log: ${e.message})" }

    fun copy(ctx: Context) {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE) as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText("Homestead diagnostics", text(ctx)))
    }

    fun share(ctx: Context) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, "Homestead Companion diagnostics")
            putExtra(Intent.EXTRA_TEXT, text(ctx))
        }
        ctx.startActivity(Intent.createChooser(intent, "Share diagnostics log"))
    }

    fun clear(ctx: Context) { try { file(ctx).delete() } catch (_: Exception) {} }

    // --- Crash reports to Downloads ---

    private val crashInstalled = AtomicBoolean(false)

    /** Uncaught-exception handler: write a timestamped report
     *  to Downloads (MediaStore on Android 10+, the app's
     *  external Downloads folder before that), note it in the
     *  diagnostics log, then chain the previous handler so the
     *  system crash behaviour is unchanged. Never overwrites. */
    fun installCrashHandler(ctx: Context) {
        if (!crashInstalled.compareAndSet(false, true)) return
        val appCtx = ctx.applicationContext
        val previous = Thread.getDefaultUncaughtExceptionHandler()
        Thread.setDefaultUncaughtExceptionHandler { thread, error ->
            try {
                writeCrashReport(appCtx, thread, error)
            } catch (_: Exception) {}
            previous?.uncaughtException(thread, error)
        }
    }

    fun crashReportBody(ctx: Context, threadName: String, error: Throwable): String {
        val sw = StringWriter()
        error.printStackTrace(PrintWriter(sw))
        val tail = try {
            if (file(ctx).exists())
                file(ctx).readText().lines().takeLast(200).joinToString("\n")
            else ""
        } catch (_: Exception) { "" }
        return buildString {
            appendLine("Homestead Companion crash report")
            appendLine("time: " + SimpleDateFormat(
                "yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US).format(Date()))
            appendLine("version: " + BuildConfig.VERSION_NAME)
            appendLine("android: sdk=" + Build.VERSION.SDK_INT +
                " release=" + Build.VERSION.RELEASE)
            appendLine("device: " + Build.MANUFACTURER + " " + Build.MODEL)
            appendLine("thread: $threadName")
            appendLine()
            appendLine(sanitize(sw.toString()))
            appendLine("recent diagnostics log:")
            appendLine(sanitize(tail))
        }
    }

    private fun writeCrashReport(ctx: Context, thread: Thread, error: Throwable) {
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US).format(Date())
        val body = crashReportBody(ctx, thread.name, error)
        var name: String? = null
        if (Build.VERSION.SDK_INT >= 29) {
            name = writeViaMediaStore(ctx, stamp, body)
        }
        if (name == null) {
            name = writeToAppDownloads(ctx, stamp, body)
        }
        if (name != null) {
            log(ctx, "crash: uncaught ${error.javaClass.simpleName} on " +
                "thread ${thread.name} — report written to Downloads/$name")
        }
    }

    private fun writeViaMediaStore(ctx: Context, stamp: String, body: String): String? {
        val resolver = ctx.contentResolver
        for (n in 0 until 100) {
            val name = if (n == 0) "Homestead-Companion-crash-$stamp.log"
                else "Homestead-Companion-crash-$stamp-$n.log"
            // Never overwrite: skip names already in Downloads.
            val exists = resolver.query(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                arrayOf(MediaStore.Downloads._ID),
                MediaStore.Downloads.DISPLAY_NAME + "=?",
                arrayOf(name), null)?.use { it.moveToFirst() } ?: false
            if (exists) continue
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, name)
                put(MediaStore.Downloads.MIME_TYPE, "text/plain")
                put(MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS)
            }
            val uri = resolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values) ?: return null
            resolver.openOutputStream(uri)?.use { it.write(body.toByteArray()) }
                ?: return null
            return name
        }
        return null
    }

    private fun writeToAppDownloads(ctx: Context, stamp: String, body: String): String? {
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(ctx.filesDir, "Downloads")
        dir.mkdirs()
        for (n in 0 until 100) {
            val name = if (n == 0) "Homestead-Companion-crash-$stamp.log"
                else "Homestead-Companion-crash-$stamp-$n.log"
            val f = File(dir, name)
            if (f.exists()) continue
            f.writeText(body)
            return name
        }
        return null
    }
}
