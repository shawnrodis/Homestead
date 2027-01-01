package com.shawnrodis.homesteadcompanion

import org.json.JSONObject
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicInteger

/** v0.9.0 optimization logic: backoff, coalescing, log
 *  throttle, LAN-first, wake batching, delta merge, relay
 *  compression, caches, write batching, image sizing. */
class LadderBackoffTest {
    @org.junit.Test fun flapGraceFirstFailureOnly() {
        val b = LadderBackoff()
        org.junit.Assert.assertEquals(10_000L,
            b.noteFailure(0, RouteUrgency.POLL_FOREGROUND,
                "x", recentlyReachable = true))
        // Second failure escalates to the asleep ladder.
        org.junit.Assert.assertEquals(60_000L,
            b.noteFailure(10_000, RouteUrgency.POLL_FOREGROUND,
                "x", recentlyReachable = true))
    }

    @Test fun doublesToForegroundCap() {
        val b = LadderBackoff()
        var now = 0L
        val delays = (1..6).map {
            val d = b.noteFailure(now, RouteUrgency.POLL_FOREGROUND, "x")
            now += d
            d
        }
        assertEquals(
            listOf(30_000L, 60_000L, 120_000L, 120_000L, 120_000L, 120_000L),
            delays)
    }

    @Test fun backgroundCapIsFifteenMinutes() {
        val b = LadderBackoff()
        var now = 0L
        var last = 0L
        repeat(10) {
            last = b.noteFailure(now, RouteUrgency.POLL_BACKGROUND, "x")
            now += last
        }
        assertEquals(15 * 60_000L, last)
    }

    @Test fun manualNeverArmsAndNeverSkips() {
        val b = LadderBackoff()
        assertEquals(0L, b.noteFailure(0, RouteUrgency.MANUAL, "x"))
        assertFalse(b.shouldSkip(0, RouteUrgency.MANUAL))
        b.noteFailure(0, RouteUrgency.POLL_FOREGROUND, "asleep")
        assertTrue(b.shouldSkip(1_000, RouteUrgency.POLL_FOREGROUND))
        assertFalse(b.shouldSkip(1_000, RouteUrgency.MANUAL))
        assertFalse(b.shouldSkip(31_000, RouteUrgency.POLL_FOREGROUND))
    }

    @Test fun resetIsInstant() {
        val b = LadderBackoff()
        repeat(4) { b.noteFailure(it * 1_000L, RouteUrgency.POLL_BACKGROUND, "x") }
        assertTrue(b.shouldSkip(5_000, RouteUrgency.POLL_BACKGROUND))
        b.reset()
        assertFalse(b.shouldSkip(5_000, RouteUrgency.POLL_BACKGROUND))
        assertEquals(30_000L,
            b.noteFailure(6_000, RouteUrgency.POLL_BACKGROUND, "x"))
    }
}

class StatsCoalescerTest {
    @Test fun concurrentSubscribersShareOneFetch() {
        val c = StatsCoalescer<Int>()
        val fetchCount = AtomicInteger(0)
        val pool = Executors.newFixedThreadPool(8)
        val gate = CountDownLatch(1)
        val results = java.util.Collections.synchronizedList(mutableListOf<Int>())
        repeat(8) {
            pool.submit {
                gate.await()
                results += c.get("pc", 900, { 1_000L }) {
                    fetchCount.incrementAndGet()
                    Thread.sleep(150)
                    42
                }
            }
        }
        gate.countDown()
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        assertEquals(1, fetchCount.get())
        assertEquals(List(8) { 42 }, results.sorted())
        assertTrue("coalesced=${c.coalesced.get()}",
            c.coalesced.get() + c.cacheHits.get() >= 7)
    }

    @Test fun ttlIsMinOfFetcherAndCaller() {
        val c = StatsCoalescer<Int>()
        var now = 0L
        var fetches = 0
        // Widget fetches under a long TTL...
        assertEquals(1, c.get("pc", 60_000, { now }) { ++fetches })
        now = 5_000
        // ...the 1 s foreground card must NOT reuse it at 5 s.
        assertEquals(2, c.get("pc", 900, { now }) { ++fetches })
        now = 5_500
        // The widget reuses the card's fresh entry.
        assertEquals(2, c.get("pc", 60_000, { now }) { ++fetches })
        assertEquals(2, fetches)
    }

