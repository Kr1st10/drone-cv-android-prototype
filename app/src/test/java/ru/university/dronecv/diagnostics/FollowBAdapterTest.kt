package ru.university.dronecv.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Test
import ru.university.dronecv.camera.CaptureTimebase
import ru.university.dronecv.camera.FrameStamp
import ru.university.dronecv.camera.TrackingSampleKind
import ru.university.dronecv.camera.TrackingSignal
import ru.university.dronecv.follow.FollowDecision
import ru.university.dronecv.follow.FollowReason
import ru.university.dronecv.follow.FollowState
import ru.university.dronecv.tracking.*

class FollowBAdapterTest {
    private val t = 10_000_000_000L
    private fun frame(sequence: Long = 1, clock: CaptureTimebase = CaptureTimebase.ELAPSED_REALTIME, yolo: Long = t): TrackingSignal {
        val stamp = FrameStamp(t + sequence * 1_000_000, clock, t + sequence * 1_000_000)
        val key = FrameKey(1, 2, sequence)
        val estimate = TrackEstimate(TrackBox(140.0, 20.0, 160.0, 40.0), TrackQuality(8, 10, 0.1, 0.9))
        return TrackingSignal(TrackingObservation(key, stamp, VisualPhase.TRACKING, 1, estimate,
            ClassConfirmation.CONFIRMED, 0.9f, FrameStamp(yolo, clock, yolo), null, FrameKey(1, 2, 1)),
            TrackingSampleKind.FRAME, 200, 100, stamp.analyzerEntryNs, 0.0)
    }

    @Test fun lossIsPublishedBeforeNextFrameAndExpiryDoesNotNeedNewFrames() {
        var now = t + 10_000_000
        val events = mutableListOf<String>()
        val adapter = FollowBAdapter(2, { now },
            { events += "start"; FollowDecision(FollowState.STOPPED, FollowReason.PROFILE_REQUIRED, epoch = 5) },
            { value, revision -> events += "frame:${value.sequence}:$revision:${value.epoch}:${value.error}" },
            { events += "loss:$it" })
        adapter.accept(frame())
        adapter.accept(null)
        now = t + 15_000_000
        adapter.accept(frame(12))
        adapter.accept(frame(12, yolo = t + 11_000_000))
        now = t + 300_000_000
        adapter.expire()
        assertEquals(listOf("start", "frame:1:0:5:0.25", "loss:1", "start", "frame:12:1:5:0.25", "loss:2"), events)
    }

    @Test fun exposureGeometryChangesRevokeEvenWhenFrameDimensionsStayTheSame() {
        var now = t + 10_000_000
        var geometry = "camera-a-crop-zoom-1"
        val events = mutableListOf<String>()
        val adapter = FollowBAdapter(2, { now },
            { context -> events += "start:${context.geometry}"; FollowDecision(FollowState.ACQUIRE, FollowReason.WAITING, epoch = 5) },
            { _, _ -> events += "frame" }, { events += "loss" }, { geometry })
        adapter.accept(frame())
        geometry = "camera-a-crop-zoom-2"
        adapter.accept(frame(2))
        now = t + 20_000_000
        adapter.accept(frame(15, yolo = t + 11_000_000))
        assertEquals(listOf("start:camera-a-crop-zoom-1", "frame", "loss"), events)
    }


    @Test fun zoomChangeAfterSoftLossPermanentlyRevokesSession() {
        var geometry = "one"
        val events = mutableListOf<String>()
        val adapter = FollowBAdapter(2, { t + 20_000_000 },
            { events += "start"; FollowDecision(FollowState.ACQUIRE, FollowReason.WAITING, epoch = 5) },
            { _, _ -> events += "frame" }, { events += "hard" }, { geometry },
            visualLoss = { events += "soft" }, onGeometryChange = { events += "stop" })
        adapter.accept(frame())
        adapter.accept(null)
        geometry = "five"
        adapter.accept(frame(2))
        geometry = "one"
        adapter.accept(frame(3))
        assertEquals(listOf("start", "frame", "soft", "hard", "stop"), events)
    }

