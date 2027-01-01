package com.shawnrodis.homesteadcompanion

import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.json.JSONArray
import org.json.JSONObject

/**
 * Pure optimization logic (v0.9.0): route-ladder backoff, stats
 * request coalescing, change-only log throttling, LAN-first VPN
 * decision, wakeup alignment, delta-stats merge, relay payload
 * compression, TTL caches, write debounce, DNS/STUN cache.
 * No Android framework calls in here, so JVM unit tests cover
 * every decision; callers supply the clock and the I/O.
 */

/** Why a route-ladder call is happening. Manual work (commands,
 *  pull-to-refresh, wake, test routes) is never backed off;
 *  polling is, with a longer cap in the background. */
enum class RouteUrgency { MANUAL, POLL_FOREGROUND, POLL_BACKGROUND }

/** Per-rung cooldown decision (pure). Cooldowns throttle
 *  polling only: an explicit user tap (MANUAL — Apps
 *  refresh, fleet fetch, stats refresh, any command)
 *  always climbs the ladder, even when every rung failed
 *  seconds ago while polling. Field 2026-12-28: DESKTOP
 *  read unreachable with every route "cooldown-skipped"
 *  on a manual Apps fetch while LAN stats had just
 *  worked. The last-proven rung also always tries.
 *  Returns seconds left when the rung should be skipped,
 *  else 0. */
/** Global mailbox (ntfy) 429 backoff. The quota is per
 *  phone/IP, not per computer or rung: a Punch 429 means
 *  Relay, presence polls, and the find subscription will
 *  429 too, and every extra attempt extends the limit
 *  (field 2026-12-30: punch/relay burning attempts while
 *  LAN had already recovered). One gate for all mailbox
 *  traffic: exponential 60 s -> 15 min cap per consecutive
 *  429, Retry-After honored up to the cap. Direct rungs
 *  (LAN/VPN/IPv6/Mapped) never consult it. Explicit Test
 *  routes bypasses it (one deliberate probe). */
object MailboxBackoff {
    @Volatile var strikes: Int = 0
        private set
    @Volatile var untilMs: Long = 0L
        private set

    /** Delay for the [strike]-th consecutive 429 (pure). */
    fun delayMs(strike: Int, retryAfterSecs: Long?): Long {
        var d = 60_000L
        repeat((strike - 1).coerceIn(0, 4)) {
            d = minOf(d * 2, 15 * 60_000L) }
        val retry = (retryAfterSecs ?: 0L) * 1000
        return minOf(15 * 60_000L, maxOf(d, retry))
    }

    /** Arm/extend on a 429; returns the delay now in
     *  force. A 429 inside an active window does not
     *  re-arm (no attempt should have been made). */
    @Synchronized
    fun note429(nowMs: Long, retryAfterSecs: Long?): Long {
        if (nowMs < untilMs) return untilMs - nowMs
        strikes++
        val delay = delayMs(strikes, retryAfterSecs)
        untilMs = nowMs + delay
        return delay
    }

    fun remainingMs(nowMs: Long): Long =
        maxOf(0L, untilMs - nowMs)

    /** A proven mailbox round trip ends the streak. */
    @Synchronized
    fun noteSuccess() { strikes = 0; untilMs = 0L }
}

fun rungCooldownSkipSecs(
    urgency: RouteUrgency, isLastRoute: Boolean,
    isRelay: Boolean, failedAtMs: Long, cooldownMs: Long,
    nowMs: Long,
): Long {
    if (urgency == RouteUrgency.MANUAL) return 0L
    if (!isRelay && isLastRoute) return 0L
    if (failedAtMs == 0L) return 0L
    val left = cooldownMs - (nowMs - failedAtMs)
    return if (left > 0) left / 1000 else 0L
}

/** Route outage recovery (pure): a full-ladder failure
 *  opens an outage; the next proven route closes it. Only
 *  outages >=15 s log — a single slow poll that recovers
 *  on the next try is not an outage worth a line. */
object RouteOutage {
    const val MIN_LOG_MS = 15_000L
    fun recoveredLine(pcName: String, rungLabel: String,
                      outageStartMs: Long?, failures: Int,
                      nowMs: Long): String? {
        val start = outageStartMs ?: return null
        val outageMs = nowMs - start
        if (outageMs < MIN_LOG_MS) return null
        return "routes: $pcName recovered via $rungLabel " +
            "after ${outageMs / 1000}s unreachable " +
            "($failures full-ladder failure(s))"
    }
}

/**
 * Exponential backoff after a FULL route-ladder failure for one
 * computer (every rung failed — it is asleep/off). 30 s doubling
 * to a 2-minute cap while the app is in the foreground (someone
 * may be watching it wake) and 15 minutes in the background.
 * Any success, manual action, foreground transition, network
 * change, wake press, or fresh presence resets it instantly —
 * callers invoke [reset] for those.
 */
class LadderBackoff {
    @Volatile var failures: Int = 0
        private set
    @Volatile var untilMs: Long = 0L
        private set
    @Volatile var lastMessage: String? = null
        private set

    fun delayFor(failureCount: Int, urgency: RouteUrgency): Long {
        if (urgency == RouteUrgency.MANUAL || failureCount <= 0) return 0L
        val cap = if (urgency == RouteUrgency.POLL_BACKGROUND)
            BG_CAP_MS else FG_CAP_MS
        var d = BASE_MS
        repeat(failureCount - 1) { d = minOf(d * 2, cap) }
        return minOf(d, cap)
    }

    /** True when a polling call should skip the network and
     *  replay the last failure instead of climbing the ladder. */
    fun shouldSkip(nowMs: Long, urgency: RouteUrgency): Boolean =
        urgency != RouteUrgency.MANUAL && failures > 0 && nowMs < untilMs

    /** Record a full-ladder failure; returns the backoff delay
     *  now in force (0 for manual calls, which never arm it). */
    @Synchronized
    fun noteFailure(nowMs: Long, urgency: RouteUrgency,
                    message: String,
                    recentlyReachable: Boolean = false): Long {
        lastMessage = message
        if (urgency == RouteUrgency.MANUAL) return 0L
        failures++
        // Flap grace: a computer reachable minutes ago that
        // stops answering (Mac power-nap / Wi-Fi roam,
        // 2026-12-30: 3 min all-route timeouts, then mapped
        // recovered) gets a short first backoff so recovery
        // is noticed in seconds, not after the 30-120 s
        // asleep ladder. Later failures escalate normally.
        val delay = if (recentlyReachable && failures == 1)
            FLAP_GRACE_MS else delayFor(failures, urgency)
        untilMs = nowMs + delay
        return delay
    }

