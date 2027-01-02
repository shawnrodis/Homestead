package com.shawnrodis.homesteadcompanion

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test

/** JVM unit tests for the pure logic (no Android framework calls):
 *  Wake-on-LAN packet building, gauge math, refresh rates. */
class WolTest {
    @Test fun wattsGaugeGpuOnlyDerivesTotalAndMax() {
        // Field failure 2026-12-24: GPU measured, CPU absent,
        // total/max null in payload — gauge must still render.
        val (total, max) = Power.wattsGauge(null, null, 45.0, null)
        assertEquals(45.0, total!!, 0.001)
        assertEquals(100.0, max!!, 0.001)
        val (t2, m2) = Power.wattsGauge(145.0, 100.0, 45.0, 350.0)
        assertEquals(145.0, t2!!, 0.001)
        assertEquals(350.0, m2!!, 0.001)
        // Stale payload total never overrides the components
        // (field: total=375 cpu=59 gpu=128).
        val (t4, _) = Power.wattsGauge(375.0, 59.0, 128.0, 450.0)
        assertEquals(187.0, t4!!, 0.001)
        val (t5, _) = Power.wattsGauge(130.0, 56.0, null, 450.0)
        assertEquals(56.0, t5!!, 0.001)
        val (t3, m3) = Power.wattsGauge(null, null, null, null)
        assertNull(t3); assertNull(m3)
    }

    @Test fun thermalWarningThrottlingAndHotPackage() {
        // N100 field shape: package 83 C + throttling active.
        assertEquals("CPU thermal throttling \u00b7 package 83\u00b0C",
            Power.thermalWarning(83.0, 83.0, true))
        // Hot package warns even without a throttling bit.
        assertEquals("CPU package hot \u00b7 92\u00b0C",
            Power.thermalWarning(92.0, null, false))
        assertEquals("CPU package hot \u00b7 90\u00b0C",
            Power.thermalWarning(null, 90.0, null))
        // Normal / unknown never warns; no fabricated %.
        assertNull(Power.thermalWarning(83.0, 83.0, false))
        assertNull(Power.thermalWarning(83.0, 83.0, null))
        assertNull(Power.thermalWarning(null, null, null))
        assertEquals("CPU thermal throttling",
            Power.thermalWarning(null, null, true))
    }

    @Test fun gpuTempSourceLabelHonestProxy() {
        assertEquals(
            "GPU temp: Intel package DTS proxy " +
                "(not measured iGPU)",
            Power.gpuTempSourceLabel("intel",
                "intel-igpu/package-dts (proxy, " +
                    "not measured iGPU)"))
        assertEquals(
            "GPU temp: LibreHardwareMonitor/WMI (amd)",
            Power.gpuTempSourceLabel("amd",
                "libre/openhardwaremonitor wmi gpu temperature"))
        assertNull(Power.gpuTempSourceLabel("nvidia",
            "nvml temperature.gpu"))
        assertNull(Power.gpuTempSourceLabel(null, null))
    }

    @Test fun gpuSummaryMultiGpu() {
        assertNull(Power.gpuSummaryLines(
            listOf(Triple("UHD", "intel", 83.0))))
        val lines = Power.gpuSummaryLines(listOf(
            Triple("Intel UHD", "intel", 83.0),
            Triple("Intel Arc A770", "intel", null)))!!
        assertTrue(lines.contains("83\u00b0C"))
        assertTrue(lines.contains("temp unavailable"))
    }

    @Test fun versionHandshakeAndLogsErrors() {
        // Both ends named; older desktop reads unknown,
        // never blank (2026-12-28 handshake).
        val line = Power.desktopVersionLine(
            "2.10.0", "1798490000-abc1234",
            "1798490000-abc1234", "1798489007-52c740a",
            "desktop+service-sensors")
        assertTrue(line.contains("companion v"))
        assertTrue(line.contains("desktop v2.10.0"))
        assertTrue(line.contains("gui_build=1798490000-abc1234"))
        assertTrue(line.contains("service_build=1798489007-52c740a"))
        val old = Power.desktopVersionLine(null, null, null, null, null)
        assertTrue(old.contains("desktop vunknown"))
        assertTrue(old.contains("service_build=unknown"))
        // Peer identity carries version/code/build/platform.
        val peer = Power.peerJson()
        assertEquals("android", peer.getString("platform"))
        assertTrue(peer.getString("version").isNotEmpty())
        assertTrue(peer.getInt("code") > 0)
        assertTrue(peer.getString("build").isNotEmpty())
        assertTrue(Power.peerHeader().startsWith("HomesteadCompanion/"))
        // Fresher 1 s GPU temp vs 3 s sampled_ms clamps to 0 instead of negative age.
        assertEquals(0L, Power.tempAgeMs(10_000L, 12_582L))
        assertEquals(250L, Power.tempAgeMs(10_250L, 10_000L))
        assertNull(Power.tempAgeMs(null, 10_000L))
        assertNull(Power.tempAgeMs(10_000L, 0L))
        // Logs 404 = old desktop, distinctly not unreachable.
        val tooOld = Power.logsErrorMessage(404, "not found", "SERVER")
        assertTrue(tooOld.contains("too old"))
        assertTrue(tooOld.contains("SERVER"))
        val down = Power.logsErrorMessage(null, "timed out", "SERVER")
        assertTrue(down.contains("Could not fetch Homestead logs from SERVER"))
        assertTrue(!down.contains("too old"))
    }

    @Test fun stats404RecognizedOnEveryRung() {
        // Field 2026-12-24: over Mapped/Punch the HS1 layer
        // threw only the desktop's bare "not found", so the
        // delta-stats fallback never fired and gauges stayed
        // blank while sessions connected every 30 s.
        assertTrue(Power.isStats404(ApiException("not found")))
        assertTrue(Power.isStats404(
            ApiException("not found (HTTP 404)", status = 404)))
        assertTrue(Power.isStats404(ApiException(
            "SERVER power endpoint error (HTTP 404).")))
        assertTrue(!Power.isStats404(
            ApiException("refused the pairing", status = 401)))
        assertTrue(!Power.isStats404(
            ApiException("SERVER unreachable — asleep")))
    }

    @Test fun homeShowsOnlyConfirmedAwake() {
        val ids = listOf("mac", "desktop", "server")
        val activity = mapOf("mac" to 300L, "desktop" to 200L,
            "server" to 100L)
        // Nothing confirmed yet: no card, no checking flash.
        assertNull(Power.homeComputer(ids, emptySet(), activity))
        // Most recent awake auto-chosen.
        assertEquals("desktop", Power.homeComputer(
            ids, setOf("desktop", "server"), activity))
        // Most recent overall awake wins even if listed last.
        assertEquals("mac", Power.homeComputer(
            ids, setOf("mac", "server"), activity))
        // Most recent goes offline: fall to next most recent.
        assertEquals("server", Power.homeComputer(
            ids, setOf("server"), activity))
        // All offline: no computer section.
        assertNull(Power.homeComputer(ids, emptySet(), activity))
    }

    @Test fun wattageRowLivesInCardBodyUnderDisk() {
        // Field 2026-12-24: parse log said "rendered" but no
        // row showed — it was nested inside the macOS-only
        // wake-assertions block. Guard the composition order:
        // Disk row, then wattage row, then wake assertions.
        val src = listOf(
            "src/main/java/com/shawnrodis/homesteadcompanion/MainActivity.kt",
            "app/src/main/java/com/shawnrodis/homesteadcompanion/MainActivity.kt",
        ).map { java.io.File(it) }.first { it.exists() }.readText()
        val disk = src.indexOf("\"Disk\" +")
        val watts = src.indexOf("testTag(\"wattage-row\")")
        val wake = src.indexOf("st.wakeAssertions?.let")
        assertTrue("disk row found", disk >= 0)
        assertTrue("wattage row found", watts > disk)
        assertTrue("wattage row before wake block", wake > watts)
    }

    @Test fun stackedWattsBoundaryExact() {
        // 140 W measured, ~210 W estimated total, scale 600:
        // measured boundary at exactly 140/600 of the bar.
        val st = Gauges.stackedWatts(140.0, 210.0, 600.0, 450.0)!!
        assertEquals(140.0 / 600.0, st.measuredFrac, 0.0001)
        assertEquals(210.0 / 600.0, st.estFrac, 0.0001)
        assertEquals(600.0, st.scaleMax, 0.001)
        assertTrue(st.estSegs > 0)
        assertTrue(st.measuredSegs + st.estSegs <= Gauges.SEGMENTS)
        // No estimate: measured-only, measured scale.
        val m = Gauges.stackedWatts(140.0, null, null, 450.0)!!
        assertEquals(m.measuredFrac, m.estFrac, 0.0001)
        assertEquals(0, m.estSegs)
        // No measured: no gauge.
        assertNull(Gauges.stackedWatts(null, 210.0, 600.0, 450.0))
    }

    @Test fun parseMacColon() {
        assertArrayEquals(
            byteArrayOf(0xAA.toByte(), 0xBB.toByte(), 0xCC.toByte(),
                0xDD.toByte(), 0xEE.toByte(), 0xFF.toByte()),
            Wol.parseMac("AA:BB:CC:DD:EE:FF"))
    }

    @Test fun parseMacOtherSeparatorsAndBareHex() {
        val expected = Wol.parseMac("AA:BB:CC:DD:EE:FF")!!
        assertArrayEquals(expected, Wol.parseMac("aa-bb-cc-dd-ee-ff")!!)
        assertArrayEquals(expected, Wol.parseMac("aa.bb.cc.dd.ee.ff")!!)
        assertArrayEquals(expected, Wol.parseMac("aabbccddeeff")!!)
        assertArrayEquals(expected, Wol.parseMac("  AA:BB:CC:DD:EE:FF  ")!!)
    }

    @Test fun parseMacRejectsBadInput() {
        assertNull(Wol.parseMac(""))
        assertNull(Wol.parseMac("AA:BB:CC:DD:EE"))
        assertNull(Wol.parseMac("AA:BB:CC:DD:EE:FF:00"))
        assertNull(Wol.parseMac("GG:BB:CC:DD:EE:FF"))
        assertNull(Wol.parseMac("not a mac"))
    }

    @Test fun normalizeMacUppercases() {
        assertEquals("AA:BB:CC:DD:EE:FF", Wol.normalizeMac("aa-bb-cc-dd-ee-ff"))
        assertNull(Wol.normalizeMac("nope"))
    }

    @Test fun magicPacketShape() {
        val mac = Wol.parseMac("01:02:03:04:05:06")!!
        val packet = Wol.magicPacket(mac)
        assertEquals(102, packet.size)
        assertTrue(packet.copyOfRange(0, 6).all { it == 0xFF.toByte() })
        for (i in 0 until 16) {
            assertArrayEquals(mac, packet.copyOfRange(6 + i * 6, 12 + i * 6))
        }
    }
}

class GaugesTest {
    @Test fun voltageLitEndsAndClamps() {
        assertEquals(0, Gauges.voltageLit(11.0))
        assertEquals(0, Gauges.voltageLit(10.0))
        assertEquals(Gauges.SEGMENTS, Gauges.voltageLit(12.7))
        assertEquals(Gauges.SEGMENTS, Gauges.voltageLit(14.4))
        assertEquals(5, Gauges.voltageLit(11.85))
    }

    @Test fun carDataStaleUsesCarTimestampNotFetch() {
        val now = 1_700_000_000_000L
        // Unknown car timestamp is stale even if just fetched:
        // cached engine-running data must not read as fresh.
        assertEquals(true, Gauges.carDataStale(null, now))
        assertEquals(false, Gauges.carDataStale(now - 29 * 60_000L, now))
        // 2027-01-01 mismatch: 1 hr old is stale.
        assertEquals(true, Gauges.carDataStale(now - 60 * 60_000L, now))
        assertEquals(true, Gauges.carDataLabel(now - 5 * 60_000L, now, now)
            .startsWith("Car reported 5 min ago · "))
        val stale = Gauges.carDataLabel(
            now - 60 * 60_000L, now - 11 * 60_000L, now)
        assertTrue(stale.startsWith("⚠ Stale — car last reported"))
        assertTrue(stale.contains("(1 hr ago)"))
        assertTrue(stale.contains("checked DroneMobile"))
        assertEquals(true, Gauges.carDataLabel(null, now, now)
            .startsWith("⚠ Stale — car report time unknown"))
        assertTrue(Gauges.carAsOfPrefix(now - 60 * 60_000L, now)
            .startsWith("As of "))
        assertEquals("", Gauges.carAsOfPrefix(now - 5 * 60_000L, now))
        // Presence wake (2027-01-02): 10 min anti-spam only;
        // the 46-min-stale field case wakes on open.
        assertTrue(Gauges.shouldOpenWake(now - 60 * 60_000L, now, 0L))
        assertTrue(Gauges.shouldOpenWake(
            now - 46 * 60_000L, now, now - 46 * 60_000L))
        assertEquals(false, Gauges.shouldOpenWake(
            now - 60 * 60_000L, now, now - 5 * 60_000L))
        assertTrue(Gauges.shouldOpenWake(
            now - 60 * 60_000L, now, now - 10 * 60_000L))
        assertEquals(false, Gauges.shouldOpenWake(now - 5 * 60_000L, now, 0L))
        assertEquals(0L, Gauges.presenceWakeInSecs(now, 0L))
        assertEquals(300L, Gauges.presenceWakeInSecs(
            now, now - 5 * 60_000L))
    }

    @Test fun droneTimestampParsing() {
        // Real API shape (desktop fixture): ISO-8601 string.
        assertEquals(1797367080000L,
            Drone.parseTimestampMs("2026-12-15T20:38:00Z"))
        assertEquals(1797367080000L, Drone.parseTimestampMs(1797367080L))
        assertEquals(1797367080000L, Drone.parseTimestampMs("1797367080000"))
        assertNull(Drone.parseTimestampMs(null))
        assertNull(Drone.parseTimestampMs("garbage"))
    }

    @Test fun voltageColorThresholds() {
        assertEquals(Pal.DANGER, Gauges.voltageColor(11.6))
        assertEquals(Pal.ORANGE, Gauges.voltageColor(11.7))
        assertEquals(Pal.GREEN, Gauges.voltageColor(12.0))
    }

