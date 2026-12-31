package com.shawnrodis.homesteadcompanion

import org.json.JSONObject
import java.io.OutputStreamWriter
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.security.MessageDigest
import java.security.SecureRandom
import android.util.Base64

class ApiException(
    message: String,
    val needsSignIn: Boolean = false,
    val transient: Boolean = false,
    /** Server-side block (WAF / rate limit): back off, don't retry. */
    val blocked: Boolean = false,
    val status: Int? = null,
    /** Machine-readable broker error (e.g.
     *  app_log_not_found), distinct from a bare HTTP status:
     *  a 404 with this set is a current desktop answering,
     *  a 404 without it is an old desktop. */
    val errorCode: String? = null,
) : Exception(message)

data class HttpResult(val status: Int, val body: String, val headers: Map<String, List<String>>) {
    fun header(name: String): String? =
        headers.entries.firstOrNull { it.key.equals(name, true) }?.value?.firstOrNull()
    fun json(): JSONObject = try { JSONObject(body) } catch (e: Exception) { JSONObject() }
}

object Http {
    /** Keep-alive pooled requests: the body is always fully
     *  read and disconnect() is never called, so HttpURLConnection
     *  returns the socket to its pool for the next request to
     *  the same host (1 s stats polling reuses one LAN
     *  connection instead of a TCP handshake per poll). A GET
     *  that fails on a reused-but-dead pooled connection is
     *  retried exactly once on a fresh connection; non-GETs
     *  are never auto-retried (they may have acted). */
    fun request(
        method: String, url: String,
        headers: Map<String, String> = emptyMap(),
        body: String? = null,
        followRedirects: Boolean = true,
        timeoutMs: Int = 30000,
        // Hard epoch deadline for the WHOLE request,
        // retry included. Without it a GET retry took
        // timeoutMs a second time and connect+read each
        // took it in full — a 4200 ms LAN cap ran
        // 9478 ms (field 2026-12-31).
        deadlineMs: Long? = null,
    ): HttpResult {
        fun remaining(): Long = deadlineMs?.let {
            deadlineRemainingMs(it,
                System.currentTimeMillis()) }
            ?: timeoutMs.toLong()
        fun attemptTimeout(): Int =
            minOf(timeoutMs.toLong(), remaining())
                .toInt()
        if (remaining() <= 0L)
            throw java.net.SocketTimeoutException(
                "request deadline already passed")
        try {
            return requestOnce(method, url, headers, body,
                followRedirects, attemptTimeout(),
                deadlineMs)
        } catch (e: java.io.IOException) {
            // The pooled-connection retry shares the
            // deadline: only with real time left, and
            // only for what is left — never a fresh
            // full timeout.
            if (method != "GET" || remaining() < 400L)
                throw e
            return requestOnce(method, url, headers, body,
                followRedirects, attemptTimeout(),
                deadlineMs)
        }
    }

    private fun requestOnce(
        method: String, url: String,
        headers: Map<String, String>,
        body: String?,
        followRedirects: Boolean,
        timeoutMs: Int,
        deadlineMs: Long? = null,
    ): HttpResult {
        val conn = URL(url).openConnection() as HttpURLConnection
        conn.requestMethod = method
        conn.instanceFollowRedirects = followRedirects
        // Each phase is bounded by what is left, and a
        // watchdog disconnects at the deadline so
        // connect-then-read cannot stack two timeouts
        // past the cap.
        conn.connectTimeout = timeoutMs.coerceAtLeast(1)
        conn.readTimeout = timeoutMs.coerceAtLeast(1)
        val done = java.util.concurrent.atomic
            .AtomicBoolean(false)
        if (deadlineMs != null) {
            val waitMs = deadlineRemainingMs(deadlineMs,
                System.currentTimeMillis())
            Thread {
                try { Thread.sleep(waitMs) }
                catch (e: InterruptedException) {}
                if (!done.get()) try { conn.disconnect() }
                    catch (e: Exception) {}
            }.apply { isDaemon = true
                name = "http-deadline"; start() }
        }
        try {
            return requestConnected(conn, method, headers,
                body, timeoutMs, deadlineMs)
        } finally { done.set(true) }
    }

    private fun requestConnected(
        conn: HttpURLConnection,
        method: String,
        headers: Map<String, String>,
        body: String?,
        timeoutMs: Int,
        deadlineMs: Long?,
    ): HttpResult {
        headers.forEach { (k, v) -> conn.setRequestProperty(k, v) }
        if (body != null) {
            conn.doOutput = true
            OutputStreamWriter(conn.outputStream, Charsets.UTF_8).use { it.write(body) }
        }
        val status = conn.responseCode
        val stream = if (status >= 400) conn.errorStream else conn.inputStream
        val text = stream?.bufferedReader(Charsets.UTF_8)?.use { it.readText() } ?: ""
        val hdrs = conn.headerFields.filterKeys { it != null }
        // No disconnect(): fully-read responses return the
        // connection to the keep-alive pool.
        return HttpResult(status, text, hdrs)
    }

    fun enc(s: String): String = URLEncoder.encode(s, "UTF-8")
    fun form(fields: List<Pair<String, String>>): String =
        fields.joinToString("&") { "${enc(it.first)}=${enc(it.second)}" }

