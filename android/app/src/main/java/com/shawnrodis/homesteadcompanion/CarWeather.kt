package com.shawnrodis.homesteadcompanion

import android.Manifest
import android.content.Context
import android.content.pm.PackageManager
import android.location.LocationManager
import androidx.core.content.ContextCompat
import org.json.JSONObject

/** Jump-start likelihood, same logic as desktop (drone.rs
 *  jump_start_warning): at or below 11.0 V the car likely needs a
 *  jump, and cold outside air makes cranking harder still.
 *
 *  The outside temperature is for where the car is, which is
 *  assumed to be where the phone is: weather comes from the
 *  phone's own geolocation unless a manual car-location override
 *  (city or ZIP) is set. Fallbacks when there's no GPS fix: the
 *  weather location paired from the desktop, then IP location —
 *  the source is always labelled in the UI. Conditions from
 *  Open-Meteo, same as desktop (free, no key). */
object JumpStart {
    const val VOLTAGE = 11.0

    fun warning(voltage: Double, outsideTempF: Double?): String? {
        if (voltage > VOLTAGE) return null
        return when {
            outsideTempF != null && outsideTempF <= 32.0 ->
                "⚠ Likely needs a jump start — and it's %.0f°F out, which makes cranking even harder."
                    .format(outsideTempF)
            outsideTempF != null && outsideTempF < 50.0 ->
                "⚠ Likely needs a jump start — the cold (%.0f°F) makes cranking harder."
                    .format(outsideTempF)
            else -> "⚠ Likely needs a jump start."
        }
    }
}

data class CarWeatherReading(
    val tempF: Double,
    /** Where the weather is for, e.g. "Richmond, Virginia". */
    val place: String,
    /** How that place was chosen: "phone location", "manual", … */
    val source: String,
    val fetchedMs: Long,
) {
    fun toJson() = JSONObject().apply {
        put("temp", tempF); put("place", place)
        put("source", source); put("fetched", fetchedMs)
    }.toString()

    /** One-line outside temp for the car card (source stays in
     *  the diag log; the parenthetical was clutter). */
    fun describe(): String =
        "Outside %.0f°F · %s".format(tempF, place)

    companion object {
        fun fromJson(s: String?): CarWeatherReading? {
            if (s.isNullOrEmpty()) return null
            return try {
                val o = JSONObject(s)
                CarWeatherReading(
                    tempF = o.getDouble("temp"),
                    place = o.optString("place", "Current location"),
                    source = o.optString("source", "phone location"),
                    fetchedMs = o.optLong("fetched"),
                )
            } catch (e: Exception) { null }
        }
    }
}

object CarWeather {
    private const val CACHE_MS = 30 * 60 * 1000L
    // Cache effectiveness counters (30-min TTL, invalidated
    // on override change / force refresh).
    val cacheHits = java.util.concurrent.atomic.AtomicLong(0)
    val cacheMisses = java.util.concurrent.atomic.AtomicLong(0)

    fun cached(ctx: Context): CarWeatherReading? =
        CarWeatherReading.fromJson(Store(ctx).get("car_weather_json"))

    fun override(ctx: Context): String =
        Store(ctx).get("car_location_override")?.trim().orEmpty()

    /** Set/clear the manual car location and refetch weather for
     *  it right away. Throws with a plain message when the place
     *  can't be found. Blocking — call off the UI thread. */
    fun setOverride(ctx: Context, value: String): CarWeatherReading? {
        val store = Store(ctx)
        store.put("car_location_override", value.trim().ifEmpty { null })
        store.put("car_weather_json", null)
        return refresh(ctx, force = true)
    }

    /** Best-effort refresh; returns the (possibly cached) reading,
     *  or null when no location/weather could be had. Never
     *  throws — weather must not break a car refresh. */
    fun refresh(ctx: Context, force: Boolean = false): CarWeatherReading? {
        val store = Store(ctx)
        val existing = cached(ctx)
        if (!force && existing != null &&
            System.currentTimeMillis() - existing.fetchedMs < CACHE_MS
        ) {
            cacheHits.incrementAndGet()
            return existing
        }
        cacheMisses.incrementAndGet()
        return try {
            val place = resolvePlace(ctx, store) ?: return existing
            val url = "https://api.open-meteo.com/v1/forecast" +
                "?latitude=%.4f&longitude=%.4f".format(place.lat, place.lon) +
                "&current=temperature_2m&temperature_unit=fahrenheit&timezone=auto"
            val r = Http.request("GET", url, timeoutMs = 15000)
            if (r.status != 200) return existing
            val temp = r.json().optJSONObject("current")
                ?.takeIf { it.has("temperature_2m") }
                ?.getDouble("temperature_2m") ?: return existing
            val reading = CarWeatherReading(
                tempF = temp, place = place.label, source = place.source,
                fetchedMs = System.currentTimeMillis(),
            )
            store.put("car_weather_json", reading.toJson())
            DiagLog.log(ctx, "car-weather: %.0f°F at %s (%s)"
                .format(temp, place.label, place.source))
            reading
        } catch (e: Exception) {
            DiagLog.log(ctx, "car-weather: refresh failed: ${e.message}")
            existing
        }
    }