    @Test fun temperatureGauges() {
        assertEquals(0, Gauges.cabinLit(0.0))
        assertEquals(7, Gauges.cabinLit(60.0))
        assertEquals(Gauges.SEGMENTS, Gauges.cabinLit(120.0))
        assertEquals(0, Gauges.thermoLit(40.0))
        assertEquals(7, Gauges.thermoLit(70.0))
        assertEquals(Gauges.SEGMENTS, Gauges.thermoLit(100.0))
        assertEquals(0f, Gauges.thermoMarker(40.0))
        assertEquals(0.5f, Gauges.thermoMarker(70.0))
        assertEquals(1f, Gauges.thermoMarker(100.0))
    }

    @Test fun gradientEndsAndClamps() {
        assertEquals(0xFF2563EB.toInt(), Gauges.gradient(0.0))
        assertEquals(0xFFF43F5E.toInt(), Gauges.gradient(1.0))
        assertEquals(Gauges.gradient(0.0), Gauges.gradient(-1.0))
        assertEquals(Gauges.gradient(1.0), Gauges.gradient(2.0))
    }

    @Test fun agoLabels() {
        val now = 1_000_000_000_000L
        assertEquals("just now", Gauges.ago(now, now))
        assertEquals("just now", Gauges.ago(now + 60_000, now))
        assertEquals("5 min ago", Gauges.ago(now - 5 * 60_000, now))
        assertEquals("2 hr ago", Gauges.ago(now - 2 * 3_600_000, now))
        assertEquals("1 day ago", Gauges.ago(now - 30 * 3_600_000, now))
        assertEquals("3 days ago", Gauges.ago(now - 3 * 86_400_000, now))
    }
}

class RefreshAndThermoTest {
    @Test fun refreshRates() {
        assertEquals(30, RefreshRates.valid(30, 60))
        assertEquals(60, RefreshRates.valid(7, 60))
        assertEquals("5 min", RefreshRates.label(5))
        assertEquals("1 hr", RefreshRates.label(60))
        assertEquals("2 hrs", RefreshRates.label(120))
    }

    @Test fun thermoModeAndSetpoint() {
        assertEquals("Off", ThermoState(mode = 0).modeLabel)
        assertEquals("Cool", ThermoState(mode = 2).modeLabel)
        assertEquals("Auto", ThermoState(mode = 99).modeLabel)
        assertEquals(72.0, ThermoState(mode = 2, heatF = 68.0, coolF = 72.0).activeSetpoint)
        assertEquals(68.0, ThermoState(mode = 1, heatF = 68.0, coolF = 72.0).activeSetpoint)
        assertEquals(68.0, ThermoState(mode = 2, heatF = 68.0).activeSetpoint)
        assertNull(ThermoState(mode = 2).activeSetpoint)
    }
}

class HomeRefreshTest {
    @Test fun onlyPullDownWakesAndForces() {
        // Opening Home is cached-only (never a car wake, gates
        // apply); the pull is the manual refresh the removed
        // thermostat/car Refresh buttons used to be.
        assertEquals(false, HomeRefresh.wakeCar(HomeRefresh.TAB_OPEN))
        assertEquals(false, HomeRefresh.force(HomeRefresh.TAB_OPEN))
        assertTrue(HomeRefresh.wakeCar(HomeRefresh.PULL_DOWN))
        assertTrue(HomeRefresh.force(HomeRefresh.PULL_DOWN))
        assertEquals(false, HomeRefresh.wakeCar("interval"))
        assertEquals(false, HomeRefresh.wakeCar("worker"))
    }

    @Test fun updatedAndMaskedLabels() {
        assertEquals("Updated just now", Fleet.updatedLabel(0))
        assertEquals("Updated just now", Fleet.updatedLabel(59))
        assertEquals("Updated 2 min ago", Fleet.updatedLabel(120))
        assertEquals("Updated 1 day ago", Fleet.updatedLabel(90_000))
        assertEquals("Updated 3 days ago",
            Fleet.updatedLabel(3 * 86_400))
        assertEquals("s•••@example.com",
            AccountLabel.masked("shawn@example.com"))
        assertEquals("+1•••96", AccountLabel.masked("+18045550196"))
        assertEquals("", AccountLabel.masked("  "))
    }

    @Test fun ageLabelNamesAgeOrUnknown() {
        val now = 1_000_000L
        assertEquals("90s", HomeRefresh.ageLabel(now, now - 90_000L))
        assertEquals("0s", HomeRefresh.ageLabel(now, now + 5_000L))
        assertEquals("unknown", HomeRefresh.ageLabel(now, null))
        assertEquals("unknown", HomeRefresh.ageLabel(now, 0L))
    }

    @Test fun startLineNamesTriggerSourceAgesIntervals() {
        val now = 10_000_000L
        val line = HomeRefresh.startLine(
            HomeRefresh.PULL_DOWN, now,
            thermoFetchedMs = now - 300_000L,
            carUpdatedMs = now - 3_600_000L,
            carFetchedMs = now - 60_000L,
            thermoIntervalMin = 15, carIntervalMin = 30)
        assertTrue(line, line.contains("trigger=pull-down"))
        assertTrue(line, line.contains("source=home"))
        assertTrue(line, line.contains("thermo_age=300s"))
        assertTrue(line, line.contains("car_data_age=3600s"))
        assertTrue(line, line.contains("car_fetched_age=60s"))
        assertTrue(line, line.contains("thermo_interval_min=15"))
        assertTrue(line, line.contains("car_interval_min=30"))
        assertTrue(line, line.contains("wake_car=true"))
        val open = HomeRefresh.startLine(
            HomeRefresh.TAB_OPEN, now, null, null, null, 5, 5)
        assertTrue(open, open.contains("trigger=tab-open"))
        assertTrue(open, open.contains("thermo_age=unknown"))
        assertTrue(open, open.contains("wake_car=false"))
    }

    @Test fun thermoFetchedMsRoundTripsAndOldCacheParses() {
        val stamped = ThermoState(mode = 2, coolF = 72.0,
            fetchedMs = 123_456L)
        assertEquals(123_456L,
            ThermoState.fromJson(stamped.toJson())?.fetchedMs)
        // Cache written before fetchedMs existed: age unknown,
        // reading itself still parses.
        val old = ThermoState.fromJson(
            "{\"mode\":1,\"heat\":68.0}")
        assertEquals(1, old?.mode)
        assertNull(old?.fetchedMs)
    }
}

class UpdaterLogicTest {
    @Test fun changelogSnippet() {
        assertEquals("Automatic updates everywhere",
            Updater.changelogSnippet("## What's new\n\n- **Automatic updates** everywhere"))
        assertEquals("", Updater.changelogSnippet(""))
    }
}

class ReverseReconnectBackoffTest {
    @Test fun exponentialWithJitter() {
        // Jitter 1.0 = full base, 0.0 = half base.
        assertEquals(2_000L, reverseReconnectDelayMs(1, 1.0))
        assertEquals(1_000L, reverseReconnectDelayMs(1, 0.0))
        assertEquals(4_000L, reverseReconnectDelayMs(2, 1.0))
        assertEquals(8_000L, reverseReconnectDelayMs(3, 1.0))
        assertEquals(64_000L, reverseReconnectDelayMs(6, 1.0))
        // Capped at 5 min however long the streak.
        assertEquals(120_000L, reverseReconnectDelayMs(7, 1.0))
        assertEquals(120_000L, reverseReconnectDelayMs(99, 1.0))
        assertEquals(60_000L, reverseReconnectDelayMs(99, 0.0))
        // Out-of-range jitter clamped, never zero.
        assertEquals(2_000L, reverseReconnectDelayMs(1, 5.0))
        assertTrue(reverseReconnectDelayMs(0, 0.0) >= 1_000L)
    }
}

class CarStaleWakeTest {
    @Test fun wakesOnlyBeyondThreshold() {
        val now = 100L * 3_600_000L
        // 20 min old: fresh enough, no wake.
        assertTrue(!CarStaleWake.shouldWake(
            now, now - 20 * 60_000L, 60, 0L, 0))
        // 1 h old (field 2027-01-01, driving data presented as
        // current): stale, wake.
        assertTrue(CarStaleWake.shouldWake(
            now, now - 3_600_000L, 60, 0L, 0))
        // 7 h old (field 2026-12-26): wake.
        assertTrue(CarStaleWake.shouldWake(
            now, now - 7 * 3_600_000L, 60, 0L, 0))
        // Unknown timestamp: never wake blind.
        assertTrue(!CarStaleWake.shouldWake(now, null, 60, 0L, 0))
    }
    @Test fun failedWakesBackOffBounded() {
        val now = 100L * 3_600_000L
        val stale = now - 7 * 3_600_000L
        // Woke 1 h ago, failed once: retry gap is 4 h.
        assertTrue(!CarStaleWake.shouldWake(
            now, stale, 60, now - 3_600_000L, 1))
        assertTrue(CarStaleWake.shouldWake(
            now, stale, 60, now - 5 * 3_600_000L, 1))
        // Gap caps at 12 h however long the streak.
        assertEquals(12L * 3_600_000L, CarStaleWake.retryGapMs(9))
    }
    @Test fun discrepancyVerdictNamesMismatch() {
        val now = 100L * 3_600_000L
        // Phone fresh 11.9V locked, desktop hour-old 14.4V
        // unlocked (field 2027-01-01): WARN naming all three.
        val v = CarDiscrepancy.verdict(11.9, true, now - 60_000L,
            14.4, false, now - 3_600_000L, now)
        assertTrue(v != null && v.contains("WARN discrepancy") &&
            v.contains("voltage_delta=2.5") &&
            v.contains("lock_differs") &&
            v.contains("desktop_age_min=60"))
        // Agreeing surfaces: silent.
        assertEquals(null, CarDiscrepancy.verdict(11.9, true,
            now - 60_000L, 11.8, true, now - 120_000L, now))
        // No desktop summary (service/older build): silent.
        assertEquals(null, CarDiscrepancy.verdict(11.9, true,
            now, null, null, null, now))
    }
}

class PcRemovalTest {
    @Test fun removalDeletesLinkedTargetKeepsManual() {
        val linked = WolTarget("a", "SERVER", "AA:BB:CC:DD:EE:FF",
            host = "192.168.1.5", power = true, pcId = "pc1")
        val hostLinked = WolTarget("b", "DESKTOP", "AA:BB:CC:DD:EE:01",
            host = "192.168.1.6", power = true)
        val manual = WolTarget("c", "NAS", "AA:BB:CC:DD:EE:02",
            host = "192.168.1.7")
        val after = Wol.targetsAfterPcRemoval(
            listOf(linked, hostLinked, manual), "pc1", "192.168.1.6")
        assertEquals(listOf("c"), after.map { it.id })
    }
}

class DiagLogSanitizeTest {
    @Test fun redactsNetworkAndSecrets() {
        assertEquals("pair: fetching payload from [ip]:18781",
            DiagLog.sanitize("pair: fetching payload from 192.168.1.50:18781"))
        assertEquals("bridge 127.0.0.1 ok",
            DiagLog.sanitize("bridge 127.0.0.1 ok"))
        assertEquals("find-phone: last-known gps [coords]",
            DiagLog.sanitize("find-phone: last-known gps 37.54072, -77.43605"))
        assertEquals("mailbox ntfy.sh/[redacted] poll",
            DiagLog.sanitize("mailbox ntfy.sh/secret-topic poll"))
        assertTrue(!DiagLog.sanitize("token=abc123 done").contains("abc123"))
    }
}

class DiagLogCopyTextTest {
    @Test fun keepsNewestLinesWithinBudget() {
        val body = (0 until 2000).joinToString("\n") {
            "2026-12-27 12:00:00 event number $it with some detail text"
        }
        val clip = DiagLog.copyText(body, "2026-12-28 00:30:00")
        assertTrue(clip.length <= DiagLog.MAX_COPY_CHARS + 300)
        assertTrue(clip.startsWith(
            "health: app=HomesteadCompanion "))
        assertTrue(clip.contains(
            "Homestead Companion diagnostics (copied 2026-12-28 00:30:00, newest "))
        assertTrue(clip.contains("event number 1999"))
        assertTrue(!clip.contains("event number 0 "))
        // Whole lines only: no partial first line after headers.
        assertTrue(clip.lines()[2].startsWith("2026-12-27"))
    }

    @Test fun smallLogCopiedWholeAndEmptyHandled() {
        val clip = DiagLog.copyText("a\nb", "2026-12-28 00:30:00")
        assertTrue(clip.contains("all 2 lines"))
        assertTrue(clip.endsWith("a\nb"))
        assertTrue(DiagLog.copyText("", "2026-12-28 00:30:00")
            .contains("(log is empty)"))
    }
}

class DiagLogExportBodyTest {
    @Test fun boundedSanitizedWithReason() {
        val body = (0 until 900).joinToString("\n") {
            "event $it from 192.168.1.50"
        }
        val out = DiagLog.exportBody(body, "manual",
            "2026-12-28 23:00:00.000 -0500", "0.14.0")
        assertTrue(out.startsWith(
            "health: app=HomesteadCompanion "))
        assertTrue(out.contains("reason: manual"))
        assertTrue(out.contains("newest 500 of 900 lines"))
        assertTrue(out.contains("event 899"))
        assertTrue(!out.contains("event 0 "))
        assertTrue(!out.contains("192.168.1.50"))
    }
}

class SendLogIssueUrlTest {
    @Test fun keepsNewestLinesWithinUrlBudget() {
        val log = (0 until 500).joinToString("\n") {
            "2026-12-27 12:00:00 event number $it with some detail text"
        }
        val url = DiagLog.issueUrl(log, "0.12.0")
        assertTrue(url.length <= 6000)
        assertTrue(url.startsWith(
            "https://github.com/shawnrodis/Homestead/issues/new?title="))
        assertTrue(url.contains("event%20number%20499"))
        assertTrue(!url.contains("event%20number%200%20"))
        assertTrue(url.contains("newest%20lines%20only"))
        assertTrue(url.contains("health%3A%20app%3D"))
    }

    @Test fun redactsAgainAndHandlesEmpty() {
        val url = DiagLog.issueUrl(
            "login token=abc123 from 192.168.1.50", "0.12.0")
        assertTrue(!url.contains("abc123"))
        assertTrue(!url.contains("192.168"))
        assertTrue(DiagLog.issueUrl("", "0.12.0")
            .contains("log%20is%20empty"))
    }