    @Test fun failurePropagatesToWaitersAndRetriesNextTime() {
        val c = StatsCoalescer<Int>()
        var attempts = 0
        try {
            c.get("pc", 900, { 0L }) {
                attempts++; throw RuntimeException("asleep")
            }
            throw AssertionError("should have thrown")
        } catch (e: RuntimeException) {
            assertEquals("asleep", e.message)
        }
        assertEquals(7, c.get("pc", 900, { 0L }) { attempts++; 7 })
        assertEquals(2, attempts)
    }
}

class LogThrottleTest {
    @Test fun firstAndChangeLogRepeatsSummarize() {
        val t = LogThrottle()
        assertTrue(t.shouldLog("route", "LAN failed", 0))
        assertFalse(t.shouldLog("route", "LAN failed", 1_000))
        assertFalse(t.shouldLog("route", "LAN failed", 2_000))
        // Recovery (different message) logs immediately.
        assertTrue(t.shouldLog("route", "LAN ok", 3_000))
        assertFalse(t.shouldLog("route", "LAN ok", 4_000))
        // Summary only after the window, with the count.
        assertTrue(t.summaries(60_000).isEmpty())
        val s = t.summaries(3_000 + 5 * 60_000)
        assertEquals(1, s.size)
        assertTrue(s[0].contains("1 repeat"))
        // Counter reset by the summary.
        assertTrue(t.summaries(3_000 + 10 * 60_000).isEmpty())
    }

    @Test fun hiddenReasonChangeAlwaysLogs() {
        val t = LogThrottle()
        assertTrue(t.shouldLog("watts", "hidden: no sensor", 0))
        assertFalse(t.shouldLog("watts", "hidden: no sensor", 1_000))
        assertTrue(t.shouldLog("watts", "rendered", 2_000))
        assertTrue(t.shouldLog("watts", "hidden: no watts object", 3_000))
    }
}

class LanFirstTest {
    private fun decide(
        wifi: Boolean = true, lanAgeMs: Long = 60_000,
        up: Boolean = false, auth: Boolean = false,
        perm: Boolean = false, profile: Boolean = true,
    ) = LanFirst.decide(profile, up, auth, perm, wifi,
        nowMs = 1_000_000L, lastLanSuccessMs = 1_000_000L - lanAgeMs)

    @Test fun defersOnWifiUntilLanVerdict() {
        assertEquals(LanFirstDecision.DEFER_LAN_PROBE, decide())
        // 5G (no Wi-Fi): start exactly as before.
        assertEquals(LanFirstDecision.START_NOW, decide(wifi = false))
        // Stale LAN proof (morning open at home): still defer —
        // the old freshness rule raced the first LAN poll and
        // connected on home Wi-Fi.
        assertEquals(LanFirstDecision.DEFER_LAN_PROBE,
            decide(lanAgeMs = 11 * 60_000))
        // Never proven: still defer on Wi-Fi; the LAN probe
        // failure is what starts the tunnel.
        assertEquals(LanFirstDecision.DEFER_LAN_PROBE,
            LanFirst.decide(true, false, false, false, true, 0, 1_000_000))
    }

    @Test fun blockedAndUpStatesUnchanged() {
        assertEquals(LanFirstDecision.ALREADY_UP, decide(up = true))
        assertEquals(LanFirstDecision.BLOCKED, decide(auth = true))
        assertEquals(LanFirstDecision.BLOCKED, decide(perm = true))
        assertEquals(LanFirstDecision.BLOCKED, decide(profile = false))
    }
}

class HomeProofTest {
    private val now = 10_000_000L

    @Test fun recentLanOrMappedCounts() {
        // LAN answered minutes earlier, direct probe now
        // timing out: still home proof.
        assertEquals("lan", HomeProof.freshSource(
            now - 3 * 60_000, 0, now))
        // Desktops answer via mapped on Wi-Fi while direct
        // LAN times out: home proof, no tunnel.
        assertEquals("mapped", HomeProof.freshSource(
            0, now - 30_000, now))
        assertEquals("lan+mapped", HomeProof.freshSource(
            now - 60_000, now - 30_000, now))
    }

    @Test fun staleOrNeverIsNoProof() {
        assertNull(HomeProof.freshSource(0, 0, now))
        assertNull(HomeProof.freshSource(
            now - HomeProof.WINDOW_MS, 0, now))
        assertNull(HomeProof.freshSource(
            0, now - HomeProof.WINDOW_MS - 1, now))
        // One fresh source still counts beside a stale one.
        assertEquals("mapped", HomeProof.freshSource(
            now - HomeProof.WINDOW_MS - 1, now - 1_000, now))
    }

