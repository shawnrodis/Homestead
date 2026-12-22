package com.shawnrodis.homesteadcompanion

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Bitmap
import android.net.Uri
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.PixelCopy
import kotlinx.coroutines.suspendCancellableCoroutine
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.io.FileOutputStream
import kotlin.coroutines.resume

/** Multi-screenshot capture, like desktop "Capture all sections":
 *  each of the four app tabs as a full scrolling capture,
 *  saved as PNGs to Downloads/HomesteadCompanion (via the
 *  MediaStore Downloads collection, so they land in the real
 *  Downloads folder) — no share sheet. */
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
                    MediaStore.Downloads.EXTERNAL_CONTENT_URI,
                    "${MediaStore.Downloads.DISPLAY_NAME} = ? AND " +
                        "${MediaStore.Downloads.RELATIVE_PATH} = ?",
                    arrayOf(
                        fileName,
                        Environment.DIRECTORY_DOWNLOADS + "/HomesteadCompanion/",
                    ),
                )
            } catch (e: Exception) { /* fall through to insert */ }
            val values = ContentValues().apply {
                put(MediaStore.Downloads.DISPLAY_NAME, fileName)
                put(MediaStore.Downloads.MIME_TYPE, "image/png")
                put(
                    MediaStore.Downloads.RELATIVE_PATH,
                    Environment.DIRECTORY_DOWNLOADS + "/HomesteadCompanion",
                )
            }
            val uri = ctx.contentResolver.insert(
                MediaStore.Downloads.EXTERNAL_CONTENT_URI, values,
            ) ?: return null
            ctx.contentResolver.openOutputStream(uri)?.use {
                bmp.compress(Bitmap.CompressFormat.PNG, 100, it)
            }
            uri
        } else {
            val dir = File(
                Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS),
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

}