    @Synchronized
    fun reset() {
        failures = 0
        untilMs = 0L
        lastMessage = null
    }

    companion object {
        const val BASE_MS = 30_000L
        const val FLAP_GRACE_MS = 10_000L
        const val FG_CAP_MS = 120_000L
        const val BG_CAP_MS = 15 * 60_000L
    }
}

/**
 * Shared stats sampler per computer: concurrent subscribers
 * (Computers card, Home card, activity check, widget) share ONE
 * in-flight request, and a result younger than the caller's TTL
 * is reused instead of refetched. An entry is only reused while
 * younger than BOTH the TTL it was fetched under and the
 * caller's TTL, so a background widget's long TTL can never
 * serve stale stats to the 1-second foreground card, while the
 * widget happily reuses the card's fresh result. Counters make
 * the saving measurable in the diagnostics log.
 */
class StatsCoalescer<T> {
    private class Entry<T>(val value: T, val atMs: Long, val ttlMs: Long)
    private class Flight<T> {
        val latch = CountDownLatch(1)
        @Volatile var value: T? = null
        @Volatile var error: Throwable? = null
    }

    private val entries = ConcurrentHashMap<String, Entry<T>>()
    private val flights = ConcurrentHashMap<String, Flight<T>>()
    val fetches = AtomicLong(0)
    val coalesced = AtomicLong(0)
    val cacheHits = AtomicLong(0)

    /** Blocking. [fetch] runs at most once per key at a time;
     *  waiters share its result (or its failure). */
    fun get(key: String, ttlMs: Long, nowMs: () -> Long, fetch: () -> T): T {
        entries[key]?.let { e ->
            if (nowMs() - e.atMs < minOf(e.ttlMs, ttlMs)) {
                cacheHits.incrementAndGet()
                return e.value
            }
        }
        val mine = Flight<T>()
        val existing = flights.putIfAbsent(key, mine)
        if (existing != null) {
            coalesced.incrementAndGet()
            // Bounded wait: a wedged fetch must not wedge every
            // subscriber forever; fall through to our own fetch.
            if (existing.latch.await(30, TimeUnit.SECONDS)) {
                existing.error?.let { throw it }
                existing.value?.let { return it }
            }
            return get(key, ttlMs, nowMs, fetch)
        }
        try {
            // Another flight may have landed while we registered.
            entries[key]?.let { e ->
                if (nowMs() - e.atMs < minOf(e.ttlMs, ttlMs)) {
                    cacheHits.incrementAndGet()
                    mine.value = e.value
                    return e.value
                }
            }
            fetches.incrementAndGet()
            val v = fetch()
            entries[key] = Entry(v, nowMs(), ttlMs)
            mine.value = v
            return v
        } catch (t: Throwable) {
            mine.error = t
            throw t
        } finally {
            flights.remove(key, mine)
            mine.latch.countDown()
        }
    }

    fun invalidate(key: String) { entries.remove(key) }
    fun counters(): String =
        "fetches=${fetches.get()} coalesced=${coalesced.get()} " +
            "cacheHits=${cacheHits.get()}"
}

/**
 * Change-only logging with a periodic summary. The first
 * occurrence of a message logs immediately (first failure,
 * recovery, hidden-reason — whatever the caller keys), repeats
 * of the SAME message are counted silently, and every
 * [SUMMARY_MS] a summary line reports how many repeats were
 * suppressed. A different message under the same key logs at
 * once, so state changes are never swallowed.
 */
class LogThrottle(private val summaryMs: Long = SUMMARY_MS) {
    private class Slot(
        var message: String, var lastLogMs: Long, var suppressed: Int,
    )
    private val slots = ConcurrentHashMap<String, Slot>()

    /** True = log this line now. */
    @Synchronized
    fun shouldLog(key: String, message: String, nowMs: Long): Boolean {
        val slot = slots[key]
        if (slot == null || slot.message != message) {
            slots[key] = Slot(message, nowMs, 0)
            return true
        }
        slot.suppressed++
        return false
    }

    /** Summary lines due at [nowMs] (suppressed repeats older
     *  than the summary window). Calling this resets those
     *  counters; the message itself stays the current state. */
    @Synchronized
    fun summaries(nowMs: Long): List<String> {
        val out = mutableListOf<String>()
        for ((key, slot) in slots) {
            if (slot.suppressed > 0 && nowMs - slot.lastLogMs >= summaryMs) {
                out += "$key: still \"${slot.message}\" " +
                    "(${slot.suppressed} repeat(s) suppressed in " +
                    "${summaryMs / 60_000} min)"
                slot.suppressed = 0
                slot.lastLogMs = nowMs
            }
        }
        return out
    }

    fun suppressedCount(key: String): Int = slots[key]?.suppressed ?: 0

    companion object { const val SUMMARY_MS = 5 * 60_000L }
}

/** LAN-first OpenVPN decision. On Wi-Fi the tunnel start on
 *  app-open is ALWAYS deferred until the route ladder's LAN
 *  probe actually fails — fresh LAN proof or not. The earlier
 *  rule (defer only with LAN proof <10 min old, probe window
 *  expiring into a start after 2.5 s) raced the first poll:
 *  a morning open at home started the tunnel before LAN was
 *  ever tried, while a later open deferred. Now: Wi-Fi means
 *  wait for the LAN verdict; LAN success keeps the tunnel
 *  off, LAN failure starts it (ladder VPN rung also starts
 *  it on demand), and leaving Wi-Fi while deferred starts
 *  it. Off Wi-Fi (5G) the tunnel starts exactly as before.
 *  Manual Connect in Accounts always starts immediately. */
enum class LanFirstDecision { START_NOW, DEFER_LAN_PROBE, ALREADY_UP, BLOCKED }

object LanFirst {
    /** How often a pending deferral re-checks whether Wi-Fi
     *  went away. Expiry never starts the tunnel by itself. */
    const val PROBE_WINDOW_MS = 15_000L
    /** Minimum time a deferral waits before a failure verdict
     *  can start the tunnel, even if every PC refuses fast. */
    const val PROBE_GRACE_MS = 6_000L
    /** Hard cap: if some paired PC never reports a LAN result
     *  (backoff, not polled), the verdict falls at this point
     *  instead of deferring forever on foreign Wi-Fi. */
    const val PROBE_MAX_WAIT_MS = 30_000L

