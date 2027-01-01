package com.shawnrodis.homesteadcompanion

import android.content.Context
import android.net.ConnectivityManager
import android.net.Network
import android.net.NetworkCapabilities
import org.json.JSONArray
import org.json.JSONObject
import java.io.BufferedReader
import java.io.InputStreamReader
import java.net.DatagramPacket
import java.net.DatagramSocket
import java.net.HttpURLConnection
import java.net.Inet4Address
import java.net.Inet6Address
import java.net.InetAddress
import java.net.InetSocketAddress
import java.net.NetworkInterface
import java.net.Socket
import java.net.URL
import java.security.MessageDigest
import java.security.SecureRandom
import java.util.Base64
import java.util.UUID
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import javax.crypto.Cipher
import javax.crypto.Mac
import javax.crypto.spec.GCMParameterSpec
import javax.crypto.spec.SecretKeySpec
import kotlin.concurrent.thread

/**
 * Built-in outside-network access (Companion v0.4.0): the route
 * ladder to a paired computer — LAN, VPN, IPv6, router-mapped
 * port, NAT hole-punch, then Relay — with every outside rung
 * speaking HS1, the authenticated encrypted transport keyed by
 * the pairing token. The token itself never leaves the LAN;
 * HKDF-SHA256 derives auth/offer/topic/session/relay keys from it.
 *
 * Wire format mirrors desktop src/outside.rs exactly (pinned
 * test vectors there). Rendezvous is an ntfy.sh HTTPS mailbox
 * with HMAC topics (never logged): desktop publishes sealed,
 * padded presence (candidates only, change + 2h heartbeat);
 * offers (60 s) set up punch / Find My Phone sessions. Relay,
 * the last resort only, carries sealed HS1 request/response
 * frames through that same mailbox when no direct rung works;
 * it depends on ntfy availability and rate limits, so it is
 * never preferred over a direct route.
 */

private val secureRandom = SecureRandom()
private fun randomBytes(n: Int): ByteArray = ByteArray(n).also { secureRandom.nextBytes(it) }
private fun ByteArray.hex(): String = joinToString("") { "%02x".format(it) }
private fun String.unhex(): ByteArray =
    chunked(2).map { it.toInt(16).toByte() }.toByteArray()
private fun sha256(data: ByteArray): ByteArray =
    MessageDigest.getInstance("SHA-256").digest(data)
private fun hmacSha256(key: ByteArray, msg: ByteArray): ByteArray {
    val mac = Mac.getInstance("HmacSHA256")
    mac.init(SecretKeySpec(key, "HmacSHA256"))
    return mac.doFinal(msg)
}

/** HKDF-SHA256 (RFC 5869) by hand — no new dependencies. */
private fun hkdf(ikm: ByteArray, salt: ByteArray, info: ByteArray): ByteArray {
    val prk = hmacSha256(salt, ikm)
    // Expand to 32 bytes = one block.
    return hmacSha256(prk, info + byteArrayOf(1))
}

class Hs1Keys(token: String) {
    val kAuth: ByteArray
    val kOffer: ByteArray
    val kTopic: ByteArray
    val kSessionRoot: ByteArray
    val kRelay: ByteArray
    val keyId: ByteArray

    init {
        val raw = try {
            Base64.getUrlDecoder().decode(token)
        } catch (e: Exception) {
            ByteArray(0)
        }
        val ikm = if (raw.size == 32) raw else sha256(token.toByteArray(Charsets.UTF_8))
        val salt = "homestead-hs1-v1".toByteArray(Charsets.UTF_8)
        kAuth = hkdf(ikm, salt, "hs1 k_auth".toByteArray(Charsets.UTF_8))
        kOffer = hkdf(ikm, salt, "hs1 k_offer".toByteArray(Charsets.UTF_8))
        kTopic = hkdf(ikm, salt, "hs1 k_topic".toByteArray(Charsets.UTF_8))
        kSessionRoot = hkdf(ikm, salt, "hs1 k_session_root".toByteArray(Charsets.UTF_8))
        kRelay = hkdf(ikm, salt, "hs1 k_relay".toByteArray(Charsets.UTF_8))
        keyId = hmacSha256(kAuth, "hs1 key id".toByteArray(Charsets.UTF_8)).copyOf(8)
    }

    /** Mailbox topic for one direction. Never log the result. */
    fun topic(toDesktop: Boolean): String {
        val mac = hmacSha256(
            kTopic,
            (if (toDesktop) "hs1 topic to-desktop" else "hs1 topic to-phone")
                .toByteArray(Charsets.UTF_8),
        )
        return "hs1-" + mac.hex().substring(0, 32)
    }

    fun sessionKeys(clientNonce: ByteArray, serverNonce: ByteArray): SessionKeys {
        val salt = clientNonce + serverNonce
        return SessionKeys(
            i2r = hkdf(kSessionRoot, salt, "hs1 session i2r".toByteArray(Charsets.UTF_8)),
            r2i = hkdf(kSessionRoot, salt, "hs1 session r2i".toByteArray(Charsets.UTF_8)),
            sessionId = sha256(clientNonce + serverNonce).copyOf(8),
        )
    }
}

class SessionKeys(val i2r: ByteArray, val r2i: ByteArray, val sessionId: ByteArray)

private fun aeadSeal(key: ByteArray, nonce: ByteArray, aad: ByteArray, plain: ByteArray): ByteArray {
    val cipher = Cipher.getInstance("AES/GCM/NoPadding")
    cipher.init(Cipher.ENCRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
    cipher.updateAAD(aad)
    return cipher.doFinal(plain)
}

private fun aeadOpen(key: ByteArray, nonce: ByteArray, aad: ByteArray, ct: ByteArray): ByteArray? =
    try {
        val cipher = Cipher.getInstance("AES/GCM/NoPadding")
        cipher.init(Cipher.DECRYPT_MODE, SecretKeySpec(key, "AES"), GCMParameterSpec(128, nonce))
        cipher.updateAAD(aad)
        cipher.doFinal(ct)
    } catch (e: Exception) {
        null
    }

/** JSON padded to a fixed plaintext size with a "pad" field. */
private fun paddedJson(v: JSONObject, target: Int): ByteArray {
    v.put("pad", "")
    val base = v.toString().toByteArray(Charsets.UTF_8).size
    if (base < target) v.put("pad", " ".repeat(target - base))
    return v.toString().toByteArray(Charsets.UTF_8)
}

private fun nowSecs(): Long = System.currentTimeMillis() / 1000
private fun tsFresh(ts: Long): Boolean = kotlin.math.abs(nowSecs() - ts) <= 180

object Hs1 {
    val MAGIC = byteArrayOf('H'.code.toByte(), 'S'.code.toByte(), '1'.code.toByte(), 1)
    const val T_HELLO = 1
    const val T_ACK = 2
    const val T_CONFIRM = 3
    const val T_DATA = 4
    const val PRESENCE_PAD = 1536
    const val OFFER_PAD = 1024
    const val RELAY_PAD = 2048
    const val RELAY_MAX_SEALED = 4096

    fun makeHello(
        keys: Hs1Keys, clientNonce: ByteArray, aeadNonce: ByteArray,
        ts: Long, expectMachineId: String, role: String,
    ): ByteArray {
        val plain = paddedJson(
            JSONObject().put("v", 1).put("ts", ts)
                .put("machine_id", expectMachineId).put("role", role),
            256,
        )
        val aad = "hs1 hello".toByteArray(Charsets.UTF_8) + keys.keyId + clientNonce
        val ct = aeadSeal(keys.kAuth, aeadNonce, aad, plain)
        return keys.keyId + clientNonce + aeadNonce + ct
    }

    /** (clientNonce, hello JSON) or null = silently drop. */
    fun parseHello(
        keys: Hs1Keys, payload: ByteArray,
        selfMachineId: String, expectRole: String,
    ): Pair<ByteArray, JSONObject>? {
        if (payload.size < 8 + 16 + 12 + 16) return null
        if (!payload.copyOf(8).contentEquals(keys.keyId)) return null
        val clientNonce = payload.copyOfRange(8, 24)
        val nonce = payload.copyOfRange(24, 36)
        val aad = "hs1 hello".toByteArray(Charsets.UTF_8) + keys.keyId + clientNonce
        val plain = aeadOpen(keys.kAuth, nonce, aad, payload.copyOfRange(36, payload.size))
            ?: return null
        val v = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) { return null }
        if (v.optInt("v") != 1 || !tsFresh(v.optLong("ts"))) return null
        if (v.optString("role") != expectRole) return null
        val pinned = v.optString("machine_id")
        if (pinned.isNotEmpty() && pinned != selfMachineId) return null
        return clientNonce to v
    }

    fun makeAck(
        keys: Hs1Keys, clientNonce: ByteArray, serverNonce: ByteArray,
        aeadNonce: ByteArray, ts: Long, selfMachineId: String,
    ): ByteArray {
        val plain = paddedJson(
            JSONObject().put("v", 1).put("ts", ts)
                .put("machine_id", selfMachineId)
                .put("client_nonce", clientNonce.hex()),
            256,
        )
        val aad = "hs1 ack".toByteArray(Charsets.UTF_8) + clientNonce + serverNonce
        val ct = aeadSeal(keys.kAuth, aeadNonce, aad, plain)
        return serverNonce + clientNonce + aeadNonce + ct
    }

    /** (serverNonce, ack JSON); verifies echo + machine pinning. */
    fun parseAck(
        keys: Hs1Keys, payload: ByteArray,
        clientNonce: ByteArray, expectMachineId: String,
    ): Pair<ByteArray, JSONObject>? {
        if (payload.size < 16 + 16 + 12 + 16) return null
        val serverNonce = payload.copyOf(16)
        if (!payload.copyOfRange(16, 32).contentEquals(clientNonce)) return null
        val nonce = payload.copyOfRange(32, 44)
        val aad = "hs1 ack".toByteArray(Charsets.UTF_8) + clientNonce + serverNonce
        val plain = aeadOpen(keys.kAuth, nonce, aad, payload.copyOfRange(44, payload.size))
            ?: return null
        val v = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) { return null }
        if (v.optInt("v") != 1 || !tsFresh(v.optLong("ts"))) return null
        if (v.optString("client_nonce") != clientNonce.hex()) return null
        val mid = v.optString("machine_id")
        if (expectMachineId.isNotEmpty() && mid != expectMachineId) return null
        return serverNonce to v
    }

    private fun dataNonce(fromInitiator: Boolean, seq: Int): ByteArray {
        val n = ByteArray(12)
        n[0] = if (fromInitiator) 0 else 1
        n[1] = (seq ushr 24).toByte(); n[2] = (seq ushr 16).toByte()
        n[3] = (seq ushr 8).toByte(); n[4] = seq.toByte()
        return n
    }

    private fun dataAad(sessionId: ByteArray, seq: Int): ByteArray =
        "hs1 data".toByteArray(Charsets.UTF_8) + sessionId + byteArrayOf(
            (seq ushr 24).toByte(), (seq ushr 16).toByte(),
            (seq ushr 8).toByte(), seq.toByte(),
        )

    fun makeConfirm(sk: SessionKeys, serverNonce: ByteArray, ts: Long): ByteArray {
        val plain = JSONObject().put("v", 1).put("ts", ts)
            .put("server_nonce", serverNonce.hex()).toString().toByteArray(Charsets.UTF_8)
        val aad = "hs1 confirm".toByteArray(Charsets.UTF_8) + sk.sessionId
        return sk.sessionId + aeadSeal(sk.i2r, dataNonce(true, 0), aad, plain)
    }

    fun parseConfirm(sk: SessionKeys, payload: ByteArray, serverNonce: ByteArray): Boolean {
        if (payload.size < 8 + 16) return false
        if (!payload.copyOf(8).contentEquals(sk.sessionId)) return false
        val aad = "hs1 confirm".toByteArray(Charsets.UTF_8) + sk.sessionId
        val plain = aeadOpen(sk.i2r, dataNonce(true, 0), aad,
            payload.copyOfRange(8, payload.size)) ?: return false
        val v = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) { return false }
        return v.optInt("v") == 1 && tsFresh(v.optLong("ts")) &&
            v.optString("server_nonce") == serverNonce.hex()
    }

    fun sealData(sk: SessionKeys, fromInitiator: Boolean, seq: Int, plain: ByteArray): ByteArray =
        aeadSeal(if (fromInitiator) sk.i2r else sk.r2i,
            dataNonce(fromInitiator, seq), dataAad(sk.sessionId, seq), plain)

    fun openData(sk: SessionKeys, fromInitiator: Boolean, seq: Int, ct: ByteArray): ByteArray? =
        aeadOpen(if (fromInitiator) sk.i2r else sk.r2i,
            dataNonce(fromInitiator, seq), dataAad(sk.sessionId, seq), ct)

    fun sealMailbox(keys: Hs1Keys, v: JSONObject, padTo: Int): String {
        val nonce = randomBytes(12)
        val ct = aeadSeal(keys.kOffer, nonce,
            "hs1 mailbox".toByteArray(Charsets.UTF_8), paddedJson(v, padTo))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + ct)
    }

    fun openMailbox(keys: Hs1Keys, sealed: String): JSONObject? {
        val raw = try {
            Base64.getUrlDecoder().decode(sealed.trim())
        } catch (e: Exception) {
            return null
        }
        if (raw.size < 12 + 16) return null
        val plain = aeadOpen(keys.kOffer, raw.copyOf(12),
            "hs1 mailbox".toByteArray(Charsets.UTF_8),
            raw.copyOfRange(12, raw.size)) ?: return null
        return try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) { null }
    }

    /** Relay frame: JSON padded to 2048, AES-256-GCM under
     *  k_relay, AAD "hs1 relay", base64url(nonce12 || ct).
     *  When the peer advertised relay_z, the frame is deflated
     *  INSIDE the envelope first (RelayCodec) and padded to the
     *  next 512-byte bucket instead of the full 2048 — smaller
     *  on ntfy, still padded. Peers that never advertised the
     *  capability only ever receive the plain 2048 form. */
    fun sealRelay(keys: Hs1Keys, v: JSONObject,
                  peerSupportsZ: Boolean = false): String {
        val encoded = RelayCodec.encode(v, peerSupportsZ)
        val pad = if (encoded.optInt("z", 0) == 1) {
            val approx = encoded.toString().length
            ((approx + 511) / 512) * 512
        } else RELAY_PAD
        val nonce = randomBytes(12)
        val ct = aeadSeal(keys.kRelay, nonce,
            "hs1 relay".toByteArray(Charsets.UTF_8), paddedJson(encoded, pad))
        return Base64.getUrlEncoder().withoutPadding().encodeToString(nonce + ct)
    }

    fun openRelay(keys: Hs1Keys, sealed: String): JSONObject? {
        val trimmed = sealed.trim()
        if (trimmed.length > RELAY_MAX_SEALED) return null
        val raw = try {
            Base64.getUrlDecoder().decode(trimmed)
        } catch (e: Exception) {
            return null
        }
        if (raw.size < 12 + 16) return null
        val plain = aeadOpen(keys.kRelay, raw.copyOf(12),
            "hs1 relay".toByteArray(Charsets.UTF_8),
            raw.copyOfRange(12, raw.size)) ?: return null
        val frame = try {
            JSONObject(String(plain, Charsets.UTF_8))
        } catch (e: Exception) { return null }
        // Accept compressed and plain alike; a corrupt/bomb
        // compressed frame decodes to null and is dropped.
        return RelayCodec.decode(frame)
    }
}

/** 128-wide sliding replay window over data seq numbers. */
class ReplayWindow {
    private var highest = 0
    private var seenLo = 0L // bits for highest-63..highest
    private var seenHi = 0L // bits for highest-127..highest-64

    @Synchronized
    fun checkAndMark(seq: Int): Boolean {
        if (seq == 0) return false
        if (seq > highest) {
            val shift = seq - highest
            when {
                shift >= 128 -> { seenLo = 0; seenHi = 0 }
                shift >= 64 -> { seenHi = seenLo shl (shift - 64); seenLo = 0 }
                else -> {
                    seenHi = (seenHi shl shift) or (seenLo ushr (64 - shift))
                    seenLo = seenLo shl shift
                }
            }
            highest = seq
            seenLo = seenLo or 1L
            return true
        }
        val back = highest - seq
        if (back >= 128) return false
        return if (back < 64) {
            val bit = 1L shl back
            if (seenLo and bit != 0L) false else { seenLo = seenLo or bit; true }
        } else {
            val bit = 1L shl (back - 64)
            if (seenHi and bit != 0L) false else { seenHi = seenHi or bit; true }
        }
    }
}

data class Candidates(
    val ipv6: List<String> = emptyList(),
    val mappedHost: String = "",
    val mappedPort: Int = 0,
    val mappedUdpPort: Int = 0,
    val srflxHost: String = "",
    val srflxPort: Int = 0,
    val lanHost: String = "",
    val lanPort: Int = 0,
    val nat: String = "",
    val mappingError: String = "",
) {
    fun toJson(): JSONObject = JSONObject().apply {
        put("ipv6", JSONArray(ipv6))
        if (mappedHost.isNotEmpty())
            put("mapped", JSONObject().put("host", mappedHost).put("port", mappedPort))
        if (mappedUdpPort != 0) put("mapped_udp_port", mappedUdpPort)
        if (srflxHost.isNotEmpty())
            put("srflx", JSONObject().put("host", srflxHost).put("port", srflxPort))
        if (lanHost.isNotEmpty())
            put("lan", JSONObject().put("host", lanHost).put("port", lanPort))
        put("nat", nat)
    }

    fun udpTargets(defaultPort: Int): List<InetSocketAddress> {
        val out = mutableListOf<InetSocketAddress>()
        fun push(host: String, port: Int) {
            if (host.isEmpty() || port !in 1..65535) return
            try {
                val addr = InetSocketAddress(InetAddress.getByName(host), port)
                if (addr !in out) out += addr
            } catch (e: Exception) { /* unresolvable candidate */ }
        }
        push(srflxHost, srflxPort)
        push(mappedHost, if (mappedUdpPort != 0) mappedUdpPort else mappedPort)
        ipv6.forEach { push(it, defaultPort) }
        push(lanHost, lanPort)
        return out
    }

    companion object {
        fun fromJson(v: JSONObject?): Candidates {
            if (v == null) return Candidates()
            fun pair(key: String): Pair<String, Int> {
                val o = v.optJSONObject(key) ?: return "" to 0
                return o.optString("host") to o.optInt("port")
            }
            val (mh, mp) = pair("mapped")
            val (sh, sp) = pair("srflx")
            val (lh, lp) = pair("lan")
            val arr = v.optJSONArray("ipv6")
            return Candidates(
                ipv6 = if (arr == null) emptyList()
                    else (0 until arr.length()).mapNotNull {
                        arr.optString(it).takeIf { s -> s.isNotEmpty() }
                    },
                mappedHost = mh, mappedPort = mp,
                mappedUdpPort = v.optInt("mapped_udp_port"),
                srflxHost = sh, srflxPort = sp,
                lanHost = lh, lanPort = lp,
                nat = v.optString("nat"),
                mappingError = v.optString("mapping_error"),
            )
        }
    }
}

// ---- sessions: bidirectional HS1 request/response ----

interface Hs1Session {
    fun request(id: String, method: String, path: String, body: JSONObject?,
                timeoutMs: Long): Pair<Int, JSONObject>
    fun describe(): String
    fun lastSeenMs(): Long
    fun close()
}

/** Incoming desktop requests (Find My Phone) dispatch here;
 *  FindPhone registers the real handler from its service. */
object OutsideDispatch {
    @Volatile var handler: ((String, String, JSONObject) -> Pair<Int, JSONObject>)? = null