    @Test fun sourceOrGenerationChangeAfterLossEndsSessionWhileSameContextCanReacquire() {
        for (changed in listOf(false, true)) {
            for (sourceChanged in listOf(false, true)) {
                var now = t + 10_000_000
                val events = mutableListOf<String>()
                val adapter = FollowBAdapter(2, { now },
                    { events += "start"; FollowDecision(FollowState.ACQUIRE, FollowReason.WAITING, epoch = 5) },
                    { _, _ -> events += "frame" }, { events += "hard" }, { "geometry" },
                    visualLoss = { events += "soft" }, onGeometryChange = { events += "stop" })
                adapter.accept(frame()); adapter.accept(null)
                now = t + 20_000_000
                val next = frame(15, yolo = t + 11_000_000).let { f ->
                    if (!changed) f else f.copy(observation = f.observation.copy(
                        key = if (sourceChanged) FrameKey(1, 3, 15) else FrameKey(2, 2, 15)))
                }
                adapter.accept(next)
                assertEquals(if (changed) listOf("start", "frame", "soft", "hard", "stop")
                    else listOf("start", "frame", "soft", "start", "frame"), events)
            }
        }
    }

    @Test fun unsynchronizedClockNeverPublishesFrame() {
        val events = mutableListOf<String>()
        val adapter = FollowBAdapter(2, { t + 10_000_000 },
            { events += "start"; FollowDecision(FollowState.STOPPED, FollowReason.PROFILE_REQUIRED) },
            { _, _ -> events += "frame" }, { events += "loss" })
        adapter.accept(frame(clock = CaptureTimebase.UNKNOWN))
        assertEquals(emptyList<String>(), events)
    }

    @Test fun ambiguousMissRevokesWhileOrdinaryMissKeepsOriginalConfirmation() {
        val events = mutableListOf<String>()
        val adapter = FollowBAdapter(2, { t + 10_000_000 },
            { FollowDecision(FollowState.STOPPED, FollowReason.PROFILE_REQUIRED, epoch = 5) },
            { value, _ -> events += "frame:${value.confirmationNs}" }, { events += "loss:$it" })
        val first = frame()
        adapter.accept(first)
        val missed = frame(2).let { it.copy(observation = it.observation.copy(
            classification = ClassConfirmation.MISSED, reason = "yolo_no_match")) }
        adapter.accept(missed)
        val ambiguous = frame(3).let { it.copy(observation = it.observation.copy(
            classification = ClassConfirmation.MISSED, reason = "yolo_ambiguous_or_other_target")) }
        adapter.accept(ambiguous)
        assertEquals(listOf("frame:$t", "frame:$t", "loss:1"), events)
    }
    @Test fun visualLossIsSeparatedFromHardContextOrTimingChanges() {
        fun classify(next: TrackingSignal?, changeGeometry: Boolean = false): List<String> {
            var g = "geometry-a"
            val events = mutableListOf<String>()
            val adapter = FollowBAdapter(2, { t + 10_000_000 },
                { FollowDecision(FollowState.ACQUIRE, FollowReason.WAITING, epoch = 5) },
                { _, _ -> }, { events += "hard" }, { g }, visualLoss = { events += "soft" })
            adapter.accept(frame())
            if (changeGeometry) g = "geometry-b"
            adapter.accept(next)
            return events
        }
        val first = frame(2)
        val empty = first.copy(observation = first.observation.copy(estimate = null))
        val ambiguous = first.copy(observation = first.observation.copy(reason = "yolo_ambiguous_or_other_target"))
        val wrongSource = first.copy(observation = first.observation.copy(key = FrameKey(1, 3, 2)))
        val wrongGeneration = first.copy(observation = first.observation.copy(key = FrameKey(2, 2, 2)))
        assertEquals(listOf("soft"), classify(null))
        assertEquals(listOf("soft"), classify(empty))
        assertEquals(listOf("soft"), classify(ambiguous))
        assertEquals(listOf("hard"), classify(wrongSource))
        assertEquals(listOf("hard"), classify(wrongGeneration))
        assertEquals(listOf("hard"), classify(first, changeGeometry = true))
        assertEquals(listOf("hard"), classify(frame(2, clock = CaptureTimebase.UNKNOWN)))
        val invalidYolo = first.copy(observation = first.observation.copy(lastYoloStamp =
            FrameStamp(t, CaptureTimebase.UNKNOWN, t)))
        val futureYolo = first.copy(observation = first.observation.copy(lastYoloStamp =
            FrameStamp(t + 3_000_000, CaptureTimebase.ELAPSED_REALTIME, t + 3_000_000)))
        assertEquals(listOf("hard"), classify(invalidYolo))
        assertEquals(listOf("hard"), classify(futureYolo))
    }

