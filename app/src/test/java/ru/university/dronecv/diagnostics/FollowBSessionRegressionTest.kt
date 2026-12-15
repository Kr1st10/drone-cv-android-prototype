package ru.university.dronecv.diagnostics

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.CaptureTimebase
import ru.university.dronecv.camera.FrameStamp
import ru.university.dronecv.camera.TrackingSampleKind
import ru.university.dronecv.camera.TrackingSignal
import ru.university.dronecv.follow.FollowProfile
import ru.university.dronecv.follow.FollowReason
import ru.university.dronecv.follow.FollowSession
import ru.university.dronecv.follow.FollowState
import ru.university.dronecv.follow.SimulatedFollowSerial
import ru.university.dronecv.gimbal.DjiRsGimbalPackets
import ru.university.dronecv.tracking.*

class FollowBSessionRegressionTest {
    private val clock = AtomicLong(10_000_000_000L)
    private val profile = FollowProfile("simulation", "200x100", "synthetic only", 1.0, 1.0, 30.0, 1000.0, .01, .02)

    private fun frame(sequence: Long, x: Double, confirmation: Long,
                      classification: ClassConfirmation = ClassConfirmation.CONFIRMED): TrackingSignal {
        val now = clock.get()
        val stamp = FrameStamp(now, CaptureTimebase.ELAPSED_REALTIME, now)
        val yolo = FrameStamp(confirmation, CaptureTimebase.ELAPSED_REALTIME, confirmation)
        val estimate = TrackEstimate(TrackBox(x - 10, 20.0, x + 10, 40.0), TrackQuality(8, 10, 0.1, 0.9))
        val observation = TrackingObservation(FrameKey(1, 2, sequence), stamp, VisualPhase.TRACKING, 1,
            estimate, classification, 0.9f, yolo, null, FrameKey(1, 2, 1))
        return TrackingSignal(observation, TrackingSampleKind.FRAME, 200, 100, now, 0.0)
    }

    private fun waitFor(condition: () -> Boolean) {
        val deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(3)
        while (!condition() && System.nanoTime() < deadline) Thread.sleep(5)
        assertTrue("simulated exchange did not reach expected state", condition())
    }

    private fun yaw(serial: SimulatedFollowSerial): Int? = serial.lastSpeedPacket?.let {
        if ((it[13].toInt() and 255) != 1) return@let null
        val offset = DjiRsGimbalPackets.PAYLOAD_OFFSET
        ((it[offset].toInt() and 255) or (it[offset + 1].toInt() shl 8)).toShort().toInt()
    }

    private inline fun withCleanup(session: FollowSession, block: () -> Unit) {
        var primary: Throwable? = null
        try { block() } catch (error: Throwable) { primary = error; throw error }
        finally {
            try { session.close(); session.closeCompletion.get(3, TimeUnit.SECONDS) }
            catch (error: Throwable) { if (primary == null) throw error else primary.addSuppressed(error) }
        }
    }

    @Test fun cleanupFailureIsSuppressedOnPrimaryFailure() {
        val serial = SimulatedFollowSerial()
        val closeError = IllegalStateException("close failure")
        serial.onClose = { throw closeError }
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        // Opening is required for the session to own the simulated serial.
        val context = ru.university.dronecv.follow.FollowContext(1, 2, 1, "200x100")
        val started = session.start(profile, context)
        session.observe(ru.university.dronecv.follow.FollowObservation(context, started.epoch, 1,
            clock.get(), clock.get(), true, true, true, .5), 0)
        session.runTestCycle()
        val primary = AssertionError("body failure")
        try {
            withCleanup(session) { throw primary }
            fail("Expected primary failure")
        } catch (error: AssertionError) {
            assertSame(primary, error)
            assertEquals(1, error.suppressed.size)
            assertSame(closeError, error.suppressed[0].cause)
        }
    }

