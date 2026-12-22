package com.shawnrodis.homesteadcompanion

import android.content.Context
import org.json.JSONObject

/** Smart Life / Tuya account on the phone, mirroring desktop
 *  Homestead's login method exactly: the legacy consumer
 *  "homeassistant" cloud API —
 *    POST {base}auth.do  (form: userName/password/countryCode/
 *                         bizType/from=tuya) — login / refresh
 *    POST {base}skill    (Discovery / turnOnOff control)
 *  Regions: countryCode 1=US px1.tuyaus.com, 86=CN
 *  px1.tuyacn.com (via the community proxy, as desktop auto
 *  mode does), otherwise EU px1.tuyaeu.com. Platforms:
 *  smart_life / tuya. Tuya allows one auth per 180 s — the
 *  cooldown is persisted and enforced here like desktop.
 *  Password is kept only in the Keystore secret store so a dead
 *  session can re-login (desktop keeps it in its config the
 *  same way); credentials go only to Tuya's own servers. */
object Tuya {
    const val AUTH_COOLDOWN_MS = 180_000L

    data class Plug(val id: String, val name: String, val state: Boolean?)

    private fun regionBase(region: String) = when (region) {
        "US" -> "https://px1.tuyaus.com/homeassistant/"
        "CN" -> "https://px1.tuyacn.com/homeassistant/"
        else -> "https://px1.tuyaeu.com/homeassistant/"
    }
    private fun regionKey(countryCode: String) = when (countryCode) {
        "1" -> "US"; "86" -> "CN"; else -> "EU"
    }
    private fun regionFromToken(token: String): String? = when {
        token.startsWith("EU") -> "EU"
        token.startsWith("AY") -> "CN"
        token.startsWith("AZ") -> "US"
        else -> null
    }
    private fun url(region: String, path: String): String {
        val u = regionBase(region) + path
        // Desktop auto proxy: direct US/EU, community proxy CN.
        return if (region == "CN") "https://cors.smartathome.co.uk/$u" else u
    }

    fun signedIn(ctx: Context): Boolean =
        Store(ctx).secret("tuya_access") != null ||
            Store(ctx).secret("tuya_password") != null
    fun username(ctx: Context): String = Store(ctx).get("tuya_user") ?: ""

    /** Seconds until another auth attempt is allowed (0 = now). */
    fun cooldownSecs(ctx: Context): Long {
        val last = Store(ctx).get("tuya_last_auth_ms")?.toLongOrNull() ?: 0L
        if (last <= 0) return 0
        val remain = last + AUTH_COOLDOWN_MS - System.currentTimeMillis()
        return if (remain <= 0) 0 else (remain + 999) / 1000
    }

    private fun plainAuthError(msg: String): String {
        val m = msg.lowercase()
        return if (m.contains("auth exceed") || m.contains("180 seconds"))
            "Smart Life only allows one sign-in every 3 minutes, and " +
                "one was just tried. Wait a few minutes and try again."
        else msg
    }

    private data class Session(val access: String, val refresh: String?,
                               val expiresAtMs: Long, val region: String)

    private fun parseAuth(json: JSONObject, fallbackRegion: String): Session {
        val token = json.optString("access_token")
            .takeIf { it.isNotEmpty() && it != "null" }
        if (token != null) {
            val expiresIn = json.optLong("expires_in", 0)
            return Session(token,
                json.optString("refresh_token")
                    .takeIf { it.isNotEmpty() && it != "null" },
                System.currentTimeMillis() + expiresIn * 1000,
                regionFromToken(token) ?: fallbackRegion)
        }
        val msg = listOf("msg", "errorMsg", "errorCode")
            .firstNotNullOfOrNull {
                json.optString(it).takeIf { v -> v.isNotEmpty() && v != "null" }
            } ?: "Login failed — check username, password and region."
        throw ApiException(plainAuthError(msg), needsSignIn = true)
    }