    @Test fun lanLeadsAtHomeOverMapped() {
        // Fresh LAN proof on Wi-Fi: LAN leads, Mapped is
        // fallback (BOSS MAC field 2026-12-30).
        assertTrue(HomeProof.lanLeadsAtHome(
            "Mapped", now - 60_000, now, onWifi = true))
        assertTrue(HomeProof.lanLeadsAtHome(
            "Punch", now - 60_000, now, onWifi = true))
        // Away: stale LAN proof or off Wi-Fi keeps the
        // proven outside route leading.
        assertFalse(HomeProof.lanLeadsAtHome(
            "Mapped", now - HomeProof.WINDOW_MS, now,
            onWifi = true))
        assertFalse(HomeProof.lanLeadsAtHome(
            "Mapped", now - 60_000, now, onWifi = false))
        assertFalse(HomeProof.lanLeadsAtHome(
            "Mapped", 0, now, onWifi = true))
        // VPN/IPv6/LAN preferences untouched.
        assertFalse(HomeProof.lanLeadsAtHome(
            "VPN", now - 60_000, now, onWifi = true))
        assertFalse(HomeProof.lanLeadsAtHome(
            "LAN", now - 60_000, now, onWifi = true))
        assertFalse(HomeProof.lanLeadsAtHome(
            null, now - 60_000, now, onWifi = true))
    }

    @Test fun ageSecsForLogs() {
        assertEquals(-1L, HomeProof.ageSecs(0, now))
        assertEquals(90L, HomeProof.ageSecs(now - 90_500, now))
    }
}

class LanProbeTrackerTest {
    @Test fun oneAsleepPcIsNotAVerdict() {
        // Shawn's 09:11 log: asleep PC refused in the same
        // second the app opened, awake PC answered via LAN
        // in that same second. One failure of three must
        // never start the tunnel.
        val t = LanProbeTracker(setOf("a", "b", "c"), 0)
        assertFalse(t.recordFailure("a", 0))
        assertFalse(t.verdictDue(1_000))
        assertEquals(1, t.failedCount)
        assertFalse(t.allFailed)
    }

    @Test fun allFailedWaitsForGrace() {
        val t = LanProbeTracker(setOf("a", "b"), 0)
        assertFalse(t.recordFailure("a", 0))
        // Both refused instantly: still no verdict until
        // the grace window elapses.
        assertFalse(t.recordFailure("b", 100))
        assertTrue(t.allFailed)
        assertFalse(t.verdictDue(LanFirst.PROBE_GRACE_MS - 1))
        assertTrue(t.verdictDue(LanFirst.PROBE_GRACE_MS))
    }

    @Test fun duplicateFailureCountsOnce() {
        val t = LanProbeTracker(setOf("a", "b"), 0)
        t.recordFailure("a", 0)
        t.recordFailure("a", 500)
        assertEquals(1, t.failedCount)
        assertFalse(t.allFailed)
    }

    @Test fun maxWaitCapsPartialReport() {
        val t = LanProbeTracker(setOf("a", "b", "c"), 0)
        t.recordFailure("a", 0)
        assertFalse(t.verdictDue(LanFirst.PROBE_MAX_WAIT_MS - 1))
        assertTrue(t.verdictDue(LanFirst.PROBE_MAX_WAIT_MS))
    }

    @Test fun noPairedPcsVerdictsAtCap() {
        val t = LanProbeTracker(emptySet(), 0)
        assertFalse(t.verdictDue(LanFirst.PROBE_GRACE_MS))
        assertTrue(t.verdictDue(LanFirst.PROBE_MAX_WAIT_MS))
    }
}

class WakeBatchTest {
    @Test fun alignsToGrid() {
        assertEquals(0L, WakeBatch.initialDelayMs(3_600_000, 1_800_000))
        assertEquals(900_000L, WakeBatch.initialDelayMs(900_000, 1_800_000))
        assertEquals(1L, WakeBatch.initialDelayMs(1_799_999, 1_800_000))
        assertEquals(0L, WakeBatch.initialDelayMs(123, 0))
    }

    @Test fun alignedWakeupsFewer() {
        val periods = listOf(30L, 60L, 30L) // thermo, car, widget
        assertEquals(48L + 24 + 48, WakeBatch.wakeupsPerDay(periods, false))
        assertEquals(48L, WakeBatch.wakeupsPerDay(periods, true))
    }
}