    @Test fun correctionOnPublishedFramePreservesSessionAndSerialMotion() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        var starts = 0
        val adapter = FollowBAdapter(2, clock::get, { starts++; session.start(profile, it) },
            { value, revision -> session.observe(value, revision) }, { session.invalidate(it) })
        withCleanup(session) {
            val oldConfirmation = clock.get()
            adapter.accept(frame(1, 150.0, oldConfirmation))
            clock.addAndGet(100_000_000)
            val anchor = clock.get()
            adapter.accept(frame(2, 150.0, oldConfirmation))
            clock.addAndGet(50_000_000)
            val published = frame(3, 150.0, oldConfirmation)
            adapter.accept(published)
            session.runTestCycle()
            waitFor { (yaw(serial) ?: 0) < 0 && session.acceptedExchanges() > 0 }
            val epoch = session.current().epoch
            clock.addAndGet(10_000_000)
            val correction = published.copy(kind = TrackingSampleKind.CORRECTION,
                observation = published.observation.copy(lastYoloStamp = FrameStamp(anchor, CaptureTimebase.ELAPSED_REALTIME, anchor)),
                dispatchNs = clock.get())
            adapter.accept(correction)
            assertEquals(FollowState.FOLLOW, session.current().state)
            assertEquals(epoch, session.current().epoch)
            val before = session.acceptedExchanges()
            clock.addAndGet(50_000_000)
            adapter.accept(frame(4, 150.0, anchor))
            assertEquals(FollowState.FOLLOW, session.current().state)
            assertEquals(epoch, session.current().epoch)
            assertEquals(1, starts)
            session.runTestCycle()
            waitFor { session.acceptedExchanges() > before && (yaw(serial) ?: 0) < 0 }
        }
    }

    @Test fun motionMissExpiryStopAndFreshReacquisitionFlowThroughSerial() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        val adapter = FollowBAdapter(2, clock::get, { session.start(profile, it) },
            { value, revision -> session.observe(value, revision) }, { session.invalidate(it) },
            captureAfterNs = session::followCaptureBarrierNs, visualLoss = { session.invalidate(it, visualLoss = true) })
        withCleanup(session) {
            val confirmation = clock.get()
            adapter.accept(frame(1, 150.0, confirmation))
            clock.addAndGet(100_000_000)
            adapter.accept(frame(2, 150.0, confirmation))
            session.runTestCycle()
            waitFor { (yaw(serial) ?: 0) < 0 && session.acceptedExchanges() > 0 }
            val negativeBytes = checkNotNull(serial.lastSpeedPacket).copyOf()

            clock.addAndGet(100_000_000)
            adapter.accept(frame(3, 50.0, confirmation))
            session.runTestCycle()
            waitFor { (yaw(serial) ?: 0) > 0 }
            assertFalse(negativeBytes.contentEquals(checkNotNull(serial.lastSpeedPacket)))

            for (sequence in 4L..10L) {
                clock.addAndGet(100_000_000)
                adapter.accept(frame(sequence, 50.0, confirmation, ClassConfirmation.MISSED))
            }
            clock.set(confirmation + 999_000_000)
            adapter.accept(frame(11, 50.0, confirmation, ClassConfirmation.MISSED))
            assertEquals(FollowState.FOLLOW, session.current().state)
            clock.set(confirmation + 1_000_000_000)
            val beforeExpiry = session.acceptedExchanges()
            adapter.expire()
            assertEquals(FollowState.STOPPED, session.current().state)
            clock.incrementAndGet()
            adapter.accept(frame(12, 50.0, confirmation))
            assertEquals(FollowState.STOPPED, session.current().state)
            val prematureConfirmation = clock.incrementAndGet()
            adapter.accept(frame(13, 50.0, prematureConfirmation))
            assertEquals(FollowState.STOPPED, session.current().state)
            session.runTestCycle()
            waitFor { session.acceptedExchanges() > beforeExpiry && yaw(serial) == 0 }
            val zeroBarrier = session.followCaptureBarrierNs()
            clock.incrementAndGet()
            adapter.accept(frame(14, 50.0, prematureConfirmation))
            assertEquals(FollowState.STOPPED, session.current().state)
            val newConfirmation = clock.incrementAndGet()
            assertTrue(newConfirmation > zeroBarrier)
            adapter.accept(frame(15, 50.0, newConfirmation))
            clock.addAndGet(100_000_000)
            adapter.accept(frame(16, 50.0, newConfirmation))
            session.runTestCycle()
            waitFor { (yaw(serial) ?: 0) > 0 }

            val beforeStop = session.acceptedExchanges()
            session.stop()
            adapter.lost()
            assertEquals(FollowState.STOPPED, session.current().state)
            session.runTestCycle()
            waitFor { session.acceptedExchanges() > beforeStop && yaw(serial) == 0 }
        }
    }

    @Test fun missingProfileNeverAdmitsSimulatedSerial() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial)
        val adapter = FollowBAdapter(2, clock::get, { session.start(null, it) },
            { value, revision -> session.observe(value, revision) }, { session.invalidate(it) })
        withCleanup(session) {
            adapter.accept(frame(1, 150.0, clock.get()))
            assertEquals(FollowReason.PROFILE_REQUIRED, session.current().reason)
            clock.addAndGet(100_000_000)
            adapter.accept(frame(2, 150.0, clock.get()))
            Thread.sleep(150)
            assertEquals(0, serial.packets)
            assertEquals(0L, session.acceptedExchanges())
        }
    }

    @Test fun frameAfterExpiryRevokesBeforeReacquiringWithoutExpiryCallback() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        val adapter = FollowBAdapter(2, clock::get, { session.start(profile, it) },
            { value, revision -> session.observe(value, revision) }, { session.invalidate(it) })
        withCleanup(session) {
            val confirmation = clock.get()
            adapter.accept(frame(1, 150.0, confirmation))
            clock.addAndGet(100_000_000)
            adapter.accept(frame(2, 150.0, confirmation))
            session.runTestCycle()
            waitFor { (yaw(serial) ?: 0) < 0 && session.acceptedExchanges() > 0 }
            val beforeExpiry = session.acceptedExchanges()
            clock.addAndGet(250_000_001)
            adapter.accept(frame(3, 150.0, confirmation))
            assertEquals(FollowState.STOPPED, session.current().state)
            session.runTestCycle()
            waitFor { session.acceptedExchanges() > beforeExpiry && yaw(serial) == 0 }
            clock.incrementAndGet()
            adapter.accept(frame(4, 150.0, confirmation))
            assertEquals(FollowState.STOPPED, session.current().state)
            val freshConfirmation = clock.incrementAndGet()
            adapter.accept(frame(5, 150.0, freshConfirmation))
            clock.addAndGet(100_000_000)
            adapter.accept(frame(6, 150.0, freshConfirmation))
            session.runTestCycle()
            waitFor { (yaw(serial) ?: 0) < 0 }
        }
    }
}