    fun decide(
        hasProfile: Boolean,
        tunnelUpOrConnecting: Boolean,
        authFailed: Boolean,
        permissionNeeded: Boolean,
        onWifi: Boolean,
        @Suppress("UNUSED_PARAMETER") lastLanSuccessMs: Long,
        @Suppress("UNUSED_PARAMETER") nowMs: Long,
    ): LanFirstDecision = when {
        !hasProfile -> LanFirstDecision.BLOCKED
        tunnelUpOrConnecting -> LanFirstDecision.ALREADY_UP
        // Auth/permission states keep today's behaviour exactly:
        // no start attempt, no deferral bookkeeping.
        authFailed || permissionNeeded -> LanFirstDecision.BLOCKED
        onWifi -> LanFirstDecision.DEFER_LAN_PROBE
        else -> LanFirstDecision.START_NOW
    }
}

/** What counts as proof the tunnel is not needed on Wi-Fi.
 *  Direct LAN answering is the obvious proof, but it is not
 *  the only one: a desktop answering through the router's
 *  mapped port while the phone is on Wi-Fi (hairpin at home)
 *  means a working direct route already exists, and LAN
 *  having answered minutes ago means one transient LAN
 *  timeout (AP hiccup, desktop busy) must not start the
 *  tunnel either. Either source, fresh within the window,
 *  holds the LAN-probe failure verdict. Relay never counts:
 *  it answers from anywhere. Mapped off Wi-Fi never counts:
 *  that is the normal away route. */
object HomeProof {
    /** How long a LAN/mapped success keeps holding the
     *  tunnel off on Wi-Fi without a fresh success. Matches
     *  the route ladder's preferred-route freshness. */
    const val WINDOW_MS = 15 * 60_000L

    private fun fresh(atMs: Long, nowMs: Long): Boolean =
        atMs > 0 && nowMs - atMs < WINDOW_MS

    /** "lan", "mapped", "lan+mapped", or null when neither
     *  source is fresh. Caller gates mapped on Wi-Fi. */
    fun freshSource(
        lastLanSuccessMs: Long, lastMappedSuccessMs: Long,
        nowMs: Long,
    ): String? {
        val lan = fresh(lastLanSuccessMs, nowMs)
        val mapped = fresh(lastMappedSuccessMs, nowMs)
        return when {
            lan && mapped -> "lan+mapped"
            lan -> "lan"
            mapped -> "mapped"
            else -> null
        }
    }

    /** Age in whole seconds for decision logs, -1 = never. */
    fun ageSecs(atMs: Long, nowMs: Long): Long =
        if (atMs > 0) (nowMs - atMs) / 1000 else -1

    /** At home (fresh LAN proof from any paired computer
     *  while on Wi-Fi), LAN leads even for a computer
     *  whose last proven route was Mapped/Punch: mapped
     *  hairpin timing out at home burned ~12 s of a
     *  fleet fetch before the reverse channel connected
     *  via LAN (field 2026-12-30, BOSS MAC). Mapped stays
     *  in the ladder as fallback; away from home (stale
     *  LAN proof or off Wi-Fi) the proven outside route
     *  still leads. VPN/IPv6 preferences are untouched. */
    fun lanLeadsAtHome(preferredLabel: String?,
                       lastLanSuccessMs: Long,
                       nowMs: Long,
                       onWifi: Boolean): Boolean =
        onWifi && fresh(lastLanSuccessMs, nowMs) &&
            (preferredLabel == "Mapped" ||
                preferredLabel == "Punch")
}

/** Where the phone actually is, for ladder decisions
 *  (2027-01-01: out-of-network connectivity was bad and
 *  the log could not say why). Wi-Fi alone proves
 *  nothing — a café AP and the home AP look identical
 *  without an SSID (location permission, and it would
 *  leak into logs). Fresh LAN proof from any paired
 *  computer is what makes Wi-Fi "home"; Wi-Fi without
 *  it is foreign until a LAN answer says otherwise.
 *  Pure: caller supplies transports + proof stamp. */
enum class NetworkClass(val label: String) {
    HOME_WIFI("home-wifi"),
    FOREIGN_WIFI("foreign-wifi"),
    CELLULAR("cellular"),
    ETHERNET("ethernet"),
    NONE("none"),
    UNKNOWN("unknown");

    /** Away = the paired LAN addresses cannot answer
     *  directly; LAN is a cheap probe, not a rung worth
     *  seconds of ladder budget or a broadcast. */
    val away: Boolean
        get() = this == FOREIGN_WIFI || this == CELLULAR
}

fun classifyNetwork(wifi: Boolean, cellular: Boolean,
                    ethernet: Boolean,
                    lastLanSuccessMs: Long,
                    nowMs: Long,
                    gatewayMatch: Boolean = false): NetworkClass = when {
    // Home proof: fresh LAN answer, or the Wi-Fi gateway
    // matches the gateway recorded when LAN last answered
    // (2027-01-01: at home, proof expired/app restarted ->
    // "foreign-wifi", VPN led, LAN never got to prove home).
    wifi && (gatewayMatch || (lastLanSuccessMs > 0 &&
        nowMs - lastLanSuccessMs < HomeProof.WINDOW_MS)) ->
        NetworkClass.HOME_WIFI
    wifi -> NetworkClass.FOREIGN_WIFI
    ethernet -> NetworkClass.ETHERNET
    cellular -> NetworkClass.CELLULAR
    else -> NetworkClass.NONE
}

/** LAN rung cap by network class (pure). Away, the
 *  known-address connect can only fail (or hit a
 *  stranger's device at the same private address —
 *  token auth rejects it, but slowly): cap it short
 *  and give the seconds to VPN/IPv6/Mapped. At home
 *  or unclassified, keep the historical caps. */
fun lanCapMs(networkClass: NetworkClass,
             urgency: RouteUrgency,
             timeoutMs: Int): Int = when {
    networkClass.away && urgency == RouteUrgency.MANUAL ->
        minOf(timeoutMs, 1_500)
    networkClass.away -> minOf(timeoutMs, 900)
    urgency == RouteUrgency.MANUAL ->
        minOf(timeoutMs, 6_000)
    else -> minOf(timeoutMs, 2_500)
}