    /** Download over the underlying Wi-Fi/cellular network,
     *  bypassing Companion's own OpenVPN tunnel (Shawn
     *  2026-12-20: the tunnel slows update downloads). Same
     *  technique as the public outside-route sockets; the
     *  tunnel stays up for stats and everything else. If the
     *  bound download fails, one retry on default routing so
     *  the update still lands. */
    fun download(ctx: android.content.Context, url: String, file: java.io.File) {
        val net = UnderlyingNetwork.network(ctx)
        if (net != null) {
            DiagLog.log(ctx, "update: downloading over the underlying network (VPN bypass)")
            try {
                downloadOn(ctx, url, file) { u -> net.openConnection(URL(u)) as HttpURLConnection }
                return
            } catch (e: Exception) {
                DiagLog.log(ctx, "update: underlying-network download failed " +
                    "(${e.javaClass.simpleName}); retrying on default routing")
            }
        }
        downloadOn(ctx, url, file) { u -> URL(u).openConnection() as HttpURLConnection }
    }

    private fun downloadOn(ctx: android.content.Context,
                           url: String, file: java.io.File,
                           open: (String) -> HttpURLConnection) {
        var current = url
        repeat(5) {
            val conn = open(current).apply {
                connectTimeout = 30000; readTimeout = 120000
                instanceFollowRedirects = false
                setRequestProperty("User-Agent", "HomesteadCompanion/${Updater.VERSION}")
            }
            val code = conn.responseCode
            if (code in 300..399) {
                current = conn.getHeaderField("Location")
                    ?: throw ApiException("Download redirect had no target.")
                return@repeat
            }
            if (code != 200) throw ApiException("Download failed (HTTP $code).")
            // Freshest clock-skew sample, before body streams.
            DiagLog.logClockSkew(ctx, conn.getHeaderField("Date"))
            conn.inputStream.use { input ->
                file.outputStream().use { input.copyTo(it) }
            }
            return
        }
        throw ApiException("Download failed: too many redirects.")
    }
}

// ---------------------------------------------------------------- DroneMobile
// Same unofficial API + flows as desktop src/drone.rs.

object Drone {
    private const val COGNITO = "https://cognito-idp.us-east-1.amazonaws.com/"
    private const val CLIENT_ID = "3l3gtebtua7qft45b4splbeuiu"
    private const val VEHICLE_URL = "https://api.dronemobile.com/api/v1/vehicle?limit=100"
    private const val COMMAND_URL = "https://api.dronemobile.com/api/v1/iot/command"

    /** advanced: true = car sent a fresh report (or data was
     *  already <2 min old, wake skipped); false = wake sent but
     *  no new report in the wait window; null = cached fetch. */
    data class Outcome(val car: CarState, val auth: SignIn.Done, val advanced: Boolean? = null)

    sealed class SignIn {
        data class Done(
            val refreshToken: String, val idToken: String,
            val deviceKey: String? = null, val idExpMs: Long = 0L,
        ) : SignIn()
        data class Mfa(val challenge: String, val session: String, val username: String, val destination: String?) : SignIn()
    }

    private fun cognito(target: String, payload: JSONObject): HttpResult {
        val r = try {
            Http.request(
                "POST", COGNITO,
                mapOf(
                    "Referer" to "https://accounts.dronemobile.com/",
                    "X-Amz-Target" to "AWSCognitoIdentityProviderService.$target",
                    "X-Amz-User-Agent" to "aws-amplify/5.0.4 js",
                    "Content-Type" to "application/x-amz-json-1.1",
                    "User-Agent" to "HomesteadCompanion/${Updater.VERSION}",
                ),
                payload.toString(),
            )
        } catch (e: Exception) {
            throw ApiException("Could not reach DroneMobile. Check the internet connection.", transient = true)
        }
        if (r.status != 200) throw cognitoError(r)
        return r
    }

    private fun cognitoError(r: HttpResult): ApiException {
        val o = r.json()
        val type = o.optString("__type")
        val msg = o.optString("message")
        return when {
            // Cognito's WAF answers 403 with a plain message; treat
            // it (and 429) as a block to back off from, never as a
            // credential failure, and don't show the raw WAF text.
            r.status == 403 || msg.contains("WAF", ignoreCase = true) ||
                msg.contains("Request not allowed", ignoreCase = true) ->
                ApiException(
                    "DroneMobile sign-in is temporarily blocked (too many attempts).",
                    transient = true, blocked = true, status = r.status,
                )
            type.contains("CodeMismatch") -> ApiException("That verification code was incorrect. Try again.")
            type.contains("ExpiredCode") -> ApiException("That verification code expired. Sign in again for a new code.")
            type.contains("TooManyRequests") || type.contains("LimitExceeded") || r.status == 429 ->
                ApiException(
                    "DroneMobile is rate-limiting sign-in attempts.",
                    transient = true, blocked = true, status = r.status,
                )
            type.contains("NotAuthorized") || type.contains("UserNotFound") ->
                ApiException("DroneMobile rejected that email or password.", needsSignIn = true)
            msg.isNotEmpty() -> ApiException("DroneMobile sign-in failed: $msg")
            else -> ApiException("DroneMobile sign-in failed (HTTP ${r.status}).")
        }
    }