    fun dispatch(ctx: Context, method: String, path: String,
                 reqBody: JSONObject = JSONObject()): Pair<Int, JSONObject> {
        val h = handler
        if (h == null) {
            DiagLog.log(ctx, "outside: desktop request $method $path but Find My Phone listener is off")
            return 503 to JSONObject().put("error",
                "Find My Phone listening is off on the phone")
        }
        return try {
            h(method, path, reqBody)
        } catch (e: Exception) {
            500 to JSONObject().put("error", e.message ?: "phone error")
        }
    }
}

class Waiters {
    private val map = ConcurrentHashMap<String, Pair<CountDownLatch, Array<Pair<Int, JSONObject>?>>>()
    fun register(id: String): Pair<CountDownLatch, Array<Pair<Int, JSONObject>?>> {
        val entry = CountDownLatch(1) to arrayOfNulls<Pair<Int, JSONObject>>(1)
        map[id] = entry
        return entry
    }
    fun fulfill(id: String, value: Pair<Int, JSONObject>): Boolean {
        val entry = map.remove(id) ?: return false
        entry.second[0] = value
        entry.first.countDown()
        return true
    }
    fun remove(id: String) { map.remove(id) }
}

private fun handleDataJson(
    ctx: Context, plain: ByteArray, waiters: Waiters,
    respond: (ByteArray) -> Unit,
) {
    val v = try { JSONObject(String(plain, Charsets.UTF_8)) } catch (e: Exception) { return }
    val id = v.optString("id")
    if (!v.has("method")) {
        val body = v.optJSONObject("body") ?: JSONObject()
        waiters.fulfill(id, v.optInt("status", 500) to body)
        return
    }
    val method = v.optString("method")
    val path = v.optString("path")
    thread(name = "hs1-dispatch") {
        val (status, body) = OutsideDispatch.dispatch(ctx, method, path,
            v.optJSONObject("body") ?: JSONObject())
        respond(JSONObject().put("id", id).put("status", status).put("body", body)
            .toString().toByteArray(Charsets.UTF_8))
    }
}

private fun int32be(v: Int): ByteArray = byteArrayOf(
    (v ushr 24).toByte(), (v ushr 16).toByte(), (v ushr 8).toByte(), v.toByte())
private fun beInt32(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xff) shl 24) or ((b[off + 1].toInt() and 0xff) shl 16) or
        ((b[off + 2].toInt() and 0xff) shl 8) or (b[off + 3].toInt() and 0xff)
private fun beInt16(b: ByteArray, off: Int): Int =
    ((b[off].toInt() and 0xff) shl 8) or (b[off + 1].toInt() and 0xff)

/**
 * The physical network under any VPN tunnel. Companion's own
 * OpenVPN tunnel captures all of Companion's traffic, so a
 * Mapped/Punch attempt made while the tunnel is up
 * egresses from inside the home LAN and hits the router's WAN
 * address as a hairpin — most routers refuse that, which made
 * Test routes report Mapped "refused" and Punch "timed out"
 * even though neither had been tried from outside. Public
 * HS1 sockets therefore bind to the underlying Wi-Fi/cellular
 * network, bypassing the tunnel. LAN and VPN-rung traffic is
 * private-addressed and never bound here, so the working VPN
 * path is untouched.
 */
object UnderlyingNetwork {
    fun network(ctx: Context): Network? {
        val cm = ctx.getSystemService(ConnectivityManager::class.java)
            ?: return null
        var best: Network? = null
        var bestScore = -1
        for (net in cm.allNetworks) {
            val caps = cm.getNetworkCapabilities(net) ?: continue
            if (!caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_INTERNET)) continue
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_VPN)) continue
            var score = 0
            if (caps.hasCapability(NetworkCapabilities.NET_CAPABILITY_VALIDATED)) score += 4
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_WIFI)) score += 2
            if (caps.hasTransport(NetworkCapabilities.TRANSPORT_CELLULAR)) score += 1
            if (score > bestScore) { bestScore = score; best = net }
        }
        return best
    }

    private fun isPrivate(addr: InetAddress): Boolean =
        addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress

    /** Bind a TCP socket to the underlying network when the
     *  target is a public address. Best-effort: on any failure
     *  the socket keeps default routing. */
    fun bindTcp(ctx: Context, socket: Socket, addr: InetAddress) {
        if (isPrivate(addr)) return
        try {
            network(ctx)?.bindSocket(socket)
        } catch (e: Exception) {
            DiagLog.log(ctx, "outside: underlying-network bind failed " +
                "(${e.javaClass.simpleName}); using default routing")
        }
    }

    fun bindUdp(ctx: Context, socket: DatagramSocket): Network? {
        val net = network(ctx) ?: return null
        return try {
            net.bindSocket(socket)
            net
        } catch (e: Exception) {
            DiagLog.log(ctx, "outside: underlying-network UDP bind failed " +
                "(${e.javaClass.simpleName}); using default routing")
            null
        }
    }
}

class TcpHs1Session(
    private val ctx: Context,
    private val socket: Socket,
    private val sk: SessionKeys,
    private val weInitiated: Boolean,
    private val peerLabel: String,
) : Hs1Session {
    private val sendSeq = java.util.concurrent.atomic.AtomicInteger(0)
    private val window = ReplayWindow()
    private val dedupe = ConcurrentHashMap<Int, ByteArray>()
    private val waiters = Waiters()
    private val writeLock = Any()
    @Volatile private var lastSeen = System.currentTimeMillis()
    @Volatile private var closed = false

    init {
        thread(name = "hs1-tcp-reader") { readLoop() }
    }

    private fun writeFrame(kind: Int, seq: Int, payload: ByteArray) {
        synchronized(writeLock) {
            val out = socket.getOutputStream()
            out.write(Hs1.MAGIC)
            out.write(kind)
            out.write(int32be(seq))
            out.write(int32be(payload.size))
            out.write(payload)
            out.flush()
        }
    }

    private fun sendData(plain: ByteArray) {
        val seq = sendSeq.incrementAndGet()
        writeFrame(Hs1.T_DATA, seq, Hs1.sealData(sk, weInitiated, seq, plain))
    }

    private fun readLoop() {
        try {
            val input = socket.getInputStream()
            while (!closed) {
                val header = ByteArray(13)
                if (!readFully(input, header)) break
                if (!header.copyOf(4).contentEquals(Hs1.MAGIC)) break
                val kind = header[4].toInt()
                val seq = beInt32(header, 5)
                val len = beInt32(header, 9)
                if (len < 0 || len > 1_048_576) break
                val payload = ByteArray(len)
                if (!readFully(input, payload)) break
                lastSeen = System.currentTimeMillis()
                if (kind != Hs1.T_DATA || seq == 0) continue
                dedupe[seq]?.let { cached ->
                    sendData(cached)
                    return@let
                }
                if (dedupe.containsKey(seq)) continue
                if (!window.checkAndMark(seq)) continue
                val plain = Hs1.openData(sk, !weInitiated, seq, payload) ?: break
                handleDataJson(ctx, plain, waiters) { resp ->
                    dedupe[seq] = resp
                    try { sendData(resp) } catch (e: Exception) { /* peer gone */ }
                }
            }
        } catch (e: Exception) {
            // Session ended; Routes drops the cached session.
        }
        closed = true
        DiagLog.log(ctx, "outside: HS1/TCP session with $peerLabel ended")
    }

    private fun readFully(input: java.io.InputStream, buf: ByteArray): Boolean {
        var off = 0
        while (off < buf.size) {
            val n = input.read(buf, off, buf.size - off)
            if (n < 0) return false
            off += n
        }
        return true
    }

    override fun request(id: String, method: String, path: String, body: JSONObject?,
                         timeoutMs: Long): Pair<Int, JSONObject> {
        if (closed) throw ApiException("outside session closed")
        val entry = waiters.register(id)
        val req = JSONObject().put("id", id).put("method", method).put("path", path)
            .put("body", body ?: JSONObject.NULL)
        try {
            sendData(req.toString().toByteArray(Charsets.UTF_8))
        } catch (e: Exception) {
            waiters.remove(id)
            closed = true
            throw ApiException("outside session send failed (${e.javaClass.simpleName})")
        }
        if (!entry.first.await(timeoutMs, TimeUnit.MILLISECONDS)) {
            waiters.remove(id)
            throw ApiException("outside session timed out")
        }
        return entry.second[0] ?: throw ApiException("outside session closed")
    }

    override fun describe(): String = "HS1/TCP to $peerLabel"
    override fun lastSeenMs(): Long = lastSeen
    override fun close() {
        closed = true
        try { socket.close() } catch (e: Exception) {}
    }
    fun isClosed(): Boolean = closed

    companion object {
        /** Initiator handshake to a desktop candidate. */
        fun connect(
            ctx: Context, host: String, port: Int, token: String,
            expectMachineId: String, timeoutMs: Int,
        ): TcpHs1Session {
            val keys = Hs1Keys(token)
            val socket = Socket()
            val addr = InetAddress.getByName(host)
            UnderlyingNetwork.bindTcp(ctx, socket, addr)
            socket.connect(InetSocketAddress(addr, port), timeoutMs)
            socket.soTimeout = timeoutMs
            socket.tcpNoDelay = true
            val clientNonce = randomBytes(16)
            val hello = Hs1.makeHello(keys, clientNonce, randomBytes(12),
                nowSecs(), expectMachineId, "companion")
            fun writeFrame(kind: Int, payload: ByteArray) {
                val out = socket.getOutputStream()
                out.write(Hs1.MAGIC); out.write(kind)
                out.write(int32be(0)); out.write(int32be(payload.size))
                out.write(payload); out.flush()
            }
            fun readFrame(): Pair<Int, ByteArray> {
                val input = socket.getInputStream()
                val header = ByteArray(13)
                var off = 0
                while (off < 13) {
                    val n = input.read(header, off, 13 - off)
                    if (n < 0) throw ApiException("desktop closed the HS1 handshake")
                    off += n
                }
                if (!header.copyOf(4).contentEquals(Hs1.MAGIC))
                    throw ApiException("that address is not Homestead HS1")
                val len = beInt32(header, 9)
                if (len < 0 || len > 1_048_576) throw ApiException("bad HS1 frame")
                val payload = ByteArray(len)
                off = 0
                while (off < len) {
                    val n = input.read(payload, off, len - off)
                    if (n < 0) throw ApiException("desktop closed the HS1 handshake")
                    off += n
                }
                return header[4].toInt() to payload
            }
            writeFrame(Hs1.T_HELLO, hello)
            val (kind, ack) = readFrame()
            if (kind != Hs1.T_ACK) throw ApiException("unexpected HS1 reply")
            val (serverNonce, _) = Hs1.parseAck(keys, ack, clientNonce, expectMachineId)
                ?: throw ApiException(
                    "HS1 handshake refused — wrong PC, or outside access is off there")
            val sk = keys.sessionKeys(clientNonce, serverNonce)
            writeFrame(Hs1.T_CONFIRM, Hs1.makeConfirm(sk, serverNonce, nowSecs()))
            socket.soTimeout = 0
            return TcpHs1Session(ctx, socket, sk, weInitiated = true,
                peerLabel = "a desktop candidate")
        }
    }
}

// ---- UDP endpoint: punch client + Find My Phone responder ----

class UdpHs1Session(
    private val endpoint: UdpEndpoint,
    val peer: InetSocketAddress,
    val sk: SessionKeys,
    private val weInitiated: Boolean,
    private val ctx: Context,
    val pcId: String = "",
) : Hs1Session {
    private val sendSeq = java.util.concurrent.atomic.AtomicInteger(0)
    val window = ReplayWindow()
    val dedupe = ConcurrentHashMap<Int, List<ByteArray>>()
    val waiters = Waiters()
    @Volatile private var lastSeen = System.currentTimeMillis()

    fun touch() { lastSeen = System.currentTimeMillis() }

    fun sendData(plain: ByteArray): List<ByteArray> {
        val seq = sendSeq.incrementAndGet()
        val ct = Hs1.sealData(sk, weInitiated, seq, plain)
        val datagrams = UdpEndpoint.fragment(sk.sessionId, seq, ct)
        datagrams.forEach { endpoint.sendRaw(it, peer) }
        return datagrams
    }

    fun onData(seq: Int, ct: ByteArray) {
        touch()
        dedupe[seq]?.let { cached ->
            cached.forEach { endpoint.sendRaw(it, peer) }
            return
        }
        if (!window.checkAndMark(seq)) return
        val plain = Hs1.openData(sk, !weInitiated, seq, ct) ?: run {
            DiagLog.log(ctx, "outside: HS1/UDP data failed AEAD; dropping")
            return
        }
        handleDataJson(ctx, plain, waiters) { resp ->
            val datagrams = sendData(resp)
            dedupe[seq] = datagrams
        }
    }

    override fun request(id: String, method: String, path: String, body: JSONObject?,
                         timeoutMs: Long): Pair<Int, JSONObject> {
        val entry = waiters.register(id)
        val req = JSONObject().put("id", id).put("method", method).put("path", path)
            .put("body", body ?: JSONObject.NULL)
        val datagrams = sendData(req.toString().toByteArray(Charsets.UTF_8))
        val deadline = System.currentTimeMillis() + timeoutMs
        while (true) {
            if (entry.first.await(
                    minOf(700L, (deadline -
                        System.currentTimeMillis())
                        .coerceAtLeast(1L)),
                    TimeUnit.MILLISECONDS)) {
                return entry.second[0] ?: throw ApiException("outside session closed")
            }
            if (System.currentTimeMillis() >= deadline) {
                waiters.remove(id)
                throw ApiException("outside UDP session timed out")
            }
            // Retransmit identical datagrams; peer dedupes.
            datagrams.forEach { endpoint.sendRaw(it, peer) }
        }
    }

    override fun describe(): String = "HS1/UDP with ${peer.address?.hostAddress}"
    override fun lastSeenMs(): Long = lastSeen
    override fun close() { endpoint.dropSession(peer) }
}

object UdpEndpoint {
    private var socket: DatagramSocket? = null
    private var boundNetwork: Network? = null
    private val sessions = ConcurrentHashMap<InetSocketAddress, UdpHs1Session>()
    private data class PendingInit(
        val clientNonce: ByteArray, val expectMachineId: String,
        val pcId: String, val expiryMs: Long,
    )
    private data class PendingResp(
        val serverNonce: ByteArray, val clientNonce: ByteArray,
        val ackPacket: ByteArray, val sk: SessionKeys,
        val pcId: String, val expiryMs: Long, var lastAckMs: Long,
    )
    private val pendingInit = ConcurrentHashMap<InetSocketAddress, PendingInit>()
    private val pendingResp = ConcurrentHashMap<InetSocketAddress, PendingResp>()
    private val reassembly = ConcurrentHashMap<String, Pair<Int, MutableMap<Int, ByteArray>>>()
    @Volatile private var appCtx: Context? = null
    // STUN replies arrive on this same socket (the punch
    // socket); the single recv loop routes them to waiters by
    // transaction id instead of a second receiver racing it.
    val stunWaiters = ConcurrentHashMap<String, Pair<CountDownLatch, Array<InetSocketAddress?>>>()

    /** The punch socket lives on the underlying network, not
     *  inside Companion's own VPN tunnel (see
     *  [UnderlyingNetwork]). With [rebind], a socket bound to a
     *  network that is no longer the underlying one (Wi-Fi ->
     *  cellular, tunnel came up after the socket was created)
     *  is recreated on the current underlying network. */
    @Synchronized
    fun ensure(ctx: Context, rebind: Boolean = false): DatagramSocket {
        appCtx = ctx.applicationContext
        val underlying = UnderlyingNetwork.network(ctx)
        socket?.let { existing ->
            if (!existing.isClosed) {
                if (!rebind || underlying == boundNetwork) return existing
                DiagLog.log(ctx, "outside: HS1/UDP endpoint rebinding " +
                    "to the current underlying network")
                existing.close()
                sessions.clear()
            }
        }
        val s = DatagramSocket()
        // LAN broadcast discovery hellos ride this socket.
        try { s.broadcast = true } catch (e: Exception) {}
        boundNetwork = UnderlyingNetwork.bindUdp(ctx, s)
        socket = s
        thread(name = "hs1-udp-recv") { recvLoop(s) }
        DiagLog.log(ctx, "outside: HS1/UDP endpoint up (ephemeral port" +
            if (boundNetwork != null) ", underlying network)" else ")")
        return s
    }

    fun sendRaw(datagram: ByteArray, peer: InetSocketAddress) {
        try {
            socket?.send(DatagramPacket(datagram, datagram.size, peer))
        } catch (e: Exception) { /* unreachable candidate */ }
    }

    fun dropSession(peer: InetSocketAddress) { sessions.remove(peer) }
    fun sessionFor(peer: InetSocketAddress): UdpHs1Session? = sessions[peer]

    fun packet(kind: Int, sessionId: ByteArray, seq: Int,
               fragIdx: Int, fragCount: Int, payload: ByteArray): ByteArray {
        val out = ByteArray(21 + payload.size)
        System.arraycopy(Hs1.MAGIC, 0, out, 0, 4)
        out[4] = kind.toByte()
        System.arraycopy(sessionId, 0, out, 5, 8)
        System.arraycopy(int32be(seq), 0, out, 13, 4)
        out[17] = (fragIdx ushr 8).toByte(); out[18] = fragIdx.toByte()
        out[19] = (fragCount ushr 8).toByte(); out[20] = fragCount.toByte()
        System.arraycopy(payload, 0, out, 21, payload.size)
        return out
    }

    fun fragment(sessionId: ByteArray, seq: Int, ciphertext: ByteArray): List<ByteArray> {
        val chunks = ciphertext.toList().chunked(1000)
        if (chunks.isEmpty())
            return listOf(packet(Hs1.T_DATA, sessionId, seq, 0, 1, ByteArray(0)))
        return chunks.mapIndexed { i, chunk ->
            packet(Hs1.T_DATA, sessionId, seq, i, chunks.size, chunk.toByteArray())
        }
    }

    /** Knock on the desktop's candidates until a session forms
     *  (the desktop knocks back after our punch offer). */
    fun punch(
        ctx: Context, pc: PairedPc, token: String,
        targets: List<InetSocketAddress>, budgetMs: Long,
        deadlineMs: Long? = null,
    ): UdpHs1Session? {
        ensure(ctx, rebind = true)
        val keys = Hs1Keys(token)
        val clientNonce = randomBytes(16)
        val hello = Hs1.makeHello(keys, clientNonce, randomBytes(12),
            nowSecs(), pc.machineId, "companion")
        val helloPacket = packet(Hs1.T_HELLO, ByteArray(8), 0, 0, 1, hello)
        // Hard deadline wins over the budget: setup
        // time (ensure/rebind) counts against the rung.
        val deadline = minOf(
            System.currentTimeMillis() + budgetMs,
            deadlineMs ?: Long.MAX_VALUE)
        for (target in targets) {
            pendingInit[target] = PendingInit(clientNonce, pc.machineId, pc.id,
                deadline + 5000)
        }
        DiagLog.log(ctx, "outside: punching toward ${targets.size} candidate(s) for ${pc.name}")
        while (System.currentTimeMillis() < deadline) {
            // Broadcast discovery: the session forms with the
            // desktop's real address, not the broadcast
            // target knocked on.
            sessions.values.firstOrNull { it.pcId == pc.id }?.let {
                DiagLog.log(ctx, "outside: punch/discovery session " +
                    "established with ${pc.name} at " +
                    maskHost(it.peer.address?.hostAddress ?: ""))
                return it
            }
            for (target in targets) {
                sessions[target]?.let {
                    if (it.pcId == pc.id) {
                        DiagLog.log(ctx, "outside: punch session established with ${pc.name}")
                        return it
                    }
                    // Same public IP, other PC's session: never
                    // reuse it for this computer; keep knocking.
                    DiagLog.log(ctx, "outside: ignoring session at a ${pc.name} " +
                        "candidate — it belongs to a different paired computer")
                }
            }
            for (target in targets) sendRaw(helloPacket, target)
            Thread.sleep(minOf(500L,
                deadlineRemainingMs(deadline,
                    System.currentTimeMillis())
                    .coerceAtLeast(1L)))
        }
        DiagLog.log(ctx, "outside: punch window ended without a session (${pc.name})")
        return targets.firstNotNullOfOrNull { sessions[it]?.takeIf { s -> s.pcId == pc.id } }
    }

