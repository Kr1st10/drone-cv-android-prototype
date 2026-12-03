package ru.university.dronecv.diagnostics

import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.async
import kotlinx.coroutines.channels.Channel
import kotlinx.coroutines.test.runCurrent
import kotlinx.coroutines.test.runTest
import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Test
import ru.university.dronecv.camera.CaptureTimebase
import ru.university.dronecv.camera.FrameStamp
import ru.university.dronecv.camera.TrackingSampleKind
import ru.university.dronecv.camera.TrackingSignal
import ru.university.dronecv.tracking.ClassConfirmation
import ru.university.dronecv.tracking.FrameKey
import ru.university.dronecv.tracking.TrackBox
import ru.university.dronecv.tracking.TrackEstimate
import ru.university.dronecv.tracking.TrackQuality
import ru.university.dronecv.tracking.TrackingObservation
import ru.university.dronecv.tracking.VisualPhase

@OptIn(ExperimentalCoroutinesApi::class)
class SimulationTrackingTest {
    private val start = 10_000_000_000L
    private fun signal(x: Double, sequence: Long = 1, phase: VisualPhase = VisualPhase.TRACKING,
                       classification: ClassConfirmation = ClassConfirmation.CONFIRMED,
                       yolo: Long = start, clock: CaptureTimebase = CaptureTimebase.ELAPSED_REALTIME): TrackingSignal {
        val stamp = FrameStamp(start + sequence * 1_000_000, clock, start + sequence * 1_000_000)
        val key = FrameKey(1, 2, sequence)
        val estimate = if (phase == VisualPhase.TRACKING) TrackEstimate(TrackBox(x - 10, 20.0, x + 10, 40.0),
            TrackQuality(8, 10, 0.1, 0.9)) else null
        val yoloStamp = FrameStamp(yolo, clock, yolo)
        return TrackingSignal(TrackingObservation(key, stamp, phase, 1, estimate, classification, 0.9f,
            yoloStamp, null, FrameKey(1, 2, 1)), TrackingSampleKind.FRAME, 200, 100, stamp.analyzerEntryNs, 0.0)
    }

    @Test fun horizontalPositionAndLossUseTrackingFrame() {
        assertEquals(-30.0, simulationFrame(signal(40.0)).first.horizontalOffsetPercent!!, 0.001)
        assertEquals(30.0, simulationFrame(signal(160.0)).first.horizontalOffsetPercent!!, 0.001)
        assertEquals(CenteringDirection.LEFT, simulationFrame(signal(40.0)).first.horizontalOffsetPercent!!.centeringDirection())
        assertEquals(CenteringDirection.RIGHT, simulationFrame(signal(160.0)).first.horizontalOffsetPercent!!.centeringDirection())
        assertEquals(null, simulationFrame(signal(100.0)).first.horizontalOffsetPercent!!.centeringDirection())
        assertNull(simulationFrame(signal(40.0, phase = VisualPhase.LOST)).first.center)
        assertNull(simulationFrame(signal(40.0, classification = ClassConfirmation.EXPIRED)).first.center)
        assertNull(simulationFrame(signal(40.0, clock = CaptureTimebase.UNKNOWN)).first.center)
        assertEquals(start + 1_000_000_000L, simulationFrame(signal(40.0)).second)
    }

    @Test fun exposureClockAndConfirmationHaveIndependentDeadlines() {
        val signal = signal(160.0)
        val (frame, deadline) = simulationFrame(signal)
        assertEquals(null, frame.centeringIssue(start, start + 200_000_000L, 250))
        assertEquals(CenteringFrameIssue.STALE, frame.centeringIssue(start, start + 300_000_000L, 250))
        assertEquals(CenteringFrameIssue.INVALID_CLOCK,
            simulationFrame(signal(160.0, clock = CaptureTimebase.UNKNOWN)).first
                .centeringIssue(start, start + 200_000_000L, 250))
        assertEquals(start + 1_000_000_000L, deadline)
        assertNull(simulationFrame(signal(160.0, sequence = 1100)).first.center)
    }

    @Test fun consecutiveLkFramesUseCurrentCoordinatesWithSameYoloConfirmation() {
        val first = simulationFrame(signal(160.0, sequence = 1))
        val second = simulationFrame(signal(140.0, sequence = 2))
        assertEquals(30.0, first.first.horizontalOffsetPercent!!, 0.001)
        assertEquals(20.0, second.first.horizontalOffsetPercent!!, 0.001)
        assertEquals(first.second, second.second)
        assertEquals(2L, second.first.frameId)
    }

    @Test fun repeatedPublicationCannotRequestAnotherStep() = runTest {
        val frames = Channel<ru.university.dronecv.camera.TargetSignal>(8)
        val requests = mutableListOf<Long>()
        var now = start + 10_000_000
        val result = async {
            runCenteringLoop(frames, start, CenteringPolicy(1000, 1500, 5), { now }, { _, _, _ -> }) { _, _, frame, _ ->
                requests += frame.frameId
                CenteringStepResult.Completed(now)
            }
        }
        frames.send(simulationFrame(signal(160.0)).first)
        runCurrent()
        now += 10_000_000
        frames.send(simulationFrame(signal(160.0).copy(kind = TrackingSampleKind.CORRECTION)).first)
        frames.send(simulationFrame(signal(100.0, sequence = 30)).first)
        now = start + 31_000_000
        runCurrent()
        assertEquals(CenteringStop.CENTERED, result.await())
        assertEquals(listOf(1L), requests)
    }
}