    private fun parseAuth(o: JSONObject, fallbackRefresh: String? = null): SignIn.Done {
        val res = o.optJSONObject("AuthenticationResult")
            ?: throw ApiException("DroneMobile returned an unexpected sign-in response.")
        val id = res.optString("IdToken")
        val refresh = res.optString("RefreshToken").ifEmpty { fallbackRefresh ?: "" }
        if (id.isEmpty() || refresh.isEmpty())
            throw ApiException("DroneMobile returned an incomplete sign-in response.")
        // Cognito device tracking: without ConfirmDevice + DEVICE_KEY on
        // refresh, the pool rejects REFRESH_TOKEN_AUTH (desktop drone.rs
        // does both; Companion originally did neither, so every refresh
        // read as "sign-in expired" right after a manual sign-in).
        var deviceKey: String? = null
        val meta = res.optJSONObject("NewDeviceMetadata")
        val access = res.optString("AccessToken")
        if (meta != null && access.isNotEmpty()) {
            val key = meta.optString("DeviceKey")
            val group = meta.optString("DeviceGroupKey")
            if (key.isNotEmpty()) {
                deviceKey = key
                try { rememberDevice(access, key, group) } catch (e: Exception) { /* keep key; refresh may still work */ }
            }
        }
        return SignIn.Done(refresh, id, deviceKey, jwtExpMs(id))
    }

    /** exp claim (ms) from a JWT, 0 if unreadable. No verification —
     *  only used to decide whether the cached id token is reusable. */
    fun jwtExpMs(token: String): Long = try {
        val payload = token.split(".").getOrNull(1) ?: return 0L
        val json = String(
            Base64.decode(payload, Base64.URL_SAFE or Base64.NO_PADDING or Base64.NO_WRAP),
            Charsets.UTF_8,
        )
        JSONObject(json).optLong("exp", 0L) * 1000L
    } catch (e: Exception) { 0L }

    private fun hex(bytes: ByteArray) = bytes.joinToString("") { "%02x".format(it) }
    private fun padHex(v: java.math.BigInteger): String {
        var h = v.toString(16)
        if (h.length % 2 == 1) h = "0$h"
        if (h.isNotEmpty() && h[0] in "89abcdef") h = "00$h"
        return h
    }
    private fun hexBytes(h: String) = ByteArray(h.length / 2) { h.substring(it * 2, it * 2 + 2).toInt(16).toByte() }

    /** ConfirmDevice + remembered status, ported from desktop drone.rs. */
    private fun rememberDevice(accessToken: String, deviceKey: String, deviceGroupKey: String) {
        val rnd = SecureRandom()
        val passwordRandom = ByteArray(40).also { rnd.nextBytes(it) }
        val saltRandom = ByteArray(16).also { rnd.nextBytes(it) }
        val devicePassword = Base64.encodeToString(passwordRandom, Base64.NO_WRAP)
        val full = "$deviceGroupKey$deviceKey:$devicePassword"
        val fullHash = hex(MessageDigest.getInstance("SHA-256").digest(full.toByteArray()))
        val saltHex = padHex(java.math.BigInteger(1, saltRandom))
        val xHex = hex(MessageDigest.getInstance("SHA-256").digest(hexBytes(saltHex + fullHash)))
        val n = java.math.BigInteger(COGNITO_N_HEX, 16)
        val verifier = java.math.BigInteger.valueOf(2).modPow(java.math.BigInteger(xHex, 16), n)
        cognito("ConfirmDevice", JSONObject().apply {
            put("AccessToken", accessToken); put("DeviceKey", deviceKey)
            put("DeviceName", "Homestead Companion")
            put("DeviceSecretVerifierConfig", JSONObject().apply {
                put("PasswordVerifier", Base64.encodeToString(hexBytes(padHex(verifier)), Base64.NO_WRAP))
                put("Salt", Base64.encodeToString(hexBytes(saltHex), Base64.NO_WRAP))
            })
        })
        cognito("UpdateDeviceStatus", JSONObject().apply {
            put("AccessToken", accessToken); put("DeviceKey", deviceKey)
            put("DeviceRememberedStatus", "remembered")
        })
    }

    private const val COGNITO_N_HEX =
        "FFFFFFFFFFFFFFFFC90FDAA22168C234C4C6628B80DC1CD129024E088A67CC74020BBEA63B139B22514A08798E3404DDEF9519B3CD3A431B302B0A6DF25F14374FE1356D6D51C245E485B576625E7EC6F44C42E9A637ED6B0BFF5CB6F406B7EDEE386BFB5A899FA5AE9F24117C4B1FE649286651ECE45B3D" +
        "C2007CB8A163BF0598DA48361C55D39A69163FA8FD24CF5F83655D23DCA3AD961C62F356208552BB9ED529077096966D670C354E4ABC9804F1746C08CA18217C32905E462E36CE3BE39E772C180E86039B2783A2EC07A28FB5C55DF06F4C52C9DE2BCBF6955817183995497CEA956AE515D2261898FA051015728E5A8AAAC42DAD33170D04507A33A85521ABDF1CBA64" +
        "ECFB850458DBEF0A8AEA71575D060C7DB3970F85A6E1E4C7ABF5AE8CDB0933D71E8C94E04A25619DCEE3D2261AD2EE6B" +
        "F12FFA06D98A0864D87602733EC86A64521F2B18177B200CBBE117577A615D6C770988C0BAD946E208E24FA074E5AB31" +
        "43DB5BFCE0FD108E4B82D120A93AD2CAFFFFFFFFFFFFFFFF"