class DeltaStatsTest {
    private fun payload(cpu: Double, gpuW: Double?, host: String) =
        JSONObject()
            .put("hostname", host)
            .put("cpu_pct", cpu)
            .put("ram_pct", 40.0)
            .put("watts", JSONObject()
                .put("cpu", 50.0)
                .put("gpu", gpuW ?: JSONObject.NULL)
                .put("total", 50.0 + (gpuW ?: 0.0)))
            .put("disk_drives", org.json.JSONArray()
                .put(JSONObject().put("name", "C:").put("read_mbps", 1.0)))

    @Test fun deltaMergeEqualsFull() {
        val rnd = java.util.Random(42)
        var prev = payload(10.0, 100.0, "DESKTOP")
        var merged = JSONObject(prev.toString())
        repeat(200) {
            val next = payload(
                rnd.nextInt(100).toDouble(),
                if (rnd.nextBoolean()) rnd.nextInt(300).toDouble() else null,
                if (rnd.nextInt(20) == 0) "SERVER" else "DESKTOP")
            val delta = DeltaStats.diff(prev, next)
            merged = DeltaStats.merge(merged, delta)
            assertTrue("round $it delta=$delta",
                DeltaStats.jsonEquals(merged, next))
            prev = next
        }
    }

    @Test fun unchangedFieldsOmitted() {
        val a = payload(10.0, 100.0, "DESKTOP")
        val b = payload(11.0, 100.0, "DESKTOP")
        val d = DeltaStats.diff(a, b)
        assertEquals(setOf("cpu_pct"), d.keys().asSequence().toSet())
        // Nested: only watts.gpu changes.
        val c = payload(10.0, 120.0, "DESKTOP")
        val d2 = DeltaStats.diff(a, c)
        assertEquals(setOf("watts"), d2.keys().asSequence().toSet())
        assertTrue(d2.getJSONObject("watts").has("gpu"))
        assertFalse(d2.getJSONObject("watts").has("cpu"))
    }

    @Test fun deltaIsMuchSmallerThanFull() {
        val a = payload(10.0, 100.0, "DESKTOP-SHAWNR")
        val b = payload(11.0, 101.0, "DESKTOP-SHAWNR")
        val full = b.toString().length
        val delta = DeltaStats.diff(a, b).toString().length
        assertTrue("full=$full delta=$delta", delta < full / 2)
    }
}

class RelayCodecTest {
    private fun frame() = JSONObject()
        .put("kind", "relay-resp").put("v", 1)
        .put("id", "12345678-1234-1234-1234-123456789abc")
        .put("machine_id", "abcdef0123456789")
        .put("status", 200)
        .put("body", JSONObject()
            .put("hostname", "DESKTOP-SHAWNR")
            .put("cpu_pct", 23.5).put("ram_pct", 61.2)
            .put("gpu_name", "NVIDIA GeForce RTX 3080 Ti")
            .put("watts", JSONObject().put("cpu", 59.0)
                .put("gpu", 128.0).put("total", 187.0)
                .put("max", 450.0)
                .put("source", "cpu intel rapl msr measured (pawnio), gpu measured"))
            .put("disk_drives", org.json.JSONArray()
                .put(JSONObject().put("name", "C:")
                    .put("read_mbps", 12.5).put("write_mbps", 3.25)
                    .put("active_pct", 18.0))
                .put(JSONObject().put("name", "D:")
                    .put("read_mbps", 0.5).put("write_mbps", 0.25)
                    .put("active_pct", 2.0)))
            .put("outside", JSONObject()
                .put("enabled", true).put("paired", true)
                .put("candidates", JSONObject()
                    .put("srflx", "203.0.113.7:18781")
                    .put("mapped", "203.0.113.7:18781")
                    .put("lan", "192.168.1.50:18781")))
            .put("plug", JSONObject().put("associated", true)
                .put("device_id", "0123456789abcdef0123")))

    @Test fun roundTripAndShrinks() {
        val f = frame()
        val encoded = RelayCodec.encode(f, peerSupportsZ = true)
        assertEquals(1, encoded.optInt("z"))
        assertTrue(encoded.toString().length < f.toString().length)
        val back = RelayCodec.decode(encoded)!!
        assertTrue(DeltaStats.jsonEquals(back, f))
    }

    @Test fun oldPeerGetsPlainFrame() {
        val f = frame()
        val encoded = RelayCodec.encode(f, peerSupportsZ = false)
        assertFalse(encoded.has("z"))
        assertTrue(DeltaStats.jsonEquals(RelayCodec.decode(encoded)!!, f))
    }

