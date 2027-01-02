package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.security.keystore.KeyGenParameterSpec
import android.security.keystore.KeyProperties
import android.util.Base64
import org.json.JSONObject
import java.security.KeyStore
import javax.crypto.Cipher
import javax.crypto.KeyGenerator
import javax.crypto.SecretKey
import javax.crypto.spec.GCMParameterSpec
import kotlin.math.pow
import kotlin.math.roundToInt

// Desktop palette (src/main.rs dark theme + #6366f1 accent).
object Pal {
    const val BG = 0xFF0B0E14.toInt()
    const val CARD = 0xFF151A24.toInt()
    const val BORDER = 0xFF232B3A.toInt()
    const val TEXT = 0xFFE7EBF2.toInt()
    const val DIM = 0xFF8B94A7.toInt()
    const val FAINT = 0xFF5B6478.toInt()
    const val TRACK = 0xFF2A3245.toInt()
    const val ACCENT = 0xFF6366F1.toInt()
    const val DANGER = 0xFFF43F5E.toInt()
    const val GREEN = 0xFF22C55E.toInt()
    const val ORANGE = 0xFFF97316.toInt()
}

data class CarState(
    val name: String = "Vehicle",
    val voltage: Double? = null,
    val lowBattery: Boolean? = null,
    val engineOn: Boolean? = null,
    val armed: Boolean? = null,
    val doorOpen: Boolean? = null,
    val trunkOpen: Boolean? = null,
    val hoodOpen: Boolean? = null,
    val cabinTempF: Double? = null,
    val updatedMs: Long? = null,
    val fetchedMs: Long? = null,
    val deviceKey: String? = null,
) {
    fun toJson() = JSONObject().apply {
        put("name", name); voltage?.let { put("voltage", it) }
        lowBattery?.let { put("low", it) }; engineOn?.let { put("engine", it) }
        armed?.let { put("armed", it) }; doorOpen?.let { put("door", it) }
        trunkOpen?.let { put("trunk", it) }; hoodOpen?.let { put("hood", it) }
        cabinTempF?.let { put("cabin", it) }; updatedMs?.let { put("updated", it) }
        fetchedMs?.let { put("fetched", it) }
        deviceKey?.let { put("deviceKey", it) }
    }.toString()

    companion object {
        fun fromJson(s: String?): CarState? {
            if (s.isNullOrEmpty()) return null
            return try {
                val o = JSONObject(s)
                fun b(k: String) = if (o.has(k)) o.getBoolean(k) else null
                fun d(k: String) = if (o.has(k)) o.getDouble(k) else null
                CarState(
                    name = o.optString("name", "Vehicle"), voltage = d("voltage"),
                    lowBattery = b("low"), engineOn = b("engine"), armed = b("armed"),
                    doorOpen = b("door"), trunkOpen = b("trunk"), hoodOpen = b("hood"),
                    cabinTempF = d("cabin"),
                    updatedMs = if (o.has("updated")) o.getLong("updated") else null,
                    fetchedMs = if (o.has("fetched")) o.getLong("fetched") else null,
                    deviceKey = o.optString("deviceKey").ifEmpty { null },
                )
            } catch (e: Exception) { null }
        }
    }
}

data class ThermoState(
    val name: String = "Thermostat",
    val online: Boolean = false,
    val mode: Int = 0, // 0 Off 1 Heat 2 Cool 3 Auto (desktop codes)
    val currentF: Double? = null,
    val humidity: Double? = null,
    val heatF: Double? = null,
    val coolF: Double? = null,
    val hold: String? = null,
    val fan: String? = null,
    val operation: String? = null,
    // When this reading was fetched (stamped by Repo, like
    // CarState.fetchedMs) so refresh logs can name its age.
    // Null for readings cached before this field existed.
    val fetchedMs: Long? = null,
) {
    val activeSetpoint: Double? get() = if (mode == 2) coolF ?: heatF else heatF ?: coolF
    val modeLabel: String get() = listOf("Off", "Heat", "Cool", "Auto")[mode.coerceIn(0, 3)]

    fun toJson() = JSONObject().apply {
        put("name", name); put("online", online); put("mode", mode)
        currentF?.let { put("current", it) }; humidity?.let { put("humidity", it) }
        heatF?.let { put("heat", it) }; coolF?.let { put("cool", it) }
        hold?.let { put("hold", it) }; fan?.let { put("fan", it) }
        operation?.let { put("operation", it) }
        fetchedMs?.let { put("fetched", it) }
    }.toString()

    companion object {
        fun fromJson(s: String?): ThermoState? {
            if (s.isNullOrEmpty()) return null
            return try {
                val o = JSONObject(s)
                fun d(k: String) = if (o.has(k)) o.getDouble(k) else null
                ThermoState(
                    name = o.optString("name", "Thermostat"),
                    online = o.optBoolean("online"), mode = o.optInt("mode"),
                    currentF = d("current"), humidity = d("humidity"),
                    heatF = d("heat"), coolF = d("cool"),
                    hold = o.optString("hold").ifEmpty { null },
                    fan = o.optString("fan").ifEmpty { null },
                    operation = o.optString("operation").ifEmpty { null },
                    fetchedMs = if (o.has("fetched")) o.getLong("fetched") else null,
                )
            } catch (e: Exception) { null }
        }
    }
}