    fun signIn(email: String, password: String): SignIn {
        var body = cognito(
            "InitiateAuth",
            JSONObject().apply {
                put("AuthFlow", "USER_PASSWORD_AUTH"); put("ClientId", CLIENT_ID)
                put("AuthParameters", JSONObject().put("USERNAME", email).put("PASSWORD", password))
                put("ClientMetadata", JSONObject())
            },
        ).json()
        repeat(3) {
            val challenge = body.optString("ChallengeName")
            if (challenge.isEmpty()) return parseAuth(body)
            val params = body.optJSONObject("ChallengeParameters") ?: JSONObject()
            val username = params.optString("USER_ID_FOR_SRP").ifEmpty { email }
            val session = body.optString("Session")
            when (challenge) {
                "SMS_MFA", "SOFTWARE_TOKEN_MFA" -> return SignIn.Mfa(
                    challenge, session, username,
                    params.optString("CODE_DELIVERY_DESTINATION").ifEmpty { null },
                )
                "SELECT_MFA_TYPE" -> {
                    val raw = params.optString("MFAS_CAN_CHOOSE")
                    val choice = when {
                        raw.contains("SOFTWARE_TOKEN_MFA") -> "SOFTWARE_TOKEN_MFA"
                        raw.contains("SMS_MFA") -> "SMS_MFA"
                        else -> throw ApiException("DroneMobile asked to choose a verification method but offered none supported.")
                    }
                    body = cognito(
                        "RespondToAuthChallenge",
                        JSONObject().apply {
                            put("ChallengeName", "SELECT_MFA_TYPE"); put("ClientId", CLIENT_ID)
                            put("Session", session)
                            put("ChallengeResponses", JSONObject().put("USERNAME", username).put("ANSWER", choice))
                        },
                    ).json()
                }
                "MFA_SETUP" -> throw ApiException("DroneMobile requires two-factor setup first. Complete it in the DroneMobile app, then sign in here.")
                "NEW_PASSWORD_REQUIRED" -> throw ApiException("DroneMobile requires a new password first. Set it in the DroneMobile app, then sign in here.")
                else -> throw ApiException("DroneMobile requested an unsupported sign-in step ($challenge).")
            }
        }
        return parseAuth(body)
    }

    fun completeMfa(mfa: SignIn.Mfa, code: String): SignIn.Done {
        val trimmed = code.trim()
        if (trimmed.length != 6 || !trimmed.all { it.isDigit() })
            throw ApiException("Enter the 6-digit verification code.")
        val key = if (mfa.challenge == "SMS_MFA") "SMS_MFA_CODE" else "SOFTWARE_TOKEN_MFA_CODE"
        val body = cognito(
            "RespondToAuthChallenge",
            JSONObject().apply {
                put("ChallengeName", mfa.challenge); put("ClientId", CLIENT_ID)
                put("Session", mfa.session)
                put("ChallengeResponses", JSONObject().put("USERNAME", mfa.username).put(key, trimmed))
            },
        ).json()
        if (body.optString("ChallengeName").isNotEmpty())
            throw ApiException("DroneMobile requested another sign-in step (${body.optString("ChallengeName")}).")
        return parseAuth(body)
    }

    private fun refresh(refreshToken: String, deviceKey: String? = null): SignIn.Done {
        if (refreshToken.isEmpty())
            throw ApiException("DroneMobile sign-in expired. Sign in again in Accounts.", needsSignIn = true)
        var last: ApiException? = null
        repeat(2) { attempt ->
            try {
                val params = JSONObject().put("REFRESH_TOKEN", refreshToken)
                if (!deviceKey.isNullOrEmpty()) params.put("DEVICE_KEY", deviceKey)
                val body = cognito(
                    "InitiateAuth",
                    JSONObject().apply {
                        put("AuthFlow", "REFRESH_TOKEN_AUTH"); put("ClientId", CLIENT_ID)
                        put("AuthParameters", params)
                    },
                ).json()
                val challenge = body.optString("ChallengeName")
                if (challenge.isNotEmpty())
                    throw ApiException("DroneMobile needs a fresh sign-in ($challenge). Sign in again in Accounts.", needsSignIn = true)
                val done = parseAuth(body, refreshToken)
                return done.copy(deviceKey = done.deviceKey ?: deviceKey)
            } catch (e: ApiException) {
                // Only a genuine auth rejection means expired. Network,
                // rate-limit and 5xx failures are transient: retry once,
                // then surface them as-is instead of a false expiry banner.
                if (e.needsSignIn) throw ApiException(
                    "DroneMobile sign-in expired. Sign in again in Accounts.", needsSignIn = true)
                last = e
                if (e.blocked || !e.transient || attempt == 1) throw e
                Thread.sleep(2000)
            }
        }
        throw last ?: ApiException("DroneMobile sign-in expired. Sign in again in Accounts.", needsSignIn = true)
    }

    /** DroneMobile sends last_known_state.timestamp as an ISO-8601
     *  string ("2026-12-15T20:38:00Z", same fixture as desktop
     *  drone.rs). Companion only parsed epoch numbers, so
     *  updatedMs was always null: wake-wait never saw the report
     *  advance and stale cached data looked freshly fetched. */
    fun parseTimestampMs(raw: Any?): Long? = when (raw) {
        is Number -> { val n = raw.toLong(); if (kotlin.math.abs(n) < 10_000_000_000L) n * 1000 else n }
        is String -> {
            val t = raw.trim()
            t.toLongOrNull()?.let { if (kotlin.math.abs(it) < 10_000_000_000L) it * 1000 else it }
                ?: try { java.time.Instant.parse(t).toEpochMilli() } catch (e: Exception) { null }
                ?: try { java.time.OffsetDateTime.parse(t).toInstant().toEpochMilli() } catch (e: Exception) { null }
                ?: try {
                    java.time.LocalDateTime.parse(
                        t.replace(' ', 'T'),
                        java.time.format.DateTimeFormatter.ISO_LOCAL_DATE_TIME,
                    ).toInstant(java.time.ZoneOffset.UTC).toEpochMilli()
                } catch (e: Exception) { null }
        }
        else -> null
    }

