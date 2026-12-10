package ru.university.dronecv.diagnostics

import java.util.concurrent.atomic.AtomicBoolean
import org.junit.Assert.*
import org.junit.Test

class AutoBenchSeriesTest {
    @Test fun fourPulsesUseDistinctSequencesAndFiveQuietPeriods() {
        var now = 0L
        val starts = mutableListOf<Triple<Int, IntRange, Long>>()
        val events = mutableListOf<String>()
        val progress = mutableListOf<AutoBenchProgress>()
        val registry = WeActLeaseRegistry(); val lease = checkNotNull(registry.acquire())
        val runner = AutoBenchSeries(nowNs = { now }, pause = { now += it; assertNull(registry.acquire()) },
            sourceValid = { true }, pulse = { req, seq -> starts += Triple(req.yawTenths, seq, now); BenchPulseResult(true, "ok", true) }, event = events::add, progress = progress::add)
        val result = runner.run(100, 200, 20..35)
        assertTrue(result.success)
        assertEquals(listOf(100, -100, 100, -100), starts.map { it.first })
        assertEquals(listOf(20..23, 24..27, 28..31, 32..35), starts.map { it.second })
        assertEquals(listOf(3L, 6L, 9L, 12L).map { it * 1_000_000_000 }, starts.map { it.third })
        assertEquals(15_000_000_000L, now)
        assertEquals(4, events.count { it.startsWith("series_pulse") })
        assertEquals(listOf(3, 2, 1), progress.filterIsInstance<AutoBenchProgress.Waiting>().filter { it.nextPulse == 1 }.map { it.seconds })
        assertEquals(listOf(1, 2, 3, 4), progress.filterIsInstance<AutoBenchProgress.Pulse>().map { it.index })
        assertNull(registry.acquire()); lease.close(); assertNotNull(registry.acquire())
    }

    @Test fun stopBeforeAndBetweenPulsesNeverStartsAnother() {
        for (stopAfter in listOf(0, 1)) {
            var now = 0L; val cancelled = AtomicBoolean(); var pulses = 0
            val runner = AutoBenchSeries(cancelled, { now }, { ns -> now += ns; if (pulses == stopAfter) cancelled.set(true) },
                { true }, { _, _ -> pulses++; BenchPulseResult(true, "ok", true) }, {})
            val result = runner.run(10, 50, 0..15)
            assertFalse(result.success); assertTrue(result.releaseLease); assertEquals(stopAfter, pulses)
        }
    }

    @Test fun stopDuringPulseAndSourceLossNeverContinue() {
        for (loss in listOf(false, true)) {
            var now = 0L; var alive = true; val cancelled = AtomicBoolean(); var pulses = 0
            val runner = AutoBenchSeries(cancelled, { now }, { now += it }, { alive }, { _, _ ->
                pulses++; if (loss) alive = false else cancelled.set(true)
                BenchPulseResult(true, "stopped", false)
            }, {})
            val result = runner.run(10, 50, 0..15)
            assertFalse(result.success); assertEquals(1, pulses)
        }
    }

    @Test fun retriablePreCanFailureAndUnknownTransmissionBothAbort() {
        for (release in listOf(true, false)) {
            var now = 0L; var pulses = 0
            val runner = AutoBenchSeries(nowNs = { now }, pause = { now += it }, sourceValid = { true },
                pulse = { _, _ -> pulses++; BenchPulseResult(release, "failure", false) }, event = {})
            val result = runner.run(10, 50, 0..15)
            assertFalse(result.success); assertEquals(release, result.releaseLease); assertEquals(1, pulses)
        }
    }

    @Test fun lostSourceDuringPausePreventsFirstOut() {
        var now = 0L; var alive = true; var pulses = 0
        val runner = AutoBenchSeries(nowNs = { now }, pause = { now += it; alive = false }, sourceValid = { alive },
            pulse = { _, _ -> pulses++; BenchPulseResult(true, "ok", true) }, event = {})
        assertFalse(runner.run(10, 50, 0..15).success); assertEquals(0, pulses)
    }
    @Test fun planarSeriesCoversBothAxesAndDiagonalsWithinVectorCap() {
        var now = 0L
        val requests = mutableListOf<BenchPulseRequest>()
        val ranges = mutableListOf<IntRange>()
        val runner = AutoBenchSeries(nowNs = { now }, pause = { now += it }, sourceValid = { true },
            pulse = { request, range -> requests += request; ranges += range; BenchPulseResult(true, "ok", true) }, event = {})
        assertTrue(runner.runPlanar(200, 200, 40..71).success)
        assertEquals(listOf(200 to 0, -200 to 0, 0 to 200, 0 to -200,
            141 to 141, -141 to -141, 141 to -141, -141 to 141), requests.map { it.yawTenths to it.pitchTenths })
        assertTrue(requests.all { it.planar && it.yawTenths * it.yawTenths + it.pitchTenths * it.pitchTenths <= 40_000 })
        assertEquals((0..7).map { (40 + 4 * it)..(43 + 4 * it) }, ranges)
        assertEquals(27_000_000_000L, now)
    }

    @Test fun planarUnknownTransmissionStopsAndRetainsLease() {
        var now = 0L; var calls = 0
        val runner = AutoBenchSeries(nowNs = { now }, pause = { now += it }, sourceValid = { true },
            pulse = { _, _ -> calls++; BenchPulseResult(false, "unknown", false) }, event = {})
        val result = runner.runPlanar(200, 200, 0..31)
        assertFalse(result.success); assertFalse(result.releaseLease); assertEquals(1, calls)
    }

}