// Gauge math copied from desktop (drone.rs / main.rs) so the
// widgets read identically: 14 segments everywhere.
/** Cross-surface car discrepancy (2027-01-01): desktop publishes
 *  its car summary in stats; Companion compares against its own
 *  reading and logs a sanitized WARN when they disagree — the
 *  14.4V-unlocked desktop vs 11.9V-locked phone case. Pure. */
object CarDiscrepancy {
    fun verdict(phoneVoltage: Double?, phoneLocked: Boolean?,
                phoneUpdatedMs: Long?,
                deskVoltage: Double?, deskLocked: Boolean?,
                deskUpdatedMs: Long?, nowMs: Long): String? {
        if (deskUpdatedMs == null && deskVoltage == null) return null
        val parts = mutableListOf<String>()
        if (phoneVoltage != null && deskVoltage != null &&
            kotlin.math.abs(phoneVoltage - deskVoltage) >= 0.5)
            parts += "voltage_delta=" +
                "%.1f".format(kotlin.math.abs(phoneVoltage - deskVoltage))
        if (phoneLocked != null && deskLocked != null &&
            phoneLocked != deskLocked)
            parts += "lock_differs phone=$phoneLocked desktop=$deskLocked"
        if (phoneUpdatedMs != null && deskUpdatedMs != null &&
            kotlin.math.abs(phoneUpdatedMs - deskUpdatedMs) > 30 * 60_000L)
            parts += "age_delta_min=" +
                (kotlin.math.abs(phoneUpdatedMs - deskUpdatedMs) / 60_000L)
        if (parts.isEmpty()) return null
        fun age(u: Long?) = u?.let { ((nowMs - it) / 60_000L).coerceAtLeast(0) }
        return "car WARN discrepancy " + parts.joinToString(" ") +
            " phone_voltage=$phoneVoltage desktop_voltage=$deskVoltage" +
            " phone_age_min=${age(phoneUpdatedMs) ?: "unknown"}" +
            " desktop_age_min=${age(deskUpdatedMs) ?: "unknown"}"
    }
}

object Gauges {
    const val SEGMENTS = 14

    fun voltageLit(v: Double): Int {
        val frac = ((v - 11.0) / 1.7).coerceIn(0.0, 1.0)
        return (frac.pow(1.6) * SEGMENTS).roundToInt().coerceAtMost(SEGMENTS)
    }

    fun voltageColor(v: Double): Int = when {
        v <= 11.6 -> Pal.DANGER
        v < 12.0 -> Pal.ORANGE
        else -> Pal.GREEN
    }

    /** Stacked wattage gauge (v0.12.0): one bar scaled to
     *  the estimated-total max; the first segment span is
     *  measured CPU+GPU watts, the remainder is the
     *  estimated platform + PSU-loss watts. Fractions are
     *  exact (measured/scaleMax); segment counts round the
     *  boundary to the 14-segment grid and a marker line
     *  draws the exact boundary. No estimate -> measured
     *  only, scaled to the measured max. */
    data class StackedWatts(
        val measuredFrac: Double, val estFrac: Double,
        val measuredSegs: Int, val estSegs: Int,
        val scaleMax: Double,
    )
    fun stackedWatts(measured: Double?, estTotal: Double?,
                     estMax: Double?, measuredMax: Double?)
        : StackedWatts? {
        if (measured == null) return null
        val scale = when {
            estTotal != null && estMax != null && estMax > 0 -> estMax
            measuredMax != null && measuredMax > 0 -> measuredMax
            else -> return null
        }
        val mFrac = (measured / scale).coerceIn(0.0, 1.0)
        val eFrac = if (estTotal != null)
            (estTotal / scale).coerceIn(mFrac, 1.0) else mFrac
        val mSegs = (mFrac * SEGMENTS).roundToInt()
            .coerceIn(0, SEGMENTS)
        val eSegs = ((eFrac * SEGMENTS).roundToInt()
            .coerceIn(mSegs, SEGMENTS)) - mSegs
        return StackedWatts(mFrac, eFrac, mSegs, eSegs, scale)
    }