    private fun parseVehicle(v: JSONObject): CarState {
        val lks = v.optJSONObject("last_known_state")
        val c = lks?.optJSONObject("controller")
        fun b(o: JSONObject?, k: String): Boolean? = when {
            o == null || !o.has(k) || o.isNull(k) -> null
            o.opt(k) is Boolean -> o.getBoolean(k)
            o.opt(k) is Number -> o.getInt(k) != 0
            else -> when (o.optString(k).lowercase()) {
                "true", "1", "yes", "on" -> true
                "false", "0", "no", "off" -> false
                else -> null
            }
        }
        fun d(o: JSONObject?, k: String): Double? =
            if (o == null || !o.has(k) || o.isNull(k)) null
            else o.optString(k).toDoubleOrNull()
        val year = v.optString("vehicle_year").ifEmpty { v.optString("year") }
        val make = v.optString("vehicle_make").ifEmpty { v.optString("make") }
        val model = v.optString("vehicle_model").ifEmpty { v.optString("model") }
        val name = v.optString("vehicle_name").ifEmpty { v.optString("name") }
        val parts = listOf(year, make, model).filter { it.isNotBlank() }
        // Drop the redundant half when one already contains the
        // other: "Honda Accord" + "2022 Honda Accord" reads just
        // "2022 Honda Accord". A distinct custom name keeps both.
        val nameTokens = name.trim().split(Regex("\\s+")).filter { it.isNotEmpty() }
            .map { it.lowercase() }
        val partTokens = parts.joinToString(" ").split(Regex("\\s+"))
            .filter { it.isNotEmpty() }.map { it.lowercase() }
        val display = when {
            parts.isEmpty() -> name.ifBlank { "Vehicle" }
            name.isBlank() -> parts.joinToString(" ")
            nameTokens.all { it in partTokens } -> parts.joinToString(" ")
            partTokens.all { it in nameTokens } -> name.trim()
            else -> "$name (${parts.joinToString(" ")})"
        }
        val voltage = d(c, "main_battery_voltage")
        val lowFlag = b(v, "low_battery")
        val low = when {
            lowFlag != null && voltage != null -> lowFlag || voltage <= 11.8
            lowFlag != null -> lowFlag
            voltage != null -> voltage <= 11.8
            else -> null
        }
        val ts = parseTimestampMs(lks?.opt("timestamp") ?: v.opt("last_updated"))
        return CarState(
            name = display, voltage = voltage, lowBattery = low,
            engineOn = b(c, "engine_on"), armed = b(c, "armed"),
            doorOpen = b(c, "door_open"), trunkOpen = b(c, "trunk_open"),
            hoodOpen = b(c, "hood_open"),
            cabinTempF = d(c, "current_temperature")?.let { it * 9.0 / 5.0 + 32.0 },
            updatedMs = ts,
            deviceKey = v.optString("device_key").ifEmpty { null },
        )
    }

    private fun getVehicle(idToken: String): CarState {
        val r = try {
            Http.request("GET", VEHICLE_URL, mapOf("Authorization" to "Bearer $idToken", "Accept" to "application/json"))
        } catch (e: Exception) {
            throw ApiException("Could not reach DroneMobile. Check the internet connection.", transient = true)
        }
        when (r.status) {
            401 -> throw ApiException("DroneMobile rejected the sign-in.", needsSignIn = true)
            403, 429 -> throw ApiException(
                "DroneMobile is temporarily blocking status checks.",
                transient = true, blocked = true, status = r.status,
            )
            in 500..599 -> throw ApiException("DroneMobile's status service is unavailable right now.")
            200 -> {}
            else -> throw ApiException("DroneMobile status check failed (HTTP ${r.status}).")
        }
        val results = r.json().optJSONArray("results")
        if (results == null || results.length() == 0)
            throw ApiException("DroneMobile returned no vehicle.")
        return parseVehicle(results.getJSONObject(0))
    }

    /** Cached status only (free). Returns car + auth (rotated tokens).
     *  Reuses the cached id token while it is still valid — a
     *  Cognito REFRESH_TOKEN_AUTH on every poll is what trips
     *  DroneMobile's WAF. Only an expired/rejected id token pays
     *  for a refresh. */
    fun fetch(
        refreshToken: String, deviceKey: String? = null,
        cachedId: String? = null, cachedIdExpMs: Long = 0L,
    ): Outcome {
        if (!cachedId.isNullOrEmpty() && cachedIdExpMs > System.currentTimeMillis() + 120_000L) {
            try {
                return Outcome(getVehicle(cachedId),
                    SignIn.Done(refreshToken, cachedId, deviceKey, cachedIdExpMs))
            } catch (e: ApiException) {
                if (!e.needsSignIn) throw e // blocked/transient: no refresh attempt
            }
        }
        val auth = refresh(refreshToken, deviceKey)
        return Outcome(getVehicle(auth.idToken), auth)
    }