    private fun recvLoop(s: DatagramSocket) {
        val buf = ByteArray(2048)
        while (!s.isClosed) {
            val datagram = DatagramPacket(buf, buf.size)
            try {
                s.receive(datagram)
            } catch (e: Exception) {
                if (s.isClosed) return
                continue
            }
            if (datagram.length > 1200) continue
            val peer = InetSocketAddress(datagram.address, datagram.port)
            val data = buf.copyOf(datagram.length)
            try {
                handle(peer, data)
            } catch (e: Exception) {
                appCtx?.let { DiagLog.log(it,
                    "outside: UDP handler error ${e.javaClass.simpleName}") }
            }
        }
    }

    private fun pcForKeyId(ctx: Context, keyId: ByteArray): Pair<PairedPc, Hs1Keys>? {
        for (pc in Pcs.list(ctx)) {
            val token = Pcs.token(ctx, pc) ?: continue
            val keys = Hs1Keys(token)
            if (keys.keyId.contentEquals(keyId)) return pc to keys
        }
        return null
    }

    private fun handle(peer: InetSocketAddress, data: ByteArray) {
        val ctx = appCtx ?: return
        // STUN binding success response?
        if (data.size >= 20 && data[0] == 0x01.toByte() && data[1] == 0x01.toByte()) {
            val txid = data.copyOfRange(8, 20)
            val waiter = stunWaiters.remove(txid.hex())
            if (waiter != null) {
                waiter.second[0] = Stun.parseMapped(data, txid)
                waiter.first.countDown()
            }
            return
        }
        if (data.size < 21 || !data.copyOf(4).contentEquals(Hs1.MAGIC)) return
        val kind = data[4].toInt()
        val sessionId = data.copyOfRange(5, 13)
        val seq = beInt32(data, 13)
        val fragIdx = beInt16(data, 17)
        val fragCount = beInt16(data, 19)
        val payload = data.copyOfRange(21, data.size)
        when (kind) {
            Hs1.T_HELLO -> handleHello(ctx, peer, payload)
            Hs1.T_ACK -> handleAck(ctx, peer, payload)
            Hs1.T_CONFIRM -> {
                val pending = pendingResp.remove(peer) ?: return
                if (Hs1.parseConfirm(pending.sk, payload, pending.serverNonce)) {
                    establish(ctx, peer, pending.sk, weInitiated = false, pcId = pending.pcId)
                }
            }
            Hs1.T_DATA -> {
                if (seq == 0 || fragCount !in 1..512 || fragIdx >= fragCount) return
                val key = "$peer|${sessionId.hex()}|$seq"
                val entry = reassembly.getOrPut(key) { fragCount to mutableMapOf() }
                synchronized(entry) {
                    entry.second[fragIdx] = payload
                    if (entry.second.size == fragCount) {
                        val ct = (0 until fragCount)
                            .fold(ByteArray(0)) { acc, i -> acc + entry.second[i]!! }
                        reassembly.remove(key)
                        onData(ctx, peer, sessionId, seq, ct)
                    }
                }
            }
        }
    }

    private fun handleHello(ctx: Context, peer: InetSocketAddress, payload: ByteArray) {
        if (payload.size < 24) return
        // Retransmit of a hello we acked: resend the same ack.
        val nonce = payload.copyOfRange(8, 24)
        pendingResp[peer]?.let { pending ->
            if (pending.clientNonce.contentEquals(nonce)) {
                if (System.currentTimeMillis() - pending.lastAckMs >= 400) {
                    pending.lastAckMs = System.currentTimeMillis()
                    sendRaw(pending.ackPacket, peer)
                }
                return
            }
        }
        val (pc, keys) = pcForKeyId(ctx, payload.copyOf(8)) ?: return
        // Desktop punch hello: role desktop, pinned to nothing
        // (it cannot know a phone machine id); key_id + AEAD
        // prove the pairing.
        val (clientNonce, _) = Hs1.parseHello(keys, payload, "", "desktop") ?: return
        val serverNonce = randomBytes(16)
        val ack = Hs1.makeAck(keys, clientNonce, serverNonce, randomBytes(12),
            nowSecs(), "")
        val ackPacket = packet(Hs1.T_ACK, ByteArray(8), 0, 0, 1, ack)
        pendingResp[peer] = PendingResp(
            serverNonce, clientNonce, ackPacket,
            keys.sessionKeys(clientNonce, serverNonce), pc.id,
            System.currentTimeMillis() + 30_000, System.currentTimeMillis(),
        )
        sendRaw(ackPacket, peer)
    }

    private fun handleAck(ctx: Context, peer: InetSocketAddress, payload: ByteArray) {
        // Exact target first; broadcast discovery acks come
        // from the desktop's real address, which was never a
        // knock target — match any live pending hello whose
        // AEAD ack verifies instead.
        val candidates = listOfNotNull(pendingInit[peer]) +
            pendingInit.values.filter {
                System.currentTimeMillis() <= it.expiryMs }
        var matched: PendingInit? = null
        var serverNonce: ByteArray? = null
        var matchedPc: PairedPc? = null
        var matchedKeys: Hs1Keys? = null
        for (pending in candidates.distinct()) {
            if (System.currentTimeMillis() > pending.expiryMs) continue
            val pc = Pcs.list(ctx)
                .firstOrNull { it.id == pending.pcId } ?: continue
            val token = Pcs.token(ctx, pc) ?: continue
            val keys = Hs1Keys(token)
            val parsed = Hs1.parseAck(keys, payload,
                pending.clientNonce, pending.expectMachineId)
                ?: continue
            matched = pending; serverNonce = parsed.first
            matchedPc = pc; matchedKeys = keys
            break
        }
        val pending = matched ?: return
        val pc = matchedPc ?: return
        val keys = matchedKeys ?: return
        val serverNonceValue = serverNonce ?: return
        val sk = keys.sessionKeys(pending.clientNonce, serverNonceValue)
        val confirm = Hs1.makeConfirm(sk, serverNonceValue, nowSecs())
        val confirmPacket = packet(Hs1.T_CONFIRM, sk.sessionId, 0, 0, 1, confirm)
        repeat(3) { sendRaw(confirmPacket, peer) }
        pendingInit.entries.removeAll { it.value == pending }
        establish(ctx, peer, sk, weInitiated = true, pcId = pending.pcId)
    }

    private fun establish(
        ctx: Context, peer: InetSocketAddress, sk: SessionKeys, weInitiated: Boolean,
        pcId: String = "",
    ): UdpHs1Session {
        val session = UdpHs1Session(this, peer, sk, weInitiated, ctx, pcId)
        sessions[peer] = session
        DiagLog.log(ctx, "outside: HS1/UDP session established with " +
            "${peer.address?.hostAddress} (${if (weInitiated) "we knocked" else "desktop knocked"})")
        return session
    }

    private fun onData(
        ctx: Context, peer: InetSocketAddress,
        sessionId: ByteArray, seq: Int, ct: ByteArray,
    ) {
        var session = sessions[peer]?.takeIf { it.sk.sessionId.contentEquals(sessionId) }
        if (session == null) {
            val pending = pendingResp.remove(peer)
            if (pending != null && pending.sk.sessionId.contentEquals(sessionId) &&
                System.currentTimeMillis() < pending.expiryMs) {
                session = establish(ctx, peer, pending.sk, weInitiated = false, pcId = pending.pcId)
            } else {
                return
            }
        }
        session.onData(seq, ct)
    }
}

// ---- STUN (hand-rolled, from the punch socket) ----

object Stun {
    // Reflexive-candidate cache: STUN answers are stable for a
    // NAT mapping's life; 5-minute TTL, invalidated on network
    // change (ReverseChannel.kick). Saves two UDP round trips
    // per punch offer / presence refresh.
    private val cache = TtlCache<String, Pair<InetSocketAddress?, String>>(
        5 * 60_000L)
    fun invalidateCache() { cache.invalidateAll() }
    fun cacheCounters(): String = cache.counters()
    fun query(socket: DatagramSocket, serverHost: String, serverPort: Int): InetSocketAddress? {
        val txid = randomBytes(12)
        val req = ByteArray(20)
        req[0] = 0; req[1] = 1
        req[4] = 0x21; req[5] = 0x12; req[6] = 0xA4.toByte(); req[7] = 0x42
        System.arraycopy(txid, 0, req, 8, 12)
        val server = try {
            InetSocketAddress(DnsCache.resolve(serverHost), serverPort)
        } catch (e: Exception) {
            return null
        }
        // Replies are routed by UdpEndpoint's recv loop (single
        // receiver on the punch socket) via stunWaiters.
        repeat(2) {
            val entry = CountDownLatch(1) to arrayOfNulls<InetSocketAddress>(1)
            UdpEndpoint.stunWaiters[txid.hex()] = entry
            try {
                socket.send(DatagramPacket(req, req.size, server))
            } catch (e: Exception) {
                UdpEndpoint.stunWaiters.remove(txid.hex())
                return null
            }
            if (entry.first.await(900, TimeUnit.MILLISECONDS)) {
                return entry.second[0]
            }
            UdpEndpoint.stunWaiters.remove(txid.hex())
        }
        return null
    }

    fun parseMapped(packet: ByteArray, txid: ByteArray): InetSocketAddress? {
        if (packet.size < 20 || packet[0] != 0x01.toByte() || packet[1] != 0x01.toByte())
            return null
        if (!packet.copyOfRange(8, 20).contentEquals(txid)) return null
        val len = beInt16(packet, 2)
        var i = 20
        val end = minOf(20 + len, packet.size)
        var fallback: InetSocketAddress? = null
        while (i + 4 <= end) {
            val attr = beInt16(packet, i)
            val alen = beInt16(packet, i + 2)
            if (i + 4 + alen > packet.size) return fallback
            val value = packet.copyOfRange(i + 4, i + 4 + alen)
            if ((attr == 0x0020 || attr == 0x0001) && alen >= 8) {
                val family = value[1].toInt()
                var port = beInt16(value, 2)
                if (attr == 0x0020) port = port xor 0x2112
                val addr = when (family) {
                    1 -> {
                        val octets = value.copyOfRange(4, 8)
                        if (attr == 0x0020) {
                            val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
                            for (j in 0..3) octets[j] = (octets[j].toInt() xor cookie[j].toInt()).toByte()
                        }
                        InetSocketAddress(InetAddress.getByAddress(octets), port)
                    }
                    2 -> if (alen >= 20) {
                        val bytes = value.copyOfRange(4, 20)
                        if (attr == 0x0020) {
                            val cookie = byteArrayOf(0x21, 0x12, 0xA4.toByte(), 0x42)
                            for (j in 0..3) bytes[j] = (bytes[j].toInt() xor cookie[j].toInt()).toByte()
                            for (j in 0..11) bytes[4 + j] =
                                (bytes[4 + j].toInt() xor txid[j].toInt()).toByte()
                        }
                        InetSocketAddress(InetAddress.getByAddress(bytes), port)
                    } else null
                    else -> null
                }
                if (attr == 0x0020) return addr
                fallback = addr
            }
            i += 4 + ((alen + 3) and 3.inv())
        }
        return fallback
    }

    /** (srflx, nat flavour) from the punch socket itself, so
     *  the reflexive candidate matches the NAT mapping punch
     *  traffic will use. Two servers: same mapped port = cone,
     *  different = symmetric (punch unlikely; say so). */
    fun srflx(ctx: Context): Pair<InetSocketAddress?, String> {
        cache.get("srflx", System.currentTimeMillis())?.let { return it }
        val socket = UdpEndpoint.ensure(ctx, rebind = true)
        val a = query(socket, "stun.l.google.com", 19302)
        val b = query(socket, "stun.cloudflare.com", 3478)
        val result = when {
            a != null && b != null ->
                a to if (a.port == b.port && a.address == b.address) "cone" else "symmetric"
            a != null -> a to "unknown"
            b != null -> b to "unknown"
            else -> null to "unknown"
        }
        if (result.first != null)
            cache.put("srflx", result, System.currentTimeMillis())
        return result
    }
}

// ---- rendezvous mailbox (ntfy.sh) ----

object Mailbox {
    private const val BASE = "https://ntfy.sh"

    fun publish(topic: String, sealed: String): Boolean =
        publishStatus(topic, sealed)?.let { it in 200..299 } ?: false

    /** Publish, returning the HTTP status (null = network
     *  failure) so relay can tell a 429 rate limit from a dead
     *  network and say so plainly. Topic never logged. */
    fun publishStatus(
        topic: String, sealed: String, timeoutMs: Int = 15_000,
    ): Int? = publishOutcome(topic, sealed, timeoutMs).first

    /** (status, Retry-After seconds) — a 429's own backoff
     *  instruction, honored by relay/presence instead of a
     *  guessed fixed cooldown. Body fully read and no
     *  disconnect(): the connection returns to the keep-alive
     *  pool for the next publish/poll. */
    fun publishOutcome(
        topic: String, sealed: String, timeoutMs: Int = 15_000,
    ): Pair<Int?, Long?> {
        return try {
            val conn = URL("$BASE/$topic").openConnection() as HttpURLConnection
            conn.requestMethod = "POST"
            conn.connectTimeout = minOf(10_000, timeoutMs)
            conn.readTimeout = timeoutMs
            conn.doOutput = true
            conn.outputStream.use { it.write(sealed.toByteArray(Charsets.UTF_8)) }
            val status = conn.responseCode
            val retry = retryAfterSecs(conn)
            try {
                (if (status >= 400) conn.errorStream else conn.inputStream)
                    ?.use { it.readBytes() }
            } catch (e: Exception) { /* pool reuse is best-effort */ }
            status to retry
        } catch (e: Exception) {
            null to null
        }
    }

    /** One poll's messages plus its HTTP status (null =
     *  network failure): an empty list alone cannot tell "no
     *  answer yet" from "ntfy is rate-limiting us" (429), and
     *  relay polling must back off on the latter. */
    class PollOutcome(
        val messages: List<Triple<String, Long, String>>,
        val httpStatus: Int?,
        val retryAfterSecs: Long? = null,
    )

    /** Retry-After in seconds (delta-seconds form; ntfy's
     *  form). Capped by callers, never trusted unbounded. */
    fun retryAfterSecs(conn: HttpURLConnection): Long? =
        conn.getHeaderField("Retry-After")?.trim()?.toLongOrNull()
            ?.takeIf { it in 0..3600 }

    /** Cached messages since a duration ("4h") or message id:
     *  (id, time, sealed). Topic never logged. [timeoutMs] bounds
     *  one poll so a relay attempt can honour its own deadline
     *  instead of paying a full 20 s read inside it. */
    fun poll(
        topic: String, since: String, timeoutMs: Int = 20_000,
    ): List<Triple<String, Long, String>> =
        pollOutcome(topic, since, timeoutMs).messages

    fun pollOutcome(
        topic: String, since: String, timeoutMs: Int = 20_000,
    ): PollOutcome {
        return try {
            val conn = URL("$BASE/$topic/json?poll=1&since=$since")
                .openConnection() as HttpURLConnection
            conn.connectTimeout = minOf(10_000, timeoutMs)
            conn.readTimeout = timeoutMs
            val status = conn.responseCode
            val retry = retryAfterSecs(conn)
            if (status !in 200..299) {
                try { conn.errorStream?.use { it.readBytes() } }
                catch (e: Exception) { /* best-effort pool reuse */ }
                return PollOutcome(emptyList(), status, retry)
            }
            val text = conn.inputStream.bufferedReader(Charsets.UTF_8).use { it.readText() }
            PollOutcome(parseLines(text), status, retry)
        } catch (e: Exception) {
            PollOutcome(emptyList(), null)
        }
    }

    fun parseLines(text: String): List<Triple<String, Long, String>> {
        val out = mutableListOf<Triple<String, Long, String>>()
        for (line in text.lines()) {
            val v = try { JSONObject(line) } catch (e: Exception) { continue }
            if (v.optString("event") != "message") continue
            val id = v.optString("id")
            val msg = v.optString("message")
            if (id.isNotEmpty() && msg.isNotEmpty())
                out += Triple(id, v.optLong("time"), msg)
        }
        return out
    }
}

/** Phone-side candidates for offers: srflx (STUN from the
 *  punch socket), global IPv6, LAN. */
fun phoneCandidates(ctx: Context): Candidates {
    val (srflx, nat) = Stun.srflx(ctx)
    val ipv6 = mutableListOf<String>()
    try {
        for (iface in NetworkInterface.getNetworkInterfaces()) {
            if (!iface.isUp || iface.isLoopback) continue
            // Never offer tunnel-interface addresses as punch
            // candidates: a session to one rides Companion's
            // own VPN, not carrier NAT, and proves nothing
            // about punch. Cellular IPv6 stays — that is real.
            val iname = iface.name.lowercase()
            if (iname.startsWith("tun") || iname.startsWith("ppp") ||
                iname.startsWith("wg")) continue
            for (addr in iface.inetAddresses) {
                if (addr is Inet6Address && !addr.isLinkLocalAddress &&
                    !addr.isLoopbackAddress && !addr.isSiteLocalAddress &&
                    !addr.isAnyLocalAddress) {
                    addr.hostAddress?.substringBefore('%')?.let {
                        if (it !in ipv6) ipv6 += it
                    }
                }
            }
        }
    } catch (e: Exception) { /* candidates are best-effort */ }
    val lan = FindPhone.lanIp()
    return Candidates(
        ipv6 = ipv6.take(4),
        srflxHost = srflx?.address?.hostAddress ?: "",
        srflxPort = srflx?.port ?: 0,
        lanHost = lan ?: "",
        lanPort = UdpEndpoint.ensure(ctx).localPort,
        nat = nat,
    )
}

// ---- the route ladder ----

enum class Rung(val label: String) {
    LAN("LAN"), VPN("VPN"), IPV6("IPv6"), MAPPED("Mapped"),
    PUNCH("Punch"), RELAY("Relay")
}

class RouteFailure(val rung: Rung, message: String) : Exception(message)

