package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class PracticalGyroGuardTest {
    private val axis = GyroVector(0.0, 0.0, 1.0)
    private val zero = GyroVector(0.0, 0.0, 0.0)
    private fun limits() = PracticalGyroLimits(axis, zero, 0.05, 2.0, 0.01, 5.0, 0.25,
        100_000_000, 20_000_000, 100_000_000, 1_000_000_000, 0.3, 0.3)
    private fun anchor(guard: PracticalGyroGuard) = guard.sample(1_000_000_000, 1_000_000_000, zero)

    @Test fun optionalDurationKeepsCumulativeSafetyLimits() {
        val bounded = PracticalGyroGuard(limits().copy(maxDurationNs = 5_000_000_000, maxTravelRad = 1.0, maxOffAxisTravelRad = 1.0), 20)
        val unbounded = PracticalGyroGuard(limits().copy(maxDurationNs = null, maxTravelRad = 1.0, maxOffAxisTravelRad = 0.07), 21)
        assertTrue(anchor(bounded).valid)
        assertTrue(anchor(unbounded).valid)
        for (i in 1..50) {
            val t = 1_000_000_000L + i * 100_000_000L
            assertTrue(bounded.sample(t, t, zero).valid)
            assertTrue(unbounded.sample(t, t, zero).valid)
        }
        val t = 6_100_000_000L
        assertEquals("duration_limit", bounded.sample(t, t, zero).reason)
        assertTrue(unbounded.sample(t, t, zero).valid)
        var result = unbounded.sample(6_200_000_000L, 6_200_000_000L, zero)
        for (i in 63..80) {
            val next = i * 100_000_000L
            result = unbounded.sample(next, next, zero)
            if (!result.valid) break
        }
        assertEquals("off_axis_travel_limit", result.reason)
        assertEquals(result.reason, unbounded.sample(8_100_000_000L, 8_100_000_000L, zero).reason)
    }

    @Test fun integratesAndLatchesTravelLimit() {
        val guard = PracticalGyroGuard(limits(), 1)
        assertTrue(anchor(guard).valid)
        assertTrue(guard.sample(1_100_000_000, 1_100_000_000, GyroVector(0.0, 0.0, 0.5)).valid)
        assertTrue(guard.sample(1_200_000_000, 1_200_000_000, GyroVector(0.0, 0.0, 0.5)).valid)
        assertTrue(guard.sample(1_300_000_000, 1_300_000_000, GyroVector(0.0, 0.0, 0.5)).valid)
        assertTrue(guard.sample(1_400_000_000, 1_400_000_000, GyroVector(0.0, 0.0, 0.5)).valid)
        assertTrue(guard.sample(1_500_000_000, 1_500_000_000, GyroVector(0.0, 0.0, 0.5)).valid)
        val stopped = guard.sample(1_600_000_000, 1_600_000_000, GyroVector(0.0, 0.0, 0.5))
        assertFalse(stopped.valid)
        assertEquals("travel_limit", stopped.reason)
        assertFalse(guard.sample(1_610_000_000, 1_610_000_000, zero).valid)
    }
    @Test fun fiveSecondSlowBenchSessionFitsSmallWorkspaceAtFiftyHertz() {
        // A 7° operator limit minus the runtime's 0.45 s design margin at 0.04 rad/s.
        val realistic = PracticalGyroLimits(axis, zero, 0.005, 0.04, 0.0005, 1.0, 0.104,
            50_000_000, 100_000_000, 100_000_000, 6_000_000_000, 0.02, 0.052)
        val guard = PracticalGyroGuard(realistic, 9)
        assertTrue(anchor(guard).valid)
        var result = guard.check(1_000_000_000)
        for (i in 1..250) {
            val t = 1_000_000_000L + i * 20_000_000L
            val noise = if (i % 2 == 0) 0.0002 else -0.0002
            result = guard.sample(t, t, GyroVector(noise, 0.0, 0.008 + noise))
            assertTrue("sample $i: ${result.reason}", result.valid)
        }
        assertTrue(result.uncertaintyRad in 0.0025..0.006)
        assertTrue(result.relativeRad in 0.035..0.045)
    }
    @Test fun smallWorkspaceStillRejectsNoiseGapAndTravel() {
        val realistic = PracticalGyroLimits(axis, zero, 0.005, 0.04, 0.0005, 1.0, 0.067,
            50_000_000, 100_000_000, 100_000_000, 10_000_000_000, 0.02, 0.0335)
        val noise = PracticalGyroGuard(realistic, 10)
        assertTrue(anchor(noise).valid)
        assertEquals("off_axis_rate_limit", noise.sample(1_020_000_000, 1_020_000_000, GyroVector(0.03, 0.0, 0.0)).reason)
        val gap = PracticalGyroGuard(realistic, 11)
        assertTrue(anchor(gap).valid)
        assertEquals("timestamp_gap", gap.sample(1_050_000_001, 1_050_000_001, zero).reason)
        val travel = PracticalGyroGuard(realistic, 12)
        assertTrue(anchor(travel).valid)
        var reason: String? = null
        for (i in 1..300) {
            val t = 1_000_000_000L + i * 20_000_000L
            val result = travel.sample(t, t, GyroVector(0.0, 0.0, 0.02))
            if (!result.valid) { reason = result.reason; break }
        }
        assertEquals("travel_limit", reason)
    }
    @Test fun rejectsStaleAndDoesNotRecoverOnNewSample() {
        val guard = PracticalGyroGuard(limits(), 2)
        assertTrue(anchor(guard).valid)
        assertEquals("sample_stale", guard.check(1_100_000_001).reason)
        assertEquals("sample_stale", guard.sample(1_110_000_000, 1_110_000_000, zero).reason)
    }
    @Test fun rejectsMotionAtAnchorAndClockGaps() {
        val moving = PracticalGyroGuard(limits(), 3)
        assertEquals("anchor_not_quiet", moving.sample(1_000_000_000, 1_000_000_000, GyroVector(0.0, 0.0, 0.1)).reason)
        val gap = PracticalGyroGuard(limits(), 4)
        assertTrue(anchor(gap).valid)
        assertEquals("timestamp_gap", gap.sample(1_100_000_001, 1_100_000_001, zero).reason)
    }
    @Test fun freshSamplesDoNotChangeAnchorIdentity() {
        val guard = PracticalGyroGuard(limits(), 5)
        assertEquals(5, anchor(guard).anchorEpoch)
        assertEquals(5, guard.sample(1_010_000_000, 1_010_000_000, zero).anchorEpoch)
    }
    @Test fun rejectsAccelerationBeyondAssumedBound() {
        val guard = PracticalGyroGuard(limits(), 6)
        assertTrue(anchor(guard).valid)
        assertEquals("acceleration_limit", guard.sample(1_100_000_000, 1_100_000_000, GyroVector(0.0, 0.0, 1.0)).reason)
    }
    @Test fun waitsForFirstSampleWithoutLatchingFault() {
        val guard = PracticalGyroGuard(limits(), 7)
        assertEquals("anchor_pending", guard.check(1_000_000_000).reason)
        assertTrue(anchor(guard).valid)
    }
    @Test fun rejectsAccumulatedOffAxisTravel() {
        val guard = PracticalGyroGuard(limits().copy(maxOffAxisTravelRad = 0.08), 8)
        assertTrue(anchor(guard).valid)
        assertTrue(guard.sample(1_100_000_000, 1_100_000_000, GyroVector(0.1, 0.0, 0.0)).valid)
        assertTrue(guard.sample(1_200_000_000, 1_200_000_000, GyroVector(0.1, 0.0, 0.0)).valid)
        var reason: String? = null
        for (i in 3..10) {
            val t = 1_000_000_000L + i * 100_000_000L
            val result = guard.sample(t, t, GyroVector(0.1, 0.0, 0.0))
            if (!result.valid) { reason = result.reason; break }
        }
        assertEquals("off_axis_travel_limit", reason)
    }
    @Test fun disabledAngularCapsKeepIntegratingBeyondBothBudgets() {
        val baseline = limits().copy(maxDurationNs = null, maxOffAxisTravelRad = 0.08)
        val noCaps = PracticalGyroGuard(baseline.copy(maxTravelRad = null, maxOffAxisTravelRad = null), 22)
        val travelCap = PracticalGyroGuard(baseline.copy(maxOffAxisTravelRad = null), 23)
        val offCap = PracticalGyroGuard(baseline.copy(maxTravelRad = null), 24)
        listOf(noCaps, travelCap, offCap).forEach { assertTrue(anchor(it).valid) }
        var latest = noCaps.check(1_000_000_000)
        for (i in 1..30) {
            val t = 1_000_000_000L + i * 100_000_000L
            val rate = GyroVector(0.1, 0.0, 0.5)
            latest = noCaps.sample(t, t, rate)
            assertTrue("sample $i: ${latest.reason}", latest.valid)
            travelCap.sample(t, t, rate)
            offCap.sample(t, t, rate)
        }
        assertTrue(latest.relativeRad + latest.uncertaintyRad > 0.25)
        assertTrue(latest.offAxisPathRad + latest.uncertaintyRad > 0.08)
        assertEquals("travel_limit", travelCap.check(4_000_000_000).reason)
        assertEquals("off_axis_travel_limit", offCap.check(4_000_000_000).reason)
    }

    @Test fun disabledAngularCapsPreserveStickySensorAndTimingFailures() {
        val cfg = limits().copy(maxTravelRad = null, maxOffAxisTravelRad = null, maxDurationNs = null)
        fun rejected(expected: String, action: (PracticalGyroGuard) -> PracticalGyroSnapshot) {
            val g = PracticalGyroGuard(cfg, 25)
            assertTrue(anchor(g).valid)
            assertEquals(expected, action(g).reason)
            assertEquals(expected, g.sample(1_020_000_000, 1_020_000_000, zero).reason)
        }
        rejected("off_axis_rate_limit") { it.sample(1_020_000_000, 1_020_000_000, GyroVector(0.4, 0.0, 0.0)) }
        rejected("rate_limit") { it.sample(1_020_000_000, 1_020_000_000, GyroVector(0.0, 0.0, 2.0)) }
        rejected("acceleration_limit") { it.sample(1_020_000_000, 1_020_000_000, GyroVector(0.0, 0.0, 0.5)) }
        rejected("sample_stale") { it.check(1_100_000_001) }
        rejected("timestamp_gap") { it.sample(1_100_000_001, 1_100_000_001, zero) }
        rejected("invalid_sample") { it.sample(1_010_000_000, 1_010_000_000, GyroVector(Double.NaN, 0.0, 0.0)) }
        rejected("invalid_sample") { it.sample(1_010_000_000, 1_009_999_999, zero) }
        rejected("sample_stale") { it.check(999_999_999) }
    }

    @Test fun noAngularCapsDoNotDisableDurationLimit() {
        val g = PracticalGyroGuard(limits().copy(maxTravelRad = null, maxOffAxisTravelRad = null), 26)
        assertTrue(anchor(g).valid)
        for (i in 1..10) {
            val t = 1_000_000_000L + i * 100_000_000L
            assertTrue(g.sample(t, t, zero).valid)
        }
        assertEquals("duration_limit", g.sample(2_100_000_000L, 2_100_000_000L, zero).reason)
    }

    @Test fun disabledCapsStillRejectOverflowInUncertaintyAndPending() {
        val cfg = PracticalGyroLimits(axis, zero, 1.1e308, 1.2e308, 1e308, 1e308, null,
            20_000_000_000L, 20_000_000_000L, 20_000_000_000L, null, 1.1e308, null)
        val integrated = PracticalGyroGuard(cfg, 27)
        assertTrue(anchor(integrated).valid)
        assertEquals("travel_limit", integrated.sample(11_000_000_000L, 11_000_000_000L, zero).reason)
        val pending = PracticalGyroGuard(cfg, 28)
        assertTrue(anchor(pending).valid)
        assertEquals("travel_limit", pending.check(11_000_000_000L).reason)
    }

    @Test fun totalRotationIntegratesPathAcrossChangingAxes() {
        val cfg = limits().copy(axis = zero, maxDurationNs = null, maxTravelRad = 0.3,
            maxOffAxisTravelRad = null, mode = PracticalGyroMode.TOTAL_ROTATION)
        val g = PracticalGyroGuard(cfg, 30)
        assertTrue(anchor(g).valid)
        var result = g.sample(1_100_000_000, 1_100_000_000, GyroVector(0.1, 0.0, 0.0))
        assertTrue(result.valid)
        for (i in 2..12) {
            val t = 1_000_000_000L + i * 100_000_000L
            val v = if (i % 2 == 0) GyroVector(0.0, 0.1, 0.0) else GyroVector(0.1, 0.0, 0.0)
            result = g.sample(t, t, v)
            assertTrue(result.valid)
        }
        assertTrue(result.relativeRad > 0.11)
        assertEquals(0.0, result.offAxisPathRad, 0.0)
        assertTrue(result.uncertaintyRad > 0.012)
    }

    @Test fun totalRotationChecksVectorAccelerationAndTimeAndLatches() {
        val cfg = limits().copy(maxDurationNs = null, maxTravelRad = null,
            maxOffAxisTravelRad = null, mode = PracticalGyroMode.TOTAL_ROTATION)
        val g = PracticalGyroGuard(cfg, 31)
        assertTrue(anchor(g).valid)
        assertTrue(g.sample(1_100_000_000, 1_100_000_000, GyroVector(0.4, 0.0, 0.0)).valid)
        assertEquals("acceleration_limit", g.sample(1_200_000_000, 1_200_000_000, GyroVector(-0.4, 0.0, 0.0)).reason)
        assertEquals("acceleration_limit", g.sample(1_300_000_000, 1_300_000_000, zero).reason)
        val stale = PracticalGyroGuard(cfg, 32)
        assertTrue(anchor(stale).valid)
        assertEquals("sample_stale", stale.check(1_100_000_001).reason)
    }

}