    @Test fun bombAndTamperRejected() {
        // Declared size over the cap.
        val bomb = JSONObject().put("z", 1)
            .put("n", RelayCodec.MAX_INFLATED + 1).put("d", "AAAA")
        assertNull(RelayCodec.decode(bomb))
        // Highly compressible payload claiming a small size:
        // inflate must stop at the cap, not allocate the bomb.
        val big = ByteArray(200_000) { 0 }
        val packed = RelayCodec.deflate(big)
        assertNull(RelayCodec.inflateCapped(packed, 1_000))
        // Size mismatch.
        val f = frame()
        val encoded = RelayCodec.encode(f, true)
        encoded.put("n", encoded.getInt("n") - 1)
        assertNull(RelayCodec.decode(encoded))
        // Garbage base64.
        assertNull(RelayCodec.decode(
            JSONObject().put("z", 1).put("n", 10).put("d", "!!!")))
    }
}

class CacheAndBatchTest {
    @Test fun ttlCacheExpiryAndInvalidation() {
        val c = TtlCache<String, Int>(1_000)
        c.put("a", 1, 0)
        assertEquals(1, c.get("a", 500))
        assertNull(c.get("a", 1_500)) // expired
        c.put("a", 2, 2_000)
        c.invalidate("a")
        assertNull(c.get("a", 2_100))
        assertEquals(1L, c.hits.get())
        assertEquals(2L, c.misses.get())
    }

    @Test fun writeBatcherCoalescesAndFlushes() {
        val batches = mutableListOf<Map<String, String?>>()
        val b = WriteBatcher(quietMs = 2_000) { batches += it }
        b.put("activity", "1", 0)
        b.put("activity", "2", 500)
        b.put("layout", "x", 900)
        assertFalse(b.tick(1_500)) // still inside quiet window
        assertTrue(b.tick(3_000))
        assertEquals(1, batches.size)
        assertEquals("2", batches[0]["activity"]) // latest wins
        assertEquals("x", batches[0]["layout"])
        // Flush-on-quit persists pending immediately.
        b.put("activity", "3", 4_000)
        b.flush()
        assertEquals(2, batches.size)
        assertEquals(0, b.pendingCount())
    }

    @Test fun imageSampleSize() {
        // 960x540 camera frame into a 320x180 tile: sample 2
        // (480x270 decoded, still >= view, contain-fit intact).
        assertEquals(2, ImageSizing.sampleSize(960, 540, 320, 180))
        assertEquals(1, ImageSizing.sampleSize(480, 270, 320, 180))
        assertEquals(8, ImageSizing.sampleSize(3840, 2160, 480, 270)) // decoded exactly 480x270
        assertTrue(ImageSizing.decodedBytes(960, 540, 2) <
            ImageSizing.decodedBytes(960, 540, 1) / 3)
    }

    @Test fun gaugeStabilityAtDisplayPrecision() {
        assertFalse(GaugeStability.needsRecompose(
            23.4, "8.1/32 GB", 23.49, "8.1/32 GB"))
        assertTrue(GaugeStability.needsRecompose(
            23.4, "8.1/32 GB", 24.6, "8.1/32 GB"))
        assertTrue(GaugeStability.needsRecompose(
            null, "", 23.0, ""))
    }
}

class RouteOutageTest {
    @Test fun shortBlipStaysSilent() {
        assertNull(RouteOutage.recoveredLine(
            "PC", "LAN", 1_000L, 1, 10_000L))
        assertNull(RouteOutage.recoveredLine(
            "PC", "LAN", null, 0, 999_000L))
    }

    @Test fun realOutageNamesDurationAndFailures() {
        assertEquals(
            "routes: PC recovered via mapped after 180s " +
                "unreachable (3 full-ladder failure(s))",
            RouteOutage.recoveredLine(
                "PC", "mapped", 0L, 3, 180_000L))
    }
}