object Routes {
    private val lastRoute = ConcurrentHashMap<String, Rung>()
    private val lastRouteAt = ConcurrentHashMap<String, Long>()
    private val rungFailedAt = ConcurrentHashMap<String, Long>()
    // Per-candidate IPv6 failure stamps for the
    // polling throttle (manual/test always try).
    private val ipv6CandidateFailedAt =
        ConcurrentHashMap<String, Long>()
    fun probeCounters(): String = ProbeCounters.counters()
    private val rungCooldownMs = ConcurrentHashMap<String, Long>()
    // Tunnel-down verdict + single-flight probe
    // (2027-01-01): global, not per-PC — the tunnel is
    // one. While fresh, ladder calls skip the VPN wait
    // entirely instead of each serially burning ~2.8 s
    // before Mapped answers. Cleared the moment the
    // tunnel is up; re-probed by one call after TTL.
    @Volatile private var tunnelDownAtMs = 0L
    @Volatile private var tunnelDownReason = ""
    private val tunnelProbeInFlight =
        java.util.concurrent.atomic.AtomicBoolean(false)
    private val tcpSessions = ConcurrentHashMap<String, TcpHs1Session>()
    private val presenceCache = ConcurrentHashMap<String, Pair<Candidates, Long>>()
    private val presenceFetchedAt = ConcurrentHashMap<String, Long>()
    // Per-computer route lock: exclusive for commands/
    // polling/catalog, shared (bounded) only for
    // read-only fleet-log fetches during Copy all logs,
    // so sections can fetch in parallel without ever
    // racing a command or hammering the desktop.
    private val callLocks = ConcurrentHashMap<String,
        java.util.concurrent.locks.ReentrantReadWriteLock>()
    private val parallelReadPermits =
        ConcurrentHashMap<String,
            java.util.concurrent.Semaphore>()
    const val PARALLEL_LOG_READS_PER_PC = 3
    private val parallelReadsTotal =
        java.util.concurrent.atomic.AtomicLong(0)
    private val parallelReadsInFlight =
        java.util.concurrent.atomic.AtomicInteger(0)
    private val parallelReadsMax =
        java.util.concurrent.atomic.AtomicInteger(0)
    fun parallelReadCounters(): String =
        "parallel_log_reads_total=" +
            "${parallelReadsTotal.get()} " +
            "parallel_log_reads_in_flight=" +
            "${parallelReadsInFlight.get()} " +
            "parallel_log_reads_max=" +
            "${parallelReadsMax.get()} " +
            "parallel_log_reads_per_pc_cap=" +
            "$PARALLEL_LOG_READS_PER_PC"

    /** Pure: only fleet app-log GETs may share the
     *  route lock, and only when the caller opted in
     *  (Copy all logs, after the catalog proved the
     *  route). Commands, catalog, stats, identity and
     *  every POST stay exclusive. */
    fun parallelReadOnlyEligible(
        method: String, path: String,
        optedIn: Boolean): Boolean =
        optedIn && method == "GET" &&
            path.startsWith("/power/logs?app=")
    // Last successful relay /power/stats per PC (atMs to body):
    // relay rides ntfy, so 1-second stats polling must not
    // publish a sealed frame every tick. Commands and find
    // requests are never throttled — only stats.
    private val relayStatsCache = ConcurrentHashMap<String, Pair<Long, JSONObject>>()
    // Full-ladder-failure backoff per computer (asleep/off):
    // polling skips the network entirely inside the window and
    // replays the last failure; manual work never waits.
    private val ladderBackoff = ConcurrentHashMap<String, LadderBackoff>()
    // Open route outage per computer (first full-ladder
    // failure + count), closed by the next proven route so
    // recovery logs its duration instead of silence when
    // the same rung answers again.
    private val routeOutage = ConcurrentHashMap<String, Pair<Long, Int>>()
    @Volatile private var lastLanSuccessMs = 0L
    @Volatile private var lastLanPcName: String? = null
    @Volatile private var lastMappedSuccessMs = 0L
    // Change-only route/reverse logging + 5-minute summaries.
    val logThrottle = LogThrottle()
    // Desktops that advertised relay compression (presence /
    // status caps). Absent = plain frames only, forever safe.
    private val relayZPeers = ConcurrentHashMap<String, Boolean>()

    fun backoffFor(pcId: String): LadderBackoff =
        ladderBackoff.getOrPut(pcId) { LadderBackoff() }

    /** Instant backoff reset: foreground, pull-to-refresh,
     *  wake press, network change, fresh presence, test routes. */
    fun resetBackoff(pcId: String? = null, why: String = "") {
        if (pcId != null) ladderBackoff[pcId]?.reset()
        else ladderBackoff.values.forEach { it.reset() }
    }

    fun lastLanSuccessMs(): Long = lastLanSuccessMs
    fun lastMappedSuccessMs(): Long = lastMappedSuccessMs

    /** Where the phone is, for ladder decisions/logs:
     *  home Wi-Fi needs fresh LAN proof, not just an
     *  association (foreign Wi-Fi looks identical). */
    /** Hashed Wi-Fi gateway fingerprint (never the raw
     *  address in logs/store): recorded on LAN success,
     *  matched later to prove "this Wi-Fi is home" even
     *  after proof expiry or app restart. */
    fun gatewayHash(ctx: Context): String? = try {
        val wifi = ctx.applicationContext.getSystemService(
            android.content.Context.WIFI_SERVICE)
            as android.net.wifi.WifiManager
        @Suppress("DEPRECATION")
        val gw = wifi.dhcpInfo?.gateway ?: 0
        if (gw == 0) null else java.security.MessageDigest
            .getInstance("SHA-256")
            .digest("gw:$gw".toByteArray())
            .joinToString("") { "%02x".format(it) }.take(12)
    } catch (e: Exception) { null }

    fun networkClass(ctx: Context): NetworkClass {
        val kinds = OpenVpn.networkKinds(ctx)
        val gw = gatewayHash(ctx)
        val stored = Store(ctx).get("home_gateway_hash")
        val match = gw != null && stored != null && gw == stored
        val cls = classifyNetwork(
            wifi = "wifi" in kinds,
            cellular = "cellular" in kinds,
            ethernet = "ethernet" in kinds,
            lastLanSuccessMs = lastLanSuccessMs,
            nowMs = System.currentTimeMillis(),
            gatewayMatch = match)
        logThrottled(ctx, "netclass",
            "routes: network_class=${cls.label} evidence=" +
            "kinds=${kinds.joinToString("+")} " +
            "gateway_match=$match " +
            "gateway_known=${stored != null} " +
            "lan_proof_age_s=" +
            "${HomeProof.ageSecs(lastLanSuccessMs, System.currentTimeMillis())}")
        return cls
    }
    fun peerSupportsRelayZ(pcId: String): Boolean =
        relayZPeers[pcId] == true

    fun noteCaps(pcId: String, body: JSONObject?) {
        val caps = body?.optJSONArray("caps") ?: return
        for (i in 0 until caps.length()) {
            if (caps.optString(i) == RelayCodec.CAPABILITY)
                relayZPeers[pcId] = true
        }
    }

    /** Log through the change-only throttle; summaries flush
     *  opportunistically from ladder calls (no extra timer). */
    fun logThrottled(ctx: Context, key: String, message: String) {
        if (logThrottle.shouldLog(key, message, System.currentTimeMillis()))
            DiagLog.log(ctx, message)
        logThrottle.summaries(System.currentTimeMillis())
            .forEach { DiagLog.log(ctx, "log-summary: $it") }
    }

    fun lastRouteLabel(pcId: String): String? = lastRoute[pcId]?.label

    /** Seconds since any route last proved this computer
     *  reachable (in-memory, else the persisted proven
     *  route stamp), or null when never proven. */
    fun proofAgeSecs(ctx: Context, pcId: String): Long? {
        val at = lastRouteAt[pcId] ?: Store(ctx)
            .get("last_route_$pcId")?.split("|")
            ?.getOrNull(1)?.toLongOrNull() ?: return null
        return ((System.currentTimeMillis() - at) / 1000)
            .coerceAtLeast(0)
    }

    /** Plain-words failure reason for the UI. Raw socket
     *  messages carry public IPs and ports and mean nothing to
     *  read; diagnostics keep the exception class only. */
    private fun plainReason(e: Exception): String {
        val msg = (e.message ?: "").lowercase()
        return when {
            e is java.net.ConnectException || "econnrefused" in msg ||
                "connection refused" in msg -> "connection refused"
            e is java.net.SocketTimeoutException || "timed out" in msg ||
                "timeout" in msg -> "timed out"
            e is java.net.UnknownHostException -> "address did not resolve"
            e is java.net.NoRouteToHostException -> "no route to that address"
            else -> e.javaClass.simpleName
        }
    }

    private fun clearCooldown(pcId: String, rung: Rung) {
        rungFailedAt.remove("$pcId|$rung")
        rungCooldownMs.remove("$pcId|$rung")
    }

    /** The tunnel being up invalidates every earlier VPN-rung
     *  failure (they were recorded while it was still
     *  connecting). Without this, 1-second polling skipped the
     *  working VPN rung for the 60 s cooldown and stats stayed
     *  stale behind a successful Test routes. */
    private fun clearVpnCooldownsIfTunnelUp(ctx: Context) {
        if (OpenVpn.snapshot(ctx).connected) {
            tunnelDownAtMs = 0L
            tunnelDownReason = ""
            rungFailedAt.keys
                .filter { it.endsWith("|${Rung.VPN}") }
                .forEach {
                    rungFailedAt.remove(it)
                    rungCooldownMs.remove(it)
                }
        }
    }

    private fun noteRoute(ctx: Context, pc: PairedPc, rung: Rung) {
        val previous = lastRoute.put(pc.id, rung)
        lastRouteAt[pc.id] = System.currentTimeMillis()
        // Persist the proven route: after an app restart the
        // ladder otherwise re-pays every dead rung before
        // the one that worked minutes ago.
        if (previous != rung)
            Store(ctx).put("last_route_${pc.id}",
                "${rung.label}|${System.currentTimeMillis()}")
        if (rung == Rung.LAN) {
            lastLanSuccessMs = System.currentTimeMillis()
            lastLanPcName = pc.name
            // Record this Wi-Fi's gateway as "home" so a
            // later proof expiry/restart still classifies
            // home-wifi instead of foreign.
            gatewayHash(ctx)?.let {
                Store(ctx).put("home_gateway_hash", it) }
            OpenVpn.homeProofSucceeded(ctx, pc.name, "lan")
        }
        if (rung == Rung.MAPPED) {
            // Mapped answering while on Wi-Fi is home proof
            // too (hairpin): OpenVpn gates on Wi-Fi, since
            // mapped from cellular is just the away route.
            lastMappedSuccessMs = System.currentTimeMillis()
            OpenVpn.homeProofSucceeded(ctx, pc.name, "mapped")
        }
        // Any proven route ends the asleep backoff instantly.
        ladderBackoff[pc.id]?.reset()
        val outage = routeOutage.remove(pc.id)
        val recovered = RouteOutage.recoveredLine(
            pc.name, rung.label, outage?.first,
            outage?.second ?: 0, System.currentTimeMillis())
        if (recovered != null) DiagLog.log(ctx, recovered)
        else if (previous != rung)
            DiagLog.log(ctx, "routes: ${pc.name} now reached via ${rung.label}")
    }

    /** Cache desktop candidates learned over an authenticated
     *  contact (status/identity/register/stats response). This
     *  is what lets the reverse channel find BOSS MAC / the
     *  server from 5G without a mailbox presence publish —
     *  ntfy 429s starved presence while mapped HS1 worked. */
    fun cacheCandidates(ctx: Context, pc: PairedPc, body: JSONObject?) {
        noteCaps(pc.id, body)
        val candJson = body?.optJSONObject("outside")
            ?.optJSONObject("candidates") ?: return
        val cand = Candidates.fromJson(candJson)
        if (cand.mappedHost.isEmpty() && cand.ipv6.isEmpty() &&
            cand.lanHost.isEmpty()) return
        val prev = presenceCache[pc.id]?.first
        val ts = nowSecs()
        presenceCache[pc.id] = cand to ts
        Store(ctx).put("presence_${pc.id}", JSONObject()
            .put("candidates", cand.toJson()).put("ts", ts).toString())
        if (prev == null || prev.mappedHost != cand.mappedHost ||
            prev.mappedPort != cand.mappedPort || prev.ipv6 != cand.ipv6 ||
            prev.lanHost != cand.lanHost)
            DiagLog.log(ctx, "routes: cached outside candidates for " +
                "${pc.name} from direct contact (lan=" +
                "${maskHost(cand.lanHost)} mapped=" +
                "${maskHost(cand.mappedHost)}:${cand.mappedPort} " +
                "ipv6=${cand.ipv6.size})")
        // Authenticated contact just proved this desktop's
        // current LAN address. Adopt it as the paired
        // address: a DHCP move otherwise strands the LAN
        // rung on the stale paired IP forever while the
        // awake desktop answers mapped/punch (2026-12-30).
        if (cand.lanHost.isNotEmpty() && cand.lanHost != pc.host &&
            isPrivateHost(cand.lanHost)) {
            Pcs.adoptHost(ctx, pc, cand.lanHost,
                if (cand.lanPort in 1..65535) cand.lanPort else pc.port)
        }
    }

    private fun persistedPresence(ctx: Context, pc: PairedPc):
            Pair<Candidates, Long>? {
        presenceCache[pc.id]?.let { return it }
        val raw = Store(ctx).get("presence_${pc.id}") ?: return null
        return try {
            val o = JSONObject(raw)
            val cand = Candidates.fromJson(o.optJSONObject("candidates"))
            val ts = o.optLong("ts")
            presenceCache[pc.id] = cand to ts
            cand to ts
        } catch (e: Exception) { null }
    }

    /** Desktop presence (candidates), cached. Persisted/direct-
     *  contact candidates return immediately; the mailbox is
     *  only polled when nothing is cached, it is forced, or the
     *  cache is over 1 hour old. Returns candidates + ts. */
    fun presence(ctx: Context, pc: PairedPc, force: Boolean = false,
                 maxWaitMs: Int = 5_000): Pair<Candidates, Long>? {
        val token = Pcs.token(ctx, pc) ?: return null
        val now = System.currentTimeMillis()
        val fetched = presenceFetchedAt[pc.id] ?: 0
        val cached = persistedPresence(ctx, pc)
        if (!force && cached != null &&
            (cached.first.mappedHost.isNotEmpty() ||
             cached.first.ipv6.isNotEmpty() ||
             cached.first.lanHost.isNotEmpty()) &&
            // 1 h trust (was 8 h): a mapped/LAN candidate
            // that old can point at a previous DHCP lease;
            // the mailbox poll is throttled to 10 min below.
            nowSecs() - cached.second < 3600) {
            ProbeCounters.presenceCacheHits
                .incrementAndGet()
            return cached
        }
        if (!force && now - fetched < 10 * 60_000) {
            ProbeCounters.presenceThrottled
                .incrementAndGet()
            if (cached != null) {
                ProbeCounters.presenceCacheHits
                    .incrementAndGet()
                return cached
            }
            if (fetched != 0L) return null
        }
        val mailboxWait = MailboxBackoff
            .remainingMs(now)
        if (mailboxWait > 0 && !force) {
            logThrottled(ctx, "mailbox-gate-${pc.id}",
                "routes: presence poll for ${pc.name} " +
                    "skipped — mailbox rate-limited, " +
                    "backoff ${mailboxWait / 1000}s left " +
                    "(not burning an attempt)")
            return cached ?: presenceCache[pc.id]
        }
        presenceFetchedAt[pc.id] = now
        ProbeCounters.presenceMailboxPolls
            .incrementAndGet()
        val keys = Hs1Keys(token)
        // Desktop presence heartbeat is 6 h (change-driven
        // otherwise); look back 12 h so a heartbeat is never
        // missed, and a cached copy is trusted for 1 h above.
        val outcome = Mailbox.pollOutcome(keys.topic(toDesktop = false), "12h",
            maxWaitMs.coerceIn(1_000, 20_000))
        if (outcome.httpStatus == 429) {
            // Honor Retry-After (capped 15 min) before polling
            // presence again; cached candidates keep working.
            val waitMs = minOf(15 * 60_000L,
                maxOf(60_000L, (outcome.retryAfterSecs ?: 300) * 1000))
            presenceFetchedAt[pc.id] =
                now + waitMs - 10 * 60_000L
            val gateMs = MailboxBackoff.note429(
                System.currentTimeMillis(),
                outcome.retryAfterSecs)
            DiagLog.log(ctx,
                "routes: mailbox rate-limited (HTTP 429) " +
                    "presence ${pc.name}; global mailbox " +
                    "backoff ${gateMs / 1000}s " +
                    "strikes=${MailboxBackoff.strikes} " +
                    "retry_after=${outcome.retryAfterSecs}")
        }
        val messages = outcome.messages
        var best: Pair<Candidates, Long>? = null
        for ((_, _, sealed) in messages) {
            val v = Hs1.openMailbox(keys, sealed) ?: continue
            if (v.optString("kind") != "presence") continue
            val mid = v.optString("machine_id")
            if (mid.isNotEmpty() && pc.machineId.isNotEmpty() && mid != pc.machineId) {
                DiagLog.log(ctx, "routes: presence for ${pc.name} named a " +
                    "different machine — ignoring crossed presence")
                continue
            }
            if (mid.isNotEmpty() && pc.machineId.isEmpty() &&
                Pcs.list(ctx).any { it.id != pc.id && it.machineId == mid }) {
                DiagLog.log(ctx, "routes: presence for ${pc.name} actually " +
                    "belongs to another paired computer — ignoring")
                continue
            }
            noteCaps(pc.id, v)
            val ts = v.optLong("ts")
            if (best == null || ts > best.second)
                best = Candidates.fromJson(v.optJSONObject("candidates")) to ts
        }
        if (best != null) {
            // Fresh presence = the desktop is awake: any asleep
            // backoff for it ends now.
            if (nowSecs() - best.second < 600)
                ladderBackoff[pc.id]?.reset()
            presenceCache[pc.id] = best
            Store(ctx).put("presence_${pc.id}", JSONObject()
                .put("candidates", best.first.toJson()).put("ts", best.second).toString())
            DiagLog.log(ctx, "routes: presence for ${pc.name} " +
                "age=${nowSecs() - best.second}s " +
                "(ipv6=${best.first.ipv6.size} lan=${maskHost(best.first.lanHost)} " +
                "mapped=${maskHost(best.first.mappedHost)}:${best.first.mappedPort} " +
                "srflx=${best.first.srflxHost.isNotEmpty()} nat=${best.first.nat})")
        } else {
            DiagLog.log(ctx, "routes: no presence in mailbox for ${pc.name} " +
                "(desktop off or asleep)")
        }
        return best ?: presenceCache[pc.id]
    }

    private fun isPrivateHost(host: String): Boolean {
        return try {
            val addr = InetAddress.getByName(host)
            addr.isLoopbackAddress || addr.isSiteLocalAddress || addr.isLinkLocalAddress
        } catch (e: Exception) {
            false
        }
    }