/** Broadcast-discovery decision (pure), with the
 *  reason named for the log. Discovery only helps
 *  when the desktop may have moved (DHCP) on a
 *  network it could be on. Away, the broadcast goes
 *  to a foreign subnet and can never answer — pure
 *  budget burn (field 2027-01-01: ~1 s of a 9 s
 *  ladder). At home with fresh presence advertising
 *  the same address that just failed, the machine
 *  is dead/asleep, not moved; discovery cannot fix
 *  that either. Everywhere else, keep knocking. */
fun lanDiscoveryDecision(
    networkClass: NetworkClass,
    pairedHost: String, advertisedHost: String,
    presenceAgeSecs: Long?,
    pairedIsLan: Boolean = true,
    advertisedIsLan: Boolean = true,
): Pair<Boolean, String> = when {
    networkClass.away -> false to "away-network"
    // No known LAN address at all (paired host is a
    // public/mapped address or empty, advertised too):
    // discovery by identity is the only LAN path left.
    // Field 2027-01-01: desktop alive at home, paired
    // address non-LAN, rung threw before discovery.
    !pairedIsLan && !advertisedIsLan ->
        true to "no-lan-address-known"
    networkClass != NetworkClass.HOME_WIFI ->
        true to "unclassified-network"
    advertisedHost.isEmpty() -> true to "no-advertised-address"
    advertisedHost != pairedHost ->
        true to "advertised-differs"
    presenceAgeSecs == null || presenceAgeSecs > 3_600 ->
        true to "presence-stale"
    else -> false to "fresh-presence-same-address"
}

/** Manual mailbox-gate fairness (pure): a manual
 *  Punch/Relay call whose 429 gate lifts soon waits
 *  it out inside the ladder budget instead of
 *  skipping the rung outright (field 2027-01-01:
 *  punch skipped with 414 s left on a manual fleet
 *  fetch — that one is too long to wait, but a
 *  20 s gate should not cost the whole rung).
 *  Polling never waits; the gate exists to stop
 *  quota burn. Returns ms to sleep, 0 = skip. */
fun mailboxGateWaitMs(urgency: RouteUrgency,
                      gateWaitMs: Long,
                      ladderRemainingMs: Long): Long =
    if (urgency == RouteUrgency.MANUAL &&
        gateWaitMs in 1..20_000 &&
        ladderRemainingMs > gateWaitMs + 2_000)
        gateWaitMs else 0L

/** Failure taxonomy for the final ladder message
 *  (pure): one named class so Copy-all says what
 *  kind of unreachable this was, not just that it
 *  was. Inputs are the per-rung outcome strings. */
fun routeFailureClass(outcomes: Map<String, String>,
                      networkClass: NetworkClass): String {
    val all = outcomes.values.joinToString(" ")
    return when {
        "429" in all || "rate-limited" in all ->
            "mailbox-rate-limited"
        "stale-presence" in all -> "stale-presence"
        networkClass.away -> "away-no-route"
        "LAN unreachable" in all &&
            ("nothing answered" in all ||
                "no presence" in all) ->
            "asleep-or-off-likely"
        else -> "no-route"
    }
}

/** Ladder order (pure). VPN is always the last
 *  fallback (Shawn 2027-01-01, superseding the earlier
 *  VPN-leads rule): Mapped/IPv6/Punch/Relay are faster
 *  and the tunnel stuck connecting must never tax a
 *  request that a direct route would answer in
 *  milliseconds. At home LAN leads; away, LAN is a
 *  cheap probe just before VPN (detects coming home).
 *  Relay sits before VPN because it needs no tunnel
 *  establishment; VPN last because it is the only rung
 *  that starts a system tunnel. A fresh proven route
 *  may lead except VPN/Relay. Labels in, labels out. */
fun ladderOrderLabels(
    networkClass: NetworkClass,
    tunnelConnected: Boolean,
    preferredLabel: String?,
    homeLanLead: Boolean,
    relayExcluded: Boolean,
): List<String> {
    val all = listOf("LAN", "Mapped", "IPv6", "Punch",
        "Relay", "VPN")
    val base = if (relayExcluded)
        all.filter { it != "Relay" } else all
    val ordered = if (networkClass.away) {
        // Away: direct routes first, LAN probe, VPN last.
        base.filter { it != "LAN" && it != "VPN" } +
            listOf("LAN", "VPN").filter { it in base }
    } else base
    if (!homeLanLead && !networkClass.away &&
        preferredLabel != null &&
        preferredLabel != "LAN" &&
        preferredLabel != "Relay" &&
        preferredLabel != "VPN" &&
        preferredLabel in ordered)
        return listOf(preferredLabel) +
            ordered.filter { it != preferredLabel }
    if (networkClass.away && preferredLabel != null &&
        preferredLabel in listOf("Mapped", "IPv6", "Punch"))
        return listOf(preferredLabel) +
            ordered.filter { it != preferredLabel }
    return ordered
}

/** Tunnel pre-warm decision on foreground (pure):
 *  Wi-Fi with fresh LAN proof defers (home); Wi-Fi
 *  without it is foreign until proven otherwise, so
 *  the tunnel starts now and a later LAN answer
 *  cancels it. The old rule deferred on ANY Wi-Fi
 *  until every PC failed LAN — foreign Wi-Fi paid
 *  the full LAN/Mapped ladder with the tunnel held
 *  off (field 2027-01-01). */
fun tunnelPrewarmOnForeground(
    onWifi: Boolean, lastLanSuccessMs: Long,
    nowMs: Long,
): Boolean = false
// VPN is the last fallback: never pre-warmed or
// started on foreground; the ladder starts it only
// when every earlier rung has failed, or the user
// explicitly asks (Test routes / Accounts).

/** Tunnel-down verdict (pure, 2027-01-01 field: away,
 *  tunnel stuck CONNECTING, EVERY request serially
 *  burned ~2.8 s on the VPN rung before Mapped answered
 *  in 20-100 ms — a Mapped success cleared the VPN
 *  failure stamp and manual calls bypass cooldowns, so
 *  nothing remembered the tunnel was down). One ladder
 *  call waits for the tunnel (single-flight probe);
 *  while its down verdict is fresh, or another call is
 *  already waiting, later calls skip the VPN wait and
 *  go straight to the next rung. The verdict never
 *  blocks a tunnel that has since connected — callers
 *  check connected first and clear it. TTL is short:
 *  after it, one call re-probes. */
object TunnelDown {
    const val TTL_MS = 30_000L