    @Test fun fleetBundleBoundsAndNamesFailures() {
        val big = (0 until 500).joinToString("\n") {
            "line $it " + "x".repeat(80) }
        val bundle = Fleet.assembleBundle("header", listOf(
            Fleet.BundleSection("Picket logs — DESKTOP", big),
            Fleet.BundleSection("PaperTrail logs — DESKTOP",
                null, "no log found"),
            Fleet.BundleSection("Toolbox logs — DESKTOP",
                "(phone/web only)"),
        ))
        assertTrue(bundle.contains("===== Picket logs — DESKTOP ====="))
        assertTrue(bundle.contains("[truncated: newest"))
        assertTrue(bundle.contains("line 499"))
        assertTrue(!bundle.contains("line 0 "))
        assertTrue(bundle.contains(
            "[failed: no log found]"))
        assertTrue(bundle.contains("(phone/web only)"))
        // Per-section char bound respected (plus header/truncation note).
        assertTrue(bundle.length < 6000 + 2000)
        // Companion section override: bigger newest tail.
        val companion = Fleet.assembleBundle("header", listOf(
            Fleet.BundleSection(
                "Homestead Companion diagnostics — this phone " +
                    "(newest lines)", big,
                maxLines = 400, maxChars = 24_000)))
        assertTrue(companion.contains("line 499"))
        assertTrue(companion.contains("line 300"))
        assertTrue(companion.length > 20_000)
    }

    @Test fun fleetHealthDriftCrashAndVerdicts() {
        fun app(id: String, v: String?, latest: String?,
                crash: Boolean = false) = Fleet.FleetApp(
            id, id, "available", true, v, latest,
            null, null, null, crash)
        fun catalog(apps: List<Fleet.FleetApp>,
                    stale: Boolean = false) = Fleet.Catalog(
            "PC", "2.11.0", "b", "desktop", true, "0.2.0",
            60, stale, null, 60, null, null, apps)
        val health = Fleet.health(listOf(
            Fleet.PcFleet("DESKTOP", catalog(listOf(
                app("picket", "1.3.0", "1.4.0"),
                app("papertrail", "0.3.0", "0.3.0",
                    crash = true)))),
            Fleet.PcFleet("SERVER", catalog(listOf(
                app("picket", "1.4.0", "1.4.0")), stale = true)),
            Fleet.PcFleet("MAC", null, "unreachable"),
        ))
        assertEquals(2, health.reachable)
        assertEquals(3, health.total)
        assertEquals(1, health.updatesOwed)
        assertEquals(1, health.crashBadges)
        assertEquals(1, health.drift.size)
        assertTrue(health.drift[0].contains("DESKTOP v1.3.0"))
        assertTrue(health.drift[0].contains("SERVER v1.4.0"))
        // State 60 s old is fresh (heartbeat 60 s): no
        // stale warning despite the flag.
        assertTrue(health.staleWarnings.none {
            it.contains("SERVER") })
        // Unknown is never "Current".
        assertEquals("Unknown", Fleet.updateVerdict(
            app("picket", null, null)))
        // Equal versions alone are not proof of current
        // (a same-version patch may be owed); LR saying
        // current is.
        assertEquals("Unknown", Fleet.updateVerdict(
            app("picket", "1.4.0", "1.4.0")))
        assertEquals("Current", Fleet.updateVerdict(
            app("picket", "1.4.0", "1.4.0")
                .copy(updateState = "current")))
        assertEquals("Update owed", Fleet.updateVerdict(
            app("picket", "1.3.0", "1.4.0")))
    }

    @Test fun fleetDriftIgnoresCrossOsPatchStamps() {
        fun app(patch: String, installedPatch: String) =
            Fleet.FleetApp("homestead", "Homestead",
                "available", true, "2.11.0", "2.11.0",
                patch, null, "current", false,
                installedPatchAt = installedPatch)
        fun catalog(os: String, a: Fleet.FleetApp) =
            Fleet.Catalog("PC", "2.11.0", "b", "service",
                true, "0.1.0", 26, false, null, 26,
                "999999", null, listOf(a),
                catalogStale = true,
                catalogStaleReason = "rate limited", os = os)
        val health = Fleet.health(listOf(
            Fleet.PcFleet("DESKTOP",
                catalog("windows", app("100", "100"))),
            Fleet.PcFleet("MAC",
                catalog("macos", app("200", "200"))),
        ))
        // Same version current on both OSes: no drift, and
        // a 26 s-old rate-limited catalog is not a warning.
        assertEquals(0, health.drift.size)
        assertEquals(0, health.staleWarnings.size)
    }

    @Test fun fleetDiscrepancyLinesNameBothSides() {
        fun app(id: String, state: String?,
                lrInstalled: Boolean? = true,
                presence: String? = "installed",
                source: String? = "launching_reality",
                iv: String? = "1.0.0",
                latest: String? = "1.0.0") = Fleet.FleetApp(
            id, id, "available", true, iv, latest,
            "200", null, state, false,
            installedPatchAt = "100", presence = presence,
            presenceSource = source, lrInstalled = lrInstalled,
            latestFingerprint = "App-Setup.exe@2026-12-30" +
                " size=1 digest=abc")
        val catalog = Fleet.Catalog(
            "PC", "2.11.0", "b", "desktop", true, "0.1.0",
            42, false, null, 99, null, null,
            listOf(
                // LR current, Companion infers owed from
                // installed patch older than latest patch.
                app("picket", "current"),
                // LR says not installed, broker bundle
                // evidence overrides presence.
                app("papertrail", "unknown",
                    lrInstalled = false, source = "app_bundle"),
                // Agreement: no line.
                app("homestead", "owed", latest = "1.1.0"),
            ), lrOwedCount = 1)
        val lines = Fleet.discrepancyLines("MAC", catalog)
        assertEquals(2, lines.size)
        assertTrue(lines[0].contains("app=picket"))
        assertTrue(lines[0].contains(
            "companion_verdict=Update owed"))
        assertTrue(lines[0].contains("lr_state=current"))
        assertTrue(lines[0].contains("fingerprint=App-Setup"))
        assertTrue(lines[0].contains("state_age_s=42"))
        assertTrue(lines[0].contains(
            "reason=lr-current-companion-owed"))
        assertTrue(lines[1].contains("app=papertrail"))
        assertTrue(lines[1].contains("lr_installed=false"))
        assertTrue(lines[1].contains("presence-override"))
        val summary = Fleet.discrepancySummary("MAC", catalog)
        assertTrue(summary.contains("mismatches=2"))
        assertTrue(summary.contains("lr_owed_count=1"))
        assertTrue(summary.contains("companion_owed=3"))
    }

    @Test fun fleetErrorWordingAndRelayExclusion() {
        // app_log_not_found is NOT an old desktop.
        val notFound = Fleet.logsErrorMessage(404,
            "app_log_not_found", "no log", "DESKTOP", "Picket")
        assertTrue(notFound.contains("not found on DESKTOP"))
        assertTrue(!notFound.contains("too old"))
        // Bare 404 = old desktop, named version.
        val old = Fleet.logsErrorMessage(404, null,
            "not found", "DESKTOP", "Picket")
        assertTrue(old.contains("too old"))
        assertTrue(old.contains("v2.11.0"))
        // Relay exclusion named.
        val relay = Fleet.logsErrorMessage(null, null,
            "unreachable. Relay is not used for logs",
            "DESKTOP", "Picket")
        assertTrue(relay.contains("never ride relay"))
        assertTrue(Routes.relayExcluded("/power/logs?app=picket"))
        assertTrue(Routes.relayExcluded("/power/logs?catalog=1"))
        assertTrue(Routes.relayExcluded("/power/lr-action"))
        assertTrue(Routes.relayExcluded("/power/lr-state"))
        assertTrue(Routes.relayExcluded("/power/lr-status?id=x"))
        assertTrue(!Routes.relayExcluded("/power/stats"))
        assertTrue(!Routes.relayExcluded("/power/status"))
    }

    @Test fun actionLockDoublePress() {
        val lock = Fleet.ActionLock()
        assertTrue(lock.tryAcquire("picket"))
        // Double-tap cannot retrigger while locked.
        assertTrue(!lock.tryAcquire("picket"))
        assertTrue(lock.isLocked("picket"))
        // Other apps unaffected.
        assertTrue(lock.tryAcquire("papertrail"))
        // Terminal releases; retry allowed after failure.
        lock.release("picket")
        assertTrue(!lock.isLocked("picket"))
        assertTrue(lock.tryAcquire("picket"))
    }

    @Test fun actionTimeoutCoversUacWait() {
        // Install-class: approval on the desktop + download
        // + install must not hit the old 180s give-up.
        for (a in listOf("force", "update", "install",
                         "update-all", "rollback",
                         "uninstall", "reinstall",
                         "check-updates")) {
            assertEquals(1_200_000L, Fleet.actionTimeoutMs(a))
        }
        for (a in listOf("open", "close", "refresh")) {
            assertEquals(300_000L, Fleet.actionTimeoutMs(a))
        }
        // Old-version results still unlock; new ones land
        // or fail after the desktop prompt.
        assertTrue(Fleet.isTerminal("uac_needed"))
        assertTrue(Fleet.isTerminal("landed"))
        assertTrue(Fleet.isTerminal("failed"))
        assertTrue(!Fleet.isTerminal("running"))
    }

    @Test fun primaryActionOnTile() {
        fun app(installed: Boolean?, state: String?,
                log: String = "available") = Fleet.FleetApp(
            id = "picket", label = "Picket", logState = log,
            installed = installed,
            installedVersion = "1.1", latestVersion = "1.1",
            patchAt = null, lastUpdatedAt = null,
            updateState = state, presence =
                if (installed == true) "installed"
                else if (installed == false)
                    "not_installed" else "unknown")
        assertEquals("install",
            Fleet.primaryAction(app(false, "current")))
        assertEquals("update",
            Fleet.primaryAction(app(true, "owed")))
        assertEquals("open",
            Fleet.primaryAction(app(true, "current")))
        // Windows-only on a Mac: no Install, reason verdict.
        val winOnly = app(false, "current").copy(
            platformSupported = false,
            platformReason = "Windows only")
        assertEquals(null, Fleet.primaryAction(winOnly))
        assertEquals("Windows only",
            Fleet.updateVerdict(winOnly))
        assertEquals(null, Fleet.primaryAction(
            app(true, "current", "phone_web_only")))
    }

    @Test fun tileBadgeAndDiskUnitsAndTileHeight() {
        // Field 2027-01-01 screenshots: badge truncated
        // ("Windows only \u2014 no\u2026"), action chip squeezed
        // into a thin bar by the 214dp tile, disk rates
        // unitless. Badge keeps the head only.
        assertEquals("Windows only", Fleet.tileBadge(
            "Windows only \u2014 no macOS build"))
        assertEquals("Phone/web only", Fleet.tileBadge(
            "Phone/web only \u2014 no Windows build"))
        assertEquals("Current", Fleet.tileBadge("Current"))
        fun src(name: String) = listOf(
            "src/main/java/com/shawnrodis/homesteadcompanion/$name",
            "app/src/main/java/com/shawnrodis/homesteadcompanion/$name",
        ).map { java.io.File(it) }.first { it.exists() }
            .readText()
        val apps = src("AppsTab.kt")
        assertTrue("tile tall enough for its chip",
            apps.contains(".height(242.dp)"))
        assertTrue("badge uses shortened wording",
            apps.contains("Fleet.tileBadge(verdict)"))
        assertTrue("disk rates carry units",
            src("MainActivity.kt").contains("MB/s"))
    }

    @Test fun mailboxBackoffExponentialRetryAfter() {
        assertEquals(60_000L,
            MailboxBackoff.delayMs(1, null))
        assertEquals(120_000L,
            MailboxBackoff.delayMs(2, null))
        assertEquals(15 * 60_000L,
            MailboxBackoff.delayMs(9, null))
        // Retry-After wins, capped at 15 min.
        assertEquals(600_000L,
            MailboxBackoff.delayMs(1, 600))
        assertEquals(15 * 60_000L,
            MailboxBackoff.delayMs(1, 3600))
        MailboxBackoff.noteSuccess()
        val d = MailboxBackoff.note429(1_000_000, null)
        assertEquals(60_000L, d)
        assertEquals(60_000L,
            MailboxBackoff.remainingMs(1_000_000))
        // Inside the window: no re-arm, no new strike.
        MailboxBackoff.note429(1_010_000, null)
        assertEquals(1, MailboxBackoff.strikes)
        assertEquals(50_000L,
            MailboxBackoff.remainingMs(1_010_000))
        MailboxBackoff.noteSuccess()
        assertEquals(0L,
            MailboxBackoff.remainingMs(1_010_000))
    }

    @Test fun phoneVerdictCurrentOwedAbsentWeb() {
        fun inst(v: String?) = Fleet.PhoneInstall(
            "com.shawnrodis.toolbox", v != null, v,
            if (v == null) null else 7L, v != null)
        // Equal version alone never proves Current:
        // a same-version patch may exist (Toolbox
        // v1.3.22, 2026-12-30).
        assertEquals("Unknown",
            Fleet.phoneVerdict(inst("1.3.22"), "1.3.22"))
        assertEquals("Update owed",
            Fleet.phoneVerdict(inst("1.3.21"), "1.3.22"))
        assertEquals("Current",
            Fleet.phoneVerdict(inst("1.4.0"), "1.3.22"))
        assertEquals("Not installed",
            Fleet.phoneVerdict(inst(null), "1.3.22"))
        assertEquals("Unknown",
            Fleet.phoneVerdict(inst("1.3.22"), null))
        assertEquals("Web only",
            Fleet.phoneVerdict(null, "1.2.0"))
        assertEquals("Web only", Fleet.phoneVerdict(
            Fleet.PhoneInstall(null, false, null, null,
                false), "1.2.0"))
    }

    @Test fun phoneInstallCommandAllowlist() {
        fun cmd(repo: String, kind: String, url: String,
                digest: String = "sha256:" + "a".repeat(64)) =
            org.json.JSONObject().put("id", "phone-1")
                .put("repo", repo).put("kind", kind)
                .put("url", url).put("size", 10)
                .put("digest", digest)
        assertTrue(PhoneInstall.valid(cmd("Toolbox", "apk",
            "https://github.com/shawnrodis/Toolbox/releases/download/v1/Toolbox.apk")))
        assertFalse(PhoneInstall.valid(cmd("Toolbox", "apk",
            "https://example.com/Toolbox.apk")))
        assertFalse(PhoneInstall.valid(cmd("Other", "apk",
            "https://github.com/shawnrodis/Other/releases/download/v1/x.apk")))
        assertFalse(PhoneInstall.valid(cmd("Toolbox", "apk",
            "https://github.com/shawnrodis/Toolbox/releases/download/v1/Toolbox.apk",
            "sha256:short")))
        assertFalse(PhoneInstall.valid(cmd("Lumpiacraft", "apk",
            "https://github.com/shawnrodis/Lumpiacraft/releases/download/v1/x.apk")))
        assertTrue(PhoneInstall.valid(cmd("Lumpiacraft", "web",
            "https://shawnrodis.github.io/Lumpiacraft/")))
    }

