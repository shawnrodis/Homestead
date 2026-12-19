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
                throw ApiException("That pairing code is incomplete. Generate a fresh one on desktop.")
            host = parts[1]; port = parts[2].toIntOrNull() ?: 0
            key = try {
                Base64.decode(parts[3], Base64.URL_SAFE or Base64.NO_PADDING)
            } catch (e: Exception) { ByteArray(0) }
        } else {
            val qr = try { JSONObject(text) } catch (e: Exception) {
                throw ApiException("That QR code isn't a Homestead pairing code.")
            }
            if (qr.optString("kind") != "homestead-pair")
                throw ApiException("That QR code isn't a Homestead pairing code.")
            host = qr.optString("host"); port = qr.optInt("port")
            key = Base64.decode(qr.optString("key"), Base64.DEFAULT)
        }
        if (host.isEmpty() || port == 0 || key.size != 32)
            throw ApiException("That pairing code is incomplete. Generate a fresh one on desktop.")
        val r = try {
            Http.request("GET", "http://$host:$port/pair")
        } catch (e: Exception) {
            throw ApiException("Could not reach the desktop at $host:$port. Same Wi-Fi network? Pairing still open?")
        }
        if (r.status != 200) throw ApiException("Desktop refused pairing (HTTP ${r.status}). Generate a fresh code.")
        val body = r.json()
        val nonce = Base64.decode(body.optString("nonce"), Base64.DEFAULT)
        val ct = Base64.decode(body.optString("ciphertext"), Base64.DEFAULT)
        val plain = try {
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
            cipher.updateAAD("homestead-pair-v1".toByteArray(Charsets.UTF_8))
            String(cipher.doFinal(ct), Charsets.UTF_8)
        } catch (e: Exception) {
            throw ApiException("Pairing payload could not be decrypted. Generate a fresh code on desktop.")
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
        }
        payload.optString("thermostat_name").ifEmpty { null }?.let {
            store.put("resideo_name", it); applied += "thermostat name"
        }
        payload.optJSONObject("prefs")?.let { prefs ->
            prefs.optString("accent").ifEmpty { null }?.let {
                store.put("accent", it); applied += "accent colour"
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
        Widgets.updateAll(ctx)
        return if (applied.isEmpty()) "Paired. Sign in to each account below."
        else "Paired — brought over ${applied.joinToString(", ")}. Sign in to each account below."
    }
}
