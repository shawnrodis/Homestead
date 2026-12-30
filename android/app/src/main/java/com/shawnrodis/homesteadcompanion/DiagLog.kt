package com.shawnrodis.homesteadcompanion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.os.Build
import android.os.Process
import android.os.StatFs
import android.os.SystemClock
import android.net.Uri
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


    private fun healthSlug(v: String): String {
        val slug = v.map { c ->
            if (c.isLetterOrDigit() || c in ".-_") c else '-'
        }.joinToString("").replace(Regex("-+"), "-").trim('-')
        return if (slug.isEmpty()) "unknown" else slug.take(60)
    }

    /** Error-ish lines in a log tail (cheap scan). */
    fun recentErrorCount(lines: List<String>): Int =
        lines.count {
            val low = it.lowercase()
            "error" in low || "failed" in low || "crash" in low
        }

    /** One-line health summary (pure): first line of every
     *  copied/shared log. */
    fun healthLinePure(version: String, build: String,
                       os: String, uptimeS: Long?,
                       update: String, errorsRecent: Int): String =
        "health: app=HomesteadCompanion " +
            "version=${healthSlug(version)} " +
            "build=${healthSlug(build)} os=${healthSlug(os)} " +
            "uptime_s=${uptimeS?.toString() ?: "unknown"} " +
            "update=${healthSlug(update)} " +
            "errors_recent=$errorsRecent"

    fun uptimeS(): Long =
        ((SystemClock.elapsedRealtime() -
            Process.getStartElapsedRealtime()) / 1000)
            .coerceAtLeast(0)

    private fun updateStatus(ctx: Context): String = try {
        Store(ctx).get("update_last_result") ?: "unknown"
    } catch (_: Exception) { "unknown" }

    /** Health line with live state; errors counted over the
     *  newest 400 log lines. */
    fun healthLine(ctx: Context): String {
        val tail = try {
            if (file(ctx).exists())
                file(ctx).readText().lines().takeLast(400)
            else emptyList()
        } catch (_: Exception) { emptyList() }
        return healthLinePure(
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE.toString(),
            "android-${Build.VERSION.RELEASE}-sdk${Build.VERSION.SDK_INT}",
            uptimeS(), updateStatus(ctx),
            recentErrorCount(tail))
    }

    // --- Update preflight: disk + clock skew ---

    @Volatile private var serverClockOffsetS: Long? = null

    /** Parse an HTTP Date header to epoch ms (pure-ish). */
    fun parseHttpDateMs(v: String?): Long? = try {
        if (v.isNullOrBlank()) null else
            SimpleDateFormat("EEE, dd MMM yyyy HH:mm:ss zzz",
                Locale.US).parse(v)?.time
    } catch (_: Exception) { null }

    /** Remember a GitHub Date header (no log per response). */
    fun noteServerDate(date: String?) {
        val server = parseHttpDateMs(date) ?: return
        serverClockOffsetS =
            (System.currentTimeMillis() - server) / 1000
    }

    /** Log clock skew vs the server Date header. Logging
     *  only — never blocks an update. Warns past 5 minutes. */
    fun logClockSkew(ctx: Context, date: String?) {
        noteServerDate(date)
        val off = serverClockOffsetS
        when {
            off == null -> log(ctx,
                "update preflight: clock_offset_s=unknown " +
                    "(no GitHub Date header seen yet)")
            kotlin.math.abs(off) > 300 -> log(ctx,
                "update preflight WARNING clock skew: " +
                    "clock_offset_s=$off vs GitHub Date " +
                    "header (>5 min — check the system " +
                    "clock; proceeding)")
            else -> log(ctx,
                "update preflight: clock_offset_s=$off " +
                    "vs GitHub Date header")
        }
    }

    /** Before an update download/install: free space on the
     *  target volume vs asset + margin (64 MiB + a quarter
     *  of the asset), and clock skew. Warns only. */
    fun logUpdatePreflight(ctx: Context, assetName: String,
                           assetSize: Long, dir: File) {
        val need = assetSize + 64L * 1024 * 1024 + assetSize / 4
        val free = try {
            StatFs(dir.absolutePath).availableBytes
        } catch (_: Exception) { -1L }
        when {
            free < 0 -> log(ctx,
                "update preflight: $assetName free space unknown")
            free < need -> log(ctx,
                "update preflight WARNING disk space: " +
                    "$assetName free_bytes=$free " +
                    "need_bytes=$need (asset $assetSize " +
                    "+ margin) — download/install may fail")
            else -> log(ctx,
                "update preflight: $assetName " +
                    "free_bytes=$free need_bytes=$need " +
                    "(asset $assetSize + margin)")
        }
        logClockSkew(ctx, null)
    }

    // --- UI freeze watchdog ---

    /** Stall verdict (pure): main-thread heartbeat gap past
     *  the expected cadence + 2 s, capped at 10 s (longer is
     *  background/sleep, not a freeze). */
    fun uiStallMs(gapMs: Long, expectedMs: Long): Long? =
        if (gapMs > expectedMs + 2000 && gapMs <= 10_000)
            gapMs else null

    @Volatile private var lastUiStallAtMs = 0L

    /** Log a UI stall once, deduped to one line per minute. */
    fun logUiStall(ctx: Context, gapMs: Long, expectedMs: Long) {
        val stall = uiStallMs(gapMs, expectedMs) ?: return
        val now = SystemClock.elapsedRealtime()
        if (now - lastUiStallAtMs < 60_000) return
        lastUiStallAtMs = now
        log(ctx, "ui stall: main-thread gap ${stall}ms " +
            "(expected heartbeat ~${expectedMs}ms)")
    }

    fun text(ctx: Context): String = try {
        val body = if (file(ctx).exists()) file(ctx).readText() else ""
        healthLine(ctx) + "\nHomestead Companion diagnostics\n" +
            sanitize(body).ifEmpty { "(log is empty)" }
    } catch (e: Exception) { "Homestead Companion diagnostics\n(could not read log: ${e.message})" }

    // Paste targets truncate long clips from the end, so copying
    // the whole (up to 256 KB) log buried the newest lines past
    // the truncation point — pastes looked hours stale. Copy the
    // newest tail only, headed by the copy time so freshness is
    // visible even if a paste is cut short.
    const val MAX_COPY_CHARS = 24_000

    /** Pure tail builder (unit-tested): newest lines of [body]
     *  within [maxChars], whole lines only, sanitized. */
    fun copyText(body: String, stamp: String,
                 maxChars: Int = MAX_COPY_CHARS,
                 update: String = "unknown",
                 uptimeS: Long? = null): String {
        val lines = sanitize(body).lines().filter { it.isNotBlank() }
        val kept = ArrayDeque<String>()
        var used = 0
        for (line in lines.asReversed()) {
            if (used + line.length + 1 > maxChars) break
            kept.addFirst(line); used += line.length + 1
        }
        val note = if (kept.size < lines.size)
            "newest ${kept.size} of ${lines.size} lines"
        else "all ${lines.size} lines"
        val health = healthLinePure(
            BuildConfig.VERSION_NAME,
            BuildConfig.VERSION_CODE.toString(),
            "android-${Build.VERSION.RELEASE}-sdk${Build.VERSION.SDK_INT}",
            uptimeS, update, recentErrorCount(kept))
        return health + "\n" +
            "Homestead Companion diagnostics (copied $stamp, $note)\n" +
            if (kept.isEmpty()) "(log is empty)" else kept.joinToString("\n")
    }

    /** Copies the newest log tail; returns a status line with
     *  time/size, verified by reading the clip back. */
    fun copy(ctx: Context): String {
        val stamp = SimpleDateFormat("yyyy-MM-dd HH:mm:ss", Locale.US)
            .format(Date())
        val body = try {
            if (file(ctx).exists()) file(ctx).readText() else ""
        } catch (_: Exception) { "" }
        val clip = copyText(body, stamp,
            update = updateStatus(ctx), uptimeS = uptimeS())
        return try {
            val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
                as ClipboardManager
            cm.setPrimaryClip(
                ClipData.newPlainText("Homestead diagnostics", clip))
            val back = cm.primaryClip?.getItemAt(0)?.text?.length ?: -1
            val ok = back == clip.length
            log(ctx, "diagnostics copy: chars=${clip.length} " +
                "readback=$back ok=$ok")
            if (ok) "Diagnostics copied $stamp (${clip.length} chars, newest lines)."
            else "Copy may have failed (clipboard readback $back of ${clip.length} chars)."
        } catch (e: Exception) {
            log(ctx, "diagnostics copy failed: ${e.javaClass.simpleName}: ${e.message}")
            "Copy failed: ${e.message}"
        }
    }

    /** Copy arbitrary log text (desktop logs viewer),
     *  verified by clipboard readback like [copy]. */
    fun copyTextToClipboard(ctx: Context, label: String,
                            text: String): String = try {
        val cm = ctx.getSystemService(Context.CLIPBOARD_SERVICE)
            as ClipboardManager
        cm.setPrimaryClip(ClipData.newPlainText(label, text))
        val back = cm.primaryClip?.getItemAt(0)?.text?.length ?: -1
        log(ctx, "copy '$label': chars=${text.length} readback=$back")
        if (back == text.length) "$label copied (${text.length} chars)."
        else "Copy may have failed (readback $back of ${text.length})."
    } catch (e: Exception) {
        "Copy failed: ${e.message}"
    }

    fun shareText(ctx: Context, subject: String, text: String) {
        val intent = Intent(Intent.ACTION_SEND).apply {
            type = "text/plain"
            putExtra(Intent.EXTRA_SUBJECT, subject)
            putExtra(Intent.EXTRA_TEXT, text)
        }
        ctx.startActivity(Intent.createChooser(intent, subject))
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

    /** "Send log": a prefilled GitHub issue draft in the
     *  browser. The app uploads nothing and holds no token —
     *  the user reviews the draft and submits it themselves.
     *  The log rides in the URL, so only the newest lines that
     *  fit a conservative length budget go in, re-sanitized.
     *  Returns false when no browser could be opened. */
    fun sendLog(ctx: Context): Boolean = try {
        val url = issueUrl(text(ctx), BuildConfig.VERSION_NAME)
        ctx.startActivity(Intent(Intent.ACTION_VIEW, Uri.parse(url)))
        true
    } catch (_: Exception) { false }

    // Whole-URL budget: safe for every browser/handler in the
    // chain, still dozens of log lines.
    private const val MAX_ISSUE_URL = 6000

    private fun pct(s: String): String {
        val sb = StringBuilder()
        for (b in s.toByteArray(Charsets.UTF_8)) {
            val v = b.toInt() and 0xFF
            val c = v.toChar()
            if (c in 'A'..'Z' || c in 'a'..'z' || c in '0'..'9' ||
                c == '-' || c == '_' || c == '.' || c == '~') sb.append(c)
            else sb.append("%%%02X".format(v))
        }
        return sb.toString()
    }

    /** Pure URL builder (unit-tested): tail of [log], sanitized,
     *  encoded URL never longer than MAX_ISSUE_URL. */
    fun issueUrl(log: String, version: String): String {
        val base = "https://github.com/shawnrodis/Homestead/issues/new" +
            "?title=" + pct("Log report (Homestead Companion $version)") +
            "&body="
        fun body(tail: String, truncated: Boolean): String {
            val note = if (truncated)
                " (newest lines only — Copy diagnostics in the app" +
                    " grabs the full log)" else ""
            val health = healthLinePure(version,
                BuildConfig.VERSION_CODE.toString(),
                "android-${Build.VERSION.RELEASE}-sdk${Build.VERSION.SDK_INT}",
                try { uptimeS() } catch (_: Exception) { null },
                "unknown",
                recentErrorCount(tail.lines()))
            return health + "\n\nWhat happened:\n\n\n---\n" +
                "Homestead Companion $version\n" +
                "Android: sdk=" + Build.VERSION.SDK_INT +
                " release=" + Build.VERSION.RELEASE + "\n\n" +
                "Diagnostics log$note:\n```\n$tail\n```\n"
        }
        val rawLines = log.lines()
        val lines = if (rawLines.all { it.isBlank() })
            listOf("(log is empty)")
        else rawLines.map { sanitize(it).replace("```", "'''") }
        val kept = ArrayDeque<String>()
        var truncated = false
        for (line in lines.asReversed()) {
            val trial = (listOf(line) + kept).joinToString("\n")
            if (base.length + pct(body(trial, true)).length <= MAX_ISSUE_URL) {
                kept.addFirst(line)
            } else {
                truncated = true
                if (kept.isEmpty()) {
                    // One line alone overflows: keep its tail.
                    var tail = line
                    while (tail.isNotEmpty() &&
                        base.length + pct(body(tail, true)).length > MAX_ISSUE_URL) {
                        tail = tail.drop(maxOf(1, tail.length / 8))
                    }
                    return base + pct(body(tail, true))
                }
                break
            }
        }
        if (kept.size < lines.size) truncated = true
        return base + pct(body(kept.joinToString("\n"), truncated))
    }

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
            appendLine(healthLine(ctx))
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
        val name = writeToDownloads(
            ctx, "Homestead-Companion-crash-$stamp", body)
        if (name != null) {
            val frames = error.stackTrace.take(6)
                .joinToString(" <- ") {
                    "${it.className.substringAfterLast('.')}" +
                        ".${it.methodName}:${it.lineNumber}" }
            log(ctx, "crash: uncaught ${error.javaClass.simpleName} on " +
                "thread ${thread.name}: ${error.message} " +
                "at $frames — report written to Downloads/$name")
        }
    }

    /** Pure export body (unit-tested): header + newest 500
     *  lines, sanitized, truncation stated. */
    fun exportBody(body: String, reason: String, stamp: String,
                   version: String,
                   health: String? = null): String {
        val lines = sanitize(body).lines().filter { it.isNotBlank() }
        val kept = lines.takeLast(500)
        return buildString {
            appendLine(health ?: healthLinePure(version,
                BuildConfig.VERSION_CODE.toString(), "android",
                null, "unknown", recentErrorCount(kept)))
            appendLine("Homestead Companion diagnostics export")
            appendLine("time: $stamp")
            appendLine("version: $version")
            appendLine("reason: $reason")
            appendLine("log: newest ${kept.size} of ${lines.size} lines (sanitized)")
            appendLine()
            if (kept.isEmpty()) appendLine("(log is empty)")
            else kept.forEach { appendLine(it) }
        }
    }

    /** Diagnostics to Downloads like a crash report:
     *  timestamped, sanitized, bounded, never overwriting.
     *  Automatic exports throttle to one per reason per day;
     *  manual always writes. Returns a status line. */
    fun exportToDownloads(ctx: Context, reason: String,
                          automatic: Boolean): String {
        if (automatic) {
            val prefs = ctx.getSharedPreferences(
                "diag-export", Context.MODE_PRIVATE)
            val last = prefs.getLong(reason, 0L)
            val now = System.currentTimeMillis()
            if (now - last < 24 * 3600 * 1000L) {
                return "Diagnostics export skipped (already saved today)."
            }
            prefs.edit().putLong(reason, now).apply()
        }
        val stamp = SimpleDateFormat("yyyyMMdd-HHmmss-SSS", Locale.US)
            .format(Date())
        val human = SimpleDateFormat("yyyy-MM-dd HH:mm:ss.SSS Z", Locale.US)
            .format(Date())
        val raw = try {
            if (file(ctx).exists()) file(ctx).readText() else ""
        } catch (_: Exception) { "" }
        val body = exportBody(raw, reason, human,
            BuildConfig.VERSION_NAME, healthLine(ctx))
        val name = writeToDownloads(
            ctx, "Homestead-Companion-diagnostics-$stamp-$reason", body)
        log(ctx, "diagnostics export reason=$reason automatic=$automatic " +
            "file=${name ?: "FAILED"}")
        return if (name != null) "Diagnostics saved to Downloads/$name"
        else "Could not save diagnostics to Downloads."
    }

    private fun writeToDownloads(ctx: Context, base: String,
                                 body: String): String? {
        if (Build.VERSION.SDK_INT >= 29) {
            writeViaMediaStore(ctx, base, body)?.let { return it }
        }
        return writeToAppDownloads(ctx, base, body)
    }

    private fun writeViaMediaStore(ctx: Context, base: String, body: String): String? {
        val resolver = ctx.contentResolver
        for (n in 0 until 100) {
            val name = if (n == 0) "$base.log" else "$base-$n.log"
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

    private fun writeToAppDownloads(ctx: Context, base: String, body: String): String? {
        val dir = ctx.getExternalFilesDir(Environment.DIRECTORY_DOWNLOADS)
            ?: File(ctx.filesDir, "Downloads")
        dir.mkdirs()
        for (n in 0 until 100) {
            val name = if (n == 0) "$base.log" else "$base-$n.log"
            val f = File(dir, name)
            if (f.exists()) continue
            f.writeText(body)
            return name
        }
        return null
    }
}
