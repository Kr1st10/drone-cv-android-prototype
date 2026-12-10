package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class ContinuousFollowTest {
    private val profile = FollowProfile("synthetic-test-only", "test-geometry", "synthetic test evidence", -0.02, 1.0, 10.0, 100.0, 0.01, 0.02)
    private val context = FollowContext(1, 2, 3, "test-geometry")
    private val base = 1_000_000_000L
    private fun observation(time: Long = base, error: Double = 0.1, sequence: Long = 1) =
        FollowObservation(context, 1, sequence, time, time, true, true, true, error)

    @Test fun noProfileNeverAllowsMotion() {
        val c = ContinuousFollow()
        assertEquals(FollowReason.PROFILE_REQUIRED, c.start(null, context, base).reason)
        assertEquals(0, c.observe(observation(), base).speedTenths)
        assertEquals(FollowState.STOPPED, c.tick(base + 1).state)
    }

    @Test fun proportionalOutputIsRateLimitedQuantizedAndExpiresWithoutFrames() {
        val c = ContinuousFollow()
        c.start(profile, context, base)
        assertEquals(0, c.observe(observation(), base).speedTenths)
        assertEquals(50, c.tick(base + 100_000_000).speedTenths)
        assertEquals(FollowReason.EXPIRED, c.tick(base + 250_000_000).reason)
        assertEquals(0, c.tick(base + 251_000_000).speedTenths)
    }

    @Test fun hysteresisAndReversalFollowLimits() {
        val c = ContinuousFollow()
        c.start(profile, context, base)
        c.observe(observation(error = 0.015), base)
        assertEquals(FollowReason.CENTERED, c.tick(base + 10_000_000).reason)
        c.observe(observation(base + 20_000_000, 0.1, 2), base + 20_000_000)
        assertEquals(50, c.tick(base + 120_000_000).speedTenths)
        c.observe(observation(base + 130_000_000, -0.1, 3), base + 130_000_000)
        assertEquals(-50, c.tick(base + 230_000_000).speedTenths)
        c.observe(observation(base + 240_000_000, 0.015, 4), base + 240_000_000)
        assertEquals(FollowReason.TRACKING, c.tick(base + 250_000_000).reason)
        c.observe(observation(base + 260_000_000, 0.005, 5), base + 260_000_000)
        assertEquals(FollowReason.CENTERED, c.tick(base + 270_000_000).reason)
    }

    @Test fun invalidInputsAndChangedContextRevokeUntilExplicitRestart() {
        val inputs = listOf(
            observation().copy(synchronizedClock = false), observation().copy(trackingValid = false),
            observation().copy(unambiguous = false), observation().copy(error = Double.NaN),
            observation().copy(context = context.copy(source = 99)), observation().copy(confirmationNs = base + 1),
        )
        for (input in inputs) {
            val c = ContinuousFollow()
            c.start(profile, context, base)
            assertTrue(c.observe(input, base).state in setOf(FollowState.STOPPED, FollowState.LOST))
            assertEquals(0, c.observe(observation(), base).speedTenths)
        }
        val c = ContinuousFollow()
        c.start(profile, context, base)
        c.observe(observation(), base)
        assertEquals(FollowState.FOLLOW, c.observe(observation(), base + 1).state)
        assertEquals(FollowState.ACQUIRE, c.start(profile, context, base + 1).state)
    }

    @Test fun expiredConfirmationClockRegressionAndFaultLatch() {
        val c = ContinuousFollow()
        c.start(profile, context, base)
        assertEquals(FollowReason.EXPIRED, c.observe(observation(base + 1_000_000_000).copy(confirmationNs = base), base + 1_000_000_000).reason)
        c.start(profile, context, base + 1_000_000_000)
        assertEquals(FollowReason.CLOCK_ERROR, c.tick(base).reason)
        c.transportFault()
        assertEquals(FollowState.FAULT, c.start(profile, context, base + 2_000_000_000).state)
        assertEquals(FollowState.FAULT, c.stop().state)
    }

    @Test fun lossReacquiresOnlyWithNewEpochAndConfirmation() {
        val c = ContinuousFollow()
        val initial = c.start(profile, context, base)
        c.observe(observation().copy(epoch = initial.epoch), base)
        val lost = c.tick(base + 250_000_000)
        assertEquals(FollowState.LOST, lost.state)
        val waiting = c.tick(base + 250_000_001)
        assertEquals(FollowState.ACQUIRE, waiting.state)
        assertEquals(FollowState.ACQUIRE, c.observe(observation().copy(epoch = initial.epoch), base + 250_000_001).state)
        val repeatedConfirmation = observation(base + 250_000_001, sequence = 2).copy(epoch = waiting.epoch, confirmationNs = base)
        assertEquals(FollowState.ACQUIRE, c.observe(repeatedConfirmation, base + 250_000_001).state)
        val fresh = observation(base + 250_000_002, sequence = 3).copy(epoch = waiting.epoch)
        assertEquals(FollowState.FOLLOW, c.observe(fresh, base + 250_000_002).state)
    }

    @Test fun lossWithNoConfirmationRevokesCurrentEpoch() {
        val c = ContinuousFollow()
        val epoch = c.start(profile, context, base).epoch
        c.observe(observation().copy(epoch = epoch), base)
        val lost = c.observe(observation(base, sequence = 1).copy(epoch = epoch, trackingValid = false, confirmationNs = 0), base + 1)
        assertEquals(FollowState.LOST, lost.state)
        assertTrue(lost.epoch > epoch)
        assertEquals(0, lost.speedTenths)
    }

    @Test fun freshInvalidConfirmationRevokesMotionButOldObservationsAreIgnored() {
        val c = ContinuousFollow()
        val epoch = c.start(profile, context, base).epoch
        c.observe(observation().copy(epoch = epoch), base)
        val moving = c.tick(base + 100_000_000)
        assertTrue(moving.speedTenths > 0)
        val older = observation(base - 1, sequence = 0).copy(confirmationNs = 0, context = context.copy(source = 99))
        assertEquals(moving, c.observe(older, base + 100_000_001))
        val previousEpoch = observation(base + 100_000_001, sequence = 2).copy(epoch = epoch - 1, confirmationNs = 0)
        assertEquals(moving, c.observe(previousEpoch, base + 100_000_001))
        val invalid = observation(base + 100_000_002, sequence = 2).copy(epoch = epoch, confirmationNs = 0)
        val revoked = c.observe(invalid, base + 100_000_002)
        assertEquals(FollowReason.INVALID, revoked.reason)
        assertEquals(0, revoked.speedTenths)
        assertTrue(revoked.epoch > epoch)
    }

    @Test fun staleCallbacksCannotExtendTheCurrentObservationsDeadline() {
        for (oldEpoch in listOf(false, true)) {
            val c = ContinuousFollow()
            val epoch = c.start(profile, context, base).epoch
            c.observe(observation().copy(epoch = epoch), base)
            assertTrue(c.tick(base + 100_000_000).speedTenths > 0)
            val stale = observation(base - 1, sequence = 0).copy(epoch = if (oldEpoch) epoch - 1 else epoch)
            val result = c.observe(stale, base + 250_000_000)
            assertEquals(FollowReason.EXPIRED, result.reason)
            assertEquals(FollowState.LOST, result.state)
            assertEquals(0, result.speedTenths)
        }
    }

    @Test fun correctionPreservesEpochAndOriginalCaptureDeadline() {
        val c = ContinuousFollow()
        val epoch = c.start(profile, context, base).epoch
        c.observe(observation().copy(epoch = epoch), base)
        val capture = base + 100_000_000
        val frame = observation(capture, sequence = 2).copy(epoch = epoch, confirmationNs = base)
        assertEquals(FollowState.FOLLOW, c.observe(frame, capture).state)
        val corrected = frame.copy(confirmationNs = capture)
        val decision = c.observe(corrected, capture + 10_000_000)
        assertEquals(FollowState.FOLLOW, decision.state)
        assertEquals(epoch, decision.epoch)
        assertEquals(FollowState.FOLLOW, c.observe(corrected, capture + 20_000_000).state)
        val expired = c.observe(corrected, capture + 250_000_000)
        assertEquals(FollowState.LOST, expired.state)
        assertEquals(FollowReason.EXPIRED, expired.reason)
        assertEquals(0, expired.speedTenths)
        assertEquals(FollowState.LOST, c.observe(corrected, capture + 250_000_001).state)
    }

    @Test fun olderConfirmationRevokesInsteadOfRollingBack() {
        val c = ContinuousFollow()
        val epoch = c.start(profile, context, base).epoch
        c.observe(observation().copy(epoch = epoch), base)
        val capture = base + 100_000_000
        val corrected = observation(capture, sequence = 2).copy(epoch = epoch)
        c.observe(corrected, capture)
        val stale = corrected.copy(confirmationNs = base)
        val revoked = c.observe(stale, capture + 1)
        assertEquals(FollowState.STOPPED, revoked.state)
        assertEquals(FollowReason.INVALID, revoked.reason)
        assertEquals(0, revoked.speedTenths)
        assertEquals(FollowState.STOPPED, c.observe(corrected, capture + 2).state)
    }

    @Test fun sameCaptureCorrectionStillRejectsInvalidInputs() {
        val capture = base + 100_000_000
        val invalids = listOf<(FollowObservation) -> FollowObservation>(
            { it.copy(confirmationNs = 0) }, { it.copy(synchronizedClock = false) },
            { it.copy(unambiguous = false) }, { it.copy(error = Double.NaN) },
            { it.copy(confirmationNs = capture + 1) }, { it.copy(sequence = 3) },
            { it.copy(context = context.copy(source = 99)) },
        )
        for (invalid in invalids) {
            val c = ContinuousFollow()
            val epoch = c.start(profile, context, base).epoch
            c.observe(observation().copy(epoch = epoch), base)
            val frame = observation(capture, sequence = 2).copy(epoch = epoch, confirmationNs = base)
            c.observe(frame, capture)
            val result = c.observe(invalid(frame), capture + 1)
            assertEquals(FollowState.STOPPED, result.state)
            assertEquals(0, result.speedTenths)
        }
    }

    @Test fun previousEpochCannotRearmAfterStopOrRestart() {
        val c = ContinuousFollow()
        val first = c.start(profile, context, base)
        c.observe(observation().copy(epoch = first.epoch), base)
        val stopped = c.stop()
        assertTrue(stopped.epoch > first.epoch)
        val restarted = c.start(profile, context, base + 1)
        assertTrue(restarted.epoch > stopped.epoch)
        assertEquals(FollowState.ACQUIRE, c.observe(observation().copy(epoch = first.epoch), base + 1).state)
        assertEquals(FollowState.FOLLOW, c.observe(observation(base + 2).copy(epoch = restarted.epoch), base + 2).state)
    }

    @Test fun idealPlantConvergesAndLeavesHoldWithoutRestart() {
        val c = ContinuousFollow()
        val epoch = c.start(profile, context, base).epoch
        var error = 0.1
        var time = base
        var last = c.observe(observation(time, error).copy(epoch = epoch), time)
        for (sequence in 2L..100L) {
            time += 100_000_000
            last = c.tick(time)
            error += profile.gain * (last.speedTenths / 10.0) * 0.1
            last = c.observe(observation(time, error, sequence).copy(epoch = epoch), time)
            if (last.state == FollowState.HOLD) break
        }
        assertEquals(FollowState.HOLD, last.state)
        assertTrue(kotlin.math.abs(error) <= profile.deadEnter)
        time += 100_000_000
        val moved = c.observe(observation(time, -0.1, 101).copy(epoch = epoch), time)
        assertEquals(FollowState.FOLLOW, moved.state)
        assertTrue(moved.speedTenths < 0)
    }

    @Test fun profileRejectsInvalidOrUnboundedParameters() {
        for (bad in listOf(0.0, Double.NaN, Double.POSITIVE_INFINITY)) {
            assertThrows(IllegalArgumentException::class.java) { profile.copy(gain = bad) }
        }
        assertThrows(IllegalArgumentException::class.java) { profile.copy(deadExit = profile.deadEnter) }
        profile.copy(maxSpeed = 360.0)
        assertThrows(IllegalArgumentException::class.java) { profile.copy(maxSpeed = 360.0001) }
    }
    @Test fun planeControlUsesBothErrorsAndVectorLimits() {
        val matrix = FollowPlaneControl(-0.02, 0.004, 0.003, -0.04)
        val p = profile.copy(gain = matrix.xx, maxSpeed = 4.0, maxAcceleration = 10.0, plane = matrix)
        val c = ContinuousFollow()
        val epoch = c.start(p, context, base).epoch
        c.observe(observation(error = 0.2).copy(epoch = epoch, verticalError = 0.2), base)
        val first = c.tick(base + 100_000_000)
        assertTrue(first.speedTenths > 0 && first.pitchSpeedTenths > 0)
        assertTrue(kotlin.math.hypot(first.speedTenths.toDouble(), first.pitchSpeedTenths.toDouble()) <= 11.0)
        c.observe(observation(base + 200_000_000, 0.2, 2).copy(epoch = epoch, verticalError = 0.2), base + 200_000_000)
        val next = c.tick(base + 300_000_000)
        assertTrue(kotlin.math.hypot(next.speedTenths.toDouble(), next.pitchSpeedTenths.toDouble()) <= 40.0)
        assertEquals(0, c.stop().pitchSpeedTenths)
    }

    @Test fun planeControlRejectsInvalidMatrixAndMissingOrInvalidVerticalError() {
        for (make in listOf<() -> FollowPlaneControl>(
            { FollowPlaneControl(1.0, 1.0, 1.0, 1.0) },
            { FollowPlaneControl(1.0, 1.0, 1.0, 1.0001) },
            { FollowPlaneControl(Double.NaN, 0.0, 0.0, 1.0) })) {
            try { make(); fail("invalid matrix accepted") } catch (_: IllegalArgumentException) { }
        }
        val plane = FollowPlaneControl(-0.02, 0.0, 0.0, -0.04)
        try { profile.copy(gain = -0.03, plane = plane); fail("mismatched gain") } catch (_: IllegalArgumentException) { }
        for (y in listOf(null, Double.NaN, Double.POSITIVE_INFINITY)) {
            val c = ContinuousFollow()
            val epoch = c.start(profile.copy(plane = plane), context, base).epoch
            val rejected = c.observe(observation().copy(epoch = epoch, verticalError = y), base)
            assertEquals(FollowReason.INVALID, rejected.reason)
            assertEquals(0, rejected.pitchSpeedTenths)
            assertEquals(FollowState.STOPPED, c.tick(base + 1).state)
        }
    }

    @Test fun planeOnlyPitchExpiresAndYawOnlyStillIgnoresVerticalError() {
        val plane = FollowPlaneControl(-0.02, 0.0, 0.0, -0.04)
        val c = ContinuousFollow()
        val epoch = c.start(profile.copy(plane = plane), context, base).epoch
        c.observe(observation(error = 0.0).copy(epoch = epoch, verticalError = 0.2), base)
        val moving = c.tick(base + 100_000_000)
        assertEquals(0, moving.speedTenths)
        assertTrue(moving.pitchSpeedTenths > 0)
        assertEquals(FollowState.LOST, c.tick(base + 250_000_000).state)
        assertEquals(0, c.tick(base + 250_000_001).pitchSpeedTenths)
        val yaw = ContinuousFollow()
        yaw.start(profile, context, base)
        yaw.observe(observation().copy(verticalError = Double.NaN), base)
        assertEquals(50, yaw.tick(base + 100_000_000).speedTenths)
    }

}