    @Test fun sameObservationCarriesNormalizedVerticalError() {
        var received: Double? = null
        val adapter = FollowBAdapter(2, { t + 10_000_000 },
            { FollowDecision(FollowState.ACQUIRE, FollowReason.WAITING, epoch = 5) },
            { value, _ -> received = value.verticalError }, { _ -> })
        adapter.accept(frame())
        assertEquals(-0.2, checkNotNull(received), 1e-12)
    }

    @Test fun handoffBarrierRequiresBothFreshCaptureAndConfirmation() {
        var barrier=Long.MAX_VALUE
        val events=mutableListOf<String>()
        val adapter=FollowBAdapter(2,{t+30_000_000},
            { events += "start";FollowDecision(FollowState.ACQUIRE,FollowReason.WAITING,epoch=5) },
            { _,_ -> events += "frame" }, { events += "loss" }, captureAfterNs={barrier})
        adapter.accept(frame(1,yolo=t))
        assertEquals(emptyList<String>(),events)
        barrier=t+10_000_000
        adapter.accept(frame(11,yolo=t+9_000_000))
        adapter.accept(frame(12,yolo=t+10_000_000))
        assertEquals(emptyList<String>(),events)
        adapter.accept(frame(13,yolo=t+11_000_000))
        assertEquals(listOf("start","frame"),events)
    }

    @Test fun rejectedGeometryStillPublishesOnlyFreshCandidateCaptureBeforeStart() {
        val events=mutableListOf<String>()
        val adapter=FollowBAdapter(2,{t+10_000_000},
            { events += "start:${it.geometry}"; FollowDecision(FollowState.STOPPED,FollowReason.CONTEXT_CHANGED) },
            { _,_ -> events += "observe" }, {}, { "5x" }, candidateCapture={ events += "capture:$it" })
        adapter.accept(frame(clock=CaptureTimebase.UNKNOWN))
        adapter.accept(frame().let { it.copy(observation=it.observation.copy(key=FrameKey(1,3,1))) })
        assertEquals(emptyList<String>(), events)
        adapter.accept(frame())
        assertEquals(listOf("capture:${t+1_000_000}","start:5x"),events)
    }

    @Test fun startupMessageUsesFreshGeometryAndActualImuReason() {
        val mismatch = practicalStartupIssues(t, t+10_000_000) { "geometry_changed" }
        assertEquals(listOf("Геометрия профиля не подходит текущей камере или zoom"), mismatch)
        assertEquals(listOf("Ожидаются корректные данные IMU"), practicalStartupIssues(t,t+10_000_000) { "anchor_pending" })
        assertEquals(emptyList<String>(), practicalStartupIssues(t,t+10_000_000) { null })
        assertEquals(listOf("Ожидается свежий кадр камеры"), practicalStartupIssues(t,t+250_000_000) { error("stale frame must not be checked") })
        assertEquals(listOf("Ожидается свежий кадр камеры"), practicalStartupIssues(0,t) { error("no frame must not be checked") })
    }

}