class RouteBudgetTest {
    @Test fun fleetLadderFitsFleetDeadline() {
        // Fleet lr-state timeout 15 s, fleet deadline 45 s.
        assertEquals(40_000L,
            ladderBudgetMs(15_000, RouteUrgency.MANUAL))
        assertTrue(ladderBudgetMs(15_000, RouteUrgency.MANUAL) < 45_000)
        assertEquals(12_000L,
            ladderBudgetMs(3_000, RouteUrgency.POLL_FOREGROUND))
    }
    @Test fun rungBudgetReservesLaterRungs() {
        assertEquals(2_500L, rungBudgetMs(2_500, 40_000, 5))
        // VPN cap 15 s cannot starve the four rungs after it.
        assertEquals(10_200L, rungBudgetMs(15_000, 15_000, 4))
        assertEquals(0L, rungBudgetMs(15_000, 500, 0))
        assertEquals(5_000L, rungBudgetMs(15_000, 5_000, 0))
    }
    @Test fun fleetCapAndSubBudgetSharing() {
        // Fleet catalog cap beats manual timeout+25 s;
        // manual actions without a cap are unchanged.
        assertEquals(15_000L, ladderBudgetMs(12_000,
            RouteUrgency.MANUAL, capMs = 15_000))
        assertEquals(9_000L, ladderBudgetMs(6_000,
            RouteUrgency.MANUAL, capMs = 9_000))
        assertEquals(45_000L, ladderBudgetMs(20_000,
            RouteUrgency.MANUAL))
        assertEquals(12_000L, ladderBudgetMs(3_000,
            RouteUrgency.POLL_FOREGROUND, capMs = 15_000))
        // Sub-steps share one rung budget with reserve.
        assertEquals(5_400L, subBudgetMs(6_000, 600, 8_000))
        assertEquals(4_000L, subBudgetMs(6_000, 600, 4_000))
        assertEquals(0L, subBudgetMs(500, 600, 8_000))
        // A whole fleet ladder of rung budgets fits the
        // 15 s cap: reserves keep later rungs alive and
        // no rung exceeds what remains.
        var remaining = 15_000L
        for (left in 5 downTo 0) {
            val rung = rungBudgetMs(12_000, remaining,
                left)
            assertTrue(rung in 0..remaining)
            remaining -= rung
        }
        assertTrue(remaining >= 0)
    }
    @Test fun lanTargetsIncludeAdvertised() {
        assertEquals(listOf("192.168.1.20"),
            lanTargets("192.168.1.20", "192.168.1.20"))
        assertEquals(listOf("192.168.1.20", "192.168.1.44"),
            lanTargets("192.168.1.20", "192.168.1.44"))
        assertEquals(listOf("192.168.1.44"),
            lanTargets("", "192.168.1.44"))
    }
    @Test fun maskHostHidesFullAddress() {
        assertEquals("192.168.x.x", maskHost("192.168.1.20"))
        assertEquals("203.0.x.x", maskHost("203.0.113.9"))
        assertEquals("none", maskHost(""))
    }
}

class BroadcastDiscoveryTest {
    @Test fun targetsFromPhoneLan() {
        assertEquals(
            listOf("192.168.1.255", "255.255.255.255"),
            broadcastTargets("192.168.1.44"))
        assertEquals(emptyList<String>(), broadcastTargets(""))
        assertEquals(emptyList<String>(),
            broadcastTargets("not-an-ip"))
    }
}

class NetworkClassTest {
    private val now = 10_000_000L

    @Test fun wifiNeedsFreshLanProofToBeHome() {
        assertEquals(NetworkClass.HOME_WIFI,
            classifyNetwork(true, false, false,
                now - 60_000, now))
        // Foreign Wi-Fi: associated, no LAN proof.
        assertEquals(NetworkClass.FOREIGN_WIFI,
            classifyNetwork(true, false, false, 0, now))
        assertEquals(NetworkClass.FOREIGN_WIFI,
            classifyNetwork(true, false, false,
                now - HomeProof.WINDOW_MS, now))
        // Gateway fingerprint match proves home even with
        // expired/absent LAN proof (app restart at home).
        assertEquals(NetworkClass.HOME_WIFI,
            classifyNetwork(true, false, false, 0, now,
                gatewayMatch = true))
        assertEquals(NetworkClass.CELLULAR,
            classifyNetwork(false, true, false,
                now - 60_000, now))
        assertEquals(NetworkClass.ETHERNET,
            classifyNetwork(false, false, true, 0, now))
        assertEquals(NetworkClass.NONE,
            classifyNetwork(false, false, false, 0, now))
        assertTrue(NetworkClass.FOREIGN_WIFI.away)
        assertTrue(NetworkClass.CELLULAR.away)
        assertFalse(NetworkClass.HOME_WIFI.away)
    }