    private fun saveSession(ctx: Context, s: Session) {
        val store = Store(ctx)
        store.putSecret("tuya_access", s.access)
        store.putSecret("tuya_refresh", s.refresh)
        store.put("tuya_expires_ms", s.expiresAtMs.toString())
        store.put("tuya_region", s.region)
    }
    private fun loadSession(ctx: Context): Session? {
        val store = Store(ctx)
        val access = store.secret("tuya_access") ?: return null
        return Session(access, store.secret("tuya_refresh"),
            store.get("tuya_expires_ms")?.toLongOrNull() ?: 0L,
            store.get("tuya_region") ?: "US")
    }

    /** Login (blocking). Enforces the 180 s auth cooldown. */
    fun signIn(ctx: Context, user: String, password: String,
               countryCode: String, platform: String) {
        val wait = cooldownSecs(ctx)
        if (wait > 0) throw ApiException(
            "Smart Life allows one sign-in every 3 minutes. " +
                "Wait ${wait / 60}:${"%02d".format(wait % 60)} and try again.")
        val region = regionKey(countryCode)
        Store(ctx).put("tuya_last_auth_ms",
            System.currentTimeMillis().toString())
        val resp = Http.request("POST", url(region, "auth.do"),
            headers = mapOf("Content-Type" to
                "application/x-www-form-urlencoded"),
            body = Http.form(listOf(
                "userName" to user, "password" to password,
                "countryCode" to countryCode, "bizType" to platform,
                "from" to "tuya")))
        val session = parseAuth(resp.json(), region)
        val store = Store(ctx)
        store.put("tuya_user", user)
        store.putSecret("tuya_password", password)
        store.put("tuya_country", countryCode)
        store.put("tuya_platform", platform)
        saveSession(ctx, session)
        DiagLog.log(ctx, "tuya: signed in ($platform, $region)")
    }

    fun signOut(ctx: Context) {
        val store = Store(ctx)
        store.putSecret("tuya_access", null)
        store.putSecret("tuya_refresh", null)
        store.putSecret("tuya_password", null)
        store.put("tuya_expires_ms", null)
        store.put("tuya_plugs_cache", null)
        DiagLog.log(ctx, "tuya: signed out")
    }

    /** Fresh session: cached, refreshed, or re-login with saved
     *  credentials (cooldown-gated), like desktop fresh_session. */
    private fun freshSession(ctx: Context): Session {
        val session = loadSession(ctx)
        if (session != null &&
            System.currentTimeMillis() < session.expiresAtMs - 60_000)
            return session
        if (session?.refresh != null) {
            try {
                val u = url(session.region,
                    "auth.do?grant_type=refresh_token&refresh_token=" +
                        "${Http.enc(session.refresh)}&rand=" +
                        "${Math.random()}")
                val resp = Http.request("GET", u)
                var s = parseAuth(resp.json(), session.region)
                if (s.refresh == null) s = s.copy(refresh = session.refresh)
                saveSession(ctx, s)
                return s
            } catch (e: Exception) {
                DiagLog.log(ctx, "tuya: refresh failed (${e.message})")
            }
        }
        val store = Store(ctx)
        val user = store.get("tuya_user") ?: ""
        val password = store.secret("tuya_password")
        if (user.isNotEmpty() && password != null) {
            signIn(ctx, user, password,
                store.get("tuya_country") ?: "1",
                store.get("tuya_platform") ?: "smart_life")
            return loadSession(ctx)
                ?: throw ApiException("Smart Life session expired",
                    needsSignIn = true)
        }
        throw ApiException(
            "Not signed in to Smart Life — Accounts → Smart Life / Tuya.",
            needsSignIn = true)
    }

    private fun skill(ctx: Context, name: String,
                      payload: JSONObject): JSONObject {
        val session = freshSession(ctx)
        payload.put("accessToken", session.access)
        val body = JSONObject()
            .put("header", JSONObject()
                .put("name", name)
                .put("namespace",
                    if (name == "Discovery") "discovery" else "control")
                .put("payloadVersion", 1))
            .put("payload", payload)
        val resp = Http.request("POST", url(session.region, "skill"),
            headers = mapOf("Content-Type" to "application/json"),
            body = body.toString())
        return resp.json()
    }

