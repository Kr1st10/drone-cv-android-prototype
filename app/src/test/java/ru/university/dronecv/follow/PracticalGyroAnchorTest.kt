package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class PracticalGyroAnchorTest {
    private val zero = GyroVector(0.0, 0.0, 0.0)
    private val limits = PracticalGyroLimits(GyroVector(1.0, 0.0, 0.0), zero, 0.05, 0.4, 0.001,
        1.0, 0.5, 50_000_000, 30_000_000, 50_000_000, 3_000_000_000, 0.08, 0.2)
    private fun anchor() = PracticalGyroAnchor(limits, 1, 1_000_000_000, 300_000_000, 1_000_000_000, 0.005, 0.005)
    @Test fun requiresFullQuietWindowAndRetainsEpoch() {
        val a = anchor()
        for (i in 0 until 15) {
            val t = 1_000_000_000L + i * 20_000_000L
            assertEquals("anchor_pending", a.sample(t, t, zero, 3).reason)
        }
        assertTrue(a.sample(1_300_000_000, 1_300_000_000, zero, 3).valid)
        assertEquals(1L, a.sample(1_320_000_000, 1_320_000_000, zero, 3).anchorEpoch)
    }
    @Test fun doesNotLearnConstantRotationAsNewBias() {
        val a = anchor()
        val rotation = GyroVector(0.02, 0.0, 0.0)
        for (i in 0 until 15) {
            val t = 1_000_000_000L + i * 20_000_000L
            assertEquals("anchor_pending", a.sample(t, t, rotation, 3).reason)
        }
        assertEquals("anchor_pending", a.sample(1_300_000_000, 1_300_000_000, rotation, 3).reason)
        assertEquals("anchor_timeout", a.sample(2_000_000_001, 2_000_000_001, zero, 3).reason)
    }
    @Test fun cachedHalSampleBeforeStartDoesNotPreventFreshAnchor() {
        val a = anchor()
        assertEquals("anchor_pending", a.sample(900_000_000, 1_000_000_000, zero, 3).reason)
        for (i in 0..15) {
            val t = 1_000_000_000L + i * 20_000_000L
            val result = a.sample(t, t, zero, 3)
            if (i == 15) assertTrue(result.valid)
        }
        assertEquals("invalid_sample", a.sample(900_000_000, 1_320_000_000, zero, 3).reason)
        assertEquals("invalid_sample", a.sample(1_340_000_000, 1_340_000_000, zero, 3).reason)
    }
    @Test fun oldSamplesCannotExtendAnchorDeadline() {
        val a = anchor()
        assertEquals("anchor_pending", a.sample(900_000_000, 1_900_000_000, zero, 3).reason)
        assertEquals("anchor_timeout", a.sample(900_000_001, 2_000_000_001, zero, 3).reason)
        assertEquals("anchor_timeout", a.sample(2_020_000_000, 2_020_000_000, zero, 3).reason)
    }
    @Test fun timeoutAndInvalidAccuracyAreSticky() {
        val a = anchor()
        assertEquals("anchor_timeout", a.check(2_000_000_001).reason)
        assertEquals("anchor_timeout", a.sample(2_020_000_000, 2_020_000_000, zero, 3).reason)
        val b = anchor()
        assertEquals("invalid_sample", b.sample(1_000_000_000, 1_000_000_000, zero, 0).reason)
    }
    @Test fun tapThenFullQuietWindowCanAnchor() {
        val a = PracticalGyroAnchor(limits, 1, 1_000_000_000, 300_000_000, 3_000_000_000, 0.005, 0.005)
        assertEquals("anchor_pending", a.sample(1_000_000_000,1_000_000_000,GyroVector(.1,0.0,0.0),3).reason)
        for (i in 1..16) {
            val t=1_000_000_000L+i*20_000_000L
            val r=a.sample(t,t,zero,3)
            if(i<16) assertEquals("anchor_pending",r.reason) else assertTrue(r.valid)
        }
        assertEquals("rate_limit",a.sample(1_340_000_000,1_340_000_000,GyroVector(1.0,0.0,0.0),3).reason)
        assertEquals("rate_limit",a.sample(1_360_000_000,1_360_000_000,zero,3).reason)
    }
    @Test fun resetDoesNotHideBadClockOrGap() {
        val a=anchor(); val moving=GyroVector(.1,0.0,0.0)
        a.sample(1_000_000_000,1_000_000_000,moving,3)
        assertEquals("timestamp_gap",a.sample(1_060_000_000,1_060_000_000,zero,3).reason)
        val b=anchor(); b.sample(1_000_000_000,1_000_000_000,moving,3)
        assertEquals("timestamp_gap",b.sample(1_000_000_000,1_000_000_000,zero,3).reason)
        val c=anchor(); c.sample(1_000_000_000,1_000_000_000,moving,3)
        assertEquals("invalid_sample",c.sample(1_020_000_000,1_020_000_000,zero,0).reason)
    }

    @Test fun checkUsesClockInsideAnchorLockAfterNewerSample() {
        fun ready(): PracticalGyroAnchor {
            val a=anchor()
            for(i in 0..16) { val t=1_000_000_000L+i*20_000_000L; a.sample(t,t,zero,3) }
            return a
        }
        val old=ready(); assertEquals("sample_stale",old.check(1_310_000_000).reason)
        val fixed=ready(); assertTrue(fixed.checkCurrent(1_310_000_000) { 1_320_000_000 }.valid)
        assertEquals("sample_stale",fixed.checkCurrent(1_310_000_000) { 1_380_000_001 }.reason)
    }

    @Test fun continuousMotionExpiresAtThreeSeconds() {
        val a=PracticalGyroAnchor(limits,1,1_000_000_000,300_000_000,3_000_000_000,0.005,0.005)
        for(i in 0..150) {
            val t=1_000_000_000L+i*20_000_000L
            assertEquals("anchor_pending",a.sample(t,t,GyroVector(.1,0.0,0.0),3).reason)
        }
        assertEquals("anchor_timeout",a.sample(4_020_000_000,4_020_000_000,zero,3).reason)
        assertEquals("anchor_timeout",a.sample(4_040_000_000,4_040_000_000,zero,3).reason)
    }

    private fun fast(l: PracticalGyroLimits = limits, travel: Double = 0.3) =
        PracticalGyroAnchor(l, 1, 1_000_000_000, 300_000_000, 3_000_000_000, 0.005, 0.005,
            movingStart = true, startupTravelRad = travel, startupMaxRateRadS = 0.3)

    @Test fun movingStartIntegratesFromFirstSampleAndReservesUnknownInterval() {
        val a = fast(); val rotation = GyroVector(0.1, 0.0, 0.0)
        assertEquals("anchor_pending", a.sample(1_020_000_000, 1_020_000_000, rotation, 3).reason)
        assertEquals("anchor_pending", a.sample(1_040_000_000, 1_040_000_000, rotation, 3).reason)
        val r = a.sample(1_060_000_000, 1_060_000_000, rotation, 3)
        assertTrue(r.valid)
        assertEquals(0.004, r.relativeRad, 1e-12)
        assertEquals(0.00802 + 0.00004, r.uncertaintyRad, 1e-12)
        assertEquals(1L, r.anchorEpoch)
    }

    @Test fun fastStartUsesFixedBiasAndAcceptsRestWithoutQuietWindow() {
        val l = limits.copy(bias = GyroVector(0.02, 0.0, 0.0))
        val a = fast(l); val v = GyroVector(0.12, 0.0, 0.0)
        for (i in 0..2) {
            val t = 1_000_000_000L + i * 20_000_000L
            val r = a.sample(t, t, v, 3)
            if (i < 2) assertEquals("anchor_pending", r.reason) else assertEquals(0.004, r.relativeRad, 1e-12)
        }
        val b = fast()
        for (i in 0..2) {
            val t = 1_000_000_000L + i * 20_000_000L
            val r = b.sample(t, t, zero, 3)
            if (i < 2) assertEquals("anchor_pending", r.reason) else assertTrue(r.valid)
        }
    }

    @Test fun movingStartFailsClosedForBadRateAccelerationGapTimeAndAccuracy() {
        fun first(a: PracticalGyroAnchor) = a.sample(1_000_000_000, 1_000_000_000, zero, 3)
        assertEquals("rate_limit", fast().sample(1_000_000_000, 1_000_000_000, GyroVector(.3,0.0,0.0),3).reason)
        val accel=fast(); first(accel)
        assertEquals("acceleration_limit", accel.sample(1_020_000_000,1_020_000_000,GyroVector(.2,0.0,0.0),3).reason)
        val gap=fast(); first(gap)
        assertEquals("timestamp_gap",gap.sample(1_060_000_000,1_060_000_000,zero,3).reason)
        val clock=fast(); first(clock)
        assertEquals("timestamp_gap",clock.sample(1_000_000_000,1_000_000_000,zero,3).reason)
        assertEquals("invalid_sample",fast().sample(1_000_000_000,1_100_000_000,zero,3).reason)
        assertEquals("invalid_sample",fast().sample(1_000_000_000,1_000_000_000,zero,0).reason)
        assertEquals("travel_limit",fast(travel = .01).sample(1_030_000_000,1_030_000_000,zero,3).reason)
        val pending=fast(); first(pending)
        assertEquals("anchor_pending",pending.check(1_010_000_000).reason)
        assertEquals("sample_stale",pending.check(1_050_000_001).reason)
    }

    @Test fun totalRotationCountsMotionWithoutInventingAxes() {
        val l=limits.copy(axis=zero, mode=PracticalGyroMode.TOTAL_ROTATION, maxOffAxisTravelRad=null)
        val a=fast(l); val v=GyroVector(0.06,0.08,0.0)
        for (i in 0..2) { val t=1_000_000_000L+i*20_000_000L
            val r=a.sample(t,t,v,3)
            if(i==2) { assertTrue(r.valid); assertEquals(.004,r.relativeRad,1e-12) }
        }
    }

    @Test fun fastModeRequiresExplicitFiniteStartupBounds() {
        fun construct(travel: Double?, speed: Double?) = PracticalGyroAnchor(limits, 1, 1_000_000_000,
            300_000_000, 3_000_000_000, .005, .005, movingStart = true,
            startupTravelRad = travel, startupMaxRateRadS = speed)
        for ((travel,speed) in listOf(null to 0.3, 0.3 to null, Double.NaN to 0.3, 0.3 to 0.0)) {
            try { construct(travel,speed); fail("invalid fast startup bounds accepted") }
            catch (_: IllegalArgumentException) { }
        }
    }

}