    @Test fun fleetGzipRoundtrip() {
        val text = "log line with some detail\n".repeat(200)
        val encoded = Fleet.gzipB64(text)
        assertTrue(encoded.length < text.length)
        assertEquals(text, Fleet.gunzipB64(encoded))
        val o = org.json.JSONObject()
            .put("log_gzip_b64", encoded)
        assertEquals(text, Fleet.logTextOf(o))
        val plain = org.json.JSONObject().put("log", "plain")
        assertEquals("plain", Fleet.logTextOf(plain))
    }

    @Test fun fleetCatalogParseStaleAndRollback() {
        val o = org.json.JSONObject("""
            {"computer":"DESKTOP","version":"2.11.0",
             "build_stamp":"b1","served_by":"service",
             "lr":{"installed":true,"lr_version":"0.2.0",
               "age_secs":7200,"stale":true,
               "stale_reason":"rate limited",
               "catalog":{"age_secs":7200,
                 "rate_limit_until":123456,
                 "next_check_at":999999}},
             "apps":[{"id":"picket","label":"Picket",
               "log_state":"available","installed":true,
               "installed_version":"1.3.0",
               "latest_version":"1.4.0","patch_at":111,
               "last_updated_at":222,
               "update_state":"update-owed",
               "crash_suspected":true,
               "crash_hint":"panic: boom",
               "rollback_available":true,
               "previous_version":"1.2.0"}]}
        """)
        val c = Fleet.parseCatalog(o, "fallback")
        assertEquals("DESKTOP", c.computer)
        assertTrue(c.lrInstalled)
        assertTrue(c.lrStale)
        assertEquals("0.2.0", c.lrVersion)
        assertEquals(1, c.apps.size)
        assertTrue(c.apps[0].crashSuspected)
        assertEquals(true, c.apps[0].rollbackAvailable)
        assertEquals("1.2.0", c.apps[0].previousVersion)
        assertEquals("Update owed",
            Fleet.updateVerdict(c.apps[0]))
    }
}

class CompanionTabsTest {
    @Test fun tabLabelsMatchIndices() {
        // v0.14.0 field failure: Apps rendered Accounts and
        // Accounts rendered Settings because the dispatch
        // never got the new tab. Labels/indices one source.
        assertEquals(
            listOf("Home", "Computers", "Apps", "Accounts",
                "Settings"),
            CompanionTabs.labels)
        assertEquals(0, CompanionTabs.HOME)
        assertEquals(1, CompanionTabs.COMPUTERS)
        assertEquals(2, CompanionTabs.APPS)
        assertEquals(3, CompanionTabs.ACCOUNTS)
        assertEquals(4, CompanionTabs.SETTINGS)
        assertEquals("Apps",
            CompanionTabs.labels[CompanionTabs.APPS])
        assertEquals("Accounts",
            CompanionTabs.labels[CompanionTabs.ACCOUNTS])
        assertEquals("Settings",
            CompanionTabs.labels[CompanionTabs.SETTINGS])
        // Every tab renders its own page; the v0.14.0
        // off-by-one (Apps->Accounts, Accounts->Settings)
        // is exactly a mismatch.
        for (i in CompanionTabs.labels.indices)
            assertEquals(CompanionTabs.labels[i],
                CompanionTabs.pageFor(i))
        assertTrue(CompanionTabs.mismatch(
            CompanionTabs.APPS, "Accounts"))
        assertTrue(CompanionTabs.mismatch(
            CompanionTabs.ACCOUNTS, "Settings"))
        assertTrue(!CompanionTabs.mismatch(
            CompanionTabs.APPS, "Apps"))
    }
}

class FleetTileTest {
    private fun app(
        logState: String = "available",
        installed: Boolean? = true,
        iv: String? = "1.3.0", lv: String? = "1.3.0",
        patchAt: String? = "200", installedPatchAt: String? = "200",
        state: String? = "current",
    ) = Fleet.FleetApp("picket", "Picket", logState, installed,
        iv, lv, patchAt, "300", state,
        installedPatchAt = installedPatchAt)

    @Test fun unknownNeverFormatsAsVunknown() {
        assertEquals("—", Fleet.versionLabel(null))
        assertEquals("—", Fleet.versionLabel("unknown"))
        assertEquals("v1.3.0", Fleet.versionLabel("1.3.0"))
        assertEquals("—", Fleet.timeLabel(null))
        assertEquals("—", Fleet.timeLabel("0"))
        assertEquals("LR", Fleet.initials("Launching Reality"))
        assertEquals("P", Fleet.initials("Picket"))
    }

    @Test fun verdictPatchAndPhoneOnly() {
        // patch_at present alone must not owe an update.
        assertEquals("Current", Fleet.updateVerdict(app()))
        assertEquals("Update owed", Fleet.updateVerdict(
            app(installedPatchAt = "100", state = "unknown")))
        assertEquals("Phone/web only", Fleet.updateVerdict(
            app(logState = "phone_web_only", installed = false,
                iv = null, state = "unknown")))
        assertEquals("Unknown", Fleet.updateVerdict(
            app(iv = null, lv = null, patchAt = null,
                installedPatchAt = null, state = "unknown")))
        // Log available + installed=false is log-only
        // evidence now: unknown/current, never not-installed.
        // Not installed needs no log evidence.
        assertEquals("Not installed", Fleet.updateVerdict(
            app(logState = "not_found", installed = false,
                iv = null, lv = null, state = "unknown")))
    }

    @Test fun presenceVerdictNeverNotInstalledWithEvidence() {
        // Log-only (Mac without Launching Reality): unknown,
        // even if an older desktop said installed=false.
        val logOnly = app(installed = false, iv = null,
            lv = null, state = "unknown")
        assertEquals(null, Fleet.presenceVerdict(logOnly))
        assertEquals("Unknown", Fleet.updateVerdict(logOnly))
        // Bundle evidence: installed.
        val bundled = app(installed = false, iv = null,
            state = "unknown").copy(
            presence = "installed",
            presenceSource = "app_bundle")
        assertEquals(true, Fleet.presenceVerdict(bundled))
        // Explicit not-installed, no log: false.
        val absent = app(logState = "not_found",
            installed = false, iv = null, state = "unknown")
            .copy(presence = "not_installed",
                presenceSource = "launching_reality")
        assertEquals(false, Fleet.presenceVerdict(absent))
        assertEquals("Not installed",
            Fleet.updateVerdict(absent))
        // Presence unknown from broker wins over stale false.
        val unknown = app(logState = "not_found",
            installed = false, iv = null, state = "unknown")
            .copy(presence = "unknown",
                presenceSource = "log")
        assertEquals(null, Fleet.presenceVerdict(unknown))
    }

    @Test fun knownLatestFillsAcrossComputers() {
        fun catalog(apps: List<Fleet.FleetApp>) =
            Fleet.Catalog("PC", "2.11.0", "b", "desktop",
                false, null, null, true, null, null, null,
                null, apps)
        val desktop = Fleet.PcFleet("DESKTOP", catalog(listOf(
            app(installed = null, iv = "1.3.0", lv = null,
                state = "unknown"))))
        val server = Fleet.PcFleet("SERVER", catalog(listOf(
            app(iv = "1.4.0", lv = "1.4.0"))))
        val filled = Fleet.withKnownLatest(
            listOf(desktop, server))
        assertEquals("1.4.0",
            filled[0].catalog!!.apps[0].latestVersion)
        // Installed version stays per-computer.
        assertEquals("1.3.0",
            filled[0].catalog!!.apps[0].installedVersion)
        assertEquals("Update owed",
            Fleet.updateVerdict(filled[0].catalog!!.apps[0]))
    }

    @Test fun knownLatestFillsAssetIdentity() {
        fun catalog(apps: List<Fleet.FleetApp>) =
            Fleet.Catalog("PC", "2.11.0", "b", "desktop",
                false, null, null, true, null, null, null,
                null, apps)
        val digest = "sha256:" + "a".repeat(64)
        val bare = Fleet.FleetApp("companion",
            "Homestead Companion", "phone_web_only", null,
            null, "0.14.0", null, null, null)
        val withDigest = bare.copy(androidDigest = digest)
        val filled = Fleet.withKnownLatest(listOf(
            Fleet.PcFleet("A", catalog(listOf(bare))),
            Fleet.PcFleet("B", catalog(listOf(withDigest)))))
        assertEquals(digest,
            filled[0].catalog!!.apps[0].androidDigest)
        assertTrue(
            filled[0].catalog!!.apps[0].latestFromOtherPc)
    }

    @Test fun companionVerdictPatchIdentity() {
        // Build compiled 2026-12-30T23:30Z; its asset
        // uploaded 23:36Z; a same-version patch asset
        // uploaded 2026-12-31T00:17:34Z is within the
        // upload margin of that build, so only the
        // digest can call it — and must.
        val build = "1798673400-471bf84"
        fun fp(updated: String, d: String) =
            "Homestead-Companion-v0.14.0.apk|9555212|" +
                "$updated|sha256:$d"
        val own = fp("2026-12-30T23:36:33Z", "a".repeat(64))
        val patch = fp("2026-12-31T00:17:34Z",
            "b".repeat(64))
        fun verdict(iv: String? = "0.14.0",
                    lv: String? = "0.14.0",
                    ownFp: String? = own,
                    source: String? = "confirmed",
                    catFp: String? = null,
                    catDigest: String? = null,
                    stamp: String? = build,
                    age: Long? = null,
                    stale: Boolean = false,
                    now: Long? = null) =
            Fleet.companionVerdict(iv, lv, ownFp, source,
                catFp, catDigest, stamp,
                catalogAgeSecs = age,
                catalogStale = stale,
                nowEpochSecs = now)
        // Version ordering still wins first.
        assertEquals("Update owed",
            verdict(lv = "0.15.0").verdict)
        assertEquals("Current",
            verdict(iv = "0.15.0").verdict)
        assertEquals("Unknown", verdict(lv = null).verdict)
        // Same version, catalog digest = installed
        // asset: Current, proven.
        assertEquals(Fleet.OwnVerdict("Current",
            "digest-match"),
            verdict(catDigest = "sha256:" + "a".repeat(64)))
        // Same version, catalog digest is the patch and
        // a fresh catalog checked well after this build
        // existed: owed even though versions match.
        assertEquals(Fleet.OwnVerdict("Update owed",
            "patch-digest-differs"),
            verdict(catDigest = "b".repeat(64),
                age = 60, now = 1798673400 + 7200))
        // Same differing digest, but the catalog is
        // stale / its knowledge predates this build /
        // its age is unknown: never false-owe the newest
        // build (field 2026-12-30) — Unknown or Current
        // with a re-check queued.
        assertEquals(Fleet.OwnVerdict("Unknown",
            "catalog-stale-digest-differs"),
            verdict(catDigest = "b".repeat(64),
                age = 7200, stale = true,
                now = 1798673400 + 7200 + 7200))
        assertEquals(Fleet.OwnVerdict("Current",
            "catalog-predates-build"),
            verdict(catDigest = "b".repeat(64),
                age = 7200, now = 1798673400 + 3600))
        assertEquals(Fleet.OwnVerdict("Unknown",
            "digest-differs-unproven"),
            verdict(catDigest = "b".repeat(64)))
        // Recorded asset uploaded after the catalog
        // asset (uploads minutes apart, inside the old
        // margin): catalog lags this phone — Current.
        val olderCat = fp("2026-12-30T23:20:00Z",
            "b".repeat(64))
        assertEquals(Fleet.OwnVerdict("Current",
            "ahead-of-catalog-digest"),
            verdict(catFp = olderCat))
        assertEquals("Update owed",
            verdict(catFp = patch).verdict)
        // Baseline record naming an asset uploaded long
        // after this build: the record describes the
        // patch, not this build — owed, not Current.
        val latePatch = fp("2027-01-02T00:00:00Z",
            "b".repeat(64))
        assertEquals(Fleet.OwnVerdict("Update owed",
            "recorded-fingerprint-newer-than-build"),
            verdict(ownFp = latePatch, source = "baseline",
                catDigest = "b".repeat(64)))
        // Install-confirmed record is trusted over
        // build-stamp ordering (delayed upload).
        assertEquals("Current",
            verdict(ownFp = latePatch, source = "confirmed",
                catDigest = "b".repeat(64)).verdict)
        // No recorded fingerprint: asset updated_at vs
        // build stamp orders the builds.
        assertEquals(Fleet.OwnVerdict("Update owed",
            "asset-newer-than-build"),
            verdict(ownFp = null, catFp = latePatch))
        assertEquals("Current", verdict(ownFp = null,
            catFp = fp("2026-12-30T20:00:00Z",
                "c".repeat(64))).verdict)
        assertEquals("Unknown", verdict(ownFp = null,
            catFp = patch).verdict)
        // No identity proof at all: Unknown, never a
        // version-only Current.
        assertEquals(Fleet.OwnVerdict("Unknown",
            "same-version-unproven"),
            verdict(ownFp = null))
        // Stale catalog behind an already-patched
        // phone: recorded asset is the newer upload.
        assertEquals("Current", verdict(ownFp = latePatch,
            catFp = own).verdict)
        // Fingerprint parsing helpers.
        assertEquals(1798676254L,
            Fleet.fingerprintUpdatedEpoch(patch))
        assertEquals(1798673400L,
            Fleet.buildStampEpoch(build))
        assertTrue(Fleet.assetNewerThanBuild(
            latePatch, build))
        assertTrue(!Fleet.assetNewerThanBuild(
            patch, build))
    }

    @Test fun manualTapBypassesRungCooldown() {
        // Every rung failed 1 s ago, 60 s cooldown: polling
        // skips, an explicit tap never does.
        assertTrue(rungCooldownSkipSecs(
            RouteUrgency.POLL_FOREGROUND, false, false,
            1_000, 60_000, 2_000) > 0)
        assertEquals(0L, rungCooldownSkipSecs(
            RouteUrgency.MANUAL, false, false,
            1_000, 60_000, 2_000))
        // Last-proven rung always tries while polling.
        assertEquals(0L, rungCooldownSkipSecs(
            RouteUrgency.POLL_FOREGROUND, true, false,
            1_000, 60_000, 2_000))
        // Relay keeps its cooldown even when last-proven.
        assertTrue(rungCooldownSkipSecs(
            RouteUrgency.POLL_FOREGROUND, true, true,
            1_000, 60_000, 2_000) > 0)
    }

