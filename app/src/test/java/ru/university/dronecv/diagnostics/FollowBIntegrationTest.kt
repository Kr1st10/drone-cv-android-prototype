package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.*
import ru.university.dronecv.follow.*
import ru.university.dronecv.gimbal.DjiRsGimbalPackets
import ru.university.dronecv.tracking.*

class FollowBIntegrationTest {
    private fun frame(sequence: Long, x: Double, confirmation: Long,
                      classification: ClassConfirmation = ClassConfirmation.CONFIRMED): TrackingSignal {
        val now = System.nanoTime()
        val stamp = FrameStamp(now, CaptureTimebase.ELAPSED_REALTIME, now)
        val yolo = FrameStamp(confirmation, CaptureTimebase.ELAPSED_REALTIME, confirmation)
        val key = FrameKey(1, 2, sequence)
        val estimate = TrackEstimate(TrackBox(x - 10, 20.0, x + 10, 40.0), TrackQuality(8, 10, 0.1, 0.9))
        return TrackingSignal(TrackingObservation(key, stamp, VisualPhase.TRACKING, 1, estimate,
            classification, 0.9f, yolo, null, FrameKey(1, 2, 1)), TrackingSampleKind.FRAME, 200, 100, now, 0.0)
    }

    @Test fun bFramesDriveSimulatedOwnerAndLossRevokesIt() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(System::nanoTime, serial)
        val profile = effectivePracticalFollowControl(
            FollowProfile("simulation", "200x100", "simulation only", 1.0, 1.0, 30.0, 1000.0, .01, .02), false)
        var revision = 0L
        val adapter = FollowBAdapter(2, System::nanoTime, { session.start(profile, it) },
            { value, rev -> session.observe(value, rev) }, { rev -> revision = rev; session.invalidate(rev) })
        try {
            adapter.accept(frame(1, 100.0, System.nanoTime()))
            assertEquals(FollowState.HOLD, session.current().state)
            adapter.accept(frame(2, 150.0, System.nanoTime()))
            assertEquals(FollowState.FOLLOW, session.current().state)
            val deadline = System.nanoTime() + 2_000_000_000L
            fun yaw(): Int? = serial.lastPacket?.let {
                val offset = DjiRsGimbalPackets.PAYLOAD_OFFSET
                ((it[offset].toInt() and 255) or (it[offset + 1].toInt() shl 8)).toShort().toInt()
            }
            while ((session.acceptedExchanges() == 0L || yaw() == null || yaw() == 0) && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("simulated SLCAN exchange did not complete", session.acceptedExchanges() > 0)
            assertTrue(serial.packets > 0)
            assertTrue("expected negative yaw bytes for right-hand target", (yaw() ?: 0) < 0)
            adapter.accept(frame(3, 150.0, System.nanoTime() - 1_100_000_000L, ClassConfirmation.MISSED))
            assertEquals(1L, revision)
            assertEquals(FollowState.STOPPED, session.current().state)
            adapter.accept(null)
            assertEquals(1L, revision)
        } finally { session.close() }
    }
}