    /** Skip the VPN wait? Returns the named reason, or
     *  null to probe (caller claims the single flight). */
    fun skipReason(verdictAtMs: Long, verdictReason: String,
                   probeInFlight: Boolean,
                   nowMs: Long): String? = when {
        probeInFlight ->
            "tunnel probe already in flight (single-flight)"
        verdictAtMs > 0 && nowMs - verdictAtMs < TTL_MS ->
            "tunnel-down verdict cached " +
                "${(nowMs - verdictAtMs) / 1000}s ago: " +
                verdictReason
        else -> null
    }

    /** Only a wait that actually expired (or a hard
     *  tunnel failure) earns a verdict. Instant answers
     *  (home proof, LAN deferral, tunnel up but the PC
     *  silent) must not poison later calls. */
    fun earnsVerdict(message: String?): Boolean {
        val m = message ?: return false
        return m.startsWith("still connecting") ||
            m.startsWith("another VPN") ||
            m.contains("could not connect") ||
            m.contains("connection failed") ||
            m.contains("Server unreachable") ||
            m.contains("Server refused") ||
            m.contains("did not resolve") ||
            m.contains("TLS/certificate")
    }
}

/** VPN wait cap by connecting age (pure): a tunnel
 *  that just started gets the caller's full wait; one
 *  already connecting for a while has had its chance
 *  on earlier calls, so this call only glances at it
 *  before falling to Mapped. Explicit Test routes
 *  bypass this (their long wait is the point). */
fun vpnWaitCapMs(connectingAgeMs: Long,
                 requestedWaitMs: Long): Long = when {
    connectingAgeMs < 10_000 -> requestedWaitMs
    connectingAgeMs < 30_000 -> minOf(requestedWaitMs, 1_000L)
    else -> minOf(requestedWaitMs, 300L)
}

/** Align periodic background work to a shared epoch grid so
 *  car/thermostat/widget wakeups land in the same window
 *  instead of scattering across the hour. Returns the initial
 *  delay that puts the first run on the next grid boundary for
 *  [periodMs] (never negative, always < period). */
object WakeBatch {
    fun initialDelayMs(nowMs: Long, periodMs: Long): Long {
        if (periodMs <= 0) return 0L
        val into = ((nowMs % periodMs) + periodMs) % periodMs
        return if (into == 0L) 0L else periodMs - into
    }

    /** Estimated device wakeups per day for a set of periodic
     *  jobs, before (independent phases) vs after (aligned to
     *  the shared grid: jobs whose periods divide the longest
     *  period coincide with it). */
    fun wakeupsPerDay(periodsMin: List<Long>, aligned: Boolean): Long {
        if (periodsMin.isEmpty()) return 0L
        val perDay = periodsMin.map { 1440L / it.coerceAtLeast(1) }
        if (!aligned) return perDay.sum()
        // Aligned: every job fires on grid boundaries of its own
        // period; boundaries of a shorter period that coincide
        // with a longer one are shared. The union count is the
        // shortest period's count when periods divide each
        // other (the common 15/30/60 case).
        val shortest = periodsMin.min()
        return if (periodsMin.all { it % shortest == 0L })
            1440L / shortest
        else perDay.sum()
    }
}

/**
 * Delta stats payloads: the desktop sends only fields that
 * changed since the last payload THIS client acked by sequence
 * number; Companion merges onto its last full snapshot. A full
 * snapshot is sent on connect, on version change, on reconnect
 * (sequence gap / unknown base), and periodically as a
 * backstop. Merge is plain field replacement (nested objects
 * like "watts" merge field-wise too), so delta-merge == full
 * by construction — the tests prove it on generated payloads.
 */
object DeltaStats {
    const val FULL_EVERY = 60

    /** Changed top-level fields of [next] vs [prev]; nested
     *  objects recurse so watts.cpu alone can change. A field
     *  present in [prev] but absent in [next] is emitted as
     *  JSON null (deletion == null in this payload's schema). */
    fun diff(prev: JSONObject, next: JSONObject): JSONObject {
        val out = JSONObject()
        val keys = mutableSetOf<String>()
        prev.keys().forEach { keys += it }
        next.keys().forEach { keys += it }
        for (k in keys) {
            val a = if (prev.has(k)) prev.get(k) else JSONObject.NULL
            val b = if (next.has(k)) next.get(k) else JSONObject.NULL
            if (jsonEquals(a, b)) continue
            if (a is JSONObject && b is JSONObject) {
                val sub = diff(a, b)
                if (sub.length() > 0) out.put(k, sub)
            } else {
                out.put(k, b)
            }
        }
        return out
    }

    /** Merge [delta] onto [base], returning a new object.
     *  Nested objects merge field-wise; anything else replaces. */
    fun merge(base: JSONObject, delta: JSONObject): JSONObject {
        val out = JSONObject(base.toString())
        delta.keys().forEach { k ->
            val d = delta.get(k)
            val cur = if (out.has(k)) out.get(k) else null
            if (d is JSONObject && cur is JSONObject) {
                out.put(k, merge(cur, d))
            } else {
                out.put(k, d)
            }
        }
        return out
    }

    fun jsonEquals(a: Any?, b: Any?): Boolean = when {
        a === b -> true
        a == null || b == null -> false
        a is JSONObject && b is JSONObject -> {
            val ka = a.keys().asSequence().toSet()
            val kb = b.keys().asSequence().toSet()
            ka == kb && ka.all { jsonEquals(a.get(it), b.get(it)) }
        }
        a is JSONArray && b is JSONArray ->
            a.length() == b.length() &&
                (0 until a.length()).all { jsonEquals(a.get(it), b.get(it)) }
        a is Number && b is Number -> a.toDouble() == b.toDouble()
        else -> a == b
    }
}

/**
 * Relay payload compression, inside the sealed envelope only:
 * the frame JSON is deflated BEFORE AEAD sealing, never sent
 * compressed-but-plain. Negotiation is by capability flag in
 * the (sealed) presence/offer handshake: a peer that never
 * advertised "relay_z" only ever receives plain frames, and a
 * receiver accepts both, so old peers keep working untouched.
 * Decompression is capped — a frame that inflates past
 * [MAX_INFLATED] is rejected whole (bomb guard), as is any
 * frame whose declared size disagrees with the actual.
 */
object RelayCodec {
    const val MAX_INFLATED = 64 * 1024
    const val CAPABILITY = "relay_z"