    private fun command(idToken: String, deviceKey: String, cmd: String, deviceType: String) {
        val r = try {
            Http.request(
                "POST", COMMAND_URL,
                mapOf("Authorization" to "Bearer $idToken", "Accept" to "application/json", "Content-Type" to "application/json"),
                JSONObject().put("device_key", deviceKey).put("command", cmd).put("device_type", deviceType).toString(),
            )
        } catch (e: Exception) {
            throw ApiException("Could not reach DroneMobile. Check the internet connection.", transient = true)
        }
        if (r.status == 200) return
        if (r.status == 401) throw ApiException("DroneMobile rejected the sign-in.", needsSignIn = true)
        if (r.status == 403 || r.status == 429) throw ApiException(
            "DroneMobile is temporarily blocking commands.",
            transient = true, blocked = true, status = r.status,
        )
        val o = r.json()
        val detail = o.optJSONObject("parsed")?.optString("detail")?.ifEmpty { null }
            ?: o.optString("detail").ifEmpty { null }
            ?: o.optString("message").ifEmpty { null }
        throw ApiException(
            when {
                r.status == 429 -> "DroneMobile is rate-limiting commands. Try again later."
                detail != null -> "DroneMobile refused the command: $detail"
                r.status == 424 -> "DroneMobile could not reach the car."
                else -> "DroneMobile command failed (HTTP ${r.status})."
            }
        )
    }

    /** Wake (DEVICE_STATUS) then poll cached status until the car reports. */
    fun wake(
        refreshToken: String, deviceKey: String? = null,
        cachedId: String? = null, cachedIdExpMs: Long = 0L,
    ): Outcome =
        commandAndWait(refreshToken, null, deviceKey, cachedId, cachedIdExpMs)

    /** Approved commands only: ARM/DISARM/REMOTE_START/REMOTE_STOP/TRUNK. */
    fun sendCommand(
        refreshToken: String, apiName: String, deviceKey: String? = null,
        cachedId: String? = null, cachedIdExpMs: Long = 0L,
    ): Outcome =
        commandAndWait(refreshToken, apiName, deviceKey, cachedId, cachedIdExpMs)

    private fun commandAndWait(
        refreshToken: String, apiName: String?, deviceKey: String? = null,
        cachedId: String? = null, cachedIdExpMs: Long = 0L,
    ): Outcome {
        var (car, auth) = fetch(refreshToken, deviceKey, cachedId, cachedIdExpMs)
        // Manual refresh: wake only if needed. Data under 2 min
        // old is already fresh; don't burn a DEVICE_STATUS.
        if (apiName == null && car.updatedMs != null &&
            System.currentTimeMillis() - car.updatedMs < 120_000L)
            return Outcome(car, auth, advanced = true)
        val deviceKey = car.deviceKey
            ?: throw ApiException("DroneMobile did not provide a device key for this vehicle, so it cannot be commanded.")
        val pre = car.updatedMs
        if (apiName != null) command(auth.idToken, deviceKey, apiName, "1")
        // Wake for a fresh report (counts against the monthly allowance).
        try { command(auth.idToken, deviceKey, "DEVICE_STATUS", "2") } catch (e: ApiException) {
            if (apiName == null) throw e
        }
        repeat(12) {
            Thread.sleep(5000)
            // Poll with the same id token; a Cognito refresh every
            // 5s here is exactly the traffic the WAF blocks.
            car = try { getVehicle(auth.idToken) } catch (e: ApiException) {
                if (!e.needsSignIn) throw e
                auth = refresh(auth.refreshToken, auth.deviceKey)
                getVehicle(auth.idToken)
            }
            val ts = car.updatedMs
            if (ts != null && (pre == null || ts > pre))
                return Outcome(car, auth, advanced = true)
        }
        return Outcome(car, auth, advanced = false)
    }
}

// ---------------------------------------------------------------- Resideo
// Same unofficial Resideo Connect cloud as desktop src/resideo.rs.
object Resideo {
    private const val AUTH0 = "https://login.resideo.com"
    private const val CLIENT_ID = "SRmiA7CaYi1JgivDZdzzoZu4X5VBogGt"
    private const val REDIRECT = "https://login.resideo.com/ios/com.resideo.firstalert/callback"
    private const val AUDIENCE = "https://resideo-prod.auth0.com/api/v2/"
    private const val SCOPE = "openid profile email offline_access"
    private const val AUTH0_CLIENT_APP =
        "eyJ2ZXJzaW9uIjoiMS4xNC4wIiwibmFtZSI6ImF1dGgwLWZsdXR0ZXIiLCJlbnYiOnsiY29yZSI6IjIuMTAuMCIsImlPUyI6IjI2LjEiLCJzd2lmdCI6IjUueCJ9fQ"
    private const val API = "https://api.ha.resideo.com"
    private const val APIM_KEY = "b60885e8a9b44680a29ea1f03452878a"
    private const val CHANNEL = "ds-notification-service"
    private const val WEB_UA = "Mozilla/5.0 (iPhone; CPU iPhone OS 18_0 like Mac OS X)"
    private const val APP_UA = "First Alert/2440 CFNetwork/3860.600.12 Darwin/25.5.0"

    data class Session(val accessToken: String, val refreshToken: String, val email: String = "")

    private fun b64url(bytes: ByteArray): String =
        Base64.encodeToString(bytes, Base64.URL_SAFE or Base64.NO_WRAP or Base64.NO_PADDING)

    private fun randomB64(): String =
        b64url(ByteArray(32).also { SecureRandom().nextBytes(it) })

    class AuthorizeRequest(val url: String, val verifier: String, val state: String)

    fun buildAuthorize(): AuthorizeRequest {
        val verifier = randomB64(); val state = randomB64()
        val challenge = b64url(MessageDigest.getInstance("SHA-256").digest(verifier.toByteArray()))
        val params = listOf(
            "state" to state, "scope" to SCOPE,
            "signUpUrl" to "https://myid.resideo.com/sign-up?userType=consumer",
            "client_id" to CLIENT_ID, "code_challenge_method" to "S256",
            "response_type" to "code", "max_age" to "0", "audience" to AUDIENCE,
            "redirect_uri" to REDIRECT, "code_challenge" to challenge, "prompt" to "login",
        )
        val url = "$AUTH0/authorize?" + Http.form(params) + "&auth0Client=" + Http.enc(AUTH0_CLIENT_APP)
        return AuthorizeRequest(url, verifier, state)
    }