    private data class Place(
        val label: String, val lat: Double, val lon: Double, val source: String,
    )

    private fun resolvePlace(ctx: Context, store: Store): Place? {
        // 1. Manual override wins — Shawn said the car is elsewhere.
        val manual = override(ctx)
        if (manual.isNotEmpty()) {
            return geocode(manual, "manual")
                ?: throw ApiException(
                    "Car location \"$manual\" not found — try a city name or ZIP code.")
        }
        // 2. Phone geolocation: the car is assumed to be with him.
        phoneLocation(ctx)?.let { (lat, lon) ->
            return Place(reverseLabel(ctx, lat, lon), lat, lon, "phone location")
        }
        // 3. Weather location paired from the desktop.
        store.get("weather_location")?.trim()?.takeIf { it.isNotEmpty() }?.let {
            geocode(it, "paired desktop location")?.let { p -> return p }
        }
        // 4. IP location, same fallback as desktop weather.
        return ipPlace()
    }

    /** Freshest last-known fix across providers; coarse is fine
     *  for weather. Null without permission or any fix. */
    private fun phoneLocation(ctx: Context): Pair<Double, Double>? {
        val granted = listOf(
            Manifest.permission.ACCESS_FINE_LOCATION,
            Manifest.permission.ACCESS_COARSE_LOCATION,
        ).any {
            ContextCompat.checkSelfPermission(ctx, it) ==
                PackageManager.PERMISSION_GRANTED
        }
        if (!granted) return null
        val lm = ctx.getSystemService(Context.LOCATION_SERVICE) as LocationManager
        var best: android.location.Location? = null
        for (provider in lm.getProviders(true)) {
            try {
                @Suppress("MissingPermission")
                val loc = lm.getLastKnownLocation(provider) ?: continue
                if (best == null || loc.time > best!!.time) best = loc
                // Nudge a fresh fix for next time.
                @Suppress("MissingPermission")
                lm.requestSingleUpdate(provider, { }, ctx.mainLooper)
            } catch (e: Exception) {}
        }
        // A fix older than a day says little about where the car is.
        val loc = best ?: return null
        if (System.currentTimeMillis() - loc.time > 24 * 3600 * 1000L) return null
        return loc.latitude to loc.longitude
    }

    private fun reverseLabel(ctx: Context, lat: Double, lon: Double): String {
        return try {
            @Suppress("DEPRECATION")
            val addr = android.location.Geocoder(ctx)
                .getFromLocation(lat, lon, 1)?.firstOrNull()
            val city = addr?.locality ?: addr?.subAdminArea
            val region = addr?.adminArea
            when {
                !city.isNullOrEmpty() && !region.isNullOrEmpty() -> "$city, $region"
                !city.isNullOrEmpty() -> city
                !region.isNullOrEmpty() -> region
                else -> "Current location"
            }
        } catch (e: Exception) { "Current location" }
    }

    /** Open-Meteo geocoding, same as desktop weather.rs. */
    private fun geocode(query: String, source: String): Place? {
        val url = "https://geocoding-api.open-meteo.com/v1/search" +
            "?name=${Http.enc(query)}&count=1&language=en&format=json"
        val r = Http.request("GET", url, timeoutMs = 15000)
        if (r.status != 200) return null
        val first = r.json().optJSONArray("results")?.optJSONObject(0) ?: return null
        val name = first.optString("name")
        val admin = first.optString("admin1")
        val label = when {
            name.isNotEmpty() && admin.isNotEmpty() -> "$name, $admin"
            name.isNotEmpty() -> name
            else -> query
        }
        return Place(label, first.getDouble("latitude"),
            first.getDouble("longitude"), source)
    }

    private fun ipPlace(): Place? {
        return try {
            val r = Http.request("GET", "https://ipwho.is/", timeoutMs = 15000)
            val o = r.json()
            if (r.status != 200 || o.optBoolean("success", true) == false ||
                !o.has("latitude")
            ) return null
            val city = o.optString("city")
            val region = o.optString("region_code").ifEmpty { o.optString("region") }
            val label = when {
                city.isNotEmpty() && region.isNotEmpty() -> "$city, $region"
                city.isNotEmpty() -> city
                else -> "Current location"
            }
            Place(label, o.getDouble("latitude"), o.getDouble("longitude"),
                "network location")
        } catch (e: Exception) { null }
    }
}
