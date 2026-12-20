package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.os.Build
import android.os.VibrationEffect
import android.os.Vibrator
import android.os.VibratorManager
import android.util.Base64
import com.google.mlkit.vision.barcode.BarcodeScanning
import com.google.mlkit.vision.barcode.BarcodeScannerOptions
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
    /** One line of the pairing confirmation: what connected (or
     *  did not), with the actual value/state from the desktop. */
    data class Item(val ok: Boolean, val label: String, val detail: String)

    data class Report(val items: List<Item>) {
        val summary: String
            get() = "✓ Paired — ${items.count { it.ok }} of ${items.size} " +
                "things set up. Sign in to each account below."
    }

    /** Distinct haptics so the result is felt, not just seen:
     *  success = two short pulses, failure = three longer buzzes. */
    fun vibrate(ctx: Context, success: Boolean) {
        try {
            val vibrator = if (Build.VERSION.SDK_INT >= 31)
                (ctx.getSystemService(Context.VIBRATOR_MANAGER_SERVICE) as VibratorManager)
                    .defaultVibrator
            else @Suppress("DEPRECATION")
                ctx.getSystemService(Context.VIBRATOR_SERVICE) as Vibrator
            val pattern = if (success) longArrayOf(0, 60, 90, 60)
                          else longArrayOf(0, 200, 110, 200, 110, 350)
            vibrator.vibrate(VibrationEffect.createWaveform(pattern, -1))
        } catch (e: Exception) { /* haptics are best-effort */ }
    }

    /** Decode a pairing QR from an uploaded screenshot/image.
     *  Full-screen screenshots make the QR small, so after the
     *  whole image we also try overlapping quadrants. A Homestead
     *  code is preferred if the image contains other QR codes. */
    fun scanPhoto(ctx: Context, uri: Uri, done: (String?, String?) -> Unit) {
        val bitmap = try {
            // Read the picked file exactly once, into memory. Some
            // providers (cloud/virtual files, Downloads) refuse a
            // second openInputStream on the same Uri, which made
            // upload fail with "the file could not be opened" even
            // though the picker had just handed us the image.
            val bytes = ctx.contentResolver.openInputStream(uri)?.use { it.readBytes() }
                ?: throw IllegalStateException("the file could not be opened")
            DiagLog.log(ctx, "pair-image: read ${bytes.size} bytes " +
                "type=${ctx.contentResolver.getType(uri) ?: "?"}")
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outWidth <= 0 || bounds.outHeight <= 0)
                throw IllegalStateException("that file is not a readable image")
            var sample = 1
            while (maxOf(bounds.outWidth, bounds.outHeight) / (sample * 2) >= 2048) sample *= 2
            val opts = BitmapFactory.Options().apply { inSampleSize = sample }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
                ?: throw IllegalStateException("that file is not a readable image")
        } catch (e: Exception) {
            DiagLog.log(ctx, "pair-image: unreadable ${e.javaClass.simpleName}: ${e.message}")
            done(null, "Could not read that image (${e.message ?: "unknown error"}). " +
                "Pick a PNG or JPG screenshot of the desktop pairing QR code.")
            return
        }

        val attempts = mutableListOf(bitmap)
        if (bitmap.width > 1200 || bitmap.height > 1200) {
            val cw = (bitmap.width * 0.62f).toInt().coerceAtLeast(1)
            val ch = (bitmap.height * 0.62f).toInt().coerceAtLeast(1)
            for (y in listOf(0, bitmap.height - ch)) for (x in listOf(0, bitmap.width - cw)) {
                attempts += Bitmap.createBitmap(bitmap, x, y, cw, ch)
            }
        }
        val scanner = BarcodeScanning.getClient(
            BarcodeScannerOptions.Builder()
                .setBarcodeFormats(Barcode.FORMAT_QR_CODE).build())
        var sawOtherQr = false
        fun finish(raw: String?, error: String?) {
            attempts.drop(1).forEach { if (!it.isRecycled) it.recycle() }
            if (!bitmap.isRecycled) bitmap.recycle()
            scanner.close()
            DiagLog.log(ctx, if (raw != null) "pair-image: QR decoded"
                else "pair-image: no Homestead QR (${error ?: "unknown"})")
            done(raw, error)
        }
        fun attempt(index: Int) {
            if (index >= attempts.size) {
                finish(null, if (sawOtherQr)
                    "That image contains a QR code, but it is not a Homestead pairing code. " +
                        "Screenshot Settings → Accounts → Pair phone on the desktop and upload that."
                else
                    "No QR code found in that image. Upload a screenshot that shows the whole " +
                        "pairing QR code, without cropping its edges.")
                return
            }
            scanner.process(InputImage.fromBitmap(attempts[index], 0))
                .addOnSuccessListener { codes ->
                    val values = codes.mapNotNull { it.rawValue?.trim() }
                        .filter { it.isNotEmpty() }
                    val homestead = values.firstOrNull {
                        it.startsWith("hsp1:") || it.contains("\"homestead-pair\"")
                    }
                    when {
                        homestead != null -> finish(homestead, null)
                        values.isNotEmpty() -> { sawOtherQr = true; attempt(index + 1) }
                        else -> attempt(index + 1)
                    }
                }
                .addOnFailureListener { attempt(index + 1) }
        }
        attempt(0)
    }

    /** Applies the pairing payload and returns a per-item report of
     *  everything connected (and anything that was not).
     *  Blocking; call off-main. */
    fun pair(ctx: Context, qrText: String): Report {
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
        DiagLog.log(ctx, "pair: fetching payload from $host:$port")
        val r = try {
            Http.request("GET", "http://$host:$port/pair", timeoutMs = 10000)
        } catch (e: Exception) {
            DiagLog.log(ctx, "pair: fetch failed ${e.javaClass.simpleName}: ${e.message}")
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
        DiagLog.log(ctx, "pair: payload fetched and decrypted")
        val payload = JSONObject(plain)
        val store = Store(ctx)
        val items = mutableListOf<Item>()
        // Multi-PC: pairing another computer must not overwrite the
        // account emails/settings already on the phone. Only the
        // first PC (or re-pairing the same one) applies those.
        val powerObj = payload.optJSONObject("power")
        var incomingName = powerObj?.optString("hostname").orEmpty()
        val incomingHost = powerObj?.optString("host").orEmpty()
        val incomingPort = powerObj?.optInt("port", 18781) ?: 18781
        val incomingToken = powerObj?.optString("token").orEmpty()
        // Prove who this computer is before deciding anything:
        // a Mac pairs as the generic "This computer" at whatever
        // DHCP address it has today, so name+host matching made
        // it a duplicate third card. The identity endpoint's
        // stable machine id (and real hostname, when the desktop
        // can read it) is the match key. Payload machine_id is
        // accepted too if the desktop sends one.
        var incomingMachineId = powerObj?.optString("machine_id").orEmpty()
            .takeIf { it != "null" } ?: ""
        if (incomingHost.isNotEmpty() && incomingToken.isNotEmpty()) {
            try {
                val identity = Power.identityWithToken(
                    incomingHost, incomingPort, incomingToken, incomingName)
                incomingMachineId = identity.machineId
                if (isRealName(identity.hostname)) incomingName = identity.hostname
                DiagLog.log(ctx, "pair: identity $incomingName confirmed")
            } catch (e: Exception) {
                DiagLog.log(ctx, "pair: identity check skipped — ${e.message}")
            }
        }
        val existingPcs = Pcs.list(ctx)
        val additionalPc = existingPcs.isNotEmpty() && existingPcs.none {
            (incomingMachineId.isNotEmpty() && it.machineId == incomingMachineId) ||
                (isRealName(incomingName) &&
                    it.name.equals(incomingName, ignoreCase = true)) ||
                it.host == incomingHost
        }
        if (additionalPc) {
            items += Item(true, "Additional PC",
                "$incomingName added alongside ${existingPcs.joinToString { it.name }} — " +
                    "account emails and settings already on the phone were kept. " +
                    "Switch PCs in the PCs tab.")
        }

        if (!additionalPc) {
            // Account emails (sign-in itself still happens on the phone;
            // no passwords or sessions are ever sent).
            val acc = payload.optJSONObject("accounts")
            fun emailItem(label: String, key: String, storeKey: String, missing: String) {
                val value = acc?.optString(key).orEmpty()
                if (value.isNotEmpty()) {
                    store.put(storeKey, value)
                    items += Item(true, label, "$value — sign in below to finish")
                } else {
                    items += Item(false, label, missing)
                }
            }
            // Pairing must never clobber a live DroneMobile session:
            // it carries no tokens, so if the phone is already signed
            // in, keep its email/token exactly as they are.
            if (Repo.droneSignedIn(ctx)) {
                items += Item(true, "Car account (DroneMobile)",
                    "already signed in on this phone — session kept")
                DiagLog.log(ctx, "pair: existing DroneMobile session preserved")
            } else {
                emailItem("Car account (DroneMobile)", "drone_email", "drone_email",
                    "no car account on the desktop — sign in manually below")
            }
            emailItem("Thermostat account (Resideo)", "resideo_email", "resideo_email",
                "no Resideo account on the desktop — sign in manually below")
            emailItem("Smart Life account", "tuya_email", "tuya_email",
                "no Smart Life account on the desktop")

            // Thermostat device.
            val thermoName = payload.optString("thermostat_name")
            val thermoMac = payload.optString("thermostat_mac")
            if (thermoName.isNotEmpty()) store.put("resideo_name", thermoName)
            if (thermoMac.isNotEmpty()) store.put("resideo_mac", thermoMac)
            items += if (thermoName.isNotEmpty() || thermoMac.isNotEmpty())
                Item(true, "Thermostat",
                    listOf(thermoName, thermoMac).filter { it.isNotEmpty() }.joinToString(" · "))
            else
                Item(false, "Thermostat", "no thermostat set up on the desktop")

            // Weather.
            val weather = payload.optJSONObject("weather")
            if (weather == null) {
                items += Item(false, "Weather", "not sent by the desktop")
            } else {
                val on = weather.optBoolean("enabled", true)
                store.put("weather_enabled", if (on) "1" else "0")
                val loc = weather.optString("location")
                if (loc.isNotEmpty()) store.put("weather_location", loc)
                items += if (on)
                    Item(true, "Weather",
                        "on · " + if (loc.isNotEmpty()) loc else "location automatic (by network)")
                else
                    Item(false, "Weather", "off on the desktop")
            }

            // Refresh intervals + car auto-wake.
            val iv = payload.optJSONObject("intervals")
            if (iv == null) {
                items += Item(false, "Refresh intervals", "not sent by the desktop")
            } else {
                val carMin = iv.optInt("car_poll_interval_min", 0)
                if (carMin > 0) {
                    store.carIntervalMin = carMin
                    items += Item(true, "Car refresh", "every ${store.carIntervalMin} minutes")
                } else {
                    items += Item(false, "Car refresh",
                        "not sent — phone keeps every ${store.carIntervalMin} minutes")
                }
                val thermoSec = iv.optInt("thermostat_interval_sec", 0)
                val thermoMin = thermoSec / 60
                if (thermoMin > 0) {
                    store.thermoIntervalMin = thermoMin
                    items += Item(true, "Thermostat refresh", "every ${store.thermoIntervalMin} minutes")
                } else {
                    items += Item(false, "Thermostat refresh",
                        "desktop checks every ${thermoSec}s — too often for the phone, " +
                            "which keeps every ${store.thermoIntervalMin} minutes")
                }
                val weatherMin = iv.optInt("weather_refresh_interval_min", 0)
                if (weatherMin > 0) {
                    store.put("weather_refresh_min", weatherMin.toString())
                    items += Item(true, "Weather refresh", "every $weatherMin minutes")
                } else {
                    items += Item(false, "Weather refresh", "not sent by the desktop")
                }
                val wakeH = iv.optInt("car_auto_wake_hours", -1)
                if (wakeH >= 0) {
                    store.put("car_auto_wake_hours", wakeH.toString())
                    items += if (wakeH > 0)
                        Item(true, "Car auto-wake", "every $wakeH hour${if (wakeH == 1) "" else "s"}")
                    else
                        Item(false, "Car auto-wake", "off on the desktop")
                } else {
                    items += Item(false, "Car auto-wake", "not sent by the desktop")
                }
            }

            // Theme / accent from the desktop. The phone follows the
            // Android system light/dark setting (dark is OLED true
            // black), so these are saved, not forced.
            val prefs = payload.optJSONObject("prefs")
            val theme = prefs?.optString("theme").orEmpty()
            val accent = prefs?.optString("accent").orEmpty()
            if (theme.isNotEmpty()) store.put("theme", theme)
            if (accent.isNotEmpty()) store.put("accent", accent)
            items += if (theme.isNotEmpty() || accent.isNotEmpty())
                Item(true, "Theme",
                    "desktop theme ${theme.ifEmpty { "—" }}" +
                        (if (accent.isNotEmpty()) ", accent $accent" else "") +
                        " — phone follows Android light/dark (dark is OLED black)")
            else
                Item(false, "Theme",
                    "not sent — phone follows Android light/dark (dark is OLED black)")
        }

        // PC power control (awake status + sleep/hibernate).
        // Unlimited paired PCs: this one is added/updated in the
        // list and selected, others are kept.
        val power = powerObj
        val powerHost = incomingHost
        val powerToken = incomingToken
        val pcStatsOn = payload.optJSONObject("pc_stats")?.optBoolean("enable") == true
        var pairedPc: PairedPc? = null
        if (power != null && powerHost.isNotEmpty() && powerToken.isNotEmpty()) {
            val powerPort = incomingPort
            val hostname = incomingName.ifEmpty { "Desktop" }
            val incomingIpv6 = power.optJSONArray("ipv6")?.let { arr ->
                (0 until arr.length()).mapNotNull {
                    arr.optString(it).takeIf { v -> v.isNotEmpty() }
                }
            } ?: emptyList()
            pairedPc = Pcs.upsert(ctx, hostname, powerHost, powerPort,
                powerToken, pcStatsOn, machineId = incomingMachineId,
                ipv6 = incomingIpv6)
            // The freshly proven identity may merge an older
            // duplicate record of this same computer away.
            Power.reconcilePcs(ctx, force = true)
            pairedPc = Pcs.selected(ctx) ?: pairedPc
            items += Item(true, "PC power control",
                "$hostname at $powerHost:$powerPort — awake status, sleep/hibernate. " +
                    "${Pcs.list(ctx).size} PC(s) paired; this one is selected in the PCs tab.")
            val outsideOn = power.optBoolean("outside", true)
            items += if (outsideOn)
                Item(true, "Outside-network access",
                    "on — Companion can reach $hostname away from home " +
                        "(LAN first, then IPv6 / router mapping / hole-punch, " +
                        "encrypted HS1; the pairing token never leaves your network)")
            else
                Item(false, "Outside-network access",
                    "off on the desktop — home network only " +
                        "(desktop Settings → Accounts → Outside-network access)")
        } else {
            items += Item(false, "PC power control",
                "desktop sent no power endpoint — awake status and sleep/hibernate unavailable")
        }

        // Wake-on-LAN machines from the desktop (this computer,
        // power-linked): add/update by MAC so re-pairing does
        // not duplicate the target.
        val wolArr = payload.optJSONArray("wol")
        var wolAdded = 0
        if (wolArr != null) {
            for (i in 0 until wolArr.length()) {
                val m = wolArr.optJSONObject(i) ?: continue
                val payloadName = m.optString("name", "Desktop").ifEmpty { "Desktop" }
                val name = if (isRealName(payloadName)) payloadName
                    else pairedPc?.name?.takeIf { isRealName(it) } ?: payloadName
                val mac = Wol.normalizeMac(m.optString("mac"))
                if (mac == null) {
                    items += Item(false, "Wake-on-LAN machine",
                        "$name — desktop could not read its MAC address, " +
                            "so it cannot be woken from the phone")
                    continue
                }
                val existing = Wol.targets(ctx)
                    .firstOrNull { Wol.normalizeMac(it.mac) == mac }
                val target = WolTarget(
                    id = existing?.id ?: "paired-" +
                        mac.replace(":", "").lowercase(),
                    name = name,
                    mac = mac,
                    host = m.optString("host"),
                    port = m.optInt("port", 9).takeIf { it in 1..65535 } ?: 9,
                    power = m.optBoolean("power", true),
                    pcId = pairedPc?.id ?: "",
                )
                Wol.upsert(ctx, target)
                wolAdded++
                items += Item(true, "Wake-on-LAN machine",
                    "${target.name} · $mac" +
                        (if (target.host.isNotBlank()) " · ${target.host}" else "") +
                        " · port ${target.port}" +
                        (if (target.power) " · awake status + sleep/hibernate linked" else ""))
            }
        }
        if (wolAdded == 0 && (wolArr == null || wolArr.length() == 0)) {
            items += Item(false, "Wake-on-LAN machine", "none sent by the desktop")
        }

        // Find My Phone: turn listening on and register with
        // the desktop so Ring works right after pairing.
        if (payload.optJSONObject("find_phone")?.optBoolean("enable") == true) {
            try {
                FindPhone.setListening(ctx, true)
                val err = FindPhone.register(ctx)
                items += if (err == null)
                    Item(true, "Find My Phone",
                        "listening on and registered with the desktop — Ring works now")
                else
                    Item(false, "Find My Phone", "listening on, but not registered: $err")
            } catch (e: Exception) {
                items += Item(false, "Find My Phone",
                    "could not start listening: ${e.message}")
            }
        } else {
            items += Item(false, "Find My Phone",
                "not turned on by pairing — enable it in the Widgets tab")
        }

        // PC stats widget: same power endpoint; fetch once now
        // so the widget shows CPU/GPU/RAM immediately.
        // Explicit opt-in on desktop, default off: record it so
        // the card/widget never poll stats unless enabled there.
        if (pcStatsOn && pairedPc != null) {
            try {
                val st = Power.stats(ctx, pairedPc)
                Power.cacheStats(ctx, st, pairedPc)
                fun pct(v: Double?) = v?.let { "%.0f%%".format(it) } ?: "--%"
                items += Item(true, "PC stats",
                    "on (opted in on desktop) · CPU ${pct(st.cpuPct)}" +
                        (st.gpuPct?.let { " · GPU core ${pct(it)}" } ?: "") +
                        " · RAM ${pct(st.ramPct)}")
            } catch (e: Exception) {
                items += Item(false, "PC stats",
                    "on (opted in on desktop), but the desktop did not answer yet — " +
                        "it will fill in when reachable")
            }
        } else {
            items += Item(false, "PC stats",
                "off — not opted in on the desktop (Settings → Accounts → " +
                    "\"Share PC stats\"), then pair again. Nothing is sampled while off")
        }

        Widgets.updateAll(ctx)
        items.forEach { DiagLog.log(ctx, "pair: ${if (it.ok) "ok" else "MISS"} ${it.label} — ${it.detail}") }
        return Report(items)
    }
}