    /** Discover plugs: switches that are not lights (no
     *  brightness/temp/color data), mirroring desktop. */
    fun plugs(ctx: Context): List<Plug> {
        val json = skill(ctx, "Discovery", JSONObject())
        val code = json.optJSONObject("header")?.optString("code")
            .orEmpty()
        val devices = json.optJSONObject("payload")
            ?.optJSONArray("devices")
        if (devices == null) throw ApiException(
            "Smart Life discovery failed: " +
                code.ifEmpty { "unexpected response" })
        val plugs = mutableListOf<Plug>()
        for (i in 0 until devices.length()) {
            val d = devices.optJSONObject(i) ?: continue
            val data = d.optJSONObject("data")
            // Desktop parse_device: light = brightness/temp/color
            // keys; plug = dev_type switch and not a light.
            val isLight = data != null && (data.has("brightness") ||
                data.has("color_temp") || data.has("color_mode") ||
                data.has("hue") || data.has("saturation"))
            val devType = d.optString("dev_type")
                .ifEmpty { d.optString("devType") }
            if (devType != "switch" || isLight) continue
            val state = when {
                data == null || !data.has("state") -> null
                data.opt("state") is Boolean -> data.optBoolean("state")
                data.optString("state") == "true" -> true
                data.optString("state") == "false" -> false
                else -> null
            }
            val id = d.optString("id").takeIf { it.isNotEmpty() }
                ?: continue
            plugs += Plug(id, d.optString("name", "Plug"), state)
        }
        val sorted = plugs.sortedBy { it.name.lowercase() }
        Store(ctx).put("tuya_plugs_cache",
            org.json.JSONArray(sorted.map {
                JSONObject().put("id", it.id).put("name", it.name)
                    .put("state", it.state ?: JSONObject.NULL)
            }).toString())
        DiagLog.log(ctx, "tuya: discovered ${sorted.size} plug(s)")
        return sorted
    }

    fun cachedPlugs(ctx: Context): List<Plug> {
        val raw = Store(ctx).get("tuya_plugs_cache") ?: return emptyList()
        return try {
            val arr = org.json.JSONArray(raw)
            (0 until arr.length()).mapNotNull { i ->
                val d = arr.optJSONObject(i) ?: return@mapNotNull null
                Plug(d.optString("id"), d.optString("name", "Plug"),
                    if (d.has("state") && !d.isNull("state"))
                        d.optBoolean("state") else null)
            }.filter { it.id.isNotEmpty() }
        } catch (e: Exception) { emptyList() }
    }

    /** turnOnOff with silent rate-limit retries, like desktop. */
    fun setPlug(ctx: Context, plugId: String, on: Boolean): Boolean {
        repeat(3) { attempt ->
            val json = try {
                skill(ctx, "turnOnOff", JSONObject()
                    .put("devId", plugId)
                    .put("value", if (on) 1 else 0))
            } catch (e: Exception) {
                DiagLog.log(ctx, "tuya: control failed: ${e.message}")
                return false
            }
            val code = json.optJSONObject("header")?.optString("code")
                .orEmpty()
            when {
                code == "SUCCESS" -> return true
                code.contains("frequent", ignoreCase = true) &&
                    attempt < 2 -> Thread.sleep(1000)
                else -> {
                    DiagLog.log(ctx, "tuya: control rejected: $code")
                    return false
                }
            }
        }
        return false
    }

    /** Direct cycle from the phone: off, 5 s, on. */
    fun cyclePlug(ctx: Context, plugId: String, plugName: String): String {
        DiagLog.log(ctx, "tuya: cycling $plugName directly — off, 5s, on")
        if (!setPlug(ctx, plugId, false)) throw ApiException(
            "Could not turn $plugName off from the phone")
        Thread.sleep(5000)
        if (!setPlug(ctx, plugId, true)) throw ApiException(
            "Turned $plugName off but could not turn it back on — " +
                "use the Smart Life app")
        DiagLog.log(ctx, "tuya: cycle $plugName done — plug back on")
        return "$plugName cycled — plug is back on"
    }
}