    private fun queryParam(url: String, key: String): String? {
        val q = url.substringAfter('?', url)
        for (pair in q.split('&')) {
            val kv = pair.split('=', limit = 2)
            if (kv.size == 2 && kv[0] == key)
                return java.net.URLDecoder.decode(kv[1], "UTF-8")
        }
        return null
    }

    private fun classify(code: String?, fallback: String): ApiException = when (code) {
        "invalid_user_password", "invalid_grant", "invalid_credentials" ->
            ApiException("Resideo rejected that sign-in. Check your email and password on Resideo's page and try again.")
        "invalid_captcha" ->
            ApiException("Resideo's bot detection blocked the sign-in (CAPTCHA). Complete the challenge on Resideo's page, then paste the callback again.")
        "mfa_required" ->
            ApiException("This account requires multi-factor authentication. Complete it on Resideo's page, then paste the callback again.")
        "too_many_attempts", "blocked_user" ->
            ApiException("Resideo has temporarily locked sign-in for this account. Wait a while, then try again.")
        null -> ApiException(fallback)
        else -> ApiException("Resideo sign-in failed ($code). $fallback")
    }

    // Account email from the ID token's claims, for the signed-in
    // label only — never an auth decision.
    private fun emailFromIdToken(idToken: String): String = try {
        val payload = idToken.split('.').getOrNull(1) ?: ""
        if (payload.isEmpty()) "" else
            JSONObject(String(Base64.decode(payload, Base64.URL_SAFE), Charsets.UTF_8))
                .optString("email")
    } catch (e: Exception) { "" }

    private fun tokenPost(body: JSONObject, what: String): Session {
        val r = try {
            Http.request(
                "POST", "$AUTH0/oauth/token",
                mapOf("Auth0-Client" to AUTH0_CLIENT_APP, "User-Agent" to WEB_UA, "Content-Type" to "application/json"),
                body.toString(),
            )
        } catch (e: Exception) {
            throw ApiException("Could not reach Resideo to $what — check your internet connection.")
        }
        if (r.status !in 200..299) {
            val o = r.json()
            val code = listOf("code", "name", "error").firstNotNullOfOrNull { o.optString(it).ifEmpty { null } }
            if (what == "refresh the sign-in" && r.status == 401)
                throw ApiException("Your Resideo Connect sign-in expired. Sign in again in Accounts.", needsSignIn = true)
            throw classify(code, o.optString("error_description").ifEmpty { "Resideo returned HTTP ${r.status}." })
        }
        val o = r.json()
        val access = o.optString("access_token")
        if (access.isEmpty()) throw ApiException("Resideo sign-in returned no access token.")
        return Session(access, o.optString("refresh_token"), emailFromIdToken(o.optString("id_token")))
    }

    private fun exchange(code: String, verifier: String): Session = tokenPost(
        JSONObject().put("client_id", CLIENT_ID).put("code", code)
            .put("redirect_uri", REDIRECT).put("code_verifier", verifier)
            .put("grant_type", "authorization_code"),
        "finish sign-in",
    )

    fun completeBrowser(pasted: String, req: AuthorizeRequest): Session {
        val piece = pasted.split(Regex("[\\s'\"]+")).firstOrNull {
            it.contains("code=") || it.contains("error=")
        } ?: throw ApiException("That paste carries no sign-in code. Paste the full callback address your browser landed on.")
        queryParam(piece, "error")?.let {
            throw classify(it, "Resideo returned an error: ${queryParam(piece, "error_description") ?: ""}")
        }
        val code = queryParam(piece, "code")
            ?: throw ApiException("That address carries no sign-in code.")
        val state = queryParam(piece, "state")
        if (state != null && state != req.state)
            throw ApiException("That redirect belongs to a different sign-in attempt. Start browser sign-in again.")
        return exchange(code, req.verifier)
    }

    private fun refresh(refreshToken: String): Session {
        if (refreshToken.isEmpty())
            throw ApiException("Not signed in to Resideo Connect. Sign in in Accounts.", needsSignIn = true)
        val s = tokenPost(
            JSONObject().put("grant_type", "refresh_token")
                .put("refresh_token", refreshToken).put("client_id", CLIENT_ID),
            "refresh the sign-in",
        )
        return if (s.refreshToken.isEmpty()) s.copy(refreshToken = refreshToken) else s
    }

    private fun api(session: Session, method: String, path: String, body: JSONObject? = null): JSONObject {
        val headers = mutableMapOf(
            "Authorization" to "Bearer ${session.accessToken}", "Accept" to "application/json",
            "Ocp-Apim-Subscription-Key" to APIM_KEY, "User-Agent" to APP_UA,
        )
        if (body != null) headers["Content-Type"] = "application/json"
        val r = try { Http.request(method, API + path, headers, body?.toString()) }
        catch (e: Exception) { throw ApiException("Could not reach the Resideo cloud — check your internet connection.") }
        if (r.status == 401)
            throw ApiException("Your Resideo Connect sign-in expired. Sign in again in Accounts.", needsSignIn = true)
        if (r.status !in 200..299) {
            if (r.status == 503)
                throw ApiException("The Resideo cloud is refusing requests right now. Showing the last reading.")
            throw ApiException("The Resideo cloud rejected the request (HTTP ${r.status}).")
        }
        return if (r.body.isBlank()) JSONObject() else r.json()
    }