    @Test fun githubRateLimitBackoffMath() {
        val now = 1_700_000_000_000L
        assertEquals(now + 120_000,
            Updater.rateLimitUntilMs("120", null, now))
        assertEquals(now + 3_600_000,
            Updater.rateLimitUntilMs(null,
                ((now / 1000) + 3600).toString(), now))
        assertEquals(now + 3_600_000,
            Updater.rateLimitUntilMs(null, null, now))
        // Past reset still backs off at least a minute.
        assertEquals(now + 60_000,
            Updater.rateLimitUntilMs(null, "100", now))
    }
}

class TransitionLogGateTest {
    @Test fun flapSuppressedHeartbeatBounded() {
        val g = TransitionLogGate(30_000, 300_000)
        assertEquals("", g.check("a", 0))
        // Identical every 5 s: nothing until heartbeat.
        for (t in 5_000L..295_000L step 5_000)
            assertEquals(null, g.check("a", t))
        assertTrue(g.check("a", 300_000)!!.contains("heartbeat"))
        // Flap inside min interval suppressed, then named.
        val g2 = TransitionLogGate(30_000, 300_000)
        assertEquals("", g2.check("a", 0))
        assertEquals(null, g2.check("b", 5_000))
        assertEquals(null, g2.check("a", 10_000))
        assertTrue(g2.check("b", 31_000)!!.contains("suppressed"))
    }
}

class PhoneWebTest {
    @Test fun phoneWebTargetsDirectNoDesktopInstall() {
        fun app(id: String, v: String?) = Fleet.FleetApp(
            id, id, "phone_web_only", false, null, v,
            null, null, null)
        val photo = Fleet.phoneWeb(app("photocraft", "0.2.11"))!!
        assertEquals("com.shawnrodis.photocraftexpress",
            photo.androidPackage)
        assertTrue(photo.apkUrl!!.endsWith(".apk"))
        assertTrue(photo.apkUrl.contains("PhotoCraftExpress"))
        val toolbox = Fleet.phoneWeb(app("toolbox", "1.3.22"))!!
        assertTrue(toolbox.apkUrl!!.endsWith(".apk"))
        assertTrue(toolbox.webUrl!!.contains("github.io/Toolbox"))
        val lumpia = Fleet.phoneWeb(app("lumpiacraft", null))!!
        assertEquals(null, lumpia.androidPackage)
        assertTrue(lumpia.webUrl!!.contains("Lumpiacraft"))
        assertEquals(null, Fleet.phoneWeb(app("picket", "1.3.0")))
    }
}


class DiagLogHealthTest {
    @Test fun healthLineShapeAndStallVerdict() {
        val h = DiagLog.healthLinePure("0.14.0", "22",
            "android-16-sdk36", 42, "up-to-date (installed v0.14.0)", 3)
        assertTrue(h.startsWith(
            "health: app=HomesteadCompanion version=0.14.0"))
        assertTrue(h.contains("uptime_s=42"))
        assertTrue(h.endsWith("errors_recent=3"))
        assertEquals(2, DiagLog.recentErrorCount(
            listOf("ok", "x failed", "ERROR y")))
        // Zero counters are health, not errors.
        assertEquals(0, DiagLog.recentErrorCount(listOf(
            "owed=0 failures=0 crash=0 crash_badges=0",
            "failed_count=0 errors_recent=65",
            "recovered after 0 failures, no error")))
        assertEquals(1, DiagLog.recentErrorCount(listOf(
            "failures=2 crash=0")))
        // Icon negative cache: active until expiry, and
        // the summary line must not count as an error.
        assertTrue(Fleet.iconMissActive(2000L, 1000L))
        assertTrue(!Fleet.iconMissActive(1000L, 1000L))
        assertTrue(!Fleet.iconMissActive(null, 1000L))
        val missLine = Fleet.iconMissLogLine(
            "DESKTOP", "picket", 404)
        assertEquals(0, DiagLog.recentErrorCount(
            listOf(missLine)))
        assertTrue(missLine.contains("backed off 6h"))
        assertTrue(Fleet.downloadPathBundleValue(null)
            .startsWith("none-recorded"))
        assertEquals("delta 12 bytes",
            Fleet.downloadPathBundleValue("delta 12 bytes"))
        assertTrue(Fleet.logSourceBundleValue(null)
            .contains("older build"))
        assertEquals("Homestead/diagnostics.log",
            Fleet.logSourceBundleValue(
                "Homestead/diagnostics.log"))
        assertEquals(3000L, DiagLog.uiStallMs(3000, 500))
        assertEquals(null, DiagLog.uiStallMs(600, 500))
        assertEquals(null, DiagLog.uiStallMs(60_000, 500))
        assertEquals(1798649355000L,
            DiagLog.parseHttpDateMs(
                "Wed, 30 Dec 2026 16:49:15 GMT"))
        assertEquals(null, DiagLog.parseHttpDateMs("junk"))
    }
}

class FleetRefreshSpeedTest {
    private fun catalog() = Fleet.Catalog(
        computer = "DESKTOP", homesteadVersion = "2.11.0",
        buildStamp = null, servedBy = null,
        lrInstalled = true, lrVersion = "0.1.0",
        lrAgeSecs = 10, lrStale = false,
        lrStaleReason = null, catalogAgeSecs = 10,
        rateLimitUntil = null, nextCheckAt = null,
        apps = emptyList())

    @Test fun knownRouteGetsShortTimeout() {
        assertEquals(6_000, Fleet.fleetTimeoutMs("LAN"))
        assertEquals(6_000, Fleet.fleetTimeoutMs("VPN"))
        assertEquals(12_000, Fleet.fleetTimeoutMs(null))
    }

    @Test fun failedRefreshKeepsLabeledCache() {
        val cached = Fleet.PcFleet("DESKTOP", catalog(),
            fetchedAtMs = 1_000L, fromCache = true)
        val merged = Fleet.mergeFleetResult(cached,
            Fleet.PcFleet("DESKTOP", null, "unreachable"))
        // Cache stays on screen, still flagged cached with
        // its original stamp; failure named beside it.
        assertTrue(merged.catalog != null)
        assertTrue(merged.fromCache)
        assertEquals(1_000L, merged.fetchedAtMs)
        assertEquals("unreachable", merged.error)
        // A fresh answer replaces the cache outright.
        val fresh = Fleet.PcFleet("DESKTOP", catalog(),
            fetchedAtMs = 2_000L, fromCache = false)
        val replaced = Fleet.mergeFleetResult(cached, fresh)
        assertEquals(2_000L, replaced.fetchedAtMs)
        assertEquals(false, replaced.fromCache)
        // No cache: the failure itself is the result.
        val bare = Fleet.mergeFleetResult(
            Fleet.PcFleet("MAC", null, pending = true),
            Fleet.PcFleet("MAC", null, "unreachable"))
        assertNull(bare.catalog)
        assertEquals("unreachable", bare.error)
        assertEquals(false, bare.pending)
    }

    @Test fun pullSignalClaimsOnceAcrossRemounts() {
        // A pull mints one signal; the tab claims it once.
        // A remount replaying the same value (leaving and
        // returning) must not count as a second pull, and
        // the idle 0 never claims.
        val signal = Fleet.RefreshSignals.next()
        assertTrue(Fleet.RefreshSignals.claim(signal))
        assertEquals(false, Fleet.RefreshSignals.claim(signal))
        assertEquals(false, Fleet.RefreshSignals.claim(0))
        val next = Fleet.RefreshSignals.next()
        assertTrue(next != signal)
        assertTrue(Fleet.RefreshSignals.claim(next))
    }

    @Test fun verdictSummaryCountsEveryVerdict() {
        fun app(id: String, state: String?,
                log: String = "available",
                installed: Boolean? = true,
                crash: Boolean = false) = Fleet.FleetApp(
            id, id, log, installed, "1.0.0", "1.0.0",
            null, null, state, crashSuspected = crash)
        val c = catalog().copy(apps = listOf(
            app("a", "owed", crash = true),
            app("b", "current"),
            app("c", null),
            app("d", null, log = "not_found",
                installed = false),
            app("e", null, log = "phone_web_only")))
        val summary = Fleet.verdictSummary(c)
        assertTrue(summary, summary.contains("owed=1"))
        assertTrue(summary, summary.contains("current=1"))
        assertTrue(summary, summary.contains("unknown=1"))
        assertTrue(summary,
            summary.contains("not_installed=1"))
        assertTrue(summary, summary.contains("phone_web=1"))
        assertTrue(summary, summary.contains("crash=1"))
        assertEquals("verdict=unreachable",
            Fleet.verdictSummary(null))
    }

    @Test fun catalogRecheckOnlyWhenStaleOrOld() {
        val now = 1_800_000_000_000L
        // Fresh catalog: tab open / pull-down must not
        // re-ask LR (GitHub rate limit).
        assertEquals(false,
            Fleet.catalogRecheck(catalog(), now).ask)
        assertEquals("catalog-fresh",
            Fleet.catalogRecheck(catalog(), now).reason)
        // Past the one-hour threshold: ask.
        val old = catalog().copy(catalogAgeSecs = 3601)
        assertTrue(Fleet.catalogRecheck(old, now).ask)
        assertEquals("catalog-age-over-threshold",
            Fleet.catalogRecheck(old, now).reason)
        // Exactly at the threshold is not past it.
        assertEquals(false, Fleet.catalogRecheck(
            catalog().copy(catalogAgeSecs = 3600), now).ask)
        // Stale flag / unknown age: ask.
        assertTrue(Fleet.catalogRecheck(
            catalog().copy(catalogStale = true), now).ask)
        assertEquals("catalog-age-unknown",
            Fleet.catalogRecheck(
                catalog().copy(catalogAgeSecs = null),
                now).reason)
        // Rate-limited window still open: do not ask again
        // even though the catalog is old; once it passes,
        // ask.
        val limited = old.copy(
            rateLimitUntil = "${now / 1000 + 600}")
        assertEquals("rate-limited",
            Fleet.catalogRecheck(limited, now).reason)
        assertEquals(false,
            Fleet.catalogRecheck(limited, now).ask)
        assertTrue(Fleet.catalogRecheck(
            limited, now + 601_000).ask)
        // Companion digest differs from a lagging
        // catalog: ask even when fresh, but never
        // inside a rate-limit window.
        assertEquals("companion-digest-differs",
            Fleet.catalogRecheck(catalog(), now,
                companionRefresh = true).reason)
        assertEquals(false, Fleet.catalogRecheck(
            limited, now, companionRefresh = true).ask)
        // Nothing to ask: unreachable or no LR there.
        assertEquals("unreachable",
            Fleet.catalogRecheck(null, now).reason)
        assertEquals("lr-not-installed",
            Fleet.catalogRecheck(
                old.copy(lrInstalled = false), now).reason)
    }

    @Test fun phoneTileLineUsesPhoneInstall() {
        fun phoneApp(id: String, lv: String) =
            Fleet.FleetApp(id, id, "phone_web_only",
                false, null, lv, null, null, null)
            .copy(presence = "not_installed")
        // Installed phone copy shows its version, not
        // the catalog entry's not-installed placeholder
        // (field 2026-12-30).
        assertEquals(
            "Installed \u00b7 v0.14.0 \u00b7 latest v0.14.0",
            Fleet.tileInstalledLine(
                phoneApp("companion", "0.14.0"),
                Fleet.PhoneInstall(
                    "com.shawnrodis.homesteadcompanion",
                    true, "0.14.0", 22, true)))
        assertEquals(
            "Installed \u00b7 v1.3.22 \u00b7 latest v1.3.22",
            Fleet.tileInstalledLine(
                phoneApp("toolbox", "1.3.22"),
                Fleet.PhoneInstall(
                    "com.shawnrodis.toolbox",
                    true, "1.3.22", 5, true)))
        assertEquals(
            "Not installed \u00b7 \u2014 \u00b7 latest v0.2.11",
            Fleet.tileInstalledLine(
                phoneApp("photocraft", "0.2.11"),
                Fleet.PhoneInstall(
                    "com.shawnrodis.photocraftexpress",
                    false, null, null, false)))
        // Web-only stays Web only.
        assertEquals("Web only \u00b7 latest v1.2.0",
            Fleet.tileInstalledLine(
                phoneApp("lumpiacraft", "1.2.0"), null))
        // Computer tiles keep the presence line.
        val desktop = Fleet.FleetApp("picket", "Picket",
            "available", true, "1.3.0", "1.3.0",
            null, null, null)
        assertEquals(
            "Installed \u00b7 v1.3.0 \u00b7 latest v1.3.0",
            Fleet.tileInstalledLine(desktop, null))
    }

    @Test fun bundleManifestReconciles() {
        val big = (0 until 200).joinToString("\n") {
            "line $it" }
        val sections = listOf(
            Fleet.BundleSection("Companion — this phone",
                "ok", group = "this phone"),
            Fleet.BundleSection("Picket logs — MAC", big,
                group = "MAC", sourceLines = 900),
            Fleet.BundleSection("Toolbox logs — MAC",
                "(phone/web only)", status = "missing",
                reason = "phone/web only", group = "MAC"),
            Fleet.BundleSection("PaperTrail logs — MAC",
                null, "timed out", status = "failed",
                reason = "timed out", group = "MAC"))
        val manifest = Fleet.bundleManifest(sections, 4)
        assertTrue(manifest, manifest.contains(
            "expected=4 included=2 missing=1 failed=1 " +
                "truncated=1 sections=4 reconcile=ok"))
        assertTrue(manifest, manifest.contains(
            "MAC sections=3 included=1 missing=1 " +
                "failed=1 truncated=1"))
        assertTrue(manifest, manifest.contains(
            "Toolbox logs — MAC [missing: " +
                "phone/web only]"))
        assertTrue(manifest, manifest.contains(
            "PaperTrail logs — MAC [failed: timed out]"))
        // A short bundle states the mismatch.
        assertTrue(Fleet.bundleManifest(sections, 15)
            .contains("reconcile=MISMATCH"))
        // Server-side tail truncation is noted with the
        // source total, newest lines kept.
        val bundle = Fleet.assembleBundle("header",
            sections)
        assertTrue(bundle, bundle.contains(
            "[truncated: newest 120 of 900 lines]"))
        assertTrue(bundle.contains("line 199"))
        assertEquals(12, Fleet.EXPECTED_FLEET_APPS.size)
    }

    @Test fun cachedLabelAlwaysNamesAge() {
        assertTrue(Fleet.cachedLabel(0L, 300_000L)
            .contains("5m old"))
        assertTrue(Fleet.cachedLabel(null, 300_000L)
            .contains("age unknown"))
    }
}

