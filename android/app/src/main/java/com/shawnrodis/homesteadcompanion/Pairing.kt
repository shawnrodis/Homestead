package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.net.Uri
import android.util.Base64
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.common.Barcode
import com.google.mlkit.vision.common.InputImage
import org.json.JSONObject
import javax.crypto.Cipher
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec

/** Desktop QR pairing: QR carries a one-time key + LAN address only.
 *  Payload (account metadata + settings + PC power token, no account passwords) is
 *  fetched over the LAN and decrypted with that key. */
object Pairing {
    fun scanPhoto(ctx: Context, uri: Uri, done: (String?, String?) -> Unit) {
        try {
            val image = InputImage.fromFilePath(ctx, uri)
            BarcodeScanning.getClient().process(image)
                .addOnSuccessListener { codes ->
                    val raw = codes.firstOrNull { it.format == Barcode.FORMAT_QR_CODE }?.rawValue
                    if (raw.isNullOrEmpty()) done(null, "No QR code found in that photo. Try again, closer.")
                    else done(raw, null)
                }
                .addOnFailureListener { done(null, "Could not read that photo: ${it.message}") }
        } catch (e: Exception) {
            done(null, "Could not read that photo: ${e.message}")
        }
    }

    /** Returns a summary of what was applied. Blocking; call off-main. */
    fun pair(ctx: Context, qrText: String): String {
        // Compact form hsp1:host:port:key (base64url, no padding)
        // keeps the QR sparse; legacy JSON still accepted.
        val text = qrText.trim()
        val host: String; val port: Int; val key: ByteArray
        if (text.startsWith("hsp1:")) {
            val parts = text.split(":")
            if (parts.size != 4)
                throw ApiException("That pairing code is incomplete — part of it was cut off. Generate a fresh code on the desktop and scan the whole thing.")
            host = parts[1]; port = parts[2].toIntOrNull() ?: 0
            key = try {
                Base64.decode(parts[3], Base64.URL_SAFE or Base64.NO_PADDING)
            } catch (e: Exception) { ByteArray(0) }
        } else {
            val qr = try { JSONObject(text) } catch (e: Exception) {
                throw ApiException("That QR code is not a Homestead pairing code. On the desktop, open Settings → Accounts → Pair phone and scan the code shown there.")
            }
            if (qr.optString("kind") != "homestead-pair")
                throw ApiException("That QR code is not a Homestead pairing code. On the desktop, open Settings → Accounts → Pair phone and scan the code shown there.")
            host = qr.optString("host"); port = qr.optInt("port")
            key = Base64.decode(qr.optString("key"), Base64.DEFAULT)
        }
        if (host.isEmpty() || port == 0 || key.size != 32)
            throw ApiException("That pairing code is incomplete — part of it was cut off. Generate a fresh code on the desktop and scan the whole thing.")
        val r = try {
            Http.request("GET", "http://$host:$port/pair")
        } catch (e: Exception) {
            throw ApiException("Could not reach the desktop. Make sure the phone and computer are on the same Wi-Fi network, Homestead is open on the computer, and the pairing code is still showing (codes expire after 5 minutes and work once). Then generate a fresh code and scan again.")
        }
        if (r.status != 200) throw ApiException("The desktop refused pairing (HTTP ${r.status}) — the code was probably already used or expired. Generate a fresh code on the desktop and scan that one.")
        val body = r.json()
        val nonce = Base64.decode(body.optString("nonce"), Base64.DEFAULT)
        val ct = Base64.decode(body.optString("ciphertext"), Base64.DEFAULT)
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD("homestead-pair-v1".toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiException("The pairing data could not be unlocked — the code and the desktop do not match (an old code scanned against a new session). Generate a fresh code on the desktop and scan that one.")
        }
        val payload = JSONObject(plain)
        val store = Store(ctx)
        val applied = mutableListOf<String>()
        payload.optJSONObject("accounts")?.let { acc ->
            acc.optString("drone_email").ifEmpty { null }?.let {
                store.put("drone_email", it); applied += "DroneMobile email"
            }
            acc.optString("resideo_email").ifEmpty { null }?.let {
                store.put("resideo_email", it); applied += "Resideo email"
            }
            acc.optString("tuya_email").ifEmpty { null }?.let {
                store.put("tuya_email", it); applied += "Smart Life email"
            }
        }
        payload.optString("thermostat_name").ifEmpty { null }?.let {
            store.put("resideo_name", it); applied += "thermostat name"
        }
        payload.optString("thermostat_mac").ifEmpty { null }?.let {
            store.put("resideo_mac", it); applied += "thermostat device"
        }
        payload.optJSONObject("weather")?.let { w ->
            store.put("weather_enabled", if (w.optBoolean("enabled", true)) "1" else "0")
            w.optString("location").ifEmpty { null }?.let {
                store.put("weather_location", it); applied += "weather location"
            }
        }
        payload.optJSONObject("intervals")?.let { iv ->
            val carMin = iv.optInt("car_poll_interval_min", 0)
            if (carMin > 0) {
                store.carIntervalMin = carMin; applied += "car refresh interval"
            }
            val thermoMin = iv.optInt("thermostat_interval_sec", 0) / 60
            if (thermoMin > 0) {
                store.thermoIntervalMin = thermoMin
                applied += "thermostat refresh interval"
            }
            val weatherMin = iv.optInt("weather_refresh_interval_min", 0)
            if (weatherMin > 0) store.put("weather_refresh_min", weatherMin.toString())
            val wakeH = iv.optInt("car_auto_wake_hours", -1)
            if (wakeH >= 0) store.put("car_auto_wake_hours", wakeH.toString())
        }
        payload.optJSONObject("prefs")?.let { prefs ->
            prefs.optString("accent").ifEmpty { null }?.let {
                store.put("accent", it); applied += "accent colour"
            }
            prefs.optString("theme").ifEmpty { null }?.let {
                store.put("theme", it); applied += "theme"
            }
        }
        payload.optJSONObject("power")?.let { power ->
            val host = power.optString("host")
            val token = power.optString("token")
            if (host.isNotEmpty() && token.isNotEmpty()) {
                store.put("power_host", host)
                store.put("power_port", power.optInt("port", 18781).toString())
                store.put("power_hostname", power.optString("hostname", "Desktop"))
                store.putSecret("power_token", token)
                applied += "PC power control"
            }
        }
        // Wake-on-LAN machines from the desktop (this computer,
        // power-linked): add/update by MAC so re-pairing does
        // not duplicate the target.
        payload.optJSONArray("wol")?.let { arr ->
            for (i in 0 until arr.length()) {
                val m = arr.optJSONObject(i) ?: continue
                val mac = Wol.normalizeMac(m.optString("mac")) ?: continue
                val existing = Wol.targets(ctx)
                    .firstOrNull { Wol.normalizeMac(it.mac) == mac }
                Wol.upsert(ctx, WolTarget(
                    id = existing?.id ?: "paired-" +
                        mac.replace(":", "").lowercase(),
                    name = m.optString("name", "Desktop").ifEmpty { "Desktop" },
                    mac = mac,
                    host = m.optString("host"),
                    port = m.optInt("port", 9).takeIf { it in 1..65535 } ?: 9,
                    power = m.optBoolean("power", true),
                ))
                applied += "Wake-on-LAN machine"
            }
        }
        // Find My Phone: turn listening on and register with
        // the desktop so Ring works right after pairing.
        if (payload.optJSONObject("find_phone")?.optBoolean("enable") == true) {
            try {
                FindPhone.setListening(ctx, true)
                val err = FindPhone.register(ctx)
                applied += if (err == null) "Find My Phone"
                    else "Find My Phone (listening on; $err)"
            } catch (e: Exception) {
                applied += "Find My Phone (could not start listening: ${e.message})"
            }
        }
        // PC stats widget: same power endpoint; fetch once now
        // so the widget shows CPU/GPU/RAM immediately.
        // Explicit opt-in on desktop, default off: record it so
        // the card/widget never poll stats unless enabled there.
        val pcStatsOn = payload.optJSONObject("pc_stats")?.optBoolean("enable") == true
        Store(ctx).put("pc_stats_enabled", if (pcStatsOn) "1" else null)
        if (pcStatsOn) {
            try {
                Power.cacheStats(ctx, Power.stats(ctx))
                applied += "PC stats"
            } catch (e: Exception) {
                applied += "PC stats (will fill in when the desktop is reachable)"
            }
        }
        Widgets.updateAll(ctx)
        return if (applied.isEmpty()) "✓ Paired. Sign in to each account below."
        else "✓ Paired — brought over ${applied.joinToString(", ")}. Sign in to each account below."
    }
}