    fun cabinLit(tempF: Double): Int =
        ((tempF / 120.0).coerceIn(0.0, 1.0) * SEGMENTS).roundToInt().coerceAtMost(SEGMENTS)

    fun thermoLit(indoorF: Double): Int =
        (((indoorF - 40.0) / 60.0).coerceIn(0.0, 1.0) * SEGMENTS).roundToInt().coerceAtMost(SEGMENTS)

    fun thermoMarker(setpointF: Double): Float =
        ((setpointF - 40.0) / 60.0).coerceIn(0.0, 1.0).toFloat()

    // Shared blue->red temperature gradient (drone.rs temp_gradient_rgb).
    fun gradient(frac: Double): Int {
        val stops = arrayOf(
            0.0 to intArrayOf(0x25, 0x63, 0xEB), 0.25 to intArrayOf(0x06, 0xB6, 0xD4),
            0.5 to intArrayOf(0x22, 0xC5, 0x5E), 0.7 to intArrayOf(0xEA, 0xB3, 0x08),
            0.85 to intArrayOf(0xF9, 0x73, 0x16), 1.0 to intArrayOf(0xF4, 0x3F, 0x5E),
        )
        val f = frac.coerceIn(0.0, 1.0)
        for (i in 0 until stops.size - 1) {
            val (f0, c0) = stops[i]; val (f1, c1) = stops[i + 1]
            if (f <= f1) {
                val t = if (f1 > f0) (f - f0) / (f1 - f0) else 0.0
                val r = (c0[0] + (c1[0] - c0[0]) * t).roundToInt()
                val g = (c0[1] + (c1[1] - c0[1]) * t).roundToInt()
                val b = (c0[2] + (c1[2] - c0[2]) * t).roundToInt()
                return (0xFF shl 24) or (r shl 16) or (g shl 8) or b
            }
        }
        return Pal.DANGER
    }

    fun ago(updatedMs: Long, nowMs: Long = System.currentTimeMillis()): String {
        val secs = ((nowMs - updatedMs) / 1000).coerceAtLeast(0)
        return when {
            secs < 60 -> "just now"
            secs < 3600 -> "${secs / 60} min ago"
            secs < 86400 -> "${secs / 3600} hr ago"
            secs < 172800 -> "1 day ago"
            else -> "${secs / 86400} days ago"
        }
    }

    /** Stale is about the CAR's data timestamp, not when we
     *  fetched DroneMobile's cache: a fresh fetch of an hours-old
     *  last_known_state (engine-running voltage, unlocked) must
     *  not read as fresh. Unknown data time counts as stale. */
    // 30 min (2027-01-01: hour-old driving data read as current).
    const val CAR_STALE_MS = 30 * 60_000L
    fun carDataStale(updatedMs: Long?, nowMs: Long = System.currentTimeMillis()) =
        updatedMs == null || nowMs - updatedMs > CAR_STALE_MS

    fun carAsOfPrefix(updatedMs: Long?,
                      nowMs: Long = System.currentTimeMillis()): String =
        if (!carDataStale(updatedMs, nowMs)) ""
        else if (updatedMs == null) "Last known: "
        else "As of ${clock(updatedMs)}: "

    /** Presence wake gate (2027-01-02): opening Home with
     *  stale data wakes regardless of periodic spacing —
     *  the user is looking at stale data now. Only a 10 min
     *  anti-spam gate stops tab flapping from burning the
     *  ~500/month allowance; a fresh report clears staleness
     *  so repeat opens only spend while the car is silent. */
    const val PRESENCE_WAKE_ANTI_SPAM_MS = 10 * 60_000L
    fun shouldOpenWake(updatedMs: Long?, nowMs: Long,
                       lastWakeMs: Long): Boolean =
        carDataStale(updatedMs, nowMs) &&
            (lastWakeMs <= 0L ||
                nowMs - lastWakeMs >= PRESENCE_WAKE_ANTI_SPAM_MS)