class ExpandedRowTest {
    // Options expand under the tapped tile's row only —
    // never as a panel at the bottom of the whole list.
    @Test fun panelBelongsToTappedRowOnly() {
        val rows = listOf(listOf("a", "b"), listOf("c", "d"),
            listOf("e"))
        assertEquals("b", expandedInRow(rows[0], "b") { it })
        assertNull(expandedInRow(rows[1], "b") { it })
        assertNull(expandedInRow(rows[2], "b") { it })
        assertEquals("e", expandedInRow(rows[2], "e") { it })
        assertNull(expandedInRow(rows[0], null) { it })
        assertNull(expandedInRow(rows[0], "gone") { it })
    }
}


class PhoneVerdictTest {
    private val now = 1_800_000_000L
    private val own = "a".repeat(64)
    private val cat = "b".repeat(64)
    private fun verdict(
        iv: String? = "1.3.22", lv: String? = "1.3.22",
        ownDigest: String? = own,
        catDigest: String? = cat,
        assetEpoch: Long? = null,
        lastUpdate: Long? = now - 86_400,
        verifiedAt: Long? = now - 600,
        feedAt: Long? = null,
        catalogAge: Long? = 600,
        pending: Boolean = false,
        appId: String = "toolbox",
    ) = Fleet.phoneVerdictPure(
        appId = appId,
        packageName = "com.shawnrodis.toolbox",
        installed = true, installedVersion = iv,
        latestVersion = lv, installedDigest = ownDigest,
        catalogDigest = catDigest,
        assetEpochSecs = assetEpoch,
        installedLastUpdateEpochSecs = lastUpdate,
        catalogVerifiedAt = verifiedAt,
        catalogFeedAt = feedAt,
        catalogAgeSecs = catalogAge,
        nowEpochSecs = now, digestPending = pending)

    @Test fun versionOrderingAndAbsence() {
        assertEquals(Fleet.OwnVerdict("Update owed",
            "version-older"), verdict(iv = "1.3.21"))
        assertEquals(Fleet.OwnVerdict("Current",
            "version-ahead-of-catalog"),
            verdict(iv = "1.4.0"))
        assertEquals("no-catalog-latest",
            verdict(lv = null).reason)
        assertEquals("Web only", Fleet.phoneVerdictPure(
            "lumpiacraft", null, false, null, "1.2.0",
            nowEpochSecs = now).verdict)
        assertEquals("Not installed",
            Fleet.phoneVerdictPure("toolbox",
                "com.shawnrodis.toolbox", false, null,
                "1.3.22", nowEpochSecs = now).verdict)
    }

    @Test fun digestMatchNeedsFreshVerification() {
        assertEquals(Fleet.OwnVerdict("Current",
            "digest-match"),
            verdict(catDigest = own))
        // Verified 2 h ago: a patch shipped since
        // would be invisible — Unknown + re-check.
        val stale = verdict(catDigest = own,
            verifiedAt = now - 7200)
        assertEquals(Fleet.OwnVerdict("Unknown",
            "stale-catalog-digest-match"), stale)
        assertTrue(Fleet.phoneRefreshNeeded(stale,
            verifiedFresh = false))
        // Old LR: no verified/feed stamps at all is
        // unproven however fresh the catalog age is.
        assertEquals("stale-catalog-digest-match",
            verdict(catDigest = own, verifiedAt = null,
                catalogAge = 60).reason)
        // Fresh feed stamp proves it too; exactly at
        // the 65 min line still counts.
        assertEquals("Current", verdict(catDigest = own,
            verifiedAt = null,
            feedAt = now - Fleet.PHONE_CATALOG_FRESH_SECS)
            .verdict)
        assertEquals("Unknown", verdict(catDigest = own,
            verifiedAt = null,
            feedAt = now - Fleet.PHONE_CATALOG_FRESH_SECS
                - 1).verdict)
    }

    @Test fun digestDiffersOrdering() {
        // Asset uploaded after this install: patch owed
        // even if the catalog carrying it is stale.
        assertEquals(Fleet.OwnVerdict("Update owed",
            "patch-digest-differs"),
            verdict(assetEpoch = now - 3600,
                verifiedAt = now - 7200))
        // Asset predates the install: variant (arm64
        // vs universal) or phone ahead — Unknown.
        // No android_variants published (old LR):
        // targeted re-check queues even when fresh,
        // so LR publishes the variant list.
        val variant = verdict(assetEpoch = now - 90_000)
        assertEquals(Fleet.OwnVerdict("Unknown",
            "variant-or-ahead-digest-differs"), variant)
        assertTrue(Fleet.phoneRefreshNeeded(
            variant, verifiedFresh = true))
        // Variants published and still no match: a
        // true variant — no re-check while fresh.
        assertEquals(false, Fleet.phoneRefreshNeeded(
            variant, verifiedFresh = true,
            variantsPresent = true))
        assertTrue(Fleet.phoneRefreshNeeded(variant,
            verifiedFresh = false,
            variantsPresent = true))
        // No asset epoch: fresh catalog checked well
        // after install, different digest = owed.
        assertEquals("Update owed",
            verdict(assetEpoch = null).verdict)
        // Knowledge predates install: may lag, Unknown.
        assertEquals("variant-or-ahead-digest-differs",
            verdict(assetEpoch = null,
                lastUpdate = now - 300,
                verifiedAt = now - 600).reason)
        // No ordering proof at all: Unknown + re-check.
        val unproven = verdict(assetEpoch = null,
            verifiedAt = null, catalogAge = null)
        assertEquals(Fleet.OwnVerdict("Unknown",
            "digest-differs-unproven"), unproven)
        assertTrue(Fleet.phoneRefreshNeeded(unproven,
            verifiedFresh = false))
    }

    @Test fun missingDigestAndPending() {
        assertEquals(Fleet.OwnVerdict("Unknown",
            "installed-digest-pending"),
            verdict(ownDigest = null, pending = true))
        assertEquals(Fleet.OwnVerdict("Unknown",
            "same-version-unproven"),
            verdict(ownDigest = null))
        assertEquals(Fleet.OwnVerdict("Unknown",
            "same-version-unproven"),
            verdict(catDigest = null))
        // Asset newer than install proves a patch even
        // without a catalog digest (old LR).
        assertEquals(Fleet.OwnVerdict("Update owed",
            "asset-newer-than-install"),
            verdict(catDigest = null,
                assetEpoch = now - 3600))
    }

    @Test fun companionMergesGenericDigest() {
        // Recorded fingerprint unproven, installed APK
        // digest differs from a newer asset: owed.
        val v = Fleet.phoneVerdictPure(
            appId = "companion",
            packageName =
                "com.shawnrodis.homesteadcompanion",
            installed = true,
            installedVersion = "0.14.0",
            latestVersion = "0.14.0",
            installedDigest = own, catalogDigest = cat,
            assetEpochSecs = now - 3600,
            installedLastUpdateEpochSecs = now - 86_400,
            catalogVerifiedAt = now - 600,
            nowEpochSecs = now,
            companionBuildStamp = "${now - 90_000}-abc1234")
        assertEquals("Update owed", v.verdict)
        // Digest match on a stale catalog downgrades
        // Companion's Current to Unknown + re-check.
        val stale = Fleet.phoneVerdictPure(
            appId = "companion",
            packageName =
                "com.shawnrodis.homesteadcompanion",
            installed = true,
            installedVersion = "0.14.0",
            latestVersion = "0.14.0",
            installedDigest = own, catalogDigest = own,
            catalogVerifiedAt = now - 7200,
            nowEpochSecs = now,
            companionFingerprint =
                "Homestead-Companion-v0.14.0.apk|1|" +
                    "2026-12-30T00:00:00Z|sha256:$own",
            companionFingerprintSource = "confirmed",
            companionBuildStamp = "${now - 90_000}-abc1234")
        assertEquals(Fleet.OwnVerdict("Unknown",
            "stale-catalog-digest-match"), stale)
    }

    @Test fun parseNewAndroidFieldsAndDegrade() {
        val o = org.json.JSONObject("""
            {"computer":"DESKTOP","lr":{"installed":true,
              "catalog":{"age_secs":60,
                "catalog_feed_at":${now - 300}}},
             "apps":[{"id":"toolbox","label":"Toolbox",
               "log_state":"phone_web_only",
               "latest_version":"1.3.22",
               "patch_at":111,
               "android_digest":"sha256:$cat",
               "android_fingerprint":
                 "Toolbox_v1.3.22.apk|10|${now - 3600}|sha256:$cat",
               "android_patch_at":${now - 3600},
               "catalog_verified_at":${now - 600}}]}
        """)
        val c = Fleet.parseCatalog(o, "fallback")
        val app = c.apps[0]
        assertEquals(now - 3600, app.androidPatchAt)
        assertEquals(now - 600, app.catalogVerifiedAt)
        assertEquals(now - 300, c.catalogFeedAt)
        assertEquals(now - 3600,
            Fleet.androidAssetEpoch(app))
        assertEquals(cat, Fleet.androidCatalogDigest(app))
        // Phone patch date is the Android asset's, not
        // the old platform patch_at.
        assertEquals(now - 3600, Fleet.phonePatchEpoch(app))
        // Old broker: fields absent, all null.
        val old = Fleet.parseCatalog(org.json.JSONObject(
            """{"apps":[{"id":"toolbox",
              "log_state":"phone_web_only",
              "latest_version":"1.3.22",
              "patch_at":111}]}"""), "x").apps[0]
        assertEquals(null, old.androidFingerprint)
        assertEquals(null, old.catalogVerifiedAt)
        assertEquals(null, Fleet.phonePatchEpoch(old))
        // Epoch parsing: ms and ISO degrade too.
        assertEquals(now, Fleet.epochSecsOf(now * 1000))
        assertEquals(1798676254L, Fleet.epochSecsOf(
            "2026-12-31T00:17:34Z"))
        assertEquals(null, Fleet.epochSecsOf("junk"))
    }

    @Test fun staleSummaryAndUnreachableLabel() {
        val catalog = Fleet.Catalog(
            computer = "DESKTOP", homesteadVersion = null,
            buildStamp = null, servedBy = null,
            lrInstalled = true, lrVersion = null,
            lrAgeSecs = 10, lrStale = false,
            lrStaleReason = null, catalogAgeSecs = 60,
            rateLimitUntil = null, nextCheckAt = null,
            apps = listOf(
                Fleet.FleetApp("toolbox", "Toolbox",
                    "phone_web_only", null, null, "1.3.22",
                    null, null, null,
                    catalogVerifiedAt = now - 7200),
                Fleet.FleetApp("photocraft", "PhotoCraft",
                    "phone_web_only", null, null, "0.2.11",
                    null, null, null,
                    catalogVerifiedAt = now - 60),
                Fleet.FleetApp("picket", "Picket",
                    "available", true, "1.3.0", "1.3.0",
                    null, null, null)))
        val line = Fleet.staleCatalogSummary(
            "DESKTOP", catalog, now)
        assertTrue(line, line.contains(
            "verified_fresh=1/3"))
        assertTrue(line, line.contains("toolbox:7200s"))
        assertTrue(line, line.contains(
            "picket:unknown"))
        assertTrue(Fleet.unreachableLabel("MAC", 2328)
            .contains("asleep, off, or no direct route"))
        assertTrue(Fleet.unreachableLabel("MAC", 2328)
            .contains("last proof"))
        assertTrue(Fleet.unreachableLabel("MAC", null)
            .contains("none yet"))
    }

    @Test fun catalogRecheckPhoneGate() {
        val nowMs = now * 1000
        val catalog = Fleet.Catalog(
            computer = "DESKTOP", homesteadVersion = null,
            buildStamp = null, servedBy = null,
            lrInstalled = true, lrVersion = null,
            lrAgeSecs = 10, lrStale = false,
            lrStaleReason = null, catalogAgeSecs = 60,
            rateLimitUntil = null, nextCheckAt = null,
            apps = emptyList())
        // Fresh catalog still asks for a phone verdict
        // re-check, naming the apps.
        assertEquals("phone-verdict-recheck:toolbox",
            Fleet.catalogRecheck(catalog, nowMs,
                phoneRefreshApps = listOf("toolbox"))
                .reason)
        // Rate limit gates it.
        val limited = catalog.copy(
            rateLimitUntil = "${now + 600}")
        assertEquals(false, Fleet.catalogRecheck(
            limited, nowMs,
            phoneRefreshApps = listOf("toolbox")).ask)
        // Fleet ladder cap: 9 s known route, 15 s cap.
        assertEquals(9_000L, Fleet.fleetLadderCapMs(6_000))
        assertEquals(15_000L,
            Fleet.fleetLadderCapMs(12_000))
        assertEquals(15_000L,
            Fleet.fleetLadderCapMs(20_000))
    }
}

class PhoneMergeTest {
    private val now = 1_800_000_000L
    private val own = "a".repeat(64)
    private val cat = "b".repeat(64)
    private val other = "c".repeat(64)

    private fun catalog(name: String,
                        age: Long? = 60,
                        stale: Boolean = false) =
        Fleet.Catalog(name, "2.11.0", "b", "desktop",
            true, "0.2.0", 10, false, null, age, null,
            null, emptyList(), catalogStale = stale)

    private fun phoneApp(
        id: String = "toolbox",
        lv: String? = "1.3.22",
        digest: String? = cat,
        verifiedAt: Long? = now - 600,
        assetEpoch: Long? = now - 3600,
        patchAt: Long? = assetEpoch,
        variants: List<String> = emptyList(),
    ) = Fleet.FleetApp(id, id, "phone_web_only",
        false, null, lv, null, null, null,
        androidDigest = digest?.let { "sha256:$it" },
        androidFingerprint = assetEpoch?.let {
            "${id}_v$lv.apk|10|$it|sha256:" +
                "${digest ?: cat}" },
        androidPatchAt = patchAt,
        catalogVerifiedAt = verifiedAt,
        androidVariants = variants)

    private fun install(digest: String? = own,
                        lastUpdate: Long = now - 86_400) =
        Fleet.PhoneInstall("com.shawnrodis.toolbox",
            true, "1.3.22", 5, true,
            lastUpdateTimeMs = lastUpdate * 1000,
            apkDigest = digest)