    /** One rung attempt. Throws RouteFailure with a plain
     *  reason, or ApiException for definitive answers (401). */
    private fun attempt(
        ctx: Context, pc: PairedPc, token: String, rung: Rung,
        method: String, path: String, body: JSONObject?,
        requestId: String, timeoutMs: Int, explicitTest: Boolean = false,
        urgency: RouteUrgency = RouteUrgency.MANUAL,
        networkClass: NetworkClass = NetworkClass.UNKNOWN,
    ): JSONObject {
        // One deadline for the whole rung: sub-steps
        // (targets, discovery, presence, publish, TCP,
        // UDP, request) share timeoutMs instead of each
        // taking it in full. Explicit Test routes keep
        // its longer per-rung windows.
        val attemptStartMs = System.currentTimeMillis()
        val attemptDeadlineMs = attemptStartMs +
            if (explicitTest) timeoutMs + 15_000L
            else timeoutMs.toLong()
        fun remainingMs(): Long =
            attemptDeadlineMs - System.currentTimeMillis()
        when (rung) {
            Rung.LAN -> {
                // Paired address, then the desktop-advertised
                // LAN candidate (cached presence, no mailbox
                // wait on this rung) when it differs: DHCP
                // moves strand the paired address while the
                // desktop is awake (2026-12-30).
                val advertised = persistedPresence(ctx, pc)
                    ?.first?.lanHost ?: ""
                val targets = (lanTargets(pc.host, advertised) +
                    listOf(pc.fallbackHost))
                    .filter { it.isNotEmpty() && isPrivateHost(it) }
                    .distinct()
                if (targets.isEmpty()) {
                    // No known LAN address: do NOT throw
                    // here. Broadcast discovery below finds
                    // the desktop by identity (machine-
                    // pinned HS1 ack) and adopts its real
                    // LAN address. Throwing stranded an
                    // awake desktop at home (2027-01-01).
                    logThrottled(ctx, "lan-noaddr-${pc.id}",
                        "routes: ${pc.name} no known LAN " +
                            "address (paired=" +
                            "${maskHost(pc.host)} advertised=" +
                            "${maskHost(advertised)} " +
                            "fallback=" +
                            "${maskHost(pc.fallbackHost)}); " +
                            "discovery by identity")
                }
                if (advertised.isNotEmpty() && advertised != pc.host)
                    logThrottled(ctx, "lan-adv-${pc.id}",
                        "routes: ${pc.name} advertised LAN " +
                            "${maskHost(advertised)} differs from " +
                            "paired ${maskHost(pc.host)}; trying both")
                var lastErr: Exception? = null
                // Hard LAN deadline: known-address
                // connects, the GET retry inside
                // Http.request, broadcast discovery and
                // the HS1 request after it all share
                // attemptDeadlineMs. Discovery keeps a
                // reserved slice on manual/test calls so
                // a hanging connect cannot starve it —
                // and nothing floors itself past the
                // deadline (field 2026-12-31:
                // cap_ms=4200 actual_ms=9478, ladder
                // budget 9000 exhausted, Apps 23 s).
                val manualOrTest = explicitTest ||
                    urgency == RouteUrgency.MANUAL
                // Discovery decision first: no reserve
                // is held for a broadcast that will not
                // run (away / dead-not-moved).
                val presenceAgeSecs = persistedPresence(ctx, pc)
                    ?.let { nowSecs() - it.second }
                val (discoveryWanted, discoveryReason) =
                    if (explicitTest)
                        true to "explicit-test"
                    else lanDiscoveryDecision(
                        networkClass, pc.host, advertised,
                        presenceAgeSecs,
                        pairedIsLan = isPrivateHost(pc.host) ||
                            isPrivateHost(pc.fallbackHost),
                        advertisedIsLan =
                            advertised.isNotEmpty() &&
                                isPrivateHost(advertised))
                val discoveryReserve =
                    lanDiscoveryReserveMs(
                        timeoutMs.toLong(),
                        manualOrTest && discoveryWanted)
                // Known connects cap at the rung timeout
                // even on explicit Test routes (whose
                // attempt window is longer for
                // discovery); discovery may use the rest.
                val knownDeadlineMs = minOf(
                    attemptDeadlineMs,
                    attemptStartMs + timeoutMs) -
                    discoveryReserve
                val knownStartMs =
                    System.currentTimeMillis()
                var discoveryMs = 0L
                var discoveryRan = false
                for ((index, host) in targets.withIndex()) {
                    val leftKnown = deadlineRemainingMs(
                        knownDeadlineMs,
                        System.currentTimeMillis())
                    if (leftKnown < 300) break
                    // Targets share the known-address
                    // phase; later targets keep a slice.
                    val perTarget = subBudgetMs(leftKnown,
                        (targets.size - index - 1) * 600L,
                        if (targets.size > 1 && index == 0)
                            1_500L else leftKnown)
                    if (perTarget < 200) break
                    val urlHost = if (host.contains(':')) "[$host]" else host
                    try {
                        val r = Http.request(method,
                            "http://$urlHost:${pc.port}$path",
                            headers = mapOf(
                                "Authorization" to "Bearer $token",
                                "X-Homestead-Request-Id" to requestId,
                                "X-Homestead-Peer" to Power.peerHeader(),
                                "Content-Type" to "application/json",
                            ),
                            body = body?.toString(),
                            timeoutMs = perTarget.toInt(),
                            deadlineMs = minOf(
                                knownDeadlineMs,
                                System.currentTimeMillis() +
                                    perTarget))
                        if (host != pc.host) {
                            DiagLog.log(ctx, "routes: ${pc.name} LAN " +
                                "answered at advertised " +
                                "${maskHost(host)} (paired " +
                                "${maskHost(pc.host)} stale)")
                            Pcs.adoptHost(ctx, pc, host, pc.port)
                        }
                        return httpResult(pc, r)
                    } catch (e: ApiException) {
                        throw e // definitive answer (401 etc.)
                    } catch (e: Exception) {
                        lastErr = e
                    }
                }
                val knownMs = System.currentTimeMillis() -
                    knownStartMs
                // Broadcast discovery: every known
                // address failed, so knock on the subnet
                // broadcast — the desktop answers from
                // wherever DHCP put it. Authenticated HS1
                // hello, machine-pinned; only this desktop
                // can ack. Runs inside the reserved slice
                // (or whatever a fast refusal left), never
                // past the rung deadline.
                val phoneLan = FindPhone.lanIp()
                val discoveryLeft = remainingMs()
                if (!discoveryWanted)
                    logThrottled(ctx,
                        "lan-discovery-skip-${pc.id}",
                        "routes: ${pc.name} LAN discovery " +
                            "skipped reason=$discoveryReason " +
                            "network_class=" +
                            "${networkClass.label} " +
                            "presence_age_s=" +
                            "${presenceAgeSecs ?: "none"}")
                if (discoveryWanted && discoveryLeft >= 700) {
                    val bTargets = broadcastTargets(phoneLan ?: "")
                        .map { InetSocketAddress(
                            InetAddress.getByName(it), pc.port) }
                    if (bTargets.isNotEmpty()) {
                        discoveryRan = true
                        val discoveryStartMs =
                            System.currentTimeMillis()
                        DiagLog.log(ctx, "routes: ${pc.name} LAN " +
                            "discovery broadcast " +
                            "(known addresses failed; phone_lan=" +
                            "${maskHost(phoneLan ?: "")} " +
                            "cap_ms=$timeoutMs " +
                            "known_ms=$knownMs " +
                            "discovery_left_ms=" +
                            "$discoveryLeft)")
                        // Reserve 400 ms for the HS1
                        // request after discovery answers;
                        // the punch itself is deadline-
                        // capped, no floor past it.
                        val punchBudget = subBudgetMs(
                            remainingMs(), 400, 4_000)
                        val session = if (punchBudget < 200)
                            null else UdpEndpoint.punch(
                            ctx, pc, token, bTargets,
                            punchBudget,
                            deadlineMs = attemptDeadlineMs -
                                400)
                        discoveryMs =
                            System.currentTimeMillis() -
                                discoveryStartMs
                        if (session != null) {
                            val foundHost = session.peer.address
                                ?.hostAddress ?: ""
                            DiagLog.log(ctx, "routes: ${pc.name} " +
                                "found by broadcast discovery at " +
                                maskHost(foundHost))
                            if (foundHost.isNotEmpty())
                                Pcs.adoptHost(ctx, pc, foundHost,
                                    pc.port)
                            return hs1Request(pc, session, method,
                                path, body, requestId,
                                remainingMs().toInt()
                                    .coerceAtLeast(1))
                        }
                        DiagLog.log(ctx, "routes: ${pc.name} LAN " +
                            "discovery broadcast unanswered")
                    }
                }
                OpenVpn.lanProbeFailed(ctx, pc.id, pc.name)
                logThrottled(ctx, "lan-cap-${pc.id}",
                    "routes: ${pc.name} LAN failed " +
                        "cap_ms=$timeoutMs actual_ms=" +
                        "${System.currentTimeMillis() - attemptStartMs} " +
                        "known_ms=$knownMs " +
                        "discovery_ms=$discoveryMs " +
                        "discovery_ran=$discoveryRan " +
                        "targets=${targets.size}")
                throw RouteFailure(rung,
                    "LAN unreachable (${lastErr?.javaClass?.simpleName ?: "no known LAN address, discovery unanswered"}" +
                        (if (targets.size > 1)
                            ", paired+advertised tried" else "") +
                        (if (!discoveryWanted)
                            "; discovery skipped " +
                                "($discoveryReason)" else "") +
                        ")")
            }
            Rung.VPN -> {
                // The tunnel makes the paired LAN address routable
                // from anywhere, so this rung is the LAN request
                // again once the tunnel is up. Only Companion's own
                // traffic enters the tunnel (per-app allow-list).
                OpenVpn.ensureConnected(
                    ctx,
                    // Reserve time for the HTTP request
                    // after the tunnel comes up.
                    waitMs = if (explicitTest) 25_000
                        else subBudgetMs(remainingMs(),
                            1_500, timeoutMs.toLong()),
                    explicitTest = explicitTest,
                )?.let { throw RouteFailure(rung, it) }
                if (!isPrivateHost(pc.host))
                    throw RouteFailure(rung, "paired address is not a LAN address")
                val urlHost = if (pc.host.contains(':')) "[${pc.host}]" else pc.host
                val r = try {
                    Http.request(method, "http://$urlHost:${pc.port}$path",
                        headers = mapOf(
                            "Authorization" to "Bearer $token",
                            "X-Homestead-Request-Id" to requestId,
                            "X-Homestead-Peer" to Power.peerHeader(),
                            "Content-Type" to "application/json",
                        ),
                        body = body?.toString(),
                            timeoutMs = minOf(
                                remainingMs().toInt()
                                    .coerceAtLeast(1),
                                5000),
                            deadlineMs = attemptDeadlineMs)
                } catch (e: Exception) {
                    throw RouteFailure(rung,
                        "tunnel is up but ${pc.name} did not answer at its LAN address (${e.javaClass.simpleName})")
                }
                return httpResult(pc, r)
            }
            Rung.IPV6 -> {
                ProbeCounters.ipv6RungAttempts
                    .incrementAndGet()
                // Known candidates need no mailbox poll:
                // persisted presence only. Presence is
                // polled (throttled/cached inside) only
                // when no IPv6 candidate is known at all.
                val known = (pc.ipv6 +
                    (persistedPresence(ctx, pc)
                        ?.first?.ipv6 ?: emptyList()))
                    .distinct()
                val candidates = if (known.isNotEmpty())
                    known
                else (presence(ctx, pc)?.first?.ipv6
                    ?: emptyList()).distinct()
                if (candidates.isEmpty()) {
                    ProbeCounters.ipv6Failures
                        .incrementAndGet()
                    throw RouteFailure(rung, "no IPv6 address known for this computer")
                }
                val manualOrTest = explicitTest ||
                    urgency == RouteUrgency.MANUAL
                var last: Exception? = null
                var tried = 0
                for ((index, host) in
                        candidates.withIndex()) {
                    if (!ipv6CandidateDue(
                            ipv6CandidateFailedAt[
                                "${pc.id}|$host"] ?: 0L,
                            System.currentTimeMillis(),
                            manualOrTest)) {
                        ProbeCounters
                            .ipv6CandidateThrottled
                            .incrementAndGet()
                        continue
                    }
                    val left = remainingMs()
                    if (left < 400 && index > 0) break
                    // Candidates share the rung budget;
                    // later candidates keep a slice.
                    val share = subBudgetMs(left,
                        (candidates.size - index - 1) *
                            800L, left)
                        .coerceAtLeast(400)
                    tried++
                    ProbeCounters.ipv6CandidateAttempts
                        .incrementAndGet()
                    try {
                        val result = hs1Tcp(ctx, pc, token,
                            host, pc.port, method, path,
                            body, requestId, share.toInt())
                        ipv6CandidateFailedAt.remove(
                            "${pc.id}|$host")
                        ProbeCounters.ipv6Successes
                            .incrementAndGet()
                        return result
                    } catch (e: ApiException) {
                        ipv6CandidateFailedAt[
                            "${pc.id}|$host"] =
                            System.currentTimeMillis()
                        if (e.message?.contains("refused the") == true) throw e
                        last = e
                    } catch (e: Exception) {
                        ipv6CandidateFailedAt[
                            "${pc.id}|$host"] =
                            System.currentTimeMillis()
                        last = e
                    }
                }
                ProbeCounters.ipv6Failures
                    .incrementAndGet()
                throw RouteFailure(rung,
                    if (tried == 0)
                        "IPv6 candidates throttled after " +
                            "recent failures (polling)"
                    else "IPv6 did not answer (${last?.let { plainReason(it) } ?: "unreachable"})")
            }
            Rung.MAPPED -> {
                val presence = presence(ctx, pc,
                    maxWaitMs = subBudgetMs(remainingMs(),
                        1_500, 5_000).toInt()
                        .coerceAtLeast(400))
                    ?: throw RouteFailure(rung,
                        "no presence from the desktop (off or asleep)")
                val cand = presence.first
                logThrottled(ctx, "mapped-src-${pc.id}",
                    "routes: decision ${pc.name} mapped " +
                        "source=presence age=" +
                        "${nowSecs() - presence.second}s " +
                        "endpoint=${maskHost(cand.mappedHost)}:" +
                        "${cand.mappedPort} stale=" +
                        "${nowSecs() - presence.second > 3600}")
                if (cand.mappedHost.isEmpty())
                    throw RouteFailure(rung,
                        "router did not map a port" +
                            if (cand.mappingError.isNotEmpty())
                                " — ${cand.mappingError.take(180)}"
                            else " (UPnP/PCP/NAT-PMP unavailable or off)")
                try {
                    // TCP gets half of what is left so a
                    // hanging TCP still leaves UDP a real
                    // window inside the same rung budget.
                    return hs1Tcp(ctx, pc, token, cand.mappedHost, cand.mappedPort,
                        method, path, body, requestId,
                        subBudgetMs(remainingMs(), 800,
                            maxOf(800L, remainingMs() / 2))
                            .toInt())
                } catch (e: Exception) {
                    if (e is ApiException && e.message?.contains("refused the") == true)
                        throw e
                    DiagLog.log(ctx, "routes: ${pc.name} mapped TCP " +
                        "failed (${e.javaClass.simpleName}); trying mapped UDP")
                    // TCP mapped failed; try mapped UDP.
                    val udpPort = if (cand.mappedUdpPort != 0)
                        cand.mappedUdpPort else cand.mappedPort
                    val target = InetSocketAddress(
                        DnsCache.resolve(cand.mappedHost), udpPort)
                    val session = UdpEndpoint.punch(ctx, pc, token,
                        listOf(target),
                        subBudgetMs(remainingMs(), 600,
                            8_000).coerceAtLeast(400))
                    if (session == null) {
                        // Stale presence + dead mapped
                        // endpoint: the endpoint may have
                        // moved (lease renewal, router
                        // reboot). Drop the fetch throttle
                        // so the next ladder refreshes
                        // presence from the mailbox
                        // instead of re-dialing a corpse
                        // for 10 min (2027-01-01: 2.8 h
                        // old presence, mapped silent).
                        val ageSecs = nowSecs() - presence.second
                        val stale = ageSecs > 3_600
                        if (stale) {
                            presenceFetchedAt.remove(pc.id)
                            DiagLog.log(ctx,
                                "routes: ${pc.name} mapped " +
                                    "failed on stale-presence " +
                                    "age=${ageSecs}s; presence " +
                                    "refresh unthrottled for " +
                                    "next ladder")
                        }
                        throw RouteFailure(rung,
                            "mapped port ${plainReason(e)} — the router " +
                                "mapping exists but nothing answered; check " +
                                "outside access on the desktop" +
                                if (stale)
                                    " (stale-presence age=${ageSecs}s)"
                                else "")
                    }
                    return hs1Request(pc, session, method, path, body, requestId,
                        remainingMs().toInt().coerceAtLeast(400))
                }
            }
            Rung.PUNCH -> {
                val presence = presence(ctx, pc,
                    maxWaitMs = subBudgetMs(remainingMs(),
                        1_500, 5_000).toInt()
                        .coerceAtLeast(400))
                    ?: throw RouteFailure(rung,
                        "no presence from the desktop (off or asleep)")
                val cand = presence.first
                if (cand.srflxHost.isEmpty() && cand.mappedHost.isEmpty())
                    throw RouteFailure(rung,
                        "desktop published no punch candidate (STUN and mapping both failed there)")
                // Offer first (desktop knocks back), then knock.
                val keys = Hs1Keys(token)
                val phoneCand = phoneCandidates(ctx)
                val offer = JSONObject()
                    .put("kind", "offer").put("v", 1).put("ts", nowSecs())
                    .put("id", UUID.randomUUID().toString())
                    .put("purpose", "punch")
                    .put("machine_id", pc.machineId)
                    .put("candidates", phoneCand.toJson())
                // Bounded publish (was the 15 s default inside
                // a 4-8 s rung) with the HTTP status named:
                // a 429 here is ntfy rate-limiting, not NAT.
                val (pubStatus, pubRetry) = Mailbox.publishOutcome(
                    keys.topic(toDesktop = true),
                    Hs1.sealMailbox(keys, offer, Hs1.OFFER_PAD),
                    subBudgetMs(remainingMs(), 1_000,
                        5_000).toInt().coerceAtLeast(400))
                if (pubStatus == null || pubStatus !in 200..299) {
                    DiagLog.log(ctx, "routes: punch offer for " +
                        "${pc.name} mailbox publish failed " +
                        "status=${pubStatus ?: "network"}" +
                        (pubRetry?.let { " retry_after=${it}s" } ?: ""))
                    throw RouteFailure(rung, when (pubStatus) {
                        429 -> "punch offer mailbox rate-limited " +
                            "(HTTP 429) retry_after=${pubRetry ?: 0}s; " +
                            "desktop never got the knock"
                        null -> "could not reach the rendezvous mailbox"
                        else -> "punch offer mailbox publish failed " +
                            "(HTTP $pubStatus)"
                    })
                }
                val targets = (cand.udpTargets(pc.port) + listOfNotNull(
                    try {
                        InetSocketAddress(InetAddress.getByName(pc.host), pc.port)
                    } catch (e: Exception) { null }
                )).distinct()
                DiagLog.log(ctx, "routes: punch for ${pc.name} " +
                    "(presence age ${(nowSecs() - presence.second) / 60}m, " +
                    "srflx=${cand.srflxHost.isNotEmpty()} mapped=${cand.mappedHost.isNotEmpty()} " +
                    "lan=${cand.lanHost.isNotEmpty()} nat=${cand.nat})")
                // Explicit tests get the full window; background
                // polling must not block stats for 12 s a tick.
                val budget = if (explicitTest) 12_000L
                    else subBudgetMs(remainingMs(), 600,
                        8_000).coerceAtLeast(400)
                val session = UdpEndpoint.punch(ctx, pc, token, targets, budget)
                    ?: throw RouteFailure(rung, when {
                        cand.nat == "symmetric" ->
                            "hole-punch failed — the desktop network uses symmetric NAT, which punch cannot cross"
                        phoneCand.nat == "symmetric" ->
                            "hole-punch failed — this phone's network uses symmetric NAT (carrier-grade), which punch cannot cross"
                        else ->
                            "hole-punch failed — NAT on one side would not open (symmetric NAT?)"
                    })
                return hs1Request(pc, session, method, path, body, requestId,
                    remainingMs().toInt().coerceAtLeast(400))
            }
            Rung.RELAY -> return relayRequest(ctx, pc, token, method, path,
                body, requestId, timeoutMs)
        }
    }

    private fun httpResult(pc: PairedPc, r: HttpResult): JSONObject {
        if (r.status == 401)
            throw ApiException("${pc.name} refused the power token — pair with it again.")
        if (r.status != 200) {
            // Carry status + broker error code: flattening
            // this to a generic message made a current
            // desktop's app_log_not_found read as an old
            // desktop with no logs endpoint (2026-12-28).
            val body = r.json()
            val code = body.optString("error")
                .takeIf { it.isNotEmpty() }
            val detail = body.optString("detail")
                .takeIf { it.isNotEmpty() }
            throw ApiException(
                detail ?: code
                    ?: "${pc.name} power endpoint error (HTTP ${r.status}).",
                status = r.status, errorCode = code)
        }
        return r.json()
    }