    @Test fun awayLanCapIsCheap() {
        assertEquals(1_500, lanCapMs(
            NetworkClass.FOREIGN_WIFI,
            RouteUrgency.MANUAL, 6_000))
        assertEquals(900, lanCapMs(
            NetworkClass.CELLULAR,
            RouteUrgency.POLL_FOREGROUND, 4_000))
        assertEquals(6_000, lanCapMs(
            NetworkClass.HOME_WIFI,
            RouteUrgency.MANUAL, 9_000))
        assertEquals(2_500, lanCapMs(
            NetworkClass.UNKNOWN,
            RouteUrgency.POLL_FOREGROUND, 4_000))
    }

    @Test fun discoveryOnlyWhenItCanHelp() {
        // Away: broadcast to a foreign subnet.
        assertEquals(false to "away-network",
            lanDiscoveryDecision(
                NetworkClass.FOREIGN_WIFI,
                "192.168.1.20", "192.168.1.20", 10))
        assertEquals(false to "away-network",
            lanDiscoveryDecision(
                NetworkClass.CELLULAR,
                "192.168.1.20", "", null))
        // Home, fresh presence, same address failed:
        // dead, not moved.
        assertEquals(
            false to "fresh-presence-same-address",
            lanDiscoveryDecision(
                NetworkClass.HOME_WIFI,
                "192.168.1.20", "192.168.1.20", 60))
        // Home, moved or stale: knock.
        assertEquals(true to "advertised-differs",
            lanDiscoveryDecision(
                NetworkClass.HOME_WIFI,
                "192.168.1.20", "192.168.1.44", 60))
        assertEquals(true to "presence-stale",
            lanDiscoveryDecision(
                NetworkClass.HOME_WIFI,
                "192.168.1.20", "192.168.1.20", 9_965))
        assertEquals(true to "no-advertised-address",
            lanDiscoveryDecision(
                NetworkClass.HOME_WIFI,
                "192.168.1.20", "", null))
        // No known LAN address (paired public/mapped,
        // advertised empty): discovery by identity is
        // the only LAN path (field 2027-01-01).
        assertEquals(true to "no-lan-address-known",
            lanDiscoveryDecision(
                NetworkClass.HOME_WIFI,
                "73.171.1.2", "", 8_779,
                pairedIsLan = false,
                advertisedIsLan = false))
        // Unclassified keeps historical behavior.
        assertEquals(true to "unclassified-network",
            lanDiscoveryDecision(
                NetworkClass.ETHERNET,
                "192.168.1.20", "192.168.1.20", 60))
    }

    @Test fun manualWaitsOutShortMailboxGate() {
        assertEquals(15_000L, mailboxGateWaitMs(
            RouteUrgency.MANUAL, 15_000, 30_000))
        // 414 s gate (field 2027-01-01): too long.
        assertEquals(0L, mailboxGateWaitMs(
            RouteUrgency.MANUAL, 414_000, 60_000))
        // Polling never waits.
        assertEquals(0L, mailboxGateWaitMs(
            RouteUrgency.POLL_FOREGROUND, 5_000, 30_000))
        // Not enough ladder left after the wait.
        assertEquals(0L, mailboxGateWaitMs(
            RouteUrgency.MANUAL, 15_000, 16_000))
    }

    @Test fun failureClassNamesTheKind() {
        assertEquals("mailbox-rate-limited",
            routeFailureClass(mapOf(
                "Punch" to "skipped (mailbox " +
                    "rate-limited, backoff 414s left)"),
                NetworkClass.HOME_WIFI))
        assertEquals("stale-presence",
            routeFailureClass(mapOf(
                "Mapped" to "nothing answered " +
                    "(stale-presence age=9965s)"),
                NetworkClass.HOME_WIFI))
        assertEquals("away-no-route",
            routeFailureClass(mapOf(
                "LAN" to "LAN unreachable"),
                NetworkClass.CELLULAR))
        assertEquals("asleep-or-off-likely",
            routeFailureClass(mapOf(
                "LAN" to "LAN unreachable (SocketException)",
                "Mapped" to "mapping exists but " +
                    "nothing answered"),
                NetworkClass.HOME_WIFI))
    }
}

class VpnLastOrderTest {
    @Test fun awayDirectFirstVpnLast() {
        assertEquals(
            listOf("Mapped", "IPv6", "Punch", "Relay",
                "LAN", "VPN"),
            ladderOrderLabels(
                NetworkClass.FOREIGN_WIFI, false,
                "Mapped", false, false))
        assertEquals(
            listOf("Mapped", "IPv6", "Punch", "LAN", "VPN"),
            ladderOrderLabels(
                NetworkClass.CELLULAR, false,
                null, false, true))
    }