    /** Sealed-frame plaintext marker: compressed frames carry
     *  "z":1 and the deflated JSON base64'd in "d"; plain
     *  frames are the JSON itself. The marker lives INSIDE the
     *  AEAD envelope, so it leaks nothing on the wire. */
    fun encode(frame: JSONObject, peerSupportsZ: Boolean): JSONObject {
        if (!peerSupportsZ) return frame
        val raw = frame.toString().toByteArray(Charsets.UTF_8)
        val deflated = deflate(raw)
        // Only compress when it actually wins; tiny frames stay
        // plain even between capable peers.
        if (deflated.size + 24 >= raw.size) return frame
        return JSONObject()
            .put("z", 1)
            .put("n", raw.size)
            .put("d", java.util.Base64.getEncoder()
                .encodeToString(deflated))
    }

    /** Inverse of [encode]; plain frames pass through. Returns
     *  null on any inconsistency (oversize, bad base64, size
     *  mismatch, trailing garbage). */
    fun decode(frame: JSONObject): JSONObject? {
        if (frame.optInt("z", 0) != 1) return frame
        val declared = frame.optInt("n", -1)
        if (declared !in 1..MAX_INFLATED) return null
        val packed = try {
            java.util.Base64.getDecoder()
                .decode(frame.optString("d"))
        } catch (e: Exception) { return null }
        if (packed.size > MAX_INFLATED) return null
        val raw = inflateCapped(packed, declared) ?: return null
        if (raw.size != declared) return null
        return try {
            JSONObject(String(raw, Charsets.UTF_8))
        } catch (e: Exception) { null }
    }

    fun deflate(raw: ByteArray): ByteArray {
        val d = java.util.zip.Deflater(
            java.util.zip.Deflater.BEST_COMPRESSION, true)
        d.setInput(raw)
        d.finish()
        val out = java.io.ByteArrayOutputStream(raw.size / 2 + 32)
        val buf = ByteArray(4096)
        while (!d.finished()) {
            val n = d.deflate(buf)
            if (n <= 0) break
            out.write(buf, 0, n)
        }
        d.end()
        return out.toByteArray()
    }

    /** Inflate with a hard output cap: returns null the moment
     *  output would exceed [cap], without allocating past it. */
    fun inflateCapped(packed: ByteArray, cap: Int): ByteArray? {
        if (cap !in 1..MAX_INFLATED) return null
        val inf = java.util.zip.Inflater(true)
        inf.setInput(packed)
        val out = ByteArray(cap)
        return try {
            var total = 0
            while (!inf.finished()) {
                if (total >= cap) {
                    // One more byte would exceed the cap: bomb
                    // or corrupt — reject unless exactly done.
                    val extra = ByteArray(1)
                    return if (inf.inflate(extra) == 0 && inf.finished())
                        out else null
                }
                val n = inf.inflate(out, total, cap - total)
                if (n == 0) {
                    if (inf.needsInput() || inf.needsDictionary())
                        return null
                    if (!inf.finished()) return null
                }
                total += n
            }
            if (total == cap) out else out.copyOf(total)
        } catch (e: Exception) {
            null
        } finally {
            inf.end()
        }
    }
}

/** Small TTL cache with hit/miss counters and explicit
 *  invalidation (weather readings, icon/thumbnail bytes, DNS
 *  answers, STUN reflexive candidates). Expiry is lazy: an
 *  entry past its TTL is a miss and is dropped on read. */
class TtlCache<K, V>(private val ttlMs: Long) {
    private class Slot<V>(val value: V, val atMs: Long)
    private val map = ConcurrentHashMap<K, Slot<V>>()
    val hits = AtomicLong(0)
    val misses = AtomicLong(0)

    fun get(key: K, nowMs: Long): V? {
        val slot = map[key]
        if (slot == null || nowMs - slot.atMs >= ttlMs) {
            if (slot != null) map.remove(key, slot)
            misses.incrementAndGet()
            return null
        }
        hits.incrementAndGet()
        return slot.value
    }

    fun put(key: K, value: V, nowMs: Long) {
        map[key] = Slot(value, nowMs)
    }

    fun invalidate(key: K) { map.remove(key) }
    fun invalidateAll() { map.clear() }
    fun counters(): String =
        "hits=${hits.get()} misses=${misses.get()}"
}

/**
 * Write debounce/batching for high-frequency state (activity
 * timestamps, layout, cached stats): writes coalesce inside a
 * quiet window, the latest value per key wins, and [flush]
 * (shutdown/quit/background) persists everything pending.
 * The sink decides durability (SharedPreferences apply is
 * already crash-safe for process death; the desktop side uses
 * atomic rename). Nothing is ever dropped silently: pending
 * keys are enumerable for the flush-on-quit path.
 */
class WriteBatcher(
    private val quietMs: Long = 2_000L,
    private val sink: (Map<String, String?>) -> Unit,
) {
    private val pending = LinkedHashMap<String, String?>()
    private var firstPendingMs: Long = 0L
    private var lastWriteMs: Long = 0L
    val batches = AtomicLong(0)
    val writesCoalesced = AtomicLong(0)

    @Synchronized
    fun put(key: String, value: String?, nowMs: Long) {
        if (pending.isEmpty()) firstPendingMs = nowMs
        if (pending.put(key, value) != null || pending.size > 1)
            writesCoalesced.incrementAndGet()
        lastWriteMs = nowMs
        // A steady stream must not starve persistence forever:
        // flush at 5x the quiet window even without a pause.
        if (nowMs - firstPendingMs >= quietMs * 5) flushLocked()
    }

    /** Flush if the quiet window has elapsed. Returns true if
     *  a batch was written. Callers tick this from an existing
     *  timer; it never spawns its own thread/wakeup. */
    @Synchronized
    fun tick(nowMs: Long): Boolean {
        if (pending.isEmpty()) return false
        if (nowMs - lastWriteMs < quietMs) return false
        flushLocked()
        return true
    }

    @Synchronized
    fun flush() {
        if (pending.isNotEmpty()) flushLocked()
    }

    private fun flushLocked() {
        val batch = LinkedHashMap(pending)
        pending.clear()
        batches.incrementAndGet()
        sink(batch)
    }

    @Synchronized
    fun pendingCount(): Int = pending.size
}

/** Display-size image decode math: the power-of-two sample
 *  factor that brings a decoded bitmap to at most ~2x the view
 *  size (never below the view size, contain-fit unchanged —
 *  the view still letterboxes exactly as before). */
object ImageSizing {
    fun sampleSize(srcW: Int, srcH: Int, viewW: Int, viewH: Int): Int {
        if (srcW <= 0 || srcH <= 0 || viewW <= 0 || viewH <= 0) return 1
        var sample = 1
        while (srcW / (sample * 2) >= viewW &&
            srcH / (sample * 2) >= viewH) {
            sample *= 2
        }
        return sample
    }