    /** Paths that never ride the relay rung (size +
     *  privacy), mirroring the desktop allowlist. Pure. */
    fun relayExcluded(path: String): Boolean {
        val base = path.substringBefore('?')
        return base == "/power/logs" || base.startsWith("/power/lr-")
    }

    private fun hs1Request(
        pc: PairedPc, session: Hs1Session, method: String, path: String,
        body: JSONObject?, requestId: String, timeoutMs: Int,
    ): JSONObject {
        val payload = if (body != null && body.has("_peer")) body
            else (if (body != null) JSONObject(body.toString()) else JSONObject())
                .put("_peer", Power.peerJson())
        val (status, respBody) = session.request(
            requestId, method, path, payload,
            timeoutMs.toLong().coerceAtLeast(1))
        if (status == 401)
            throw ApiException("${pc.name} refused the pairing — pair with it again.")
        if (status != 200)
            // Carry the status: callers (delta-stats 404
            // fallback) key off it, and the bare error text
            // ("not found") hid it over HS1 rungs.
            throw ApiException(
                respBody.optString("detail")
                    .ifEmpty { respBody.optString("error") }
                    .ifEmpty { "${pc.name} answered over HS1" } +
                    " (HTTP $status)", status = status,
                errorCode = respBody.optString("error")
                    .takeIf { it.isNotEmpty() })
        return respBody
    }

    /**
     * Relay, the last resort: publish one sealed relay-req to
     * the to-desktop mailbox topic, then poll the to-phone
     * topic for the matching sealed relay-resp. The request id
     * is the ladder-wide id, so the desktop can dedupe a relay
     * retry against an earlier rung that timed out after
     * acting. Relay depends on ntfy availability and rate
     * limits, which is exactly why it sits behind every direct
     * rung and why stats are throttled (below) while commands
     * and find requests go straight through.
     */
    private fun relayRequest(
        ctx: Context, pc: PairedPc, token: String, method: String, path: String,
        body: JSONObject?, requestId: String, timeoutMs: Int,
    ): JSONObject {
        if (path == "/power/stats") {
            relayStatsCache[pc.id]?.let { (atMs, cached) ->
                if (System.currentTimeMillis() - atMs < 5_000)
                    return JSONObject(cached.toString())
            }
        }
        val keys = Hs1Keys(token)
        val frame = JSONObject()
            .put("kind", "relay-req").put("v", 1).put("ts", nowSecs())
            .put("id", requestId)
            .put("machine_id", pc.machineId)
            .put("method", method).put("path", path)
            .put("body", body ?: JSONObject.NULL)
            // Capability advertisement inside the sealed frame:
            // the desktop compresses its reply only when this
            // is present, so older Companions get plain frames.
            .put("caps", org.json.JSONArray()
                .put(RelayCodec.CAPABILITY))
        val sealed = Hs1.sealRelay(keys, frame,
            peerSupportsZ = peerSupportsRelayZ(pc.id))
        if (sealed.length > Hs1.RELAY_MAX_SEALED)
            throw RouteFailure(Rung.RELAY,
                "request too large for the relay mailbox (last resort)")
        DiagLog.log(ctx, "routes: relay for ${pc.name} path=$path " +
            "(last resort via mailbox)")
        // The budget covers publish + polling together.
        val deadline = System.currentTimeMillis() + timeoutMs
        val (publishStatus, publishRetryAfter) = Mailbox.publishOutcome(
            keys.topic(toDesktop = true), sealed,
            minOf(10_000, maxOf(1_000, timeoutMs / 2)))
        if (publishStatus == 429 && publishRetryAfter != null)
            rungCooldownMs["${pc.id}|${Rung.RELAY}"] =
                minOf(15 * 60_000L, maxOf(5 * 60_000L,
                    publishRetryAfter * 1000))
        if (publishStatus == null || publishStatus !in 200..299)
            throw RouteFailure(Rung.RELAY, when (publishStatus) {
                429 -> "relay mailbox rate-limited (HTTP 429) " +
                    "retry_after=${publishRetryAfter ?: 0}s — relay is " +
                    "the last resort and depends on ntfy availability/" +
                    "rate limits; backing off before trying again"
                null -> "could not reach the relay mailbox — relay is the " +
                    "last resort and depends on ntfy availability/rate limits"
                else -> "relay mailbox publish failed (HTTP $publishStatus) — " +
                    "relay is the last resort and depends on ntfy " +
                    "availability/rate limits"
            })
        val seen = mutableSetOf<String>()
        // Poll with escalating sleeps (1s -> 2s -> 5s), never
        // tight: ntfy rate-limits (HTTP 429 seen in the field),
        // and hammering the mailbox only extends that. A 429
        // jumps straight to the 5 s step.
        var backoffMs = 1_000L
        var sawRateLimit = false
        var lastPollStatus: Int? = null
        while (true) {
            val remaining = deadline - System.currentTimeMillis()
            if (remaining <= 0) break
            val outcome = Mailbox.pollOutcome(keys.topic(toDesktop = false), "2m",
                remaining.coerceIn(250L, 5_000L).toInt())
            lastPollStatus = outcome.httpStatus
            if (outcome.httpStatus == 429 && !sawRateLimit) {
                sawRateLimit = true
                DiagLog.log(ctx, "routes: relay poll for ${pc.name} path=$path " +
                    "rate-limited (HTTP 429); backing off")
            }
            for ((msgId, _, sealedResp) in outcome.messages) {
                if (!seen.add(msgId)) continue
                val resp = Hs1.openRelay(keys, sealedResp) ?: continue
                if (resp.optString("kind") != "relay-resp") continue
                if (resp.optInt("v") != 1) continue
                if (resp.optString("id") != requestId) continue
                if (pc.machineId.isNotEmpty() &&
                    resp.optString("machine_id") != pc.machineId) continue
                val status = resp.optInt("status", 500)
                val respBody = resp.optJSONObject("body") ?: JSONObject()
                DiagLog.log(ctx, "routes: relay for ${pc.name} path=$path -> $status")
                if (status == 401)
                    throw ApiException(
                        "${pc.name} refused the pairing — pair with it again.")
                if (status != 200)
                    throw ApiException(
                        respBody.optString("detail")
                            .ifEmpty { respBody.optString("error") }
                            .ifEmpty { "${pc.name} answered over relay" } +
                            " (HTTP $status)", status = status,
                        errorCode = respBody.optString("error")
                            .takeIf { it.isNotEmpty() })
                if (path == "/power/stats")
                    relayStatsCache[pc.id] =
                        System.currentTimeMillis() to JSONObject(respBody.toString())
                return respBody
            }
            val left = deadline - System.currentTimeMillis()
            if (left <= 0) break
            val sleepMs = if (outcome.httpStatus == 429)
                maxOf(backoffMs, 5_000L,
                    minOf(60_000L, (outcome.retryAfterSecs ?: 0) * 1000))
                else backoffMs
            if (outcome.httpStatus == 429 && outcome.retryAfterSecs != null)
                rungCooldownMs["${pc.id}|${Rung.RELAY}"] =
                    minOf(15 * 60_000L, maxOf(5 * 60_000L,
                        outcome.retryAfterSecs * 1000))
            backoffMs = if (backoffMs < 2_000L) 2_000L else 5_000L
            try {
                Thread.sleep(minOf(sleepMs, left))
            } catch (e: InterruptedException) {
                Thread.currentThread().interrupt()
                break
            }
        }
        throw RouteFailure(Rung.RELAY, when {
            sawRateLimit ->
                "relay mailbox rate-limited (HTTP 429) — no answer from " +
                    "${pc.name} through the sealed relay (last resort; " +
                    "depends on ntfy availability/rate limits; backing off)"
            lastPollStatus != null && lastPollStatus !in 200..299 ->
                "relay mailbox poll failed (HTTP $lastPollStatus) — no " +
                    "answer from ${pc.name} through the sealed relay " +
                    "(last resort; depends on ntfy availability/rate limits)"
            else ->
                "relay mailbox timed out — no answer from ${pc.name} through " +
                    "the sealed relay (last resort; depends on ntfy " +
                    "availability/rate limits, and the desktop may be " +
                    "off or asleep)"
        })
    }

    /** HS1/TCP with a cached session per PC (stats poll every
     *  second; a fresh handshake each time would be wasteful).
     *  A dead cached session retries once fresh. */
    private fun hs1Tcp(
        ctx: Context, pc: PairedPc, token: String, host: String, port: Int,
        method: String, path: String, body: JSONObject?,
        requestId: String, timeoutMs: Int, explicitTest: Boolean = false,
    ): JSONObject {
        val cacheKey = "${pc.id}|$host|$port"
        tcpSessions[cacheKey]?.takeIf { !it.isClosed() }?.let { session ->
            try {
                return hs1Request(pc, session, method, path, body, requestId, timeoutMs)
            } catch (e: ApiException) {
                if (e.message?.contains("refused the") == true) throw e
                tcpSessions.remove(cacheKey)
                session.close()
            }
        }
        val tcpStartMs = System.currentTimeMillis()
        val session = TcpHs1Session.connect(ctx, host, port, token, pc.machineId,
            // Connect and request share timeoutMs.
            subBudgetMs(timeoutMs.toLong(), 600, 6000)
                .toInt().coerceAtLeast(400))
        tcpSessions[cacheKey] = session
        DiagLog.log(ctx, "routes: HS1/TCP session to ${pc.name} established")
        val requestLeft = timeoutMs -
            (System.currentTimeMillis() - tcpStartMs).toInt()
        return hs1Request(pc, session, method, path, body, requestId,
            requestLeft.coerceAtLeast(400))
    }

    /**
     * The ladder: LAN -> VPN -> IPv6 -> Mapped -> Punch -> Relay.
     * Outside rungs are skipped entirely when the per-computer
     * refusal toggle is off. One request id across rungs, so a
     * retry after a timeout never fires a reboot twice. Relay
     * is always last and never becomes the preferred rung: it
     * rides the ntfy mailbox, so a direct route that recovers
     * must win again on the very next call.
     */
    fun call(
        ctx: Context, pc: PairedPc, method: String, path: String,
        body: JSONObject? = null, timeoutMs: Int = 4000,
        urgency: RouteUrgency = RouteUrgency.MANUAL,
        ladderCapMs: Long? = null,
        parallelReadOnly: Boolean = false,
    ): JSONObject {
        val token = Pcs.token(ctx, pc)
            ?: throw ApiException("No paired desktop power endpoint — pair with desktop in Accounts.")
        // Asleep backoff: polling inside the window replays the
        // last full-ladder failure with zero network traffic
        // (no LAN timeout, no punch, no relay publish). Manual
        // calls always climb the ladder immediately.
        val backoff = backoffFor(pc.id)
        if (backoff.shouldSkip(System.currentTimeMillis(), urgency)) {
            logThrottled(ctx, "route-backoff-${pc.id}",
                "routes: decision ${pc.name} skip ladder " +
                    "reason=asleep-backoff failures=" +
                    "${backoff.failures} urgency=" +
                    urgency.name.lowercase())
            throw ApiException(backoff.lastMessage
                ?: "${pc.name} unreachable — asleep, off, or Homestead not running.")
        }
        val rw = callLocks.getOrPut(pc.id) {
            java.util.concurrent.locks
                .ReentrantReadWriteLock(true) }
        val parallel = parallelReadOnlyEligible(
            method, path, parallelReadOnly)
        // Lock/semaphore queueing counts against the
        // caller's ladder cap (2027-01-01 Copy-all:
        // BOSS MAC elapsed 70 s vs its 60 s budget —
        // time queued behind other calls was in no
        // budget at all). The cap shrinks by the wait;
        // a floor keeps one cheap rung attempt alive.
        val lockStartMs = System.currentTimeMillis()
        fun capAfterQueue(): Long? {
            val waitMs = System.currentTimeMillis() -
                lockStartMs
            if (waitMs > 1_000)
                logThrottled(ctx, "route-queue-${pc.id}",
                    "routes: ${pc.name} queued ${waitMs}ms " +
                        "for the route lock path=$path " +
                        "ladder_cap_ms=${ladderCapMs ?: -1}")
            return ladderCapMs?.let {
                (it - waitMs).coerceAtLeast(800L) }
        }
        if (!parallel) {
            rw.writeLock().lock()
            try {
                return callLocked(ctx, pc, token, method,
                    path, body, timeoutMs, urgency,
                    capAfterQueue(), backoff)
            } finally { rw.writeLock().unlock() }
        }
        val permits = parallelReadPermits.getOrPut(pc.id) {
            java.util.concurrent.Semaphore(
                PARALLEL_LOG_READS_PER_PC, true) }
        permits.acquire()
        rw.readLock().lock()
        val inFlight = parallelReadsInFlight
            .incrementAndGet()
        parallelReadsTotal.incrementAndGet()
        parallelReadsMax.accumulateAndGet(inFlight) {
            a, b -> maxOf(a, b) }
        try {
            return callLocked(ctx, pc, token, method,
                path, body, timeoutMs, urgency,
                capAfterQueue(), backoff)
        } finally {
            parallelReadsInFlight.decrementAndGet()
            rw.readLock().unlock()
            permits.release()
        }
    }