    @Test fun vpnNeverLeadsEvenTunnelUp() {
        assertEquals("VPN", ladderOrderLabels(
            NetworkClass.ETHERNET, true,
            "Mapped", false, false).last())
        assertEquals("LAN", ladderOrderLabels(
            NetworkClass.HOME_WIFI, true,
            null, false, false).first())
        assertEquals("VPN", ladderOrderLabels(
            NetworkClass.HOME_WIFI, true,
            "VPN", false, false).last())
    }

    @Test fun homeLanLeadsPreferredOtherwise() {
        assertEquals(
            listOf("LAN", "Mapped", "IPv6", "Punch",
                "Relay", "VPN"),
            ladderOrderLabels(
                NetworkClass.HOME_WIFI, false,
                "Mapped", true, false))
        assertEquals("Mapped", ladderOrderLabels(
            NetworkClass.ETHERNET, false,
            "Mapped", false, false).first())
        assertEquals("LAN", ladderOrderLabels(
            NetworkClass.UNKNOWN, false,
            "Relay", false, false).first())
    }

    @Test fun prewarmNever() {
        val now = 10_000_000L
        // VPN is last fallback: never pre-warmed, on
        // Wi-Fi or cellular; ladder reaches it last.
        assertFalse(tunnelPrewarmOnForeground(
            true, now - 60_000, now))
        assertFalse(tunnelPrewarmOnForeground(
            true, 0, now))
        assertFalse(tunnelPrewarmOnForeground(
            false, now - 60_000, now))
        assertFalse(tunnelPrewarmOnForeground(
            false, 0, now))
    }
}

class TunnelDownVerdictTest {
    @Test fun freshVerdictSkipsExpiredProbes() {
        val now = 10_000_000L
        // No verdict, no probe: probe.
        assertEquals(null, TunnelDown.skipReason(
            0, "", false, now))
        // Fresh verdict: skip, reason named.
        val skip = TunnelDown.skipReason(
            now - 5_000, "still connecting — state=connecting",
            false, now)
        assertTrue(skip!!.contains("cached 5s ago"))
        assertTrue(skip.contains("still connecting"))
        // Expired verdict: one call re-probes.
        assertEquals(null, TunnelDown.skipReason(
            now - TunnelDown.TTL_MS, "still connecting",
            false, now))
        // Single-flight: another call already waiting.
        assertTrue(TunnelDown.skipReason(
            0, "", true, now)!!.contains("single-flight"))
    }

    @Test fun onlyRealTunnelFailuresEarnVerdict() {
        assertTrue(TunnelDown.earnsVerdict(
            "still connecting — state=connecting"))
        assertTrue(TunnelDown.earnsVerdict(
            "another VPN is active (Android allows only one)"))
        // Instant / PC-side answers never poison.
        assertFalse(TunnelDown.earnsVerdict(
            "home network reachable — tunnel not needed"))
        assertFalse(TunnelDown.earnsVerdict(
            "waiting for LAN probe verdict (on Wi-Fi)"))
        assertFalse(TunnelDown.earnsVerdict(
            "tunnel is up but BOSS MAC did not answer"))
        assertFalse(TunnelDown.earnsVerdict(null))
    }

    @Test fun waitCapByConnectingAge() {
        assertEquals(2_803L, vpnWaitCapMs(0, 2_803))
        assertEquals(2_803L, vpnWaitCapMs(9_999, 2_803))
        assertEquals(1_000L, vpnWaitCapMs(10_000, 2_803))
        assertEquals(300L, vpnWaitCapMs(30_000, 2_803))
        assertEquals(200L, vpnWaitCapMs(60_000, 200))
    }
    @Test fun wolRelayCandidatesByRecencyNotRole() {
        fun pc(id: String, name: String) =
            PairedPc(id = id, name = name, host = "192.168.1.2")
        val pcs = listOf(
            pc("a", "SERVER-ONE"), pc("b", "LAPTOP"),
            pc("c", "DESKTOP"), pc("d", "NEVER-SEEN"))
        // Laptop proven reachable most recently beats the
        // server-named machine: no always-on assumption.
        val ordered = Power.relayCandidates(pcs, "c",
            mapOf("a" to 1_000L, "b" to 9_000L,
                  "c" to 99_000L, "d" to null))
        assertEquals(listOf("b", "a", "d"),
            ordered.map { it.id })
        // Target excluded even when most recent; unpaired
        // target (null) keeps everyone as a candidate.
        assertEquals(4, Power.relayCandidates(pcs, null,
            emptyMap()).size)
    }
}
