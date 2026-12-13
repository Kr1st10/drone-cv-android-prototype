package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.follow.*
import kotlin.math.hypot

class PracticalFollowControlTest {
    private val plane = FollowPlaneControl(-0.017468, 0.0, 0.0, 0.018167)
    private val profile = FollowProfile("practical", "geometry", "test", plane.xx, 0.25, 19.9, 10.0, 0.02, 0.04, plane)

    @Test fun sessionResponseLeavesStoredProfileAndSpeedLimitUntouched() {
        for (storedGain in listOf(0.1, 0.25, 2.0)) {
            val stored = profile.copy(lambda = storedGain)
            assertEquals(stored.copy(lambda = 0.75, maxAcceleration = 20.0), effectivePracticalFollowControl(stored, false))
            assertEquals(stored.copy(lambda = 1.5, maxAcceleration = 20.0), effectivePracticalFollowControl(stored, true))
            assertEquals(storedGain, stored.lambda, 0.0)
        }
    }

    @Test fun delayedTwoAxisModelConvergesFasterWithinCommandLimits() {
        for ((yaw, pitch) in listOf(5.0 to 4.0, -5.0 to -4.0, 5.0 to -4.0, -5.0 to 4.0,
            20.0 to 13.0, -20.0 to -13.0, 20.0 to -13.0, -20.0 to 13.0)) {
            for (fast in listOf(false, true)) {
                val baseline = simulate(profile.copy(lambda = if (fast) 1.0 else 0.5), yaw, pitch)
                val result = simulate(effectivePracticalFollowControl(profile, fast), yaw, pitch)
                assertTrue("three-second error must improve", result.errorAt3s < baseline.errorAt3s)
                assertTrue("model did not reach HOLD", result.held)
                assertTrue("model crossed an axis before HOLD", !result.crossed)
            }
        }
    }

    @Test fun accelerationSaturatesToFiniteValueWithoutChangingStoredProfile() {
        val stored = profile.copy(maxAcceleration = Double.MAX_VALUE)
        for (fast in listOf(false, true)) {
            val effective = effectivePracticalFollowControl(stored, fast)
            assertEquals(Double.MAX_VALUE, effective.maxAcceleration, 0.0)
            assertEquals(Double.MAX_VALUE, stored.maxAcceleration, 0.0)
            ContinuousFollow().start(effective, FollowContext(1, 2, 3, effective.geometry), 1_000_000_000L)
        }
    }

    @Test fun practicalModesImproveRampAndProportionalResponseInOneAndTwoAxes() {
        val base = 1_000_000_000L
        val context = FollowContext(1, 2, 3, profile.geometry)
        for (planar in listOf(false, true)) for (sign in listOf(-1.0, 1.0)) for (fast in listOf(false, true)) {
            val original = profile.copy(plane = if (planar) plane else null)
            val old = original.copy(lambda = if (fast) 1.0 else 0.5)
            val tuned = effectivePracticalFollowControl(original, fast)
            fun output(p: FollowProfile, error: Double, timeStep: Long): FollowDecision {
                val c = ContinuousFollow()
                val epoch = c.start(p, context, base).epoch
                c.observe(FollowObservation(context, epoch, 1, base, base, true, true, true,
                    sign * error, verticalError = if (planar) sign * error else null), base)
                return c.tick(base + timeStep)
            }
            fun norm(d: FollowDecision) = hypot(d.speedTenths.toDouble(), d.pitchSpeedTenths.toDouble()) / 10.0
            val oldRamp = norm(output(old, 0.5, 100_000_000))
            val newRamp = norm(output(tuned, 0.5, 100_000_000))
            assertTrue(newRamp > oldRamp)
            assertTrue(newRamp <= tuned.maxAcceleration * 0.1 + 0.08)
            assertTrue(newRamp <= tuned.maxSpeed)
            // High acceleration isolates proportional response from the ramp in the unsaturated region.
            val oldFree = old.copy(maxAcceleration = 1000.0)
            val tunedFree = tuned.copy(maxAcceleration = 1000.0)
            val far = norm(output(tunedFree, 0.10, 100_000_000))
            val near = norm(output(tunedFree, 0.05, 100_000_000))
            assertTrue(far > norm(output(oldFree, 0.10, 100_000_000)))
            assertTrue(near > 0.0 && near < far)
            assertTrue(far <= tuned.maxSpeed)
        }
    }

    @Test fun tunedModesHoldAtCenterAndRevokeMovingCommandsImmediately() {
        val base = 1_000_000_000L
        val context = FollowContext(1, 2, 3, profile.geometry)
        for (planar in listOf(false, true)) for (fast in listOf(false, true)) {
            val tuned = effectivePracticalFollowControl(profile.copy(plane = if (planar) plane else null), fast)
            for (cause in listOf("center", "loss", "expiry", "source", "stop", "fault")) {
                val c = ContinuousFollow()
                val epoch = c.start(tuned, context, base).epoch
                fun observation(time: Long, sequence: Long) = FollowObservation(context, epoch, sequence, time, time,
                    true, true, true, 0.3, verticalError = if (planar) 0.2 else null)
                c.observe(observation(base, 1), base)
                val moving = c.tick(base + 100_000_000)
                assertTrue(hypot(moving.speedTenths.toDouble(), moving.pitchSpeedTenths.toDouble()) > 0)
                val time = base + 100_000_001
                val result = when (cause) {
                    "center" -> {
                        c.observe(observation(time, 2).copy(error = 0.0, verticalError = if (planar) 0.0 else null), time)
                        c.tick(base + 240_000_000)
                    }
                    "loss" -> c.observe(observation(time, 2).copy(trackingValid = false), time)
                    "expiry" -> c.tick(base + 250_000_000)
                    "source" -> c.observe(observation(time, 2).copy(context = context.copy(source = 99)), time)
                    "stop" -> c.stop()
                    else -> c.transportFault()
                }
                assertEquals(cause, 0, result.speedTenths)
                assertEquals(cause, 0, result.pitchSpeedTenths)
                if (cause == "center") assertEquals(FollowState.HOLD, result.state)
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