    /** RGBA bytes for a decode at [sample] — the memory the
     *  downsample actually saves, for the audit numbers. */
    fun decodedBytes(srcW: Int, srcH: Int, sample: Int): Long =
        (srcW / sample).toLong() * (srcH / sample).toLong() * 4L
}

/** Recomposition guard: a gauge row only needs to recompose
 *  when its displayed (rounded) value changes. Polls arrive
 *  every second with float noise; the row shows whole percents
 *  and one-decimal details, so equality is judged at display
 *  precision. Pure, so the audit claim is testable. */
object GaugeStability {
    fun displayKey(pct: Double?, detail: String): String =
        "${pct?.let { Math.round(it) } ?: -1}|$detail"

    fun needsRecompose(
        oldPct: Double?, oldDetail: String,
        newPct: Double?, newDetail: String,
    ): Boolean = displayKey(oldPct, oldDetail) !=
        displayKey(newPct, newDetail)
}

/** DNS cache (5-min TTL) for STUN servers and mapped hosts.
 *  Failures are never cached; network change invalidates.
 *  Literal IPs bypass. Counters via [counters]. */
object DnsCache {
    private val cache = TtlCache<String, java.net.InetAddress>(5 * 60_000L)
    fun resolve(host: String): java.net.InetAddress {
        if (host.all { it.isDigit() || it == '.' } || host.contains(':'))
            return java.net.InetAddress.getByName(host)
        cache.get(host, System.currentTimeMillis())?.let { return it }
        val addr = java.net.InetAddress.getByName(host)
        cache.put(host, addr, System.currentTimeMillis())
        return addr
    }
    fun invalidateAll() { cache.invalidateAll() }
    fun counters(): String = cache.counters()
}

/**
 * Per-PC LAN probe verdict for a LAN-first deferral. One
 * asleep PC refusing instantly (ConnectException in the same
 * second the app opens) is NOT a home-network verdict: the
 * tunnel may only start once EVERY paired PC has failed its
 * LAN attempt AND the grace window has elapsed — another PC
 * answering via LAN in that window proves home. If some PC
 * never reports, the max-wait cap still gives a verdict.
 */
class LanProbeTracker(
    val expectedIds: Set<String>,
    val startedMs: Long,
    val graceMs: Long = LanFirst.PROBE_GRACE_MS,
    val maxWaitMs: Long = LanFirst.PROBE_MAX_WAIT_MS,
) {
    private val failedAtMs = mutableMapOf<String, Long>()
    val failedCount: Int get() = failedAtMs.size
    val allFailed: Boolean
        get() = expectedIds.isNotEmpty() &&
            failedAtMs.keys.containsAll(expectedIds)

    /** Record one PC's LAN failure; true when the failure
     *  verdict is due (start the tunnel). */
    fun recordFailure(pcId: String, nowMs: Long): Boolean {
        if (pcId !in failedAtMs) failedAtMs[pcId] = nowMs
        return verdictDue(nowMs)
    }

    fun verdictDue(nowMs: Long): Boolean {
        val elapsed = nowMs - startedMs
        if (allFailed && elapsed >= graceMs) return true
        // Nobody reported at all (no paired PCs, or none
        // polled): still verdict at the cap, never defer
        // forever. A partial report also verdicts at the cap.
        return elapsed >= maxWaitMs
    }

    /** Ms until a verdict could fall, for scheduling. */
    fun msUntilVerdict(nowMs: Long): Long {
        val elapsed = nowMs - startedMs
        val target = if (allFailed) graceMs else maxWaitMs
        return (target - elapsed).coerceAtLeast(0)
    }
}

/** Transition + heartbeat log gate (pure): a state line
 *  logs on change, but flapping A-B-A inside the minimum
 *  interval is suppressed, and an unchanged state gets
 *  one heartbeat per heartbeat interval instead of a
 *  line every poll (field 2026-12-28: identical temps
 *  line every 5 s). */
class TransitionLogGate(
    private val minIntervalMs: Long = 30_000L,
    private val heartbeatMs: Long = 300_000L,
) {
    private var lastKey: String? = null
    private var lastLogMs: Long = 0L
    private var suppressed: Int = 0

    /** Returns the suffix to log with, or null to skip. */
    @Synchronized
    fun check(key: String, nowMs: Long): String? {
        val changed = key != lastKey
        val since = nowMs - lastLogMs
        return when {
            lastKey == null -> {
                lastKey = key; lastLogMs = nowMs; ""
            }
            changed && since >= minIntervalMs -> {
                val note = if (suppressed > 0)
                    " (+$suppressed flapped states suppressed)"
                    else ""
                suppressed = 0
                lastKey = key; lastLogMs = nowMs; note
            }
            changed -> { suppressed++; null }
            since >= heartbeatMs -> {
                lastLogMs = nowMs; " (heartbeat, unchanged)"
            }
            else -> null
        }
    }
}

/** Mask a host for logs (same shape as desktop): subnet
 *  class only, never the full address. Pure. */
fun maskHost(host: String): String {
    if (host.isEmpty()) return "none"
    val v4 = host.split(".")
    if (v4.size == 4 && v4.all { it.toIntOrNull() in 0..255 })
        return "${v4[0]}.${v4[1]}.x.x"
    if (host.contains(':'))
        return host.substringBefore(':') + ":…"
    return "host"
}

/** LAN targets in order: paired address first, then the
 *  desktop-advertised LAN candidate when it differs (DHCP
 *  move — the paired address alone stranded an awake Mac,
 *  2026-12-30). Pure. */
fun lanTargets(pairedHost: String, advertisedHost: String): List<String> =
    listOf(pairedHost, advertisedHost)
        .filter { it.isNotEmpty() }.distinct()

/**
 * Whole-ladder budget (pure). Each rung used to get the
 * caller's full timeout (or more), so a 15 s fleet call
 * could climb for 100 s+, blow the 45 s fleet deadline,
 * and hold the per-PC call lock the whole time. Manual
 * work gets caller timeout + 25 s for the extra rungs;
 * polling gets 4x its short timeout, still bounded. A
 * caller may cap the whole ladder tighter (fleet
 * catalog fetch: 15 s) without touching manual-action
 * or Test-routes budgets, which pass no cap.
 */
