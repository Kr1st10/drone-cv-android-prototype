package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.follow.*
import kotlin.math.hypot

class PracticalFollowControlTest {
    private val plane = FollowPlaneControl(-0.017468, 0.0, 0.0, 0.018167)
    private val profile = FollowProfile("practical", "geometry", "test", plane.xx, 0.25, 19.9, 10.0, 0.02, 0.04, plane)

    @Test fun sessionGainIsFixedAndLeavesProfileAndLimitsUntouched() {
        for (storedGain in listOf(0.1, 0.25, 2.0)) {
            val stored = profile.copy(lambda = storedGain)
            assertEquals(stored.copy(lambda = 0.5), effectivePracticalFollowControl(stored, false))
            assertEquals(stored.copy(lambda = 1.0), effectivePracticalFollowControl(stored, true))
            assertEquals(storedGain, stored.lambda, 0.0)
        }
    }

    @Test fun delayedTwoAxisModelConvergesFasterWithinCommandLimits() {
        for ((yaw, pitch) in listOf(5.0 to 4.0, -5.0 to -4.0, 5.0 to -4.0, -5.0 to 4.0,
            20.0 to 13.0, -20.0 to -13.0, 20.0 to -13.0, -20.0 to 13.0)) {
            val baseline = simulate(profile, yaw, pitch)
            for (fast in listOf(false, true)) {
                val result = simulate(effectivePracticalFollowControl(profile, fast), yaw, pitch)
                assertTrue("three-second error must improve", result.errorAt3s < baseline.errorAt3s)
                assertTrue("model did not reach HOLD", result.held)
                assertTrue("model crossed an axis before HOLD", !result.crossed)
            }
        }
    }

    private data class Result(val errorAt3s: Double, val held: Boolean, val crossed: Boolean)

    // Ideal instantaneous response to held commands; not a physical gimbal model.
    private fun simulate(p: FollowProfile, initialYaw: Double, initialPitch: Double): Result {
        val follow = ContinuousFollow()
        val context = FollowContext(1, 2, 3, p.geometry)
        val base = 1_000_000_000L
        val step = 1_000_000_000L / 60
        val epoch = follow.start(p, context, base).epoch
        var yaw = initialYaw; var pitch = initialPitch
        var vy = 0.0; var vp = 0.0
        var errorAt3s = Double.NaN; var held = false; var crossed = false
        val history = mutableListOf<Pair<Double, Double>>()
        for (i in 0..480) {
            history.add(yaw to pitch)
            if (i == 180) errorAt3s = hypot(yaw, pitch)
            if (i % 2 == 0 && i >= 6) {
                val capture = i - 6
                val (oldYaw, oldPitch) = history[capture]
                val stamp = base + capture * step
                follow.observe(FollowObservation(context, epoch, capture / 2L + 1, stamp, stamp,
                    true, true, true, plane.xx * oldYaw, verticalError = plane.yy * oldPitch), base + i * step)
            }
            if (i % 3 == 0) {
                val decision = follow.tick(base + i * step)
                val nextYaw = decision.speedTenths / 10.0
                val nextPitch = decision.pitchSpeedTenths / 10.0
                assertTrue(hypot(nextYaw, nextPitch) <= p.maxSpeed + 1e-9)
                assertTrue(hypot(nextYaw - vy, nextPitch - vp) <= p.maxAcceleration * 0.05 + 0.15)
                vy = nextYaw; vp = nextPitch
                if (decision.state == FollowState.HOLD) held = true
            }
            yaw += vy / 60.0; pitch += vp / 60.0
            crossed = crossed || yaw * initialYaw < -1e-9 || pitch * initialPitch < -1e-9
        }
        return Result(errorAt3s, held, crossed)
    }
}
