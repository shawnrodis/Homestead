package com.shawnrodis.homesteadcompanion

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.content.Intent
import android.graphics.Bitmap
import android.graphics.Canvas
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.LayoutInflater
import android.view.PixelCopy
import android.view.View
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/** Multi-screenshot capture, like desktop "Capture all sections":
 *  every app tab plus each widget rendered at its picker size,
 *  saved as PNGs to Pictures/HomesteadCompanion for the
 *  sharing/redaction workflow, then offered via the share sheet. */
object Capture {
    /** True only while full-page slices are being shot: the
     *  computer-stats pollers pause so a card cannot change
     *  height/value between slices and tear the stitch. Data
     *  settling happens before this is set. */
    @Volatile var frozen = false

    fun saveBitmap(ctx: Context, name: String, bmp: Bitmap): Uri? = save(ctx, name, bmp)

    private fun save(ctx: Context, name: String, bmp: Bitmap): Uri? {
        val fileName = "homestead-$name.png"
        return if (Build.VERSION.SDK_INT >= 29) {
            // Overwrite the previous capture of the same name
            // instead of piling up "homestead-home (1).png" copies.
            try {
                ctx.contentResolver.delete(
                    MediaStore.Images.Media.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Images.Media.DISPLAY_NAME} = ? AND " +
                        "${MediaStore.Images.Media.RELATIVE_PATH} = ?",
                    arrayOf(
                        fileName,
                        Environment.DIRECTORY_PICTURES + "/HomesteadCompanion/",
                    ),
                )
            } catch (e: Exception) { /* fall through to insert */ }
            val values = ContentValues().apply {
                put(MediaStore.Images.Media.DISPLAY_NAME, fileName)
                put(MediaStore.Images.Media.MIME_TYPE, "image/png")
                put(
                    MediaStore.Images.Media.RELATIVE_PATH,
                    Environment.DIRECTORY_PICTURES + "/HomesteadCompanion",
                )
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Images.Media.EXTERNAL_CONTENT_URI, values,
            ) ?: return null
            ctx.contentResolver.openOutputStream(uri)?.use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            uri
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_PICTURES),
                "HomesteadCompanion",
            ).apply { mkdirs() }
            val f = File(dir, fileName)
            FileOutputStream(f).use { bmp.compress(Bitmap.CompressFormat.PNG, 100, it) }
            Uri.fromFile(f)
        }
    }

    /** One viewport of the activity window as a bitmap (a
     *  full-page capture stitches several of these). */
    suspend fun windowBitmap(activity: Activity): Bitmap? {
        val view = activity.window.decorView
        if (view.width == 0 || view.height == 0) return null
        val bmp = Bitmap.createBitmap(view.width, view.height, Bitmap.Config.ARGB_8888)
        view.invalidate()
        val ok = withTimeoutOrNull(3_000) {
            suspendCancellableCoroutine<Boolean> { cont ->
            PixelCopy.request(activity.window, bmp, { result ->
                if (cont.isActive) cont.resume(result == PixelCopy.SUCCESS)
            }, android.os.Handler(android.os.Looper.getMainLooper()))
            }
        } ?: false
        return if (ok) bmp else null
    }

    /** Capture the activity window (current tab). Main thread. */
    suspend fun window(activity: Activity, name: String): Uri? =
        windowBitmap(activity)?.let { save(activity, name, it) }

    /** Render each widget's preview layout at a representative size. */
    fun widgets(ctx: Context): List<Uri> {
        val density = ctx.resources.displayMetrics.density * 2f // supersample: crisp text in captures
        val specs = listOf(
            Triple("widget-voltage", R.layout.preview_widget_voltage, 110 to 110),
            Triple("widget-thermostat", R.layout.preview_widget_thermostat, 110 to 110),
            Triple("widget-car-strip", R.layout.preview_widget_car_strip, 360 to 90),
            Triple("widget-thermostat-strip", R.layout.preview_widget_thermostat_strip, 360 to 90),
            Triple("widget-car-card", R.layout.preview_widget_car_card, 360 to 200),
            Triple("widget-thermostat-card", R.layout.preview_widget_thermostat_card, 300 to 200),
            Triple("widget-wol", R.layout.preview_widget_wol, 110 to 110),
            Triple("widget-pc-stats", R.layout.preview_widget_pc_stats, 360 to 90),
        )
        val out = mutableListOf<Uri>()
        for ((name, layout, size) in specs) {
            try {
                val view = LayoutInflater.from(ctx).inflate(layout, null)
                val w = (size.first * density).toInt()
                val h = (size.second * density).toInt()
                view.measure(
                    View.MeasureSpec.makeMeasureSpec(w, View.MeasureSpec.EXACTLY),
                    View.MeasureSpec.makeMeasureSpec(h, View.MeasureSpec.EXACTLY),
                )
                view.layout(0, 0, w, h)
                val bmp = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888)
                view.draw(Canvas(bmp))
                save(ctx, name, bmp)?.let { out += it }
            } catch (e: Exception) { /* skip a failed render */ }
        }
        return out
    }

    fun share(ctx: Context, uris: List<Uri>) {
        if (uris.isEmpty()) return
        val intent = Intent(Intent.ACTION_SEND_MULTIPLE).apply {
            type = "image/png"
            putParcelableArrayListExtra(Intent.EXTRA_STREAM, ArrayList(uris))
            addFlags(Intent.FLAG_GRANT_READ_URI_PERMISSION)
        }
        ctx.startActivity(Intent.createChooser(intent, "Share screenshots"))
    }
}