fun ladderBudgetMs(timeoutMs: Int, urgency: RouteUrgency,
                   capMs: Long? = null): Long {
    val base = when (urgency) {
        RouteUrgency.MANUAL ->
            minOf(timeoutMs.toLong() + 25_000L, 60_000L)
        else -> minOf(timeoutMs.toLong() * 4, 30_000L)
    }
    return if (capMs != null) minOf(base, capMs) else base
}

/** One rung's share of the remaining ladder budget: its
 *  own cap, but never so much that later rungs starve
 *  (reserve ~1.2 s each) and never past the deadline.
 *  0 = skip this rung. Pure. */
fun rungBudgetMs(capMs: Long, remainingMs: Long,
                 rungsLeftAfter: Int): Long {
    if (remainingMs < 800) return 0
    val reserve = rungsLeftAfter * 1_200L
    return minOf(capMs, maxOf(800L, remainingMs - reserve))
        .coerceAtMost(remainingMs)
}

/** Sub-step share inside one rung attempt (pure): a
 *  rung's steps (presence, publish, TCP, UDP, request)
 *  share the rung budget instead of each taking the
 *  full timeout — that stacking is how a 6 s fleet
 *  timeout produced 12-13 s LAN/Mapped rungs and a
 *  51 s Apps fetch (2026-12-30). [reserveMs] is kept
 *  for the steps after this one; 0 = no time left. */
fun subBudgetMs(remainingMs: Long, reserveMs: Long,
                capMs: Long): Long =
    minOf(capMs, remainingMs - reserveMs)
        .coerceAtLeast(0L)

/** LAN discovery slice inside the LAN rung cap (pure):
 *  known-address connects may not eat the whole cap on
 *  manual/test calls — broadcast discovery (punch +
 *  request) keeps a reserved share of the same cap, so
 *  discovery and connects share one hard deadline
 *  instead of stacking past it (field 2026-12-31:
 *  cap_ms=4200 actual_ms=9478). Polling keeps the full
 *  cap for known addresses; discovery there only runs
 *  when a fast refusal leaves room. Small caps reserve
 *  nothing — a slice too thin to answer helps nobody. */
fun lanDiscoveryReserveMs(capMs: Long,
                          manualOrTest: Boolean): Long {
    if (!manualOrTest || capMs < 2_400L) return 0L
    return minOf(1_600L, capMs / 3)
}

/** Milliseconds left until an epoch deadline (pure);
 *  never negative. Every sub-attempt inside a rung
 *  (connect, GET retry, discovery punch, request)
 *  budgets from this, never from the rung cap afresh. */
fun deadlineRemainingMs(deadlineMs: Long,
                        nowMs: Long): Long =
    (deadlineMs - nowMs).coerceAtLeast(0L)

/** Broadcast discovery targets for a phone LAN address:
 *  subnet broadcast (assumes /24, the home norm) plus the
 *  limited broadcast. Empty when not on a LAN. Pure. */
fun broadcastTargets(phoneLanHost: String): List<String> {
    val o = phoneLanHost.split(".")
    if (o.size != 4 || o.any { it.toIntOrNull() !in 0..255 })
        return emptyList()
    return listOf("${o[0]}.${o[1]}.${o[2]}.255",
        "255.255.255.255").distinct()
}

/** Identity-probe throttle (pure): a computer whose
 *  machine id is already known and was probed inside
 *  the window is not re-probed, even on a forced
 *  reconcile (pull-to-refresh used to identity-probe
 *  every computer every time). An unknown machine id
 *  always probes when forced (new pairing), and
 *  throttles to the same window otherwise so an
 *  asleep unknown computer is not ladder-climbed on
 *  every open. */
const val IDENTITY_PROBE_THROTTLE_MS = 10 * 60_000L
fun identityProbeDue(lastProbeMs: Long, nowMs: Long,
                     force: Boolean,
                     knownMachineId: Boolean): Boolean {
    if (lastProbeMs <= 0L) return true
    if (nowMs - lastProbeMs >= IDENTITY_PROBE_THROTTLE_MS)
        return true
    return force && !knownMachineId
}

/** IPv6 candidate failure throttle (pure): polling
 *  skips a candidate that failed inside the window;
 *  manual/test work always tries. */
const val IPV6_CANDIDATE_THROTTLE_MS = 60_000L
fun ipv6CandidateDue(lastFailMs: Long, nowMs: Long,
                     manualOrTest: Boolean): Boolean =
    manualOrTest || lastFailMs <= 0L ||
        nowMs - lastFailMs >= IPV6_CANDIDATE_THROTTLE_MS

/** Probe/cache counters: identity probes vs cache
 *  hits/throttled skips, IPv6 rung/candidate attempts,
 *  presence cache hits vs mailbox polls. Surfaced in
 *  Copy-all/reconcile log lines so probe load is
 *  measurable instead of guessed. */
object ProbeCounters {
    val identityProbes = AtomicLong(0)
    val identityCacheHits = AtomicLong(0)
    val identityThrottled = AtomicLong(0)
    val identityFailures = AtomicLong(0)
    val testIdentityProbes = AtomicLong(0)
    val ipv6RungAttempts = AtomicLong(0)
    val ipv6CandidateAttempts = AtomicLong(0)
    val ipv6CandidateThrottled = AtomicLong(0)
    val ipv6Successes = AtomicLong(0)
    val ipv6Failures = AtomicLong(0)
    val presenceCacheHits = AtomicLong(0)
    val presenceMailboxPolls = AtomicLong(0)
    val presenceThrottled = AtomicLong(0)

    fun counters(): String =
        "identity_probes=${identityProbes.get()} " +
            "identity_cache_hits=" +
            "${identityCacheHits.get()} " +
            "identity_throttled=" +
            "${identityThrottled.get()} " +
            "identity_failures=" +
            "${identityFailures.get()} " +
            "test_identity_probes=" +
            "${testIdentityProbes.get()} " +
            "ipv6_rung_attempts=" +
            "${ipv6RungAttempts.get()} " +
            "ipv6_candidate_attempts=" +
            "${ipv6CandidateAttempts.get()} " +
            "ipv6_candidate_throttled=" +
            "${ipv6CandidateThrottled.get()} " +
            "ipv6_successes=${ipv6Successes.get()} " +
            "ipv6_failures=${ipv6Failures.get()} " +
            "presence_cache_hits=" +
            "${presenceCacheHits.get()} " +
            "presence_mailbox_polls=" +
            "${presenceMailboxPolls.get()} " +
            "presence_throttled=" +
            "${presenceThrottled.get()}"
}