    private fun callLocked(
        ctx: Context, pc: PairedPc, token: String,
        method: String, path: String,
        body: JSONObject?, timeoutMs: Int,
        urgency: RouteUrgency, ladderCapMs: Long?,
        backoff: LadderBackoff,
    ): JSONObject {
        run {
            val requestId = UUID.randomUUID().toString()
            clearVpnCooldownsIfTunnelUp(ctx)
            // Outside-network access is always on once paired;
            // there is no per-computer refusal (2026-12-30).
            val ladder = listOf(Rung.LAN, Rung.MAPPED,
                Rung.IPV6, Rung.PUNCH, Rung.RELAY, Rung.VPN)
            // Logs/LR never ride relay: drop the rung and
            // say so in the failure, instead of a relay 404
            // that reads like an old desktop.
            val effectiveLadder = if (relayExcluded(path))
                ladder.filter { it != Rung.RELAY } else ladder
            // The rung that last worked goes first while it is
            // fresh: away from home that skips the LAN timeout
            // every poll, and a just-proven VPN rung refreshes
            // stats immediately instead of after dead rungs.
            // A VPN preference only leads while the tunnel is
            // actually up, so coming home never pays a tunnel
            // connect wait before LAN. Relay never leads, even
            // when it was the rung that last worked.
            // Prefer non-LAN routes for 2 min (not 15 min) so a
            // momentary Wi-Fi blip does not pin traffic to MAPPED/
            // PUNCH long after LAN recovers.
            // Restore the persisted proven route once.
            if (lastRoute[pc.id] == null) {
                val saved = Store(ctx).get("last_route_${pc.id}")
                    ?.split("|")
                val savedRung = saved?.firstOrNull()?.let { label ->
                    Rung.values().firstOrNull { it.label == label } }
                val savedAt = saved?.getOrNull(1)?.toLongOrNull() ?: 0
                if (savedRung != null &&
                    System.currentTimeMillis() - savedAt <
                        24 * 3600_000L) {
                    lastRoute[pc.id] = savedRung
                    lastRouteAt[pc.id] = savedAt
                    DiagLog.log(ctx, "routes: ${pc.name} restored " +
                        "proven route ${savedRung.label} " +
                        "(${((System.currentTimeMillis() - savedAt) / 1000)}s old)")
                }
            }
            val preferred = lastRoute[pc.id]?.takeIf { rung ->
                val maxAgeMs = if (rung == Rung.LAN) 15 * 60_000L
                    else 2 * 60_000L
                rung in ladder && rung != Rung.RELAY &&
                    System.currentTimeMillis() - (lastRouteAt[pc.id] ?: 0) < maxAgeMs &&
                    (rung != Rung.VPN || OpenVpn.snapshot(ctx).connected)
            }
            // Home proof outranks a proven outside route:
            // fresh LAN success from any paired computer
            // while on Wi-Fi means LAN leads for this
            // computer too, Mapped/Punch as fallback.
            // LAN cooldown still applies after a failure,
            // so a genuinely dead LAN address is retried
            // at cooldown cadence, not every poll.
            val homeLanLead = HomeProof.lanLeadsAtHome(
                preferred?.label, lastLanSuccessMs,
                System.currentTimeMillis(),
                OpenVpn.onWifi(ctx))
            // VPN-last order (2027-01-01): direct routes
            // first, relay, then VPN as final fallback;
            // at home LAN leads and tunnel stays off.
            val networkClass = networkClass(ctx)
            val tunnelConnected =
                OpenVpn.snapshot(ctx).connected
            val rungs = ladderOrderLabels(
                networkClass, tunnelConnected,
                preferred?.label, homeLanLead,
                relayExcluded(path))
                .mapNotNull { label ->
                    Rung.values()
                        .firstOrNull { it.label == label } }
                .filter { it in effectiveLadder }
            // Route decision proof marker (transition-only,
            // no spam): which rung leads, why, how old the
            // proof is, and the full order chosen. A changed
            // decision logs once; repeats summarize.
            val proofAgeS = lastRouteAt[pc.id]?.let {
                (System.currentTimeMillis() - it) / 1000 }
            val decisionReason = when {
                networkClass.away -> "away-direct-first-vpn-last"
                networkClass == NetworkClass.HOME_WIFI ->
                    "home-lan-leads-vpn-last"
                homeLanLead -> "home-lan-proof-lan-leads"
                preferred != null ->
                    "proven-${preferred.label}-fresh"
                lastRoute[pc.id] == null -> "no-proven-route"
                lastRoute[pc.id] == Rung.RELAY ->
                    "relay-never-leads"
                else -> "proven-${lastRoute[pc.id]?.label}-stale"
            }
            logThrottled(ctx, "route-decision-${pc.id}",
                "routes: decision ${pc.name} lead=" +
                    "${rungs.firstOrNull()?.label} reason=" +
                    "$decisionReason proof_age=" +
                    "${proofAgeS?.let { "${it}s" } ?: "none"} " +
                    "order=" + rungs.joinToString(">") { it.label } +
                    " urgency=" + urgency.name.lowercase() +
                    " network_class=${networkClass.label}" +
                    " tunnel=" +
                    "${OpenVpn.snapshot(ctx).state.name.lowercase()}" +
                    " lan_proof_age_s=" +
                    "${HomeProof.ageSecs(lastLanSuccessMs, System.currentTimeMillis())}" +
                    " budget=" +
                    "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs) / 1000}s" +
                    (ladderCapMs?.let {
                        " ladder_cap_ms=$it" } ?: "") +
                    (if (homeLanLead)
                        " lan_proof_age_s=" +
                            "${HomeProof.ageSecs(
                                lastLanSuccessMs,
                                System.currentTimeMillis())}" +
                            " lan_proof_pc=" +
                            "${lastLanPcName ?: "unknown"}" +
                            " demoted=${preferred?.label}"
                    else "") +
                    if (relayExcluded(path))
                        " relay=excluded-logs" else "")
            val now = System.currentTimeMillis()
            // Every route named in the final failure, tried
            // or not — a generic "unreachable" hid a service
            // token mismatch behind a healthy desktop
            // (field 2026-12-28 16:14).
            val outcomes = mutableMapOf<Rung, String>()
            // Whole-ladder deadline + per-rung timings: a
            // fleet fetch must name where its seconds went
            // instead of timing out at 45 s unnamed.
            val ladderStartMs = System.currentTimeMillis()
            val ladderDeadlineMs = ladderStartMs +
                ladderBudgetMs(timeoutMs, urgency, ladderCapMs)
            val rungTimings = mutableMapOf<Rung, Long>()
            val rungCaps = mutableMapOf<Rung, Long>()
            if (relayExcluded(path)) outcomes[Rung.RELAY] =
                "not used for logs/Launching Reality (size + privacy)"
            for ((rungIndex, rung) in rungs.withIndex()) {
                // Tunnel-down verdict / single-flight
                // (2027-01-01): away with the tunnel stuck
                // connecting, only ONE call waits for it;
                // the rest skip straight to IPv6/Mapped
                // instead of serially burning the VPN
                // rung on every request. A connected
                // tunnel is never skipped.
                var vpnProbeClaimed = false
                if (rung == Rung.VPN &&
                    !OpenVpn.snapshot(ctx).connected) {
                    val skip = TunnelDown.skipReason(
                        tunnelDownAtMs, tunnelDownReason,
                        tunnelProbeInFlight.get(),
                        System.currentTimeMillis())
                    if (skip != null) {
                        outcomes[rung] = "skipped ($skip; " +
                            OpenVpn.notUpReason() + ")"
                        logThrottled(ctx,
                            "vpn-verdict-${pc.id}",
                            "routes: decision ${pc.name} " +
                                "skip VPN reason=$skip " +
                                OpenVpn.notUpReason())
                        continue
                    }
                    vpnProbeClaimed =
                        tunnelProbeInFlight
                            .compareAndSet(false, true)
                    if (!vpnProbeClaimed) {
                        outcomes[rung] = "skipped (tunnel " +
                            "probe already in flight " +
                            "(single-flight))"
                        continue
                    }
                }
                // Cooldowns keep 1-second stats polling from
                // paying the full ladder every tick while away:
                // LAN is re-probed once a minute, punch once a
                // minute, relay once a minute (it publishes to
                // ntfy), the rest every 20 s. The route that
                // last worked is always tried — except relay,
                // whose failure cooldown applies even when relay
                // was the last route that worked.
                val failedAt = rungFailedAt["${pc.id}|$rung"] ?: 0
                val cooldown = rungCooldownMs["${pc.id}|$rung"] ?: when (rung) {
                    Rung.LAN -> 15_000L
                    Rung.PUNCH, Rung.RELAY -> 60_000L
                    // A failed tunnel must not make 1-second stats
                    // polling pay a connect wait every tick.
                    Rung.VPN -> 60_000L
                    else -> 20_000L
                }
                val skipSecs = rungCooldownSkipSecs(
                    urgency,
                    rung == lastRoute[pc.id] || rung == preferred,
                    rung == Rung.RELAY, failedAt, cooldown,
                    System.currentTimeMillis())
                if (skipSecs > 0) {
                    if (vpnProbeClaimed)
                        tunnelProbeInFlight.set(false)
                    outcomes[rung] = "skipped (cooldown " +
                        "${skipSecs}s left after earlier failure)"
                    logThrottled(ctx,
                        "route-skip-${pc.id}-${rung.label}",
                        "routes: decision ${pc.name} skip " +
                            "${rung.label} reason=cooldown " +
                            "left=${skipSecs}s")
                    continue
                }
                // Mailbox gate: Punch/Relay publish to
                // ntfy. Inside a 429 window they are
                // skipped outright — even on manual
                // fetches — so attempts stop burning the
                // quota that direct rungs don't need.
                if (rung == Rung.PUNCH || rung == Rung.RELAY) {
                    var waitMs = MailboxBackoff
                        .remainingMs(System.currentTimeMillis())
                    // Manual fairness: a gate lifting
                    // within 20 s is waited out inside
                    // the ladder budget instead of
                    // costing the whole rung; polling
                    // never waits (quota protection).
                    val gateSleepMs = mailboxGateWaitMs(
                        urgency, waitMs,
                        ladderDeadlineMs -
                            System.currentTimeMillis())
                    if (gateSleepMs > 0) {
                        DiagLog.log(ctx,
                            "routes: decision ${pc.name} " +
                                "${rung.label} waiting out " +
                                "mailbox gate ${gateSleepMs}ms " +
                                "(manual, strikes=" +
                                "${MailboxBackoff.strikes})")
                        Thread.sleep(gateSleepMs + 50)
                        waitMs = MailboxBackoff
                            .remainingMs(
                                System.currentTimeMillis())
                    }
                    if (waitMs > 0) {
                        outcomes[rung] = "skipped (mailbox " +
                            "rate-limited, backoff " +
                            "${waitMs / 1000}s left, " +
                            "strikes=${MailboxBackoff.strikes})"
                        logThrottled(ctx,
                            "mailbox-gate-${pc.id}-${rung.label}",
                            "routes: decision ${pc.name} skip " +
                                "${rung.label} reason=" +
                                "mailbox-429-backoff " +
                                "left=${waitMs / 1000}s")
                        continue
                    }
                }
                val cap = when (rung) {
                    // Room for known addresses + broadcast
                    // discovery on manual calls.
                    // Away, LAN is a cheap probe only;
                    // seconds go to the outside rungs.
                    Rung.LAN -> lanCapMs(networkClass,
                        urgency, timeoutMs)
                    // Room for a tunnel that is already connecting
                    // (auto-connect on open) to finish.
                    Rung.VPN -> maxOf(timeoutMs, 10_000)
                    Rung.PUNCH -> maxOf(timeoutMs, 4000)
                    // Mailbox round trip: publish, desktop poll,
                    // publish back, our poll. Needs real time.
                    Rung.RELAY -> maxOf(timeoutMs, 15_000)
                    else -> maxOf(timeoutMs, 3000)
                }
                val budgetLong = rungBudgetMs(cap.toLong(),
                    ladderDeadlineMs - System.currentTimeMillis(),
                    rungs.size - rungIndex - 1)
                if (budgetLong == 0L) {
                    if (vpnProbeClaimed)
                        tunnelProbeInFlight.set(false)
                    outcomes[rung] = "skipped (ladder budget " +
                        "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs) / 1000}s exhausted)"
                    DiagLog.log(ctx, "routes: budget " +
                        "${pc.name} path=$path rung=" +
                        "${rung.label} budget_exhausted=true " +
                        "budget_ms=" +
                        "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs)} " +
                        "elapsed_ms=" +
                        "${System.currentTimeMillis() - ladderStartMs} " +
                        "proof_age_s=" +
                        "${proofAgeSecs(ctx, pc.id) ?: "none"}")
                    continue
                }
                val budget = budgetLong.toInt()
                rungCaps[rung] = budgetLong
                val rungStartMs = System.currentTimeMillis()
                try {
                    val result = attempt(ctx, pc, token, rung, method, path,
                        body, requestId, budget,
                        urgency = urgency,
                        networkClass = networkClass)
                    // Proven contact invalidates every
                    // rung's earlier failure for this PC —
                    // except VPN's when another rung proved
                    // it (2027-01-01): Mapped answering
                    // says nothing about the tunnel, and
                    // clearing its stamp made every next
                    // request re-pay the VPN wait. Tunnel
                    // up clears it (clearVpnCooldowns...).
                    rungFailedAt.keys
                        .filter { it.startsWith("${pc.id}|") &&
                            (rung == Rung.VPN ||
                                !it.endsWith("|${Rung.VPN}")) }
                        .forEach {
                            rungFailedAt.remove(it)
                            rungCooldownMs.remove(it)
                        }
                    if (vpnProbeClaimed)
                        tunnelProbeInFlight.set(false)
                    rungTimings[rung] =
                        System.currentTimeMillis() - rungStartMs
                    if (rung == Rung.PUNCH ||
                        rung == Rung.RELAY)
                        MailboxBackoff.noteSuccess()
                    noteRoute(ctx, pc, rung)
                    cacheCandidates(ctx, pc, result)
                    val ladderMs = System.currentTimeMillis() -
                        ladderStartMs
                    // Chosen-route line (throttled by
                    // pc+rung+class, second-bucketed):
                    // Copy-all must name which route
                    // carried each computer and where
                    // the ladder seconds went, not only
                    // on >10 s climbs.
                    logThrottled(ctx,
                        "route-ok-${pc.id}-${rung.label}-" +
                            networkClass.label,
                        "routes: ${pc.name} via " +
                            "${rung.label} network_class=" +
                            "${networkClass.label} " +
                            "ladder_s=${ladderMs / 1000} " +
                            "rungs=" + rungTimings.entries
                                .joinToString(",") {
                                    "${it.key.label}:" +
                                        "${it.value}ms" })
                    if (ladderMs > 10_000)
                        DiagLog.log(ctx, "routes: ${pc.name} $path " +
                            "via ${rung.label} after ${ladderMs}ms " +
                            "rungs=" + rungTimings.entries
                                .joinToString(",") {
                                    "${it.key.label}:${it.value}ms" +
                                        "(cap ${rungCaps[it.key] ?: -1}ms)" } +
                            " budget_ms=" +
                            "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs)}")
                    return result
                } catch (e: RouteFailure) {
                    if (vpnProbeClaimed)
                        tunnelProbeInFlight.set(false)
                    if (rung == Rung.VPN &&
                        TunnelDown.earnsVerdict(e.message)) {
                        tunnelDownAtMs =
                            System.currentTimeMillis()
                        tunnelDownReason = e.message ?: ""
                        DiagLog.log(ctx, "routes: tunnel-down " +
                            "verdict cached ttl_s=" +
                            "${TunnelDown.TTL_MS / 1000} " +
                            "reason=${e.message} — ladder " +
                            "calls skip the VPN wait until " +
                            "it expires or the tunnel connects")
                    }
                    rungTimings[rung] =
                        System.currentTimeMillis() - rungStartMs
                    rungFailedAt["${pc.id}|$rung"] = System.currentTimeMillis()
                    // A relay/mailbox 429 gets a five-minute
                    // cooldown: retrying every minute only keeps
                    // ntfy rate-limiting us. Other failures keep
                    // the normal per-rung cooldown above.
                    if (e.message?.contains("429") == true) {
                        rungCooldownMs["${pc.id}|$rung"] =
                            5 * 60_000L
                        val retry = Regex(
                            "retry_after=([0-9]+)s")
                            .find(e.message ?: "")
                            ?.groupValues?.get(1)?.toLongOrNull()
                        val gateMs = MailboxBackoff.note429(
                            System.currentTimeMillis(), retry)
                        DiagLog.log(ctx,
                            "routes: mailbox rate-limited " +
                                "(HTTP 429) ${pc.name} " +
                                "${rung.label}; global " +
                                "mailbox backoff " +
                                "${gateMs / 1000}s strikes=" +
                                "${MailboxBackoff.strikes} " +
                                "retry_after=$retry — " +
                                "punch/relay/presence paused, " +
                                "direct routes unaffected")
                    } else rungCooldownMs.remove("${pc.id}|$rung")
                    outcomes[rung] = e.message ?: "failed"
                    if ((rungTimings[rung] ?: 0) >
                        (rungCaps[rung] ?: Long.MAX_VALUE) + 250)
                        DiagLog.log(ctx, "routes: CAP OVERRUN " +
                            "${pc.name} rung=${rung.label} " +
                            "cap_ms=${rungCaps[rung]} " +
                            "actual_ms=${rungTimings[rung]} " +
                            "budget_ms=" +
                            "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs)}")
                    logThrottled(ctx, "rung-${pc.id}-${rung.label}",
                        "routes: ${pc.name} ${rung.label} failed — ${e.message} " +
                            "cap_ms=${rungCaps[rung] ?: -1} " +
                            "actual_ms=${rungTimings[rung] ?: -1} " +
                            "budget_ms=" +
                            "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs)} " +
                            "remaining_ms=" +
                            "${(ladderDeadlineMs - System.currentTimeMillis()).coerceAtLeast(0)}")
                } catch (e: ApiException) {
                    if (vpnProbeClaimed)
                        tunnelProbeInFlight.set(false)
                    // Definitive answer from a route (401 token
                    // refused, 404, broker error): name the
                    // route, keep status/errorCode, stop the
                    // ladder — other rungs share the token.
                    outcomes[rung] = e.message ?: "refused"
                    val detail = Rung.values().joinToString("; ") {
                        r -> "${r.label}: " +
                            (outcomes[r] ?: "not tried") }
                    DiagLog.log(ctx, "routes: ${pc.name} " +
                        "${rung.label} definitive failure " +
                        "status=${e.status} " +
                        "error=${e.errorCode} — ${e.message} " +
                        "[$detail]")
                    throw ApiException(
                        "${e.message} [${rung.label}] " +
                            "Routes: $detail",
                        status = e.status, errorCode = e.errorCode)
                } catch (e: Exception) {
                    // Never leak the single-flight claim.
                    if (vpnProbeClaimed)
                        tunnelProbeInFlight.set(false)
                    throw e
                }
            }
            val routeDetail = Rung.values().joinToString("; ") {
                r -> "${r.label}: ${outcomes[r] ?: "not tried"}" } +
                " [ladder ${System.currentTimeMillis() - ladderStartMs}ms " +
                "budget_ms=" +
                "${ladderBudgetMs(timeoutMs, urgency, ladderCapMs)} " +
                "rungs=" + rungTimings.entries.joinToString(",") {
                    "${it.key.label}:${it.value}ms" +
                        "(cap ${rungCaps[it.key] ?: -1}ms)" } + "]"
            val proofAge = proofAgeSecs(ctx, pc.id)
            val failureClass = routeFailureClass(
                outcomes.mapKeys { it.key.label },
                networkClass)
            val message = "${pc.name} unreachable — " +
                "asleep, off, or no direct route; " +
                "failure_class=$failureClass " +
                "network_class=${networkClass.label}; " +
                "last proof " +
                (proofAge?.let { "${it}s ago" }
                    ?: "none yet") +
                ". Routes: $routeDetail"
            val recentlyReachable =
                System.currentTimeMillis() -
                    (lastRouteAt[pc.id] ?: 0L) < 10 * 60_000L
            val failNow = System.currentTimeMillis()
            routeOutage.merge(pc.id, failNow to 1) { old, _ ->
                old.first to old.second + 1
            }
            val delay = backoff.noteFailure(
                failNow, urgency, message,
                recentlyReachable)
            if (delay > 0) {
                // State change only: each escalation logs once,
                // repeats inside the window never reach here.
                DiagLog.log(ctx, "routes: ${pc.name} full ladder failed " +
                    "(${backoff.failures}x); polling backoff ${delay / 1000}s " +
                    "(${urgency.name.lowercase()}) — $routeDetail")
            }
            throw ApiException(message)
        }
    }

    data class RouteRow(val rung: Rung, val ok: Boolean?, val detail: String)

    /** Test routes: one row per rung, plain reasons. Identity
     *  check per rung (same PC proof), bypassing cooldowns. */
    fun testRoutes(ctx: Context, pc: PairedPc): List<RouteRow> {
        // Explicit test: instant backoff reset, full ladder.
        resetBackoff(pc.id, "test routes")
        val token = Pcs.token(ctx, pc)
            ?: return listOf(RouteRow(Rung.LAN, false, "no power token — pair again"))
        // Fresh presence so rows reflect the desktop right now.
        val presence = presence(ctx, pc, force = true)
        val presenceAgeMin = presence?.let {
            (nowSecs() - it.second) / 60
        }
        DiagLog.log(ctx, "routes: test routes ${pc.name} " +
            ProbeCounters.counters())
        return Rung.values().map { rung ->
            try {
                ProbeCounters.testIdentityProbes
                    .incrementAndGet()
                val identity = attempt(ctx, pc, token, rung, "GET",
                    "/power/identity", null, UUID.randomUUID().toString(),
                    when (rung) {
                        Rung.PUNCH -> 12_000
                        Rung.VPN -> 30_000
                        // Mailbox round trip through ntfy.
                        Rung.RELAY -> 20_000
                        else -> 5000
                    }, explicitTest = true)
                val mid = identity.optString("machine_id")
                when {
                    pc.machineId.isNotEmpty() && mid.isNotEmpty() &&
                        mid != pc.machineId ->
                        RouteRow(rung, false,
                            "answered, but it is a different computer — check the address")
                    else -> {
                        // A proven rung must be usable by the
                        // very next poll, not after a cooldown
                        // recorded before it worked.
                        clearCooldown(pc.id, rung)
                        noteRoute(ctx, pc, rung)
                        RouteRow(rung, true, when (rung) {
                            Rung.LAN -> "reached ${pc.name} on the home network"
                            Rung.VPN -> "reached ${pc.name} over the OpenVPN tunnel (Companion only)"
                            Rung.IPV6 -> "reached ${pc.name} over IPv6 (encrypted HS1)"
                            Rung.MAPPED -> "reached ${pc.name} through the router mapping (encrypted HS1)"
                            Rung.PUNCH -> "reached ${pc.name} by hole-punch (encrypted HS1)"
                            Rung.RELAY -> "reached ${pc.name} via relay mailbox (sealed HS1 frames, last resort)"
                        })
                    }
                }
            } catch (e: RouteFailure) {
                rungFailedAt["${pc.id}|$rung"] = System.currentTimeMillis()
                if (e.message?.contains("429") == true)
                    rungCooldownMs["${pc.id}|$rung"] = 5 * 60_000L
                var detail = e.message ?: "failed"
                if (presenceAgeMin != null && presenceAgeMin > 7 * 60 &&
                    rung != Rung.LAN && rung != Rung.VPN) {
                    detail += " (desktop presence is ${presenceAgeMin / 60}h old — " +
                        "it may be asleep or off)"
                }
                RouteRow(rung, false, detail)
            } catch (e: Exception) {
                RouteRow(rung, false, e.message ?: "failed")
            }
        }
    }
}

// ---- Find My Phone mailbox subscription (foreground service) ----

/**
 * While Find My Phone listening is on, the foreground service
 * long-polls each paired computer's to-phone mailbox. A find offer
 * makes the phone knock on the desktop's candidates (and
 * publish find-ready so the desktop knocks back); the ring /
 * stop / location request then rides the direct HS1 session.
 * Sealed relay-req frames on the same topic are the last
 * resort when no direct session forms: only the four find
 * paths dispatch, and the sealed relay-resp (location inside
 * the sealed frame only, never logged) goes back on the
 * to-desktop topic. Relay depends on ntfy availability/rate
 * limits, so dispatch is rate-limited and deduped by id.
 */
object OutsideMailbox {
    private val running = ConcurrentHashMap<String, Boolean>()
    private val seenOffers = ConcurrentHashMap<String, Boolean>()
    private val relayFindPaths = setOf(
        "/find/ring", "/find/stop", "/find/status", "/find/location",
        "/find/app-install")
    // Guarded by relayLock: id -> (status, sealed relay-resp),
    // access-ordered, capped at 128 so a desktop retry of the
    // same id republishes the cached response instead of
    // ringing (or locating) twice.
    private val relayLock = Any()
    private val relayResponseCache =
        LinkedHashMap<String, Pair<Int, String>>(128, 0.75f, true)
    private val relayInFlight = mutableSetOf<String>()
    private val relayRate = mutableMapOf<String, ArrayDeque<Long>>()

    fun start(ctx: Context) {
        for (pc in Pcs.list(ctx)) {
            if (running.putIfAbsent(pc.id, true) == null) {
                thread(name = "hs1-mailbox-${pc.id}") { loop(ctx.applicationContext, pc.id) }
            }
        }
    }

    fun stop() {
        running.clear()
    }

