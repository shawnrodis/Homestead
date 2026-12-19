package com.shawnrodis.homesteadcompanion

import android.content.ClipData
import android.content.ClipboardManager
import android.content.Context
import android.content.Intent
import java.io.File
import java.text.SimpleDateFormat
import java.util.Date
import java.util.Locale

/** Diagnostics log: toggle (default on), copy, share. No secrets. */
object DiagLog {
    private fun prefs(ctx: Context) = ctx.getSharedPreferences("companion", Context.MODE_PRIVATE)
    fun enabled(ctx: Context) = prefs(ctx).getBoolean("diag_log_enabled", true)
    fun setEnabled(ctx: Context, on: Boolean) {
        prefs(ctx).edit().putBoolean("diag_log_enabled", on).apply()
        if (on) log(ctx, "diagnostics log enabled")
    }
    private fun file(ctx: Context) = File(ctx.filesDir, "diagnostics.log")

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
            val safe = msg.replace(Regex("(?i)(password|token|secret|authorization)[^\\s]*"), "$1=<redacted>")
            f.appendText("$ts $safe\n")
        } catch (_: Exception) {}
    }

    fun text(ctx: Context): String = try {
        val body = if (file(ctx).exists()) file(ctx).readText() else ""
        "Homestead Companion diagnostics\n" + body.ifEmpty { "(log is empty)" }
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
}