    /** Seconds until a presence wake is allowed again;
     *  0 = wake now. For the stale-wait countdown line. */
    fun presenceWakeInSecs(nowMs: Long, lastWakeMs: Long): Long =
        if (lastWakeMs <= 0L) 0L else maxOf(0L,
            (PRESENCE_WAKE_ANTI_SPAM_MS - (nowMs - lastWakeMs) + 999) / 1000)

    fun clock(ms: Long): String =
        java.text.SimpleDateFormat("h:mm a", java.util.Locale.US)
            .format(java.util.Date(ms))

    /** "Car data 5 min ago · 1:58 PM" from the car's own report
     *  time; appends the fetch/check time when the two diverge,
     *  and says so plainly when DroneMobile sent no timestamp. */
    fun carDataLabel(
        updatedMs: Long?, fetchedMs: Long?,
        nowMs: Long = System.currentTimeMillis(),
    ): String = when {
        updatedMs != null -> {
            val checked = if (fetchedMs != null &&
                fetchedMs - updatedMs > 15 * 60_000L)
                " · checked DroneMobile ${clock(fetchedMs)}" else ""
            if (carDataStale(updatedMs, nowMs))
                "⚠ Stale — car last reported ${clock(updatedMs)} " +
                    "(${ago(updatedMs, nowMs)})$checked"
            else "Car reported ${ago(updatedMs, nowMs)} · ${clock(updatedMs)}$checked"
        }
        fetchedMs != null ->
            "⚠ Stale — car report time unknown · checked DroneMobile ${clock(fetchedMs)}"
        else -> "⚠ Stale — car report time unknown"
    }
}

/** Signed-in account line, collapsed by default: masked
 *  summary, full address only on expand (Accounts tab). */
object AccountLabel {
    fun masked(raw: String): String {
        val v = raw.trim()
        if (v.isEmpty()) return ""
        val dots = "\u2022\u2022\u2022"
        val at = v.indexOf('@')
        if (at > 0) return v.first() + dots + v.substring(at)
        return if (v.length > 4)
            v.take(2) + dots + v.takeLast(2) else dots
    }
}

/** Refresh intervals: same options as desktop tiles
 *  (WEATHER_INTERVALS_MIN / CAR_POLL_INTERVALS_MIN in src/main.rs).
 *  Defaults match desktop: car 60 min, thermostat 30 min. */
object RefreshRates {
    val OPTIONS_MIN = listOf(5, 15, 30, 60, 120)
    const val CAR_DEFAULT_MIN = 60
    const val THERMO_DEFAULT_MIN = 30
    fun valid(v: Int, default: Int) = if (v in OPTIONS_MIN) v else default
    fun label(min: Int) = if (min >= 60) "${min / 60} hr${if (min == 60) "" else "s"}" else "$min min"
}

/** Secrets (refresh tokens) encrypted with an Android Keystore key;
 *  passwords are never stored, same rule as desktop. */
class Store(context: Context) {
    private val appCtx = context.applicationContext
    private val prefs = context.getSharedPreferences("companion", Context.MODE_PRIVATE)
    init { batcherPrefs = prefs }

    private fun key(): SecretKey {
        val ks = KeyStore.getInstance("AndroidKeyStore").apply { load(null) }
        (ks.getEntry("homestead_companion", null) as? KeyStore.SecretKeyEntry)?.let { return it.secretKey }
        val gen = KeyGenerator.getInstance(KeyProperties.KEY_ALGORITHM_AES, "AndroidKeyStore")
        gen.init(
            KeyGenParameterSpec.Builder(
                "homestead_companion",
                KeyProperties.PURPOSE_ENCRYPT or KeyProperties.PURPOSE_DECRYPT,
            ).setBlockModes(KeyProperties.BLOCK_MODE_GCM)
                .setEncryptionPaddings(KeyProperties.ENCRYPTION_PADDING_NONE).build()
        )
        return gen.generateKey()
    }