    private fun loop(ctx: Context, pcId: String) {
        var since = "2m"
        var rateLimitStreak = 0
        var failureStreak = 0
        while (running.containsKey(pcId)) {
            val pc = Pcs.list(ctx).firstOrNull { it.id == pcId }
            if (pc == null || !FindPhone.isListening(ctx)) {
                Thread.sleep(10_000)
                since = "2m"
                continue
            }
            val token = Pcs.token(ctx, pc)
            if (token == null) {
                Thread.sleep(10_000)
                continue
            }
            val keys = Hs1Keys(token)
            val gateWait = MailboxBackoff
                .remainingMs(System.currentTimeMillis())
            if (gateWait > 0) {
                Routes.logThrottled(ctx, "mailbox-gate-$pcId",
                    "outside: mailbox poll for ${pc.name} " +
                        "paused — rate-limited, backoff " +
                        "${gateWait / 1000}s left")
                Thread.sleep(minOf(gateWait, 60_000L))
                continue
            }
            try {
                val conn = URL("https://ntfy.sh/${keys.topic(toDesktop = false)}/json?since=$since")
                    .openConnection() as HttpURLConnection
                conn.connectTimeout = 10_000
                conn.readTimeout = 100_000
                val httpStatus = conn.responseCode
                if (httpStatus !in 200..299) {
                    // ntfy rate-limiting (429 seen in the field)
                    // or down: back off instead of reconnecting
                    // tight. 429 backs off exponentially
                    // 1 min -> 2 min -> 4 min -> 5 min cap.
                    val backoff = if (httpStatus == 429) {
                        rateLimitStreak++
                        MailboxBackoff.note429(
                            System.currentTimeMillis(),
                            Mailbox.retryAfterSecs(conn))
                    } else {
                        failureStreak++
                        minOf(120_000L,
                            20_000L shl minOf(failureStreak - 1, 3))
                    }
                    Routes.logThrottled(ctx, "mailbox-${pc.id}",
                        "outside: mailbox poll for ${pc.name} " +
                            "HTTP $httpStatus; backing off ${backoff / 1000}s")
                    conn.disconnect()
                    Thread.sleep(backoff)
                    continue
                }
                rateLimitStreak = 0
                failureStreak = 0
                val reader = BufferedReader(InputStreamReader(conn.inputStream, Charsets.UTF_8))
                while (running.containsKey(pcId)) {
                    val line = reader.readLine() ?: break
                    for ((id, _, sealed) in Mailbox.parseLines(line)) {
                        since = id
                        val offer = Hs1.openMailbox(keys, sealed)
                        if (offer != null) {
                            handleOffer(ctx, pc, token, keys, offer)
                        } else {
                            // Not a mailbox frame: try a sealed
                            // relay frame (relay-resp frames for
                            // Routes also land here and are
                            // ignored by kind in handleRelayReq).
                            Hs1.openRelay(keys, sealed)?.let {
                                handleRelayReq(ctx, pc, keys, it)
                            }
                        }
                    }
                }
                conn.disconnect()
            } catch (e: Exception) {
                failureStreak++
                val backoff = minOf(120_000L,
                    20_000L shl minOf(failureStreak - 1, 3))
                Routes.logThrottled(ctx, "mailbox-${pc.id}",
                    "outside: mailbox poll for ${pc.name} " +
                        "failed (${e.javaClass.simpleName}); " +
                        "backing off ${backoff / 1000}s")
                Thread.sleep(backoff)
            }
        }
    }

    private fun handleOffer(
        ctx: Context, pc: PairedPc, token: String, keys: Hs1Keys, offer: JSONObject,
    ) {
        if (offer.optString("kind") != "offer") return
        if (kotlin.math.abs(nowSecs() - offer.optLong("ts")) > 90) return
        val id = offer.optString("id")
        if (seenOffers.putIfAbsent(id, true) != null) return
        if (seenOffers.size > 128) seenOffers.clear()
        val purpose = offer.optString("purpose")
        if (!purpose.startsWith("find-")) return
        DiagLog.log(ctx, "outside: find offer from ${pc.name} purpose=$purpose")
        val desktop = Candidates.fromJson(offer.optJSONObject("candidates"))
        thread(name = "hs1-find-connect") {
            // Tell the desktop where to knock back, then knock
            // on its candidates ourselves: TCP IPv6/mapped
            // first, UDP punch alongside.
            val ready = JSONObject()
                .put("kind", "offer").put("v", 1).put("ts", nowSecs())
                .put("id", UUID.randomUUID().toString())
                .put("purpose", "find-ready")
                .put("caps", org.json.JSONArray().put(RelayCodec.CAPABILITY))
                .put("candidates", phoneCandidates(ctx).toJson())
            Mailbox.publish(keys.topic(toDesktop = true),
                Hs1.sealMailbox(keys, ready, Hs1.OFFER_PAD))
            var connected = false
            for (host in desktop.ipv6) {
                try {
                    TcpHs1Session.connect(ctx, host, pc.port, token, pc.machineId, 4000)
                    connected = true
                    DiagLog.log(ctx, "outside: find session via IPv6 to ${pc.name}")
                    break
                } catch (e: Exception) { /* next candidate */ }
            }
            if (!connected && desktop.mappedHost.isNotEmpty()) {
                try {
                    TcpHs1Session.connect(ctx, desktop.mappedHost,
                        desktop.mappedPort, token, pc.machineId, 4000)
                    connected = true
                    DiagLog.log(ctx, "outside: find session via mapped port to ${pc.name}")
                } catch (e: Exception) { /* fall through to punch */ }
            }
            // Punch regardless (or as the fallback): the desktop
            // is knocking on our candidates after find-ready.
            val session = UdpEndpoint.punch(ctx, pc, token,
                desktop.udpTargets(pc.port), if (connected) 3000 else 12_000)
            if (session != null)
                DiagLog.log(ctx, "outside: find session via punch to ${pc.name}")
            else if (!connected)
                DiagLog.log(ctx, "outside: find offer from ${pc.name} could not " +
                    "open a session (NAT?) — ring will fail on desktop")
        }
    }

    /**
     * One sealed relay-req from the desktop. Only the four
     * find paths dispatch — relay is not a general phone API.
     * Logs carry path/status only: never the body (location
     * rides inside the sealed relay-resp only), never a topic.
     */
    private fun handleRelayReq(
        ctx: Context, pc: PairedPc, keys: Hs1Keys, frame: JSONObject,
    ) {
        if (frame.optString("kind") != "relay-req") return
        if (frame.optInt("v") != 1) return
        val path = frame.optString("path")
        if (path !in relayFindPaths) return
        if (kotlin.math.abs(nowSecs() - frame.optLong("ts")) > 120) return
        val frameMachineId = frame.optString("machine_id")
        if (pc.machineId.isNotEmpty() && frameMachineId != pc.machineId) return
        val id = frame.optString("id")
        if (id.isEmpty()) return
        val method = frame.optString("method").ifEmpty { "GET" }
        val cacheKey = "${pc.id}|$id"
        var cached: Pair<Int, String>? = null
        synchronized(relayLock) {
            cached = relayResponseCache[cacheKey]
            if (cached == null) {
                if (cacheKey in relayInFlight) return
                // 40/min per computer: relay publishes to ntfy,
                // so a looping desktop must not turn the phone
                // into a mailbox spammer.
                val now = System.currentTimeMillis()
                val window = relayRate.getOrPut(pc.id) { ArrayDeque() }
                while (window.isNotEmpty() && now - window.first() >= 60_000)
                    window.removeFirst()
                if (window.size >= 40) {
                    DiagLog.log(ctx, "outside: relay find $path from " +
                        "${pc.name} dropped — rate limit (40/min)")
                    return
                }
                window.addLast(now)
                relayInFlight += cacheKey
            }
        }
        cached?.let { (status, sealedResp) ->
            val publishStatus =
                Mailbox.publishStatus(keys.topic(toDesktop = true), sealedResp)
            DiagLog.log(ctx, "outside: relay find $path for ${pc.name} " +
                "-> $status (cached response republished" +
                when {
                    publishStatus != null && publishStatus in 200..299 -> ")"
                    publishStatus == 429 -> ", publish rate-limited HTTP 429)"
                    publishStatus != null -> ", publish failed HTTP $publishStatus)"
                    else -> ", publish failed)"
                })
            return
        }
        // Dispatch off the mailbox reader thread: location can
        // block on a GPS fix, and a stop frame behind it must
        // still be read. In-flight dedupe above keeps a retry
        // of this id from dispatching twice meanwhile.
        thread(name = "hs1-relay-find") {
            try {
                val (status, body) = OutsideDispatch.dispatch(ctx, method, path,
                    frame.optJSONObject("body") ?: JSONObject())
                var respStatus = status
                var sealedResp = Hs1.sealRelay(keys, JSONObject()
                    .put("kind", "relay-resp").put("v", 1).put("ts", nowSecs())
                    .put("id", id)
                    .put("machine_id", pc.machineId.ifEmpty { frameMachineId })
                    .put("status", status).put("body", body))
                if (sealedResp.length > Hs1.RELAY_MAX_SEALED) {
                    respStatus = 500
                    sealedResp = Hs1.sealRelay(keys, JSONObject()
                        .put("kind", "relay-resp").put("v", 1).put("ts", nowSecs())
                        .put("id", id)
                        .put("machine_id", pc.machineId.ifEmpty { frameMachineId })
                        .put("status", respStatus)
                        .put("body", JSONObject().put("error",
                            "response too large for the relay mailbox")))
                }
                synchronized(relayLock) {
                    relayResponseCache[cacheKey] = respStatus to sealedResp
                    while (relayResponseCache.size > 128) {
                        val eldest = relayResponseCache.keys.firstOrNull() ?: break
                        relayResponseCache.remove(eldest)
                    }
                    relayInFlight -= cacheKey
                }
                val publishStatus =
                    Mailbox.publishStatus(keys.topic(toDesktop = true), sealedResp)
                DiagLog.log(ctx, "outside: relay find $path for ${pc.name} " +
                    "-> $respStatus" + when {
                        publishStatus != null && publishStatus in 200..299 -> ""
                        publishStatus == 429 ->
                            " (publish rate-limited HTTP 429; cached for retry)"
                        publishStatus != null ->
                            " (publish failed HTTP $publishStatus; cached for retry)"
                        else -> " (publish failed; cached for retry)"
                    })
            } catch (e: Exception) {
                synchronized(relayLock) { relayInFlight -= cacheKey }
                DiagLog.log(ctx, "outside: relay find $path for ${pc.name} " +
                    "failed (${e.javaClass.simpleName})")
            }
        }
    }
}

/**
 * Persistent reverse HS1 channel: while Find My Phone
 * listening is on, the foreground service holds one outbound
 * HS1/TCP session open to each paired computer (LAN address,
 * IPv6, or router-mapped candidate from presence). The
 * desktop pushes sealed find ring/stop/location requests
 * down the session the phone already holds, so an urgent
 * ring never waits on a mailbox publish — ntfy rate limits
 * (HTTP 429 in the field) starved offers while the phone was
 * already re-registering over HS1. Mailbox offer/relay stays
 * as fallback only. Keepalive is one small status request
 * every 45 s (unchanged — Find My Phone depends on it);
 * reconnect backs off exponentially with jitter (5 s ->
 * 5 min), reset by a session that lived a minute or by a
 * network change (kick).
 */
/**
 * Reverse-channel reconnect delay (patched 2026-12-25).
 * Pure: exponential 5 s doubling to a 5-min cap, scaled by
 * a jitter factor in [0.5, 1.0] so three computers (and
 * three phones' worth of loops) never retry in lockstep.
 * [failures] counts consecutive failures; a session that
 * lived at least a minute resets the streak (see loop), a
 * connect that drops immediately does not — that was the
 * 5-second reconnect loop.
 */
fun reverseReconnectDelayMs(failures: Int, jitter01: Double): Long {
    // Faster recovery (2026-12-30): 2 s doubling to a
    // 2-minute cap. Direct TCP only, no mailbox cost, and
    // an awake desktop should be back in seconds.
    val shift = (failures - 1).coerceIn(0, 6)
    val base = minOf(2_000L shl shift, 120_000L)
    val j = jitter01.coerceIn(0.0, 1.0)
    return (base * (0.5 + 0.5 * j)).toLong().coerceAtLeast(1_000L)
}

object ReverseChannel {
    private val running = ConcurrentHashMap<String, Boolean>()
    private val threads = ConcurrentHashMap<String, Thread>()
    private val sessions = ConcurrentHashMap<String, TcpHs1Session>()

    fun start(ctx: Context) {
        for (pc in Pcs.list(ctx)) {
            if (running.putIfAbsent(pc.id, true) == null) {
                threads[pc.id] = thread(name = "hs1-reverse-${pc.id}") {
                    loop(ctx.applicationContext, pc.id)
                }
            }
        }
    }

    /** Network changed (Wi-Fi -> 5G is the field failure: closed
     *  app on Wi-Fi rings fine, switching to cellular stranded
     *  it). Drop sessions bound to the old network and wake the
     *  reconnect loops now instead of after keepalive/backoff. */
    fun kick(ctx: Context, why: String) {
        DiagLog.log(ctx, "outside: reverse channels kicked ($why); " +
            "reconnecting on the new network")
        // Network change: asleep backoffs and cached STUN/DNS
        // answers from the old network are void instantly.
        Routes.resetBackoff(why = why)
        Stun.invalidateCache()
        DnsCache.invalidateAll()
        sessions.values.forEach { try { it.close() } catch (e: Exception) {} }
        sessions.clear()
        threads.values.forEach { it.interrupt() }
        start(ctx)
    }

    fun stop() {
        running.clear()
    }

    /** True when kicked (network change) out of the sleep. */
    private fun sleepQuiet(ms: Long): Boolean {
        return try { Thread.sleep(ms); false }
        catch (e: InterruptedException) { true }
    }

    private fun loop(ctx: Context, pcId: String) {
        var failures = 0
        while (running.containsKey(pcId)) {
            val pc = Pcs.list(ctx).firstOrNull { it.id == pcId }
            if (pc == null || !FindPhone.isListening(ctx)) {
                sleepQuiet(10_000)
                continue
            }
            val token = Pcs.token(ctx, pc)
            if (token == null) {
                sleepQuiet(10_000)
                continue
            }
            val connected = connect(ctx, pc, token)
            val session = connected?.first
            val connectedKind = connected?.second ?: "?"
            if (session == null) {
                // Asleep/off: exponential backoff with jitter
                // to 5 min so a sleeping desktop costs ~12
                // attempts/hour, not one a minute forever.
                // Kick (network change) interrupts the sleep.
                failures++
                val delay = reverseReconnectDelayMs(
                    failures, kotlin.random.Random.nextDouble())
                Routes.logThrottled(ctx, "reverse-backoff-${pc.id}",
                    "outside: reverse channel to ${pc.name} unreachable; " +
                        "retrying in ${delay / 1000}s")
                if (sleepQuiet(delay)) failures = 0 // kicked
                continue
            }
            val connectedAt = System.currentTimeMillis()
            sessions[pcId] = session
            DiagLog.log(ctx, "outside: reverse channel to ${pc.name} up " +
                "via $connectedKind " +
                "(desktop can push find requests; no mailbox needed)")
            var keepalives = 0
            var lastRttMs = -1L
            try {
                while (running.containsKey(pcId) && !session.isClosed()) {
                    if (!running.containsKey(pcId)) break
                    val kaStart = System.currentTimeMillis()
                    val (_, respBody) = session.request(
                        UUID.randomUUID().toString(),
                        "GET", "/power/status",
                        JSONObject()
                            .put("reverse_channel", true)
                            .put("_peer", Power.peerJson()),
                        10_000)
                    lastRttMs = System.currentTimeMillis() - kaStart
                    keepalives++
                    if (lastRttMs > 2_000)
                        DiagLog.log(ctx, "outside: reverse channel " +
                            "to ${pc.name} via $connectedKind " +
                            "keepalive slow rtt=${lastRttMs}ms " +
                            "(#$keepalives)")
                    Routes.cacheCandidates(ctx, pc, respBody)
                    // 20 s keepalive (was 45): a dead channel
                    // is noticed and rebuilt in seconds, and
                    // NAT state stays warm.
                    sleepQuiet(20_000)
                }
            } catch (e: InterruptedException) {
                // Kick (network change) interrupts the
                // keepalive wait: that is a deliberate
                // reconnect, not a drop or a failure.
                DiagLog.log(ctx, "outside: reverse channel to " +
                    "${pc.name} via $connectedKind kicked after " +
                    "${(System.currentTimeMillis() - connectedAt) / 1000}s; " +
                    "reconnecting on the new network")
                failures = 0
            } catch (e: Exception) {
                DiagLog.log(ctx, "outside: reverse channel to ${pc.name} " +
                    "via $connectedKind dropped " +
                    "(${e.javaClass.simpleName}) after " +
                    "${(System.currentTimeMillis() - connectedAt) / 1000}s " +
                    "keepalives=$keepalives last_rtt=${lastRttMs}ms; " +
                    "reconnecting")
            } finally {
                sessions.remove(pcId, session)
                session.close()
            }
            // A session that lived a minute proved the route:
            // reset the streak instantly. A connect that
            // dropped at once is another failure, so a
            // flapping route backs off instead of looping
            // every 5 s (patched 2026-12-25).
            if (System.currentTimeMillis() - connectedAt >= 60_000) {
                failures = 0
                // Proven route dropped: rebuild in ~1 s, not
                // after a backoff — recovery in seconds.
                sleepQuiet(1_000)
            } else {
                failures++
                if (sleepQuiet(reverseReconnectDelayMs(
                        failures,
                        kotlin.random.Random.nextDouble()))) {
                    failures = 0 // kicked
                }
            }
        }
    }

    private fun connect(ctx: Context, pc: PairedPc, token: String):
            Pair<TcpHs1Session, String>? {
        // (kind, host, port) — kind/masked only in logs.
        val presence = try { Routes.presence(ctx, pc) }
            catch (e: Exception) { null }
        val cand = presence?.first
        val lanTargets = lanTargets(pc.host, cand?.lanHost ?: "")
            .map { host ->
                (if (host == pc.host) "lan" else "lan-advertised") to host
            }
        val outsideTargets = mutableListOf<Triple<String, String, Int>>()
        if (cand != null) {
            cand.ipv6.forEach {
                outsideTargets += Triple("ipv6", it, pc.port) }
            if (cand.mappedHost.isNotEmpty())
                outsideTargets += Triple("mapped", cand.mappedHost,
                    cand.mappedPort)
        }
        // LAN first when it last proved itself (at home the
        // mapped hairpin refusing first only delays the
        // channel); mapped/IPv6 first when away, where LAN
        // would just time out. Advertised LAN included
        // either way (DHCP move, 2026-12-30).
        val lanFirst = Routes.lastRouteLabel(pc.id) == "LAN" ||
            System.currentTimeMillis() - Routes.lastLanSuccessMs() <
                10 * 60_000L
        val lanTriples = lanTargets.map {
            Triple(it.first, it.second, pc.port) }
        val targets = if (lanFirst) lanTriples + outsideTargets
            else outsideTargets + lanTriples
        val distinct = targets.distinctBy { it.second to it.third }
        Routes.logThrottled(ctx, "reverse-try-${pc.id}",
            "outside: reverse channel to ${pc.name} " +
                "trying ${distinct.joinToString(",") { it.first }}" +
                " presence_age=" +
                (presence?.let { "${nowSecs() - it.second}s" }
                    ?: "none") +
                " paired_lan=${maskHost(pc.host)} " +
                "advertised_lan=${maskHost(cand?.lanHost ?: "")} " +
                "mapped=${maskHost(cand?.mappedHost ?: "")}" +
                if (cand == null) " (no cached candidates)" else "")
        for ((kind, host, port) in distinct) {
            val startedMs = System.currentTimeMillis()
            try {
                val session = TcpHs1Session.connect(ctx, host, port, token,
                    pc.machineId, 3_000)
                DiagLog.log(ctx, "outside: reverse channel to " +
                    "${pc.name} connected via $kind in " +
                    "${System.currentTimeMillis() - startedMs}ms")
                return session to kind
            } catch (e: Exception) {
                Routes.logThrottled(ctx, "reverse-fail-${pc.id}-$kind",
                    "outside: reverse channel to " +
                        "${pc.name} $kind failed " +
                        "(${e.javaClass.simpleName}) after " +
                        "${System.currentTimeMillis() - startedMs}ms")
            }
        }
        return null
    }
}
