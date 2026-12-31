package com.shawnrodis.homesteadcompanion

import java.io.ByteArrayOutputStream
import java.io.File
import java.security.MessageDigest
import org.apache.commons.compress.compressors.bzip2.BZip2CompressorInputStream
import org.json.JSONObject

/** Delta updates (patched 2026-12-31): the Companion half
 *  of tools/delta_manifest.py, same shared fleet format
 *  (schema 1) and same fail-closed rule as desktop: a
 *  bsdiff (BSDIFF40) delta is applied only when the cached
 *  previous APK hashes to from_sha256, the delta hashes to
 *  delta_sha256, and the reconstruction hashes to
 *  full_sha256 (which must agree with the release asset's
 *  own digest/size). Anything else is a full download,
 *  logged with its reason by the caller. Never partial. */
object Delta {

    data class Entry(
        val fromSha256: String, val fromSize: Long,
        val deltaAsset: String, val deltaSha256: String,
        val deltaSize: Long,
    )

    private fun isSha256(s: String): Boolean =
        s.length == 64 && s.all {
            it.isDigit() || it in 'a'..'f' || it in 'A'..'F'
        }

    /** Validate the manifest and return this asset's delta
     *  entries. Throws with the fallback reason on any
     *  disagreement — the manifest never overrides the
     *  release asset's own digest/size. */
    fun selectDeltas(
        manifestJson: String, app: String, version: String,
        platform: String, assetName: String,
        fullSha256: String, fullSize: Long,
    ): List<Entry> {
        val m = JSONObject(manifestJson)
        require(m.optInt("schema") == 1) {
            "manifest schema ${m.optInt("schema")} unsupported"
        }
        require(m.optString("app") == app) {
            "manifest app ${m.optString("app")} is not $app"
        }
        require(m.optString("version") == version) {
            "manifest version ${m.optString("version")} is not $version"
        }
        val assets = m.optJSONArray("assets")
            ?: throw IllegalArgumentException("manifest has no assets")
        var found: JSONObject? = null
        for (i in 0 until assets.length()) {
            val a = assets.optJSONObject(i) ?: continue
            if (a.optString("platform") == platform &&
                a.optString("asset_name") == assetName) {
                found = a
                break
            }
        }
        val entry = found ?: throw IllegalArgumentException(
            "manifest has no $platform entry for $assetName")
        require(isSha256(entry.optString("full_sha256")) &&
            entry.optString("full_sha256")
                .equals(fullSha256, ignoreCase = true)) {
            "manifest full_sha256 disagrees with release digest"
        }
        require(entry.optLong("full_size") == fullSize && fullSize > 0) {
            "manifest full_size disagrees with release size"
        }
        val deltas = entry.optJSONArray("deltas")
        require(deltas != null && deltas.length() > 0) {
            "manifest entry carries no deltas"
        }
        val out = mutableListOf<Entry>()
        for (i in 0 until deltas!!.length()) {
            val d = deltas.optJSONObject(i)
                ?: throw IllegalArgumentException(
                    "manifest delta entry malformed")
            require(d.optString("algorithm") == "bsdiff") {
                "delta algorithm ${d.optString("algorithm")} unsupported"
            }
            val e = Entry(
                d.optString("from_sha256"), d.optLong("from_size"),
                d.optString("delta_asset"), d.optString("delta_sha256"),
                d.optLong("delta_size"))
            require(isSha256(e.fromSha256) && isSha256(e.deltaSha256) &&
                e.fromSize > 0 && e.deltaSize > 0 &&
                e.deltaSize < fullSize) {
                "manifest delta entry malformed"
            }
            // Plain filename only: it becomes a URL segment
            // and a local filename.
            require(e.deltaAsset.isNotEmpty() &&
                !e.deltaAsset.contains('/') &&
                !e.deltaAsset.contains('\\') &&
                !e.deltaAsset.contains("..")) {
                "manifest delta_asset name unsafe"
            }
            out += e
        }
        return out
    }

    fun sha256(bytes: ByteArray): String =
        MessageDigest.getInstance("SHA-256").digest(bytes)
            .joinToString("") { "%02x".format(it) }