    @Test fun staleSelectedUnknownNeverDowngradesProven() {
        // Field 2026-12-30 21:59: SERVER fresh verified
        // proves Toolbox Update owed (patch asset newer
        // than install, digest differs); selected BOSS
        // MAC stale catalog reads Unknown. Merge must
        // keep SERVER's owed, name BOSS MAC discarded.
        val server = Fleet.PhoneEntry("SERVER",
            phoneApp(), catalog("SERVER"),
            fetchedAtMs = now * 1000, reachable = true)
        val bossMac = Fleet.PhoneEntry("BOSS MAC",
            phoneApp(digest = null,
                verifiedAt = now - 86_400,
                assetEpoch = null, patchAt = null),
            catalog("BOSS MAC", age = 86_400,
                stale = true),
            fetchedAtMs = (now - 3600) * 1000,
            fromCache = true, reachable = false)
        val merged = Fleet.mergePhoneVerdictPure(
            "toolbox", listOf(bossMac, server),
            install(), now)
        assertEquals("Update owed", merged.verdict.verdict)
        assertEquals("patch-digest-differs",
            merged.verdict.reason)
        assertEquals("SERVER", merged.chosenPc)
        assertTrue(merged.disagreement)
        // Patch date from the chosen entry, not blank.
        assertEquals(now - 3600, merged.patchEpoch)
        assertEquals("android_patch_at",
            merged.patchSource)
        val line = Fleet.phoneMergeLine(merged)
        assertTrue(line, line.contains(
            "chosen_pc=SERVER"))
        assertTrue(line, line.contains("BOSS MAC:Unknown"))
        assertTrue(line, line.contains(
            "discard=unknown-does-not-downgrade-proven"))
        val discrepancy =
            Fleet.phoneMergeDiscrepancyLine(merged)
        assertTrue(discrepancy != null &&
            discrepancy.contains("SERVER=Update owed"))
    }

    @Test fun freshDigestMatchCurrentBeatsStaleUnknown() {
        // Companion shape: fresh verified digest-match
        // Current vs stale Unknown.
        val fresh = Fleet.PhoneEntry("SERVER",
            phoneApp(id = "companion", lv = "0.14.0",
                digest = own),
            catalog("SERVER"), reachable = true)
        val stale = Fleet.PhoneEntry("BOSS MAC",
            phoneApp(id = "companion", lv = "0.14.0",
                digest = null,
                verifiedAt = now - 7200,
                assetEpoch = null, patchAt = null),
            catalog("BOSS MAC", age = 7200,
                stale = true),
            fromCache = true, reachable = false)
        val merged = Fleet.mergePhoneVerdictPure(
            "companion", listOf(stale, fresh),
            install().copy(
                packageName =
                    "com.shawnrodis.homesteadcompanion",
                versionName = "0.14.0"),
            now, companionBuildStamp =
                "${now - 90_000}-abc1234",
            installedVersionOverride = "0.14.0")
        assertEquals("Current", merged.verdict.verdict)
        assertEquals("digest-match", merged.verdict.reason)
        assertEquals("SERVER", merged.chosenPc)
    }

    @Test fun freshestVerifiedWinsAmongProven() {
        // Both fresh + proven but disagreeing: the
        // freshest verified entry decides (a newer
        // catalog knowing the installed digest is
        // Current beats an older fresh owed).
        val olderOwed = Fleet.PhoneEntry("OLD",
            phoneApp(verifiedAt = now - 1800),
            catalog("OLD"), reachable = true)
        val newerCurrent = Fleet.PhoneEntry("NEW",
            phoneApp(digest = own,
                verifiedAt = now - 60),
            catalog("NEW"), reachable = true)
        val merged = Fleet.mergePhoneVerdictPure(
            "toolbox", listOf(olderOwed, newerCurrent),
            install(), now)
        assertEquals("Current", merged.verdict.verdict)
        assertEquals("NEW", merged.chosenPc)
        assertEquals(60L, merged.verifiedAgeSecs)
    }

    @Test fun rankingVerifiedThenStaleThenAsset() {
        fun entry(pc: String, verifiedAt: Long?,
                  stale: Boolean, age: Long?,
                  asset: Long?, reachable: Boolean =
                      true) = Fleet.PhoneEntry(pc,
            phoneApp(digest = null,
                verifiedAt = verifiedAt,
                assetEpoch = asset, patchAt = asset),
            catalog(pc, age = age, stale = stale),
            reachable = reachable)
        val a = entry("A", now - 100, false, 60,
            now - 3600)
        val b = entry("B", now - 200, false, 60,
            now - 3600)
        // Fresher verified ranks higher.
        assertTrue(Fleet.phoneEntryRank(a, now)
            .zip(Fleet.phoneEntryRank(b, now))
            .first { it.first != it.second }
            .let { it.first > it.second })
        // Same verified: reachable + not stale wins.
        val c = entry("C", now - 100, true, 7200,
            now - 3600, reachable = false)
        val merged = Fleet.mergePhoneVerdictPure(
            "toolbox", listOf(c, a), install(), now)
        assertEquals("A", merged.chosenPc)
        // No entries: honest Unknown.
        val none = Fleet.mergePhoneVerdictPure(
            "toolbox", emptyList(), install(), now)
        assertEquals("Unknown", none.verdict.verdict)
        assertEquals("no-catalog-entry",
            none.verdict.reason)
        assertEquals(null, none.chosenPc)
    }

    @Test fun patchFilledFromOtherComputer() {
        // Chosen entry has no patch fields; another
        // computer knows android_patch_at. Patch must
        // not read blank.
        val chosen = Fleet.PhoneEntry("SERVER",
            phoneApp(digest = own, assetEpoch = null,
                patchAt = null),
            catalog("SERVER"), reachable = true)
        val otherPc = Fleet.PhoneEntry("DESKTOP",
            phoneApp(digest = null,
                verifiedAt = now - 7200,
                assetEpoch = now - 5000,
                patchAt = now - 5000),
            catalog("DESKTOP", age = 7200),
            reachable = true)
        val merged = Fleet.mergePhoneVerdictPure(
            "toolbox", listOf(otherPc, chosen),
            install(), now)
        assertEquals("SERVER", merged.chosenPc)
        assertEquals(now - 5000, merged.patchEpoch)
        assertEquals("android_patch_at",
            merged.patchSource)
    }

    @Test fun variantMatchProvesCurrent() {
        // PhotoCraft: installed digest matches the
        // arm64 variant, not the single catalog digest.
        val variants = listOf(
            "PhotoCraftExpress_v0.2.11.apk|10|" +
                "${now - 7200}|sha256:$cat",
            "PhotoCraftExpress_v0.2.11-arm64.apk|9|" +
                "${now - 7200}|sha256:$own")
        val v = Fleet.phoneVerdictPure(
            appId = "photocraft",
            packageName =
                "com.shawnrodis.photocraftexpress",
            installed = true,
            installedVersion = "0.2.11",
            latestVersion = "0.2.11",
            installedDigest = own,
            catalogDigest = cat,
            assetEpochSecs = now - 7200,
            installedLastUpdateEpochSecs = now - 3600,
            catalogVerifiedAt = now - 600,
            nowEpochSecs = now,
            androidVariants = variants)
        assertEquals("Current", v.verdict)
        assertEquals("digest-match", v.reason)
        assertEquals(
            "PhotoCraftExpress_v0.2.11-arm64.apk",
            v.variantName)
        assertTrue(v.variantsPresent)
        // Stale verification: variant match still
        // cannot prove Current.
        val stale = Fleet.phoneVerdictPure(
            appId = "photocraft",
            packageName =
                "com.shawnrodis.photocraftexpress",
            installed = true,
            installedVersion = "0.2.11",
            latestVersion = "0.2.11",
            installedDigest = own,
            catalogDigest = cat,
            installedLastUpdateEpochSecs = now - 3600,
            catalogVerifiedAt = now - 7200,
            nowEpochSecs = now,
            androidVariants = variants)
        assertEquals("Unknown", stale.verdict)
        assertEquals("stale-catalog-digest-match",
            stale.reason)
        assertEquals(
            "PhotoCraftExpress_v0.2.11-arm64.apk",
            stale.variantName)
    }

    @Test fun variantEpochOrderingAndAbsentVariants() {
        val variants = listOf(
            "PhotoCraftExpress_v0.2.11.apk|10|" +
                "${now - 1800}|sha256:$cat",
            "PhotoCraftExpress_v0.2.11-arm64.apk|9|" +
                "${now - 1800}|sha256:$other")
        fun verdict(variants: List<String>,
                    lastUpdate: Long) =
            Fleet.phoneVerdictPure(
                appId = "photocraft",
                packageName =
                    "com.shawnrodis.photocraftexpress",
                installed = true,
                installedVersion = "0.2.11",
                latestVersion = "0.2.11",
                installedDigest = own,
                catalogDigest = cat,
                assetEpochSecs = now - 1800,
                installedLastUpdateEpochSecs =
                    lastUpdate,
                catalogVerifiedAt = now - 600,
                nowEpochSecs = now,
                androidVariants = variants)
        // Newest variant uploaded after this install,
        // no variant matches: owed.
        assertEquals("Update owed",
            verdict(variants, now - 86_400).verdict)
        // Variants all predate the install, no match:
        // variant-or-ahead Unknown, no re-check while
        // fresh (variants are published).
        val ahead = verdict(variants, now - 600)
        assertEquals("Unknown", ahead.verdict)
        assertEquals("variant-or-ahead-digest-differs",
            ahead.reason)
        assertEquals(false, Fleet.phoneRefreshNeeded(
            ahead, verifiedFresh = true))
        // Variants absent (old LR): same shape stays
        // Unknown and queues the targeted re-check.
        val absent = verdict(emptyList(), now - 600)
        assertEquals("Unknown", absent.verdict)
        assertEquals(false, absent.variantsPresent)
        assertTrue(Fleet.phoneRefreshNeeded(absent,
            verifiedFresh = true))
    }

    @Test fun parseAndroidVariantsShapes() {
        val fp = "PhotoCraftExpress_v0.2.11-arm64.apk" +
            "|9|${now - 7200}|sha256:$own"
        val o = org.json.JSONObject(
            """{"apps":[{"id":"photocraft",
              "log_state":"phone_web_only",
              "latest_version":"0.2.11",
              "android_variants":["$fp",
                {"name":"PhotoCraftExpress_v0.2.11.apk",
                 "size":10,
                 "updated_at":${now - 7200},
                 "digest":"sha256:$cat"},
                "junk"]}]}""")
        val app = Fleet.parseCatalog(o, "x").apps[0]
        assertEquals(2, app.androidVariants.size)
        assertEquals(fp, app.androidVariants[0])
        assertEquals("PhotoCraftExpress_v0.2.11.apk",
            Fleet.androidVariantsOf(app)[1].name)
        assertEquals(cat,
            Fleet.androidVariantsOf(app)[1].digest)
        assertEquals(now - 7200,
            Fleet.newestVariantEpoch(
                app.androidVariants))
        assertEquals(
            "PhotoCraftExpress_v0.2.11-arm64.apk",
            Fleet.matchedVariant(app.androidVariants,
                own)?.name)
        // Absent field degrades to empty.
        val old = Fleet.parseCatalog(
            org.json.JSONObject(
                """{"apps":[{"id":"photocraft",
                  "log_state":"phone_web_only"}]}"""),
            "x").apps[0]
        assertTrue(old.androidVariants.isEmpty())
        // Patch source falls to the variant epoch.
        val variantOnly = old.copy(
            androidVariants = listOf(fp))
        assertEquals(now - 7200,
            Fleet.phonePatchEpoch(variantOnly))
        assertEquals("android_variant",
            Fleet.phonePatch(variantOnly).second)
        // Fingerprint epoch beats variant epoch;
        // android_patch_at beats both.
        val withFp = variantOnly.copy(
            androidFingerprint =
                "x.apk|1|${now - 100}|sha256:$cat")
        assertEquals("android_fingerprint",
            Fleet.phonePatch(withFp).second)
        assertEquals("android_patch_at",
            Fleet.phonePatch(withFp.copy(
                androidPatchAt = now - 50)).second)
    }
}

class CopyAllDeliveryTest {
    @Test fun copyAllBudgetMath() {
        // Remaining never negative; per-call timeout
        // and ladder cap never exceed the budget left
        // or the fleet caps.
        assertEquals(0L, Fleet.copyAllRemainingMs(
            1000, 2000))
        assertEquals(500L, Fleet.copyAllRemainingMs(
            1500, 1000))
        assertEquals(6_000, Fleet.copyAllCallTimeoutMs(
            60_000, "LAN"))
        assertEquals(12_000,
            Fleet.copyAllCallTimeoutMs(60_000, null))
        assertEquals(3_000,
            Fleet.copyAllCallTimeoutMs(3_000, "LAN"))
        assertEquals(9_000L, Fleet.copyAllLadderCapMs(
            60_000, "LAN"))
        assertEquals(15_000L, Fleet.copyAllLadderCapMs(
            60_000, null))
        assertEquals(2_000L, Fleet.copyAllLadderCapMs(
            2_000, null))
        assertTrue(Fleet.COPY_ALL_PC_BUDGET_MS in
            30_000..90_000)
    }

    @Test fun manifestDedupesSharedFullError() {
        // Field 2026-12-31: asleep Mac repeated its
        // full route error on all 13 sections.
        val full = "BOSS MAC unreachable — asleep, " +
            "off, or no direct route; last proof 2h " +
            "ago. Routes: LAN: unreachable; VPN: " +
            "skipped; IPv6: no address; Mapped: no " +
            "presence; Punch: no candidate"
        val sections = listOf(
            Fleet.BundleSection(
                "BOSS MAC — version inventory", null,
                full, status = "failed", reason = full,
                group = "BOSS MAC")) +
            Fleet.EXPECTED_FLEET_APPS.map { (_, label) ->
                Fleet.BundleSection(
                    "$label logs — BOSS MAC",
                    "(not fetched — computer " +
                        "unreachable — asleep, off, " +
                        "or no direct route (full " +
                        "error in version inventory))",
                    status = "missing",
                    reason = "computer unreachable — " +
                        "asleep, off, or no direct " +
                        "route (full error in " +
                        "version inventory)",
                    group = "BOSS MAC") }
        val manifest = Fleet.bundleManifest(
            sections, sections.size)
        // Counts unchanged and reconciled.
        assertTrue(manifest, manifest.contains(
            "expected=13 included=0 missing=12 " +
                "failed=1"))
        assertTrue(manifest, manifest.contains(
            "reconcile=ok"))
        // Full error exactly once; short reason kept
        // per section with honest asleep/off naming.
        assertEquals(manifest, 1,
            manifest.split(full).size - 1)
        assertEquals(manifest, 12,
            manifest.split("computer unreachable — " +
                "asleep, off").size - 1)
        // A long reason shared verbatim also dedupes
        // to one manifest error line.
        val sharedSections = (1..3).map {
            Fleet.BundleSection("App$it logs — MAC",
                null, full, status = "failed",
                reason = full, group = "MAC") }
        val sharedManifest = Fleet.bundleManifest(
            sharedSections, 3)
        assertEquals(sharedManifest, 1,
            sharedManifest.split(full).size - 1)
        assertTrue(sharedManifest, sharedManifest
            .contains("manifest error MAC:"))
        assertTrue(sharedManifest, sharedManifest
            .contains("shared by 3 sections"))
        assertTrue(sharedManifest, sharedManifest
            .contains("[failed: see manifest " +
                "error MAC]"))
        assertTrue(sharedManifest, sharedManifest
            .contains("reconcile=ok"))
    }