    fun putSecret(name: String, value: String?) {
        if (value.isNullOrEmpty()) { prefs.edit().remove("s_$name").apply(); return }
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.ENCRYPT_MODE, key())
        val ct = cipher.doFinal(value.toByteArray(Charsets.UTF_8))
        val blob = Base64.encodeToString(cipher.iv, Base64.NO_WRAP) + ":" +
            Base64.encodeToString(ct, Base64.NO_WRAP)
        prefs.edit().putString("s_$name", blob).apply()
    }

    fun secret(name: String): String? {
        val blob = prefs.getString("s_$name", null) ?: return null
        return try {
            val (iv, ct) = blob.split(":", limit = 2)
            val cipher = Cipher.getInstance("AES/GCM/NoPadding")
            cipher.init(
                Cipher.DECRYPT_MODE, key(),
                GCMParameterSpec(128, Base64.decode(iv, Base64.NO_WRAP)),
            )
            String(cipher.doFinal(Base64.decode(ct, Base64.NO_WRAP)), Charsets.UTF_8)
        } catch (e: Exception) { null }
    }

    fun put(name: String, value: String?) =
        prefs.edit().apply { if (value == null) remove(name) else putString(name, value) }.apply()

    /** Batched put for high-frequency state (activity
     *  timestamps, cached stats — written every poll): writes
     *  coalesce in a 2 s quiet window into one editor batch.
     *  Reads see pending values immediately; [flushBatched]
     *  on background/quit persists everything. SharedPreferences
     *  apply() is itself crash-safe for process death. */
    fun putBatched(name: String, value: String?) {
        // ConcurrentHashMap rejects nulls: removals tracked apart.
        if (value == null) {
            batchedValues.remove(name); batchedRemovals.add(name)
        } else {
            batchedRemovals.remove(name); batchedValues[name] = value
        }
        batcher.put(name, value, System.currentTimeMillis())
        batcher.tick(System.currentTimeMillis())
    }

    fun getBatched(name: String): String? = when {
        batchedRemovals.contains(name) -> null
        batchedValues.containsKey(name) -> batchedValues[name]
        else -> get(name)
    }

    companion object {
        private val batchedValues =
            java.util.concurrent.ConcurrentHashMap<String, String>()
        private val batchedRemovals =
            java.util.concurrent.ConcurrentHashMap.newKeySet<String>()
        @Volatile private var batcherPrefs:
            android.content.SharedPreferences? = null
        private val batcher = WriteBatcher(quietMs = 2_000L) { batch ->
            val prefs = batcherPrefs ?: return@WriteBatcher
            val editor = prefs.edit()
            for ((k, v) in batch) {
                if (v == null) editor.remove(k) else editor.putString(k, v)
            }
            editor.apply()
        }
        fun flushBatched() { batcher.flush() }
        fun batchCounters(): String =
            "batches=${batcher.batches.get()} " +
                "coalesced=${batcher.writesCoalesced.get()}"
    }

    fun get(name: String): String? = prefs.getString(name, null)

    var carIntervalMin: Int
        get() = RefreshRates.valid(prefs.getInt("car_interval_min", RefreshRates.CAR_DEFAULT_MIN), RefreshRates.CAR_DEFAULT_MIN)
        set(v) {
            val valid = RefreshRates.valid(v, RefreshRates.CAR_DEFAULT_MIN)
            if (valid != carIntervalMin) {
                DiagLog.log(appCtx, "settings changed: car_interval_min=$valid")
            }
            prefs.edit().putInt("car_interval_min", valid).apply()
        }
    var thermoIntervalMin: Int
        get() = RefreshRates.valid(prefs.getInt("thermo_interval_min", RefreshRates.THERMO_DEFAULT_MIN), RefreshRates.THERMO_DEFAULT_MIN)
        set(v) {
            val valid = RefreshRates.valid(v, RefreshRates.THERMO_DEFAULT_MIN)
            if (valid != thermoIntervalMin) {
                DiagLog.log(appCtx, "settings changed: thermo_interval_min=$valid")
            }
            prefs.edit().putInt("thermo_interval_min", valid).apply()
        }

    var car: CarState?
        get() = CarState.fromJson(get("car_json"))
        set(v) = put("car_json", v?.toJson())
    var thermo: ThermoState?
        get() = ThermoState.fromJson(get("thermo_json"))
        set(v) = put("thermo_json", v?.toJson())
}