    private fun discoverMac(session: Session): Pair<String, String> {
        val accounts = api(session, "GET", "/ris-public-api/api/v1/accounts")
        val users = accounts.optJSONObject("data")?.optJSONArray("consumerUsers")
        if (users != null) {
            for (i in 0 until users.length()) {
                val locations = users.getJSONObject(i).optJSONObject("consumerAccount")
                    ?.optJSONArray("locations") ?: continue
                for (j in 0 until locations.length()) {
                    val devices = locations.getJSONObject(j).optJSONArray("consumerDevices") ?: continue
                    for (k in 0 until devices.length()) {
                        val cd = devices.getJSONObject(k)
                        val dev = cd.optJSONObject("device") ?: continue
                        val mac = dev.optString("deviceId"); if (mac.isEmpty()) continue
                        val gid = dev.optString("id")
                        val decoded = try {
                            val padded = gid + "=".repeat((4 - gid.length % 4) % 4)
                            String(Base64.decode(padded, Base64.DEFAULT))
                        } catch (e: Exception) { "" }
                        val kind = decoded.substringBefore(':').lowercase()
                        val model = dev.optString("globalDeviceType").lowercase()
                        if (kind.contains("thermostat") || model.contains("thermostat") || model.contains("lyric")) {
                            return mac to cd.optString("name").ifBlank { mac }
                        }
                    }
                }
            }
        }
        throw ApiException("Signed in, but no thermostat was found in this Resideo Connect account.")
    }

    private fun parseShadow(v: JSONObject, fallbackName: String): ThermoState {
        val rep = v.optJSONObject("Reported") ?: JSONObject()
        val sp = rep.optJSONObject("Setpoint") ?: JSONObject()
        val fan = rep.optJSONObject("FanSwitch") ?: sp.optJSONObject("FanSwitch")
        fun d(o: JSONObject, k: String): Double? =
            if (o.has(k) && !o.isNull(k)) o.optString(k).toDoubleOrNull() else null
        val mode = when (rep.optString("SystemSwitch")) {
            "Heat", "EmergencyHeat" -> 1; "Cool" -> 2; "Auto" -> 3; else -> 0
        }
        return ThermoState(
            name = rep.optString("DeviceName").ifBlank { fallbackName },
            online = rep.optBoolean("Online"), mode = mode,
            currentF = d(rep, "DisplayedIndoorTemperature"),
            humidity = d(rep, "DisplayedIndoorHumidity"),
            heatF = d(sp, "HeatSetpoint"), coolF = d(sp, "CoolSetpoint"),
            hold = sp.optString("SetpointStatus").ifEmpty { null },
            fan = fan?.optString("Position")?.ifEmpty { null },
            operation = rep.optJSONObject("OperationStatus")?.optString("Mode")?.ifEmpty { null },
        )
    }

    data class Outcome(val state: ThermoState, val refreshToken: String, val mac: String, val name: String)

    /** Fetch current state. Pass mac="" to discover. Always refreshes
     *  first (rotation-safe under the caller's lock). */
    fun fetch(refreshToken: String, mac: String, name: String): Outcome {
        val session = refresh(refreshToken)
        var m = mac; var n = name
        if (m.isEmpty()) { val (dm, dn) = discoverMac(session); m = dm; n = dn }
        val shadow = api(session, "GET", "/ris-public-api/api/v2/devices/thermostats/$m")
        val state = parseShadow(shadow, n)
        return Outcome(state, session.refreshToken, m, state.name.ifBlank { n })
    }

    fun finishSignIn(session: Session): Outcome {
        val (mac, name) = discoverMac(session)
        val shadow = api(session, "GET", "/ris-public-api/api/v2/devices/thermostats/$mac")
        val state = parseShadow(shadow, name)
        return Outcome(state, session.refreshToken, mac, state.name.ifBlank { name })
    }

    /** Complete bodies always, ChannelId injected (desktop footgun rule). */
    fun apply(
        refreshToken: String, mac: String, name: String,
        mode: Int? = null, setpointF: Double? = null, heatF: Double? = null,
        coolF: Double? = null, fanOn: Boolean? = null,
    ): Outcome {
        val session = refresh(refreshToken)
        fun put(command: String, body: JSONObject) {
            body.put("ChannelId", CHANNEL)
            api(session, "PUT", "/ris-public-api/api/v1/devices/thermostats/$mac/$command", body)
        }
        fun sp(v: Double) = JSONObject().put("SetpointStatus", "PermanentHold")
            .put("SetpointValue", Math.round(v))
        heatF?.let { put("heatSetpoint", sp(it)) }
        coolF?.let { put("coolSetpoint", sp(it)) }
        setpointF?.let {
            // Caller resolves which setpoint; default heat like desktop Off/Auto.
            put(if (mode == 2) "coolSetpoint" else "heatSetpoint", sp(it))
        }
        mode?.let {
            put("systemSwitch", JSONObject().put(
                "SystemSwitchValue", listOf("Off", "Heat", "Cool", "Auto")[it.coerceIn(0, 3)],
            ))
        }
        fanOn?.let {
            put("fanSwitch", JSONObject().put(
                "FanSwitch", JSONObject().put("Position", if (it) "On" else "Auto").put("Speed", 1),
            ))
        }
        Thread.sleep(3000)
        val shadow = api(session, "GET", "/ris-public-api/api/v2/devices/thermostats/$mac")
        val state = parseShadow(shadow, name)
        return Outcome(state, session.refreshToken, mac, state.name.ifBlank { name })
    }
}