    @Test fun lanCapSharedByConnectAndDiscovery() {
        // Field 2026-12-31: cap 4200, actual 9478.
        // Discovery keeps a slice of the same cap.
        assertEquals(1_400L,
            lanDiscoveryReserveMs(4_200, true))
        assertEquals(1_600L,
            lanDiscoveryReserveMs(6_000, true))
        assertEquals(0L,
            lanDiscoveryReserveMs(4_200, false))
        assertEquals(0L,
            lanDiscoveryReserveMs(1_500, true))
        // Known phase + discovery reserve = cap.
        assertEquals(4_200L, 4_200L -
            lanDiscoveryReserveMs(4_200, true) +
            lanDiscoveryReserveMs(4_200, true))
        assertEquals(0L,
            deadlineRemainingMs(1_000, 2_000))
        assertEquals(500L,
            deadlineRemainingMs(1_500, 1_000))
    }

    @Test fun copyAllManifestNamesUnreachable() {
        val sections = listOf(
            Fleet.BundleSection("Companion — phone",
                "ok", group = "this phone"),
            Fleet.BundleSection("Phone fleet apps",
                "ok", group = "this phone"),
            Fleet.BundleSection(
                "BOSS MAC — version inventory", null,
                "unreachable", status = "failed",
                reason = "unreachable — asleep, off, " +
                    "or no direct route; last proof " +
                    "2h old ago",
                group = "BOSS MAC"),
            Fleet.BundleSection(
                "Toolbox logs — BOSS MAC",
                "(not fetched)", status = "missing",
                reason = "computer unreachable",
                group = "BOSS MAC"))
        val manifest = Fleet.copyAllManifest(
            sections, 4,
            listOf(Fleet.CopyAllComputer(
                "BOSS MAC", "unreachable", 15_123,
                7200, 2, 0, 1, 1)),
            totalElapsedMs = 16_000)
        assertTrue(manifest, manifest.contains(
            "reconcile=ok"))
        assertTrue(manifest, manifest.contains(
            "manifest computer BOSS MAC: " +
                "outcome=unreachable " +
                "elapsed_ms=15123 " +
                "last_proof_age_s=7200"))
        assertTrue(manifest, manifest.contains(
            "total_elapsed_ms=16000"))
        // A timed-out computer reconciles too: its
        // placeholder sections are counted, not lost.
        val timedOut = Fleet.copyAllManifest(
            sections, 4,
            listOf(Fleet.CopyAllComputer(
                "BOSS MAC", "timeout", 60_000, null,
                2, 0, 1, 1)), 61_000)
        assertTrue(timedOut.contains(
            "outcome=timeout"))
        assertTrue(timedOut.contains(
            "last_proof_age_s=unknown"))
    }

    @Test fun clipboardVerificationNeverClaimsUnverified() {
        // The 98k field failure: readback -1.
        assertEquals(false, DiagLog.clipboardVerified(
            98_265, -1, false))
        assertEquals(false, DiagLog.clipboardVerified(
            98_265, 98_265, false))
        assertEquals(false, DiagLog.clipboardVerified(
            98_265, 50_000, true))
        assertTrue(DiagLog.clipboardVerified(
            98_265, 98_265, true))
        val saved = DiagLog.bundleDeliveryMessage(
            "Homestead fleet logs", 98_265, 99_000, -1,
            "Homestead-Companion-fleet-logs-x.log",
            shareOpened = true)
        assertTrue(saved, saved.contains(
            "Downloads/Homestead-Companion-" +
                "fleet-logs-x.log"))
        assertTrue(saved, saved.contains(
            "Nothing was claimed copied"))
        assertTrue(saved, !saved.contains("copied ("))
        val failed = DiagLog.bundleDeliveryMessage(
            "Homestead fleet logs", 98_265, 99_000, -1,
            null, shareOpened = false)
        assertTrue(failed, failed.contains(
            "nothing was copied or saved"))
    }
}

class DiscrepancyNoiseAndProbeTest {
    private val now = 1_800_000_000L
    private val own = "a".repeat(64)
    private val cat = "b".repeat(64)

    private fun catalog(apps: List<Fleet.FleetApp>) =
        Fleet.Catalog("PC", "2.11.0", "b", "desktop",
            true, "0.2.0", 10, false, null, 60, null,
            null, apps)

    @Test fun latestFilledAloneIsNotDiscrepancy() {
        // Computer side: agreement + latest filled.
        val app = Fleet.FleetApp(
            "picket", "Picket", "available", true,
            "1.4.0", "1.4.0", "100", null, "current",
            false, installedPatchAt = "100",
            presence = "installed",
            presenceSource = "launching_reality",
            lrInstalled = true,
            latestFromOtherPc = true)
        assertEquals(0, Fleet.discrepancyLines(
            "MAC", catalog(listOf(app))).size)
        assertTrue(Fleet.discrepancySummary(
            "MAC", catalog(listOf(app)))
            .contains("mismatches=0"))
        // A real mismatch still annotates the fill.
        val owed = app.copy(updateState = "current",
            installedPatchAt = "50")
        val lines = Fleet.discrepancyLines(
            "MAC", catalog(listOf(owed)))
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains(
            "latest-filled-from-other-pc"))
    }

    @Test fun variantMatchIsNotPhoneDiscrepancy() {
        val variants = listOf(
            "PhotoCraftExpress_v0.2.11.apk|10|" +
                "${now - 7200}|sha256:$cat",
            "PhotoCraftExpress_v0.2.11-arm64.apk|9|" +
                "${now - 7200}|sha256:$own")
        val app = Fleet.FleetApp(
            "photocraft", "PhotoCraft", "phone_web_only",
            false, null, "0.2.11", null, null, null,
            androidDigest = "sha256:$cat",
            catalogVerifiedAt = now - 600,
            androidVariants = variants,
            latestFromOtherPc = true)
        val install = Fleet.PhoneInstall(
            "com.shawnrodis.photocraftexpress", true,
            "0.2.11", 5, true,
            lastUpdateTimeMs = (now - 3600) * 1000,
            apkDigest = own)
        val verdict = Fleet.OwnVerdict(
            "Current", "digest-match",
            "PhotoCraftExpress_v0.2.11-arm64.apk", true)
        assertEquals(0, Fleet.phoneDiscrepancyLines(
            "SERVER", catalog(listOf(app)),
            mapOf("photocraft" to install),
            mapOf("photocraft" to verdict), now).size)
        // Not-installed + stale verification + filled
        // latest: also not a discrepancy.
        val absent = app.copy(
            catalogVerifiedAt = now - 86_400)
        assertEquals(0, Fleet.phoneDiscrepancyLines(
            "SERVER", catalog(listOf(absent)),
            mapOf("photocraft" to install.copy(
                installed = false, versionName = null)),
            mapOf("photocraft" to Fleet.OwnVerdict(
                "Not installed", "not-installed")),
            now).size)
        // Equal version, no variant match, digest
        // differs: still named, fill annotated.
        val noVariant = app.copy(
            androidVariants = emptyList())
        val lines = Fleet.phoneDiscrepancyLines(
            "SERVER", catalog(listOf(noVariant)),
            mapOf("photocraft" to install),
            mapOf("photocraft" to Fleet.OwnVerdict(
                "Unknown",
                "variant-or-ahead-digest-differs")),
            now)
        assertEquals(1, lines.size)
        assertTrue(lines[0].contains("digest-differs"))
        assertTrue(lines[0].contains(
            "latest-filled-from-other-pc"))
    }

    @Test fun phoneVerdictTransitionKeyIgnoresChurn() {
        val app = Fleet.FleetApp(
            "toolbox", "Toolbox", "phone_web_only",
            false, null, "1.3.22", null, null, null,
            androidDigest = "sha256:$cat",
            catalogVerifiedAt = now - 600,
            androidVariants = listOf("x.apk|1|2|sha256:$cat"))
        val install = Fleet.PhoneInstall(
            "com.shawnrodis.toolbox", true, "1.3.22", 5,
            true, apkDigest = own)
        val verdict = Fleet.OwnVerdict(
            "Update owed", "patch-digest-differs")
        val key = Fleet.phoneVerdictTransitionKey(
            app, install, verdict)
        // Verified-at / variant-count / latest churn:
        // same key, no re-log.
        assertEquals(key, Fleet
            .phoneVerdictTransitionKey(
                app.copy(catalogVerifiedAt = now,
                    androidVariants = emptyList(),
                    latestVersion = "1.3.23"),
                install, verdict))
        // Verdict or catalog-digest change: new key.
        assertTrue(key != Fleet
            .phoneVerdictTransitionKey(app, install,
                verdict.copy(verdict = "Current",
                    reason = "digest-match")))
        assertTrue(key != Fleet
            .phoneVerdictTransitionKey(
                app.copy(androidDigest =
                    "sha256:${"c".repeat(64)}"),
                install, verdict))
        // Volatile age fields strip for discrepancy
        // transition dedupe.
        assertEquals(
            Fleet.stripVolatileLogFields(
                "fleet discrepancy summary MAC " +
                    "mismatches=1 state_age_s=42 " +
                    "catalog_age_s=99"),
            Fleet.stripVolatileLogFields(
                "fleet discrepancy summary MAC " +
                    "mismatches=1 state_age_s=4200 " +
                    "catalog_age_s=9900"))
    }

    @Test fun probeThrottleDecisions() {
        // Known identity: no re-probe inside window,
        // even forced; due after it.
        assertEquals(false, identityProbeDue(
            now, now + 60_000, force = true,
            knownMachineId = true))
        assertTrue(identityProbeDue(
            now, now + IDENTITY_PROBE_THROTTLE_MS,
            force = false, knownMachineId = true))
        // Unknown identity: forced probes (pairing),
        // unforced throttles.
        assertTrue(identityProbeDue(
            now, now + 60_000, force = true,
            knownMachineId = false))
        assertEquals(false, identityProbeDue(
            now, now + 60_000, force = false,
            knownMachineId = false))
        assertTrue(identityProbeDue(
            0, now, force = false,
            knownMachineId = false))
        // IPv6 candidate: polling throttles, manual
        // always tries.
        assertEquals(false, ipv6CandidateDue(
            now, now + 30_000, manualOrTest = false))
        assertTrue(ipv6CandidateDue(
            now, now + 30_000, manualOrTest = true))
        assertTrue(ipv6CandidateDue(
            now, now + IPV6_CANDIDATE_THROTTLE_MS,
            manualOrTest = false))
        assertTrue(ProbeCounters.counters()
            .contains("identity_probes="))
        assertTrue(ProbeCounters.counters()
            .contains("ipv6_candidate_throttled="))
        assertTrue(ProbeCounters.counters()
            .contains("presence_cache_hits="))
    }

    @Test fun parallelReadsAreGentleAndReadOnly() {
        assertEquals(3, Fleet.COPY_ALL_SECTION_CONCURRENCY)
        assertEquals(3, Routes.PARALLEL_LOG_READS_PER_PC)
        assertTrue(Routes.parallelReadOnlyEligible(
            "GET", "/power/logs?app=picket&lines=120",
            optedIn = true))
        // No opt-in, catalog, commands, POST: exclusive.
        assertEquals(false, Routes
            .parallelReadOnlyEligible(
                "GET", "/power/logs?app=picket",
                optedIn = false))
        assertEquals(false, Routes
            .parallelReadOnlyEligible(
                "GET", "/power/logs?catalog=1",
                optedIn = true))
        assertEquals(false, Routes
            .parallelReadOnlyEligible(
                "POST", "/power/logs?app=picket",
                optedIn = true))
        assertEquals(false, Routes
            .parallelReadOnlyEligible(
                "GET", "/power/identity", optedIn = true))
        assertTrue(Fleet.copyAllManifest(
            emptyList(), 0, emptyList(), 1000)
            .contains("section_concurrency_per_pc=3"))
    }

    @Test fun downloadPathParsesAndLabels() {
        // LR state.json download_path, via the broker
        // catalog: raw value kept, tile label derived.
        val o = org.json.JSONObject(
            """{"computer":"DESKTOP","apps":[
              {"id":"picket","label":"Picket",
               "log_state":"available",
               "download_path":"fallback no-cached-base; full 123 bytes"},
              {"id":"homestead","label":"Homestead",
               "log_state":"available"}]}""")
        val apps = Fleet.parseCatalog(o, "x").apps
        assertEquals(
            "fallback no-cached-base; full 123 bytes",
            apps[0].downloadPath)
        assertEquals(null, apps[1].downloadPath)
        assertEquals("delta", Fleet.downloadPathLabel(
            "delta-applied 900000 of 33000000 bytes"))
        assertEquals("full", Fleet.downloadPathLabel(
            "full no-delta-manifest; 33000000 bytes"))
        assertEquals(
            "full (fallback: no-cached-base)",
            Fleet.downloadPathLabel(
                "fallback no-cached-base; full 123 bytes"))
        assertEquals("cache", Fleet.downloadPathLabel(
            "cache 33000000 bytes, no download"))
        assertEquals(null, Fleet.downloadPathLabel(null))
        assertEquals(null, Fleet.downloadPathLabel("  "))
    }

    @Test fun logProvenanceParsesFromCatalog() {
        val o = org.json.JSONObject(
            """{"computer":"BOSS MAC","apps":[
              {"id":"papertrail","label":"PaperTrail",
               "log_state":"available",
               "log_source":"com.example.papertrailFlutter/papertrail_diagnostics.log",
               "log_mtime":${now - 259200},
               "log_age_secs":259200,"log_stale":true}]}""")
        val app = Fleet.parseCatalog(o, "x").apps[0]
        assertEquals(
            "com.example.papertrailFlutter/" +
                "papertrail_diagnostics.log",
            app.logSource)
        assertEquals(now - 259200, app.logMtime)
        assertEquals(259200L, app.logAgeSecs)
        assertEquals(true, app.logStale)
    }
}
