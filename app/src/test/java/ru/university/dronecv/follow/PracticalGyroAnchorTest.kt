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

}