    fun sha256(file: File): String {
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

    /** Newest cached APK in [dirs] whose size and SHA-256
     *  match a manifest delta. `.download` partials never
     *  qualify — only verified files carry the real name. */
    fun findCachedBase(
        dirs: List<File>, deltas: List<Entry>,
    ): Pair<File, Entry>? {
        val candidates = dirs.flatMap { dir ->
            dir.listFiles()?.toList() ?: emptyList()
        }.filter {
            it.name.startsWith("Homestead-Companion-v") &&
                it.name.endsWith(".apk")
        }.sortedByDescending { it.lastModified() }
        for (file in candidates) {
            val delta = deltas.firstOrNull { it.fromSize == file.length() }
                ?: continue
            if (sha256(file).equals(delta.fromSha256, ignoreCase = true)) {
                return file to delta
            }
        }
        return null
    }

    /** Keep the newest [keep] verified APKs as delta bases;
     *  delete older ones and stale `.download` partials. */
    fun pruneCache(dir: File, keep: Int, keepFile: File?) {
        val files = dir.listFiles() ?: return
        val apks = files.filter {
            it.name.startsWith("Homestead-Companion-v") &&
                it.name.endsWith(".apk")
        }.sortedByDescending { it.lastModified() }
        files.filter { it.name.endsWith(".download") }
            .forEach { it.delete() }
        apks.forEachIndexed { i, f ->
            if (i >= keep && f != keepFile) f.delete()
        }
    }

    // BSDIFF40 apply — mirror of src/delta.rs. Every bound
    // is checked; a malformed patch throws, never crashes
    // the updater, and the caller full-downloads.
    private fun offtin(buf: ByteArray, off: Int): Long {
        var y = (buf[off + 7].toInt() and 0x7F).toLong()
        for (i in 6 downTo 0) {
            y = y * 256 + (buf[off + i].toInt() and 0xFF)
        }
        return if (buf[off + 7].toInt() and 0x80 != 0) -y else y
    }

    private fun bz2(data: ByteArray, from: Int, until: Int): ByteArray {
        val out = ByteArrayOutputStream()
        BZip2CompressorInputStream(
            data.inputStream(from, until - from)).use { input ->
            input.copyTo(out)
        }
        return out.toByteArray()
    }

    fun applyBsdiff(old: ByteArray, patch: ByteArray): ByteArray {
        require(patch.size >= 32 &&
            String(patch, 0, 8, Charsets.US_ASCII) == "BSDIFF40") {
            "not a BSDIFF40 patch"
        }
        val ctrlLen = offtin(patch, 8)
        val diffLen = offtin(patch, 16)
        val newSize = offtin(patch, 24)
        require(ctrlLen >= 0 && diffLen >= 0 && newSize >= 0) {
            "bsdiff header has negative length"
        }
        require(newSize <= 512L * 1024 * 1024) {
            "bsdiff new size implausible"
        }
        val ctrlEnd = 32 + ctrlLen
        val diffEnd = ctrlEnd + diffLen
        require(ctrlEnd <= patch.size && diffEnd <= patch.size) {
            "bsdiff blocks overrun patch"
        }
        val ctrl = bz2(patch, 32, ctrlEnd.toInt())
        val diff = bz2(patch, ctrlEnd.toInt(), diffEnd.toInt())
        val extra = bz2(patch, diffEnd.toInt(), patch.size)
        require(ctrl.size % 24 == 0) {
            "bsdiff control block not a triple stream"
        }
        val new = ByteArray(newSize.toInt())
        var oldpos = 0L
        var newpos = 0
        var diffpos = 0
        var extrapos = 0
        var t = 0
        while (t < ctrl.size) {
            val x = offtin(ctrl, t)
            val y = offtin(ctrl, t + 8)
            val z = offtin(ctrl, t + 16)
            t += 24
            require(x >= 0 && y >= 0) { "bsdiff control has negative copy" }
            require(newpos + x <= new.size &&
                diffpos + x <= diff.size) { "bsdiff diff copy overruns" }
            for (i in 0 until x.toInt()) {
                val oldByte = if (oldpos + i >= 0 &&
                    oldpos + i < old.size) {
                    old[(oldpos + i).toInt()]
                } else 0
                new[newpos + i] =
                    (diff[diffpos + i] + oldByte).toByte()
            }
            newpos += x.toInt()
            diffpos += x.toInt()
            oldpos += x
            require(newpos + y <= new.size &&
                extrapos + y <= extra.size) {
                "bsdiff extra copy overruns"
            }
            System.arraycopy(extra, extrapos, new, newpos, y.toInt())
            newpos += y.toInt()
            extrapos += y.toInt()
            oldpos += z
        }
        require(newpos == new.size) {
            "bsdiff produced $newpos of ${new.size} bytes"
        }
        return new
    }
}
