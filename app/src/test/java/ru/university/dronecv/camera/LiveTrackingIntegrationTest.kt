package ru.university.dronecv.camera

import java.util.concurrent.Executor
import kotlinx.coroutines.ExperimentalCoroutinesApi
import kotlinx.coroutines.test.StandardTestDispatcher
import kotlinx.coroutines.test.runTest
import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.centering.CenteringConfig
import ru.university.dronecv.detection.Detection
import ru.university.dronecv.detection.NormalizedBox
import ru.university.dronecv.diagnostics.shouldFeedFollowAdapter
import ru.university.dronecv.follow.SearchRequest
import ru.university.dronecv.follow.SearchStatus
import ru.university.dronecv.follow.SearchPhase
import ru.university.dronecv.diagnostics.DiagnosticFrames
import ru.university.dronecv.diagnostics.DiagnosticReport
import ru.university.dronecv.diagnostics.DryRunJournal
import ru.university.dronecv.diagnostics.toJson
import ru.university.dronecv.tracking.*
import ru.university.dronecv.motion.MotionJournal
import ru.university.dronecv.timeline.TimelineWriter

class LiveTrackingIntegrationTest {
    private class Queue : Executor {
        private val tasks = ArrayDeque<Runnable>()
        var rejectNext = false
        val size get() = tasks.size
        override fun execute(command: Runnable) {
            if (rejectNext) { rejectNext = false; throw java.util.concurrent.RejectedExecutionException("injected") }
            tasks.addLast(command)
        }
        fun step() { tasks.removeFirst().run() }
        fun drain() { while (tasks.isNotEmpty()) step() }
    }

    private class Snapshot : AutoCloseable {
        var closes = 0
        override fun close() { check(++closes == 1) }
    }

    private class Flow : VisualTracker {
        private var estimate: TrackEstimate? = null
        var closes = 0
        var lose = false
        var onUpdate: () -> Unit = {}
        var closeFails = false
        var initializeFailure: TrackingFailure? = null
        var initializeThrows = false
        override val failureReason get() = initializeFailure ?: if (lose) TrackingFailure.UPDATE_QUALITY else TrackingFailure.UNKNOWN
        override fun initialize(frame: GrayFrame, box: TrackBox): TrackEstimate? {
            if (initializeThrows) error("test initialize exception")
            if (initializeFailure != null) return null
            return TrackEstimate(box, TrackQuality(8, 8, 0.1, 0.9)).also { estimate = it }
        }
        override fun update(frame: GrayFrame): TrackEstimate? {
            onUpdate()
            if (lose) return null
            val last = checkNotNull(estimate)
            return last.copy(box = checkNotNull(last.box.translated(1.0, 0.0, frame.width, frame.height)))
                .also { estimate = it }
        }
        override fun close() {
            check(++closes == 1)
            estimate = null
            if (closeFails) error("test tracker release failure")
        }
    }

    private class Fixture(trackingCapacity: Int = 10_000, journal: MotionJournal? = null,
                          experimentalTrackingYolo: Boolean = false) {
        val vision = Queue()
        val ml = Queue()
        val diagnostic = DiagnosticFrames(trackingCapacity = trackingCapacity)
        var now = 1_000_000_000L
        val flows = mutableListOf<Flow>()
        val snapshots = mutableListOf<Snapshot>()
        var sources = 0L
        var calls = 0
        var backendCloses = 0
        var inferenceError = false
        var detections = listOf(Detection("drone", .8f, NormalizedBox(.2f, .2f, .4f, .4f)))
        var htpSelected = false
        var warmups = 0
        var warmed = false
        var initializeFailure: TrackingFailure? = null
        var initializeThrows = false
        var replayLoses = false
        var onFailure: () -> Unit = {}
        val detector = object : LiveBackend<Snapshot> {
            override fun warmUp(frame: Snapshot, confidence: Float): Boolean {
                if (warmed) return false
                warmed = true
                warmups++
                return true
            }

            override fun infer(frame: Snapshot, confidence: Float): LiveInference {
                check(frame.closes == 0)
                calls++
                if (inferenceError) error("test infer failure")
                return LiveInference(detections,
                    100, 100, 2.0, 1.0, 1.0, 1.0, htpProfileNodeEvents = if (htpSelected) 1 else null)
            }
            override fun close() { warmed = false; backendCloses++ }
        }
        val controller = LiveController(detector, ml, diagnostic, eventTime = { now },
            tracking = LiveTracking(vision, TrackingSession({ Flow().also {
                it.initializeFailure = initializeFailure; it.initializeThrows = initializeThrows; it.lose = replayLoses; flows += it
            } })) { _, key, stamp ->
                GrayFrame.copyOf(key, stamp, 100, 100, ByteArray(10000))
            }, motion = journal, onFailure = { onFailure() }, experimentalTrackingYolo = experimentalTrackingYolo,
            nanoTime = { now })

        fun start() {
            sources = controller.newSource()
            controller.configure(true, .5f)
            vision.drain()
        }

        fun frame(timeMs: Long, known: Boolean = true): Snapshot {
            now = 1_000_000_000L + timeMs * 1_000_000L
            val stamp = FrameStamp(now - 5_000_000L, if (known) CaptureTimebase.ELAPSED_REALTIME else CaptureTimebase.UNKNOWN, now)
            val raw = Snapshot()
            val snap = Snapshot().also { snapshots += it }
            val capture = LiveFrameCapture<Snapshot, Snapshot>(controller) {
                PreparedLiveFrame(snap, 1.0)
            }
            capture.analyze(raw, sources, stamp)
            assertEquals(1, raw.closes)
            return snap
        }

        fun acquire() {
            val anchor = frame(0)
            assertEquals(0, anchor.closes)
            ml.step() // Inference reads only the owned copy; release before posting the result.
            assertEquals(1, anchor.closes)
            assertEquals(1, frame(33).closes) // Camera advances before delayed result is handled.
            vision.step()
            ml.step() // Replay anchor -> sequence 2.
            frame(66) // A new frame arrives before the vision executor consumes the correction.
            vision.step()
            val signal = controller.state.value.tracking!!
            assertEquals(TrackingSampleKind.CORRECTION, signal.kind)
            assertEquals(3L, signal.observation.key.sequence)
            assertEquals(32.0, signal.center!!.x, 0.0001)
            assertEquals(71.0, signal.confirmationAgeMs!!, 0.0001)
            assertEquals(5.0, signal.captureToSignalMs!!, 0.0001)
        }
    }

    @Test fun `selection exposure requires current fresh frame and matching source`() {
        val f = Fixture(); f.start(); f.detections = emptyList()
        val binding = ExposureEvidenceStore.bind()
        val result = ExposureResult("logical", "physical", 1f, "crop", true)
        try {
            ExposureEvidenceStore.activate(binding, f.sources)
            f.frame(0); f.ml.step(); f.vision.drain()
            val capture = 1_028_000_000L
            ExposureEvidenceStore.result(binding, capture, result)
            ExposureEvidenceStore.frame(binding, f.sources, capture, 100, 100, listOf(0, 0, 100, 100), 0)
            f.frame(33); f.vision.drain()
            val evidence = f.controller.currentCenteringExposure(f.now)
            assertEquals(capture, evidence?.captureNs)
            assertEquals(result, evidence?.result)
            assertNull(f.controller.currentCenteringExposure(capture + 250_000_000L))
            ExposureEvidenceStore.activate(binding, f.sources + 1)
            assertNull(f.controller.currentCenteringExposure(f.now))
            ExposureEvidenceStore.activate(binding, f.sources)
            ExposureEvidenceStore.result(binding, 1_061_000_000L, result)
            ExposureEvidenceStore.frame(binding, f.sources, 1_061_000_000L, 100, 100, listOf(0, 0, 100, 100), 0)
            f.frame(66, known = false); f.vision.drain()
            assertNull(f.controller.currentCenteringExposure(f.now))
            f.controller.configure(false, .5f)
            assertNull(f.controller.currentCenteringExposure(f.now))
            f.controller.newSource()
            assertNull(f.controller.currentCenteringExposure(f.now))
        } finally {
            ExposureEvidenceStore.unbind(binding)
            f.controller.close(); f.ml.drain(); f.vision.drain()
        }
    }

    @Test fun `real YOLO outcome is delivered before replay including empty detections`() {
        for (detected in listOf(true, false)) {
            val f = Fixture(); f.start(); f.acquire()
            if (!detected) f.detections = emptyList()
            val outcomes = mutableListOf<YoloAnalysisOutcome>()
            val subscription = checkNotNull(f.controller.observePhysicalCentering({}, {}, {}, outcomes::add))
            for (ms in 100L..500L step 50) f.frame(ms)
            f.ml.step(); f.vision.step()
            assertEquals(1, outcomes.size)
            assertEquals(YoloAnalysisKind.SUCCESS, outcomes.single().kind)
            assertEquals(detected, outcomes.single().hasDrone)
            assertTrue(outcomes.single().key.sequence > 3)
            assertEquals(f.sources, outcomes.single().key.source)
            assertNotNull(outcomes.single().stamp.captureNs)
            if (detected) assertEquals(1, f.ml.size) // replay has not run yet
            subscription.second.close(); f.controller.close(); f.ml.drain(); f.vision.drain()
        }
    }

    @Test fun `discard and detector error never report empty and stale result is suppressed`() {
        val discarded = Fixture(); discarded.start(); discarded.acquire()
        val drops = mutableListOf<YoloAnalysisOutcome>()
        val dropSub = checkNotNull(discarded.controller.observePhysicalCentering({}, {}, {}, drops::add))
        for (ms in 100L..500L step 50) discarded.frame(ms)
        discarded.now += 2_000_000_000L; discarded.ml.step(); discarded.vision.step()
        assertEquals(YoloAnalysisKind.DISCARDED, drops.single().kind)
        dropSub.second.close(); discarded.controller.close(); discarded.ml.drain(); discarded.vision.drain()

        val failed = Fixture(); failed.start(); failed.acquire(); failed.inferenceError = true
        val errors = mutableListOf<YoloAnalysisOutcome>()
        val errorSub = checkNotNull(failed.controller.observePhysicalCentering({}, {}, {}, errors::add))
        for (ms in 100L..500L step 50) failed.frame(ms)
        failed.ml.step()
        assertEquals(YoloAnalysisKind.ERROR, errors.single().kind)
        errorSub.second.close(); failed.controller.close(); failed.ml.drain(); failed.vision.drain()

        val stale = Fixture(); stale.start(); stale.acquire()
        val events = mutableListOf<YoloAnalysisOutcome>()
        val staleSub = checkNotNull(stale.controller.observePhysicalCentering({}, {}, {}, events::add))
        for (ms in 100L..500L step 50) stale.frame(ms)
        stale.ml.step(); stale.controller.configure(false, .5f); stale.vision.drain()
        assertTrue(events.isEmpty())
        staleSub.second.close(); stale.controller.close(); stale.ml.drain(); stale.vision.drain()
    }

    @Test fun `search receives actual frames without forwarding target loss to follow`() {
        val f = Fixture(); f.start(); f.acquire()
        var observedEmptyFrame = false
        var followCallbacks = 0
        val search = SearchRequest(0.0, 0.0)
        val sub = checkNotNull(f.controller.observePhysicalCentering({}, { signal ->
            if (signal?.kind == TrackingSampleKind.FRAME && signal.observation.trackId == null) observedEmptyFrame = true
            if (shouldFeedFollowAdapter(search, SearchStatus(SearchPhase.TRANSIT))) followCallbacks++
        }, {}))
        f.flows.last().lose = true
        f.frame(100)
        assertTrue(observedEmptyFrame)
        assertEquals(0, followCallbacks)
        assertTrue(shouldFeedFollowAdapter(search, SearchStatus(SearchPhase.HANDOFF)))
        assertTrue(shouldFeedFollowAdapter(null, null))
        sub.second.close(); f.controller.close(); f.ml.drain(); f.vision.drain()
    }

    @Test fun `ambiguous YOLO result revokes physical observation before another frame`() {
        val f = Fixture()
        f.start()
        f.acquire()
        val signals = mutableListOf<TrackingSignal?>()
        val subscription = checkNotNull(f.controller.observePhysicalCentering({}, { signals += it }, {}))
        for (ms in 100L..500L step 50) f.frame(ms)
        assertEquals(1, f.ml.size)
        f.detections = listOf(Detection("drone", .9f, NormalizedBox(.75f, .2f, .95f, .4f)))
        f.ml.step()
        assertNotNull(signals.last())
        f.vision.step()
        assertNull(signals.last())
        subscription.second.close()
        f.controller.close(); f.ml.drain(); f.vision.drain()
        assertTrue(f.snapshots.all { it.closes == 1 })
    }

    @Test fun `simulation observes tracking publications and source invalidation`() {
        val fixture = Fixture()
        fixture.start()
        fixture.acquire()
        val signals = mutableListOf<TrackingSignal?>()
        var invalidated = false
        val observation = checkNotNull(fixture.controller.observeSimulation(
            yolo = { error("Tracking mode must not publish YOLO signals to the simulator") },
            lk = { signals += it }, onInvalidated = { invalidated = true }))
        assertTrue(observation.first.tracking)
        fixture.frame(99)
        fixture.vision.drain()
        assertTrue(signals.any { it?.kind == TrackingSampleKind.FRAME })
        assertEquals(fixture.controller.state.value.tracking, signals.last())
        fixture.controller.newSource()
        assertTrue(invalidated)
        assertFalse(fixture.controller.withSimulationSource(observation.first) {})
        observation.second.close()
        fixture.controller.close()
    }

    @Test fun `simulation tracking subscription is cancelled by stop and mode change`() {
        val fixture = Fixture()
        fixture.start()
        fixture.acquire()
        var invalidated = false
        val observation = checkNotNull(fixture.controller.observeSimulation({}, {}, { invalidated = true }))
        fixture.controller.configure(false, .5f)
        assertTrue(invalidated)
        assertTrue(fixture.controller.setTrackingEnabled(false))
        assertFalse(fixture.controller.withSimulationSource(observation.first) {})
        observation.second.close()
        fixture.controller.close()
    }

    @Test fun `tracking pilot warms each run and records backend, ORT and LK separately`() {
        val file = kotlin.io.path.createTempFile("timeline-qnn-lk", ".ndjson").toFile()
        var clock = 1_000_000_000L
        val journal = MotionJournal(clock = { clock }, fileFactory = { file })
        val f = Fixture(journal = journal, experimentalTrackingYolo = true)
        try {
            f.htpSelected = true
            f.start()
            fun flushYolo() {
                f.ml.drain(); f.vision.drain()
                f.ml.drain(); f.vision.drain()
            }
            f.frame(0); flushYolo()
            assertEquals(1, f.warmups)
            assertEquals(0, f.calls)
            assertNull(f.controller.state.value.htpProfileNodeEvents)
            f.frame(100); flushYolo()
            assertEquals(1, f.calls)
            assertEquals(TrackingSampleKind.CORRECTION, f.controller.state.value.tracking!!.kind)
            f.controller.startDiagnostics { f.diagnostic.start(f.now) }
            val diagnostics = f.diagnostic.stop(f.diagnostic.currentToken()!!, f.now, false, null)!!
            assertEquals(ru.university.dronecv.diagnostics.YoloExecution.HTP, diagnostics.yoloExecution)

            clock = f.now
            f.controller.startRecording()
            for (ms in 133L..700L step 27L) { f.frame(ms); flushYolo() }
            clock = f.now
            journal.stop()
            journal.awaitFinished(file)
            val report = file.readText()
            assertTrue(report.contains("\"execution_provider\":\"QNNExecutionProvider\""))
            assertTrue(report.contains("\"cpu_ep_fallback_disabled\":true"))
            assertTrue(report.contains("\"ort_ms\":2.0"))
            assertTrue(Regex("\"track_updates\":[1-9][0-9]*").containsMatchIn(report))
            assertTrue(report.contains("\"updates_fps_session\":"))

            f.controller.configure(false, .5f)
            flushYolo()
            f.htpSelected = false
            f.controller.configure(true, .5f)
            f.vision.drain()
            f.frame(1000); flushYolo()
            assertEquals(2, f.warmups)
            f.frame(1100); flushYolo()
            assertTrue(f.controller.exportMetadata().contains("\"execution_provider\":\"CPU\""))
        } finally {
            journal.stop()
            journal.awaitFinished(file)
            f.controller.close()
            f.ml.drain(); f.vision.drain()
            file.delete()
        }
    }

    @Test fun `initialization refusal releases tracker and next request succeeds without a restart`() {
        for (why in listOf(TrackingFailure.INSUFFICIENT_POINTS, TrackingFailure.UNKNOWN)) {
            val f = Fixture(trackingCapacity = 1)
            val id = f.diagnostic.start(f.now)
            f.start()
            f.initializeFailure = why
            f.frame(0); f.ml.step(); f.vision.step(); f.ml.step(); f.vision.step()
            assertEquals(1, f.flows.single().closes)
            f.frame(50)
            f.initializeFailure = null
            f.frame(100); f.ml.step(); f.vision.step(); f.ml.step(); f.vision.step()
            assertNotNull(f.controller.state.value.tracking!!.box)
            val snapshot = f.diagnostic.stop(id, f.now, false, null)!!
            val operations = snapshot.tracking!!.operations!!
            assertEquals(2L, operations.counts[TrackingEventKind.INITIALIZATION_ATTEMPT])
            assertEquals(1L, operations.counts[TrackingEventKind.INITIALIZATION_FAILED])
            assertEquals(1L, operations.counts[TrackingEventKind.REPLAY_FAILED])
            assertEquals(mapOf(why to 1L), operations.failures[TrackingEventKind.REQUEST_REJECTED])
            assertEquals(1L, operations.counts[TrackingEventKind.CORRECTION_ACCEPTED])
            assertEquals(0L, operations.unfinishedRequests)
            val json = DiagnosticReport(0, "device", "15", 35, "test", "model", "sha", .5f, snapshot, emptyList()).toJson()
            assertTrue(json.contains("\"${why.name.lowercase()}\":1"))
            System.getenv("DRONE_TRACKING_OPERATIONS_FIXTURE")?.let { java.io.File(it).writeText(json) }
            f.controller.close(); f.ml.drain(); f.vision.drain()
            assertTrue(f.snapshots.all { it.closes == 1 })
            assertTrue(f.flows.all { it.closes == 1 })
        }
    }

    @Test fun `failure callback sees exception reason before recording finalization and next start recovers`() {
        for (initialize in listOf(false, true)) {
            val f = Fixture()
            val id = f.diagnostic.start(f.now)
            var result: ru.university.dronecv.diagnostics.DiagnosticFrameSnapshot? = null
            f.onFailure = { result = f.diagnostic.stop(id, f.now, true, "failure") }
            f.start()
            f.inferenceError = !initialize
            f.initializeThrows = initialize
            f.frame(0); f.ml.drain(); f.vision.drain()
            if (initialize) { f.ml.drain(); f.vision.drain() }
            val operations = result!!.tracking!!.operations!!
            assertEquals(mapOf(TrackingFailure.PROCESSING_EXCEPTION to 1L),
                operations.failures[TrackingEventKind.REQUEST_REJECTED])
            assertEquals(0L, operations.unfinishedRequests)
            assertTrue(f.snapshots.all { it.closes == 1 })
            assertTrue(f.flows.all { it.closes == 1 })
            f.inferenceError = false; f.initializeThrows = false
            f.start(); f.frame(100); f.ml.drain(); f.vision.drain(); f.ml.drain(); f.vision.drain()
            assertNotNull(f.controller.state.value.tracking!!.box)
            f.controller.close(); f.ml.drain(); f.vision.drain()
        }
    }

    @Test fun `dispatch rejection is terminal before failure snapshot and next start recovers`() {
        for (replay in listOf(false, true)) {
            val f = Fixture()
            val id = f.diagnostic.start(f.now)
            var result: ru.university.dronecv.diagnostics.DiagnosticFrameSnapshot? = null
            var next = 0L
            var failures = 0
            f.onFailure = {
                failures++
                result = f.diagnostic.stop(id, f.now, true, "injected executor rejection")
                next = f.diagnostic.start(f.now)
            }
            f.start()
            if (!replay) f.ml.rejectNext = true
            f.frame(0)
            if (replay) {
                f.ml.step()
                f.ml.rejectNext = true
                f.vision.step()
            }
            val snapshot = checkNotNull(result)
            val operations = snapshot.tracking!!.operations!!
            assertEquals(1L, operations.counts[TrackingEventKind.REQUEST_STARTED])
            assertEquals(if (replay) 1L else 0L, operations.counts[TrackingEventKind.REPLAY_PLANNED] ?: 0L)
            assertEquals(1L, operations.counts[TrackingEventKind.REQUEST_REJECTED] ?: 0L)
            assertEquals(mapOf((if (replay) TrackingFailure.PROCESSING_EXCEPTION else TrackingFailure.CANCELLED) to 1L),
                operations.failures[TrackingEventKind.REQUEST_REJECTED])
            assertEquals(0L, operations.unfinishedRequests)
            assertEquals(if (replay) 1L else 0L, operations.unknownReplayDetails)
            for (kind in listOf(TrackingEventKind.CORRECTION_ACCEPTED, TrackingEventKind.INITIALIZATION_ATTEMPT,
                TrackingEventKind.INITIALIZATION_SUCCEEDED, TrackingEventKind.INITIALIZATION_FAILED,
                TrackingEventKind.REPLAY_SUCCEEDED, TrackingEventKind.REPLAY_FAILED)) {
                assertEquals(kind.name, 0L, operations.counts[kind] ?: 0L)
            }
            assertEquals(LivePhase.ERROR, f.controller.state.value.phase)
            f.ml.drain(); f.vision.drain()
            assertEquals(1, failures)
            assertTrue(f.snapshots.all { it.closes == 1 })
            assertTrue(f.flows.isEmpty())
            assertNull(f.diagnostic.stop(next, f.now, false, null)!!.tracking)
            println("REJECTION_REPORT_FIXTURE=" +
                DiagnosticReport(0, "test", "test", 35, "test", "model", "sha", .5f, snapshot, emptyList()).toJson())
            val recovered = f.diagnostic.start(f.now)
            f.start(); f.frame(100); f.ml.drain(); f.vision.drain(); f.ml.drain(); f.vision.drain()
            assertNotNull(f.controller.state.value.tracking!!.box)
            val recovery = f.diagnostic.stop(recovered, f.now, false, null)!!.tracking!!.operations!!
            assertEquals(1L, recovery.counts[TrackingEventKind.CORRECTION_ACCEPTED])
            assertNull(recovery.counts[TrackingEventKind.REQUEST_REJECTED])
            assertEquals(0L, recovery.unfinishedRequests)
            f.controller.close(); f.ml.drain(); f.vision.drain()
            assertTrue(f.snapshots.all { it.closes == 1 })
            assertTrue(f.flows.all { it.closes == 1 })
            assertEquals(2, f.backendCloses)
        }
    }

    @Test fun `late recording and old callbacks cannot invent operations in the new recording`() {
        val f = Fixture()
        f.start(); f.frame(0); f.ml.step(); f.vision.step(); f.ml.step()
        val id = f.diagnostic.start(f.now)
        f.vision.step(); f.frame(33)
        val first = f.diagnostic.stop(id, f.now, false, null)!!.tracking!!
        assertTrue(first.operations!!.counts.isEmpty())
        assertEquals(0L, first.lossEvents)
        val previous = f.diagnostic.start(f.now)
        f.frame(533); f.ml.step(); f.vision.step(); f.ml.step()
        f.diagnostic.stop(previous, f.now, false, null)
        val next = f.diagnostic.start(f.now)
        f.controller.configure(false, .5f); f.start()
        f.frame(566)
        f.ml.drain(); f.vision.drain(); f.ml.drain(); f.vision.drain()
        val operations = f.diagnostic.stop(next, f.now, false, null)!!.tracking!!.operations!!
        assertEquals(1L, operations.counts[TrackingEventKind.REQUEST_STARTED])
        assertEquals(1L, operations.counts[TrackingEventKind.CORRECTION_ACCEPTED])
        assertNull(operations.counts[TrackingEventKind.REQUEST_REJECTED])
        f.controller.close(); f.ml.drain(); f.vision.drain()
    }

    @Test fun `frame gap has one loss and reacquisition continues after history reset`() {
        val f = Fixture(trackingCapacity = 1)
        val id = f.diagnostic.start(f.now)
        f.start(); f.acquire()
        f.frame(300); f.ml.step(); f.vision.step(); f.ml.step(); f.vision.step()
        f.frame(333); f.frame(366)
        val operations = f.diagnostic.stop(id, f.now, false, null)!!.tracking!!.operations!!
        assertEquals(mapOf(TrackingFailure.FRAME_GAP to 1L), operations.failures[TrackingEventKind.TRACK_LOST])
        assertEquals(2L, operations.counts[TrackingEventKind.CORRECTION_ACCEPTED])
        assertEquals(1, f.flows.first().closes)
        assertNotNull(f.controller.state.value.tracking!!.box)
        f.controller.close(); f.ml.drain(); f.vision.drain()
    }

    @Test fun `unfinished replay details stay unknown and old completions cannot enter new recording`() {
        for (exception in listOf(false, true)) {
            val f = Fixture()
            val first = f.diagnostic.start(f.now)
            f.start(); f.frame(0); f.ml.step(); f.vision.step()
            val stopped = f.diagnostic.stop(first, f.now, false, null)!!.tracking!!.operations!!
            assertEquals(1L, stopped.unfinishedRequests)
            assertEquals(1L, stopped.unknownReplayDetails)
            assertNull(stopped.counts[TrackingEventKind.INITIALIZATION_ATTEMPT])
            f.initializeThrows = exception
            val second = f.diagnostic.start(f.now)
            f.ml.drain(); f.vision.drain()
            val next = f.diagnostic.stop(second, f.now, exception, null)!!
            assertNull(next.tracking)
            f.controller.close(); f.ml.drain(); f.vision.drain()
            assertTrue(f.flows.all { it.closes == 1 })
            assertTrue(f.snapshots.all { it.closes == 1 })
        }
    }

    @Test fun `replay quality refusal releases resources and next request succeeds`() {
        val f = Fixture(trackingCapacity = 1)
        val id = f.diagnostic.start(f.now)
        f.start(); f.frame(0); f.ml.step()
        f.frame(33); f.vision.step()
        f.replayLoses = true
        f.ml.step(); f.vision.step()
        assertEquals(1, f.flows.single().closes)
        f.replayLoses = false
        f.frame(100); f.ml.step(); f.vision.step(); f.ml.step(); f.vision.step()
        assertNotNull(f.controller.state.value.tracking!!.box)
        val operations = f.diagnostic.stop(id, f.now, false, null)!!.tracking!!.operations!!
        assertEquals(mapOf(TrackingFailure.REPLAY_QUALITY to 1L), operations.failures[TrackingEventKind.REQUEST_REJECTED])
        assertNull(operations.counts[TrackingEventKind.TRACK_LOST])
        assertEquals(2L, operations.counts[TrackingEventKind.INITIALIZATION_ATTEMPT])
        assertEquals(1L, operations.counts[TrackingEventKind.CORRECTION_ACCEPTED])
        f.controller.close(); f.ml.drain(); f.vision.drain()
        assertTrue(f.flows.all { it.closes == 1 })
        assertTrue(f.snapshots.all { it.closes == 1 })
    }

    @Test fun `LK and correction include preparation in state publication timing`() {
        val f = Fixture()
        f.start()
        f.controller.beforePublication = { f.now += 7_000_000L }
        f.frame(0)
        val first = f.controller.state.value.tracking!!
        assertEquals(7.0, first.analyzerToSignalMs!!, 0.0)
        assertEquals(1_000_000_000L, first.resultReadyNs)
        f.ml.step()
        f.vision.step()
        f.ml.step()
        f.vision.step()
        val correction = f.controller.state.value.tracking!!
        assertEquals(TrackingSampleKind.CORRECTION, correction.kind)
        assertTrue(correction.dispatchNs > first.dispatchNs)
        assertEquals(7_000_000L, correction.dispatchNs - correction.resultReadyNs!!)
        assertEquals(first.observation.stamp, correction.observation.stamp)
        f.controller.close(); f.vision.drain(); f.ml.drain()
    }

    @Test fun `independent timeline channels serialize only for receivers and preserve late snapshots`() {
        for (diagnosticOn in listOf(false, true)) for (motionOn in listOf(false, true)) {
            val file = kotlin.io.path.createTempFile("diagnostic-channels", ".ndjson").toFile()
            lateinit var f: Fixture
            val journal = MotionJournal(clock = { f.now }, fileFactory = { file })
            f = Fixture(trackingCapacity = 1, journal = journal)
            val serialized = java.util.concurrent.ConcurrentLinkedQueue<String>()
            f.controller.beforeDiagnosticSerialization = { serialized.add(it) }
            var trackingSerializations = 0
            f.diagnostic.beforeTrackingSerialization = { trackingSerializations++ }
            val pending = mutableListOf<Pair<String, () -> String>>()
            f.start()
            f.acquire() // Latest observation exists before either recording starts.
            val original = f.controller.state.value.tracking!!
            f.now = 1_090_000_000L // Recording begins after the last observation, before the next frame.
            assertTrue(serialized.isEmpty())
            if (diagnosticOn) f.controller.startDiagnostics {
                f.diagnostic.start(f.now)
                f.diagnostic.timeline = { type, data, _ -> pending += type to data }
            }
            if (motionOn) f.controller.startRecording()
            f.frame(100)
            val stamp = FrameStamp(f.now - 500_000_000L, CaptureTimebase.ELAPSED_REALTIME, f.now)
            assertNull(f.controller.beginFrame(f.sources, stamp))
            f.frame(130)
            val snapshot = f.diagnostic.currentToken()?.let { f.diagnostic.stop(it, f.now, false, null) }
            f.diagnostic.timeline = null
            journal.stop()
            if (motionOn) journal.awaitFinished(file)
            val diagnosticEvents = pending.map { it.first to it.second() }
            assertEquals(if (diagnosticOn) 2 else 0, trackingSerializations)
            if (!diagnosticOn && !motionOn) assertTrue(serialized.isEmpty())
            val motionStates = if (motionOn) file.readLines().filter { it.contains("\"type\":\"state\"") } else emptyList()
            val diagnosticStates = diagnosticEvents.filter { it.first == "state" }.map { it.second }
            for (states in listOf(diagnosticStates, motionStates).filter { it.isNotEmpty() }) {
                assertEquals(3, states.size)
                assertTrue(states.first().contains("\"reason\":\"initial_snapshot\""))
                assertTrue(states.first().contains("\"publication_ns\":\"1090000000\""))
                assertTrue(states.first().contains("\"capture_ns\":\"${original.observation.stamp.captureNs}\""))
                assertTrue(states.first().contains("\"analyzer_entry_ns\":\"${original.observation.stamp.analyzerEntryNs}\""))
                assertTrue(states.first().contains("\"last_yolo_capture_ns\":\"995000000\""))
                assertTrue(states.first().contains("\"last_yolo_accepted_ns\":\"1066000000\""))
                assertTrue(states.first().contains("\"frame_id\":\"3\""))
                assertTrue(states.first().contains("\"generation\":\"1\""))
                assertTrue(states.first().contains("\"source_id\":\"${f.sources}\""))
                assertTrue(states.first().contains("\"box\":[0.22,"))
                assertTrue(states.last().contains("\"frame_id\":\"5\""))
            }
            if (diagnosticOn) {
                assertEquals(listOf("metadata", "state", "state", "tracking", "discard", "state", "tracking"), diagnosticEvents.map { it.first })
                assertEquals(2L, snapshot!!.tracking!!.observedFrames)
                assertEquals(2L, snapshot.tracking!!.trackUpdates)
                assertEquals(1, snapshot.tracking!!.samples.size)
                assertEquals(1L, snapshot.tracking!!.unstoredSamples)
                assertEquals(1L, snapshot.staleFramesDiscarded)
            } else assertTrue(diagnosticEvents.isEmpty())
            if (motionOn) assertEquals(1, file.readLines().count { it.contains("\"type\":\"discard\"") })
            f.controller.close(); f.ml.drain(); f.vision.drain()
            assertTrue(f.snapshots.all { it.closes == 1 })
            file.delete()
        }
    }

    @Test fun `tracking statistics without timeline do not serialize and retain bounded samples`() {
        val f = Fixture(trackingCapacity = 1)
        var calls = 0
        f.diagnostic.beforeTrackingSerialization = { calls++ }
        val id = f.diagnostic.start(f.now)
        f.start(); f.acquire(); f.frame(100)
        val snapshot = f.diagnostic.stop(id, f.now, false, null)!!.tracking!!
        assertEquals(0, calls)
        assertEquals(4L, snapshot.observedFrames)
        assertEquals(1L, snapshot.corrections)
        assertEquals(1, snapshot.samples.size)
        assertEquals(4L, snapshot.unstoredSamples)
        assertEquals(1L, snapshot.operations!!.counts[TrackingEventKind.INITIALIZATION_ATTEMPT])
        assertEquals(1L, snapshot.operations!!.counts[TrackingEventKind.REPLAY_SUCCEEDED])
        assertEquals(1L, snapshot.operations!!.counts[TrackingEventKind.CORRECTION_ACCEPTED])
        f.controller.close(); f.ml.drain(); f.vision.drain()
    }

    @OptIn(ExperimentalCoroutinesApi::class)
    @Test fun `live tracking and lifecycle write dry run to the diagnostic timeline off the publisher`() = runTest {
        val file = kotlin.io.path.createTempFile("live-dry-run", ".ndjson").toFile()
        val f = Fixture()
        f.start()
        f.acquire()
        var decisionClockReads = 0
        val writer = TimelineWriter(file, { f.now })
        val journal = checkNotNull(DryRunJournal.open(true, writer, { decisionClockReads++; f.now },
            config = CenteringConfig(deadZoneWidthPx = 20.0), dispatcher = StandardTestDispatcher(testScheduler)))
        f.controller.startDiagnostics {
            f.diagnostic.start(f.now)
            writer.record("header", """{"start_ns":"${f.now}","clock":"elapsed_realtime_ns"}""", f.now)
            f.diagnostic.timeline = { type, data, time -> writer.record(type, data, time) }
            f.diagnostic.dryRun = journal
        }
        assertEquals(0, decisionClockReads)
        testScheduler.runCurrent()
        assertTrue(decisionClockReads > 0)

        val oldSource = f.sources
        f.controller.expire(f.controller.state.value.revision)
        assertNull(f.controller.state.value.tracking)
        testScheduler.runCurrent()
        f.frame(99)
        assertNotNull(f.controller.state.value.tracking?.box)
        testScheduler.runCurrent()

        f.start()
        assertNull(f.controller.beginFrame(oldSource, FrameStamp(f.now, CaptureTimebase.ELAPSED_REALTIME, f.now)))
        f.controller.configure(false, .5f, "activity_paused")
        f.diagnostic.dryRun = null
        journal.finish { stopNs -> writer.finish(stopNs, true, "Activity paused") }
        testScheduler.runCurrent()
        writer.awaitFinished()
        assertNull(writer.integrityIssue())
        val records = file.readLines().filter { it.contains("\"type\":\"dry_run\"") }
        file.delete()
        assertEquals(listOf("WAITING_FOR_BOX", "TARGET_OFFSET", "TRACKING_CLEARED", "TARGET_OFFSET",
            "SOURCE_CHANGED", "WAITING_FOR_BOX", "CAMERA_PAUSED"),
            records.map { it.substringAfter("\"reason\":\"").substringBefore('"') })
        assertTrue(records[1].contains("\"source_id\":\"$oldSource\",\"frame_id\":\"3\""))
        assertTrue(records[3].contains("\"source_id\":\"$oldSource\",\"frame_id\":\"4\""))
        assertTrue(records.last().contains("\"source_id\":\"${f.sources}\",\"frame_id\":null"))
    }

    @Test fun `diagnostics without opt in records tracking without dry run events`() {
        val file = kotlin.io.path.createTempFile("live-dry-run-disabled", ".ndjson").toFile()
        val f = Fixture()
        f.start()
        val writer = TimelineWriter(file, { f.now })
        f.controller.startDiagnostics {
            f.diagnostic.start(f.now)
            writer.record("header", """{"start_ns":"${f.now}","clock":"elapsed_realtime_ns"}""", f.now)
            f.diagnostic.timeline = { type, data, time -> writer.record(type, data, time) }
        }
        f.acquire()
        f.controller.expire(f.controller.state.value.revision)
        f.controller.configure(false, .5f)
        writer.finish(f.now, false, null)
        writer.awaitFinished()
        val rows = file.readLines()
        file.delete()

        assertTrue(rows.any { it.contains("\"type\":\"tracking\"") })
        assertFalse(rows.any { it.contains("\"type\":\"dry_run\"") })
    }

    @Test fun `exported delayed correction keeps detector and coordinate frame times separate`() {
        val file = kotlin.io.path.createTempFile("timeline-correction", ".ndjson").toFile()
        var clock = 1_000_000_000L
        val journal = MotionJournal(clock = { clock }, fileFactory = { file })
        val f = Fixture(journal = journal)
        f.start()
        f.controller.startRecording()
        f.acquire()
        clock = f.now
        journal.stop()
        journal.awaitFinished(file)
        val correction = file.readLines().first { it.contains("\"result_source\":\"correction\"") }
        assertTrue(correction.contains("\"frame_id\":\"3\""))
        assertTrue(correction.contains("\"detector_frame_id\":\"1\""))
        assertTrue(correction.contains("\"last_yolo_frame_id\":\"1\""))
        assertTrue(correction.contains("\"capture_ns\":\"1061000000\""))
        assertTrue(correction.contains("\"last_yolo_capture_ns\":\"995000000\""))
        assertTrue(correction.contains("\"last_yolo_accepted_ns\":\"1066000000\""))
        System.getenv("DRONE_CORRECTION_FIXTURE")?.let { file.copyTo(java.io.File(it), overwrite = true) }
        file.delete()
    }

    @Test fun `new camera frames publish during a queued detector call and export distinct metrics`() {
        val f = Fixture()
        val id = f.diagnostic.start(f.now)
        f.start()
        f.acquire()
        for (ms in 100L..500L step 50) f.frame(ms)
        assertEquals(1, f.ml.size)
        for (ms in 530L..620L step 30) assertEquals(1, f.frame(ms, known = ms != 620L).closes)
        val state = f.controller.state.value
        assertEquals(1, f.calls)
        assertEquals(1, f.ml.size)
        assertEquals(TrackingSampleKind.FRAME, state.tracking!!.kind)
        assertTrue(state.tracking!!.center!!.x > 32.0)
        assertNull(state.tracking!!.captureToSignalMs)
        assertEquals("unsynchronized_camera_clock", state.tracking!!.timingIssue)
        assertNull(f.controller.signals.value)
        f.flows.single().lose = true
        f.frame(650)
        assertEquals(VisualPhase.LOST, f.controller.state.value.tracking!!.observation.phase)
        assertNull(f.controller.state.value.tracking!!.center)
        val snapshot = f.diagnostic.stop(id, f.now, false, null)!!
        assertEquals(1L, snapshot.completedFrames)
        assertEquals(1, snapshot.frames.single().detectionCount)
        assertNull(snapshot.frames.single().targetSignal)
        val tracking = snapshot.tracking!!
        assertEquals(17L, tracking.observedFrames)
        assertEquals(13L, tracking.trackUpdates)
        assertEquals(1L, tracking.corrections)
        assertEquals(1L, tracking.lossEvents)
        println("TRACKING_REPORT_FIXTURE=" +
            DiagnosticReport(0, "test", "test", 35, "test", "model", "sha", .5f, snapshot, emptyList()).toJson())
        f.controller.close()
        f.ml.drain()
        f.vision.drain()
        assertTrue(f.snapshots.all { it.closes == 1 })
    }

    @Test fun `stop and rebind discard a replay already queued for vision and release it`() {
        val f = Fixture()
        f.start()
        f.frame(0)
        f.ml.step()
        f.vision.step()
        f.ml.step()
        assertEquals(1, f.vision.size)
        f.controller.configure(false, .5f)
        assertNull(f.controller.state.value.tracking)
        f.start() // Drains stale correction and reset callbacks for both generations.
        assertNull(f.controller.state.value.tracking)
        assertEquals(1, f.flows.single().closes)
        f.frame(33)
        f.ml.drain()
        f.vision.drain()
        f.ml.drain()
        f.vision.drain()
        assertEquals(f.sources, f.controller.state.value.tracking!!.observation.key.source)
        assertEquals(2, f.calls)
        assertEquals(1, f.backendCloses)
        f.controller.close()
        f.ml.drain()
        f.vision.drain()
        assertTrue(f.flows.all { it.closes == 1 })
    }

    @Test fun `backend error clears tracking and start can reserve a new detector job`() {
        val f = Fixture()
        f.start()
        val snap = f.frame(0)
        f.inferenceError = true
        f.ml.drain()
        f.vision.drain()
        assertEquals(1, snap.closes)
        assertEquals(LivePhase.ERROR, f.controller.state.value.phase)
        assertNull(f.controller.state.value.tracking)
        f.start()
        f.inferenceError = false
        f.frame(33)
        f.ml.drain()
        f.vision.drain()
        assertEquals(2, f.calls)
        assertEquals(LivePhase.RUNNING, f.controller.state.value.phase)
    }

    @Test fun `expiry uses confirmation deadline and an old revision cannot clear a newer track`() {
        val f = Fixture()
        f.start()
        f.acquire()
        assertEquals(f.now + 250_000_000L, f.controller.state.value.tracking!!.displayUntilNs)
        for (ms in 100L..900L step 50) f.frame(ms)
        f.frame(940)
        val previous = f.controller.state.value
        // The initial YOLO capture was 5 ms before the first analyzer entry.
        assertEquals(1_995_000_000L, previous.tracking!!.displayUntilNs)
        f.frame(950)
        val latest = f.controller.state.value
        assertEquals(previous.tracking!!.displayUntilNs, latest.tracking!!.displayUntilNs)
        f.now = latest.tracking!!.displayUntilNs
        f.controller.expire(previous.revision)
        assertSame(latest.tracking, f.controller.state.value.tracking)
        f.controller.expire(latest.revision)
        assertNull(f.controller.state.value.tracking)
        assertNotNull(f.controller.state.value.result)
        f.controller.close()
        f.ml.drain()
        f.vision.drain()
    }

    @Test fun `expired confirmation cannot publish coordinates after slow LK update`() {
        val f = Fixture()
        f.start()
        f.acquire()
        for (ms in 100L..950L step 50) f.frame(ms)
        f.flows.single().onUpdate = { f.now += 25_000_000 }
        f.frame(980)
        assertNull(f.controller.state.value.tracking)
        f.frame(1020)
        assertEquals(ClassConfirmation.EXPIRED, f.controller.state.value.tracking!!.observation.classification)
        assertNull(f.controller.state.value.tracking!!.center)
        f.controller.close()
        f.ml.drain()
        f.vision.drain()
    }

    @Test fun `stop isolates exceptions from native tracker release`() {
        val f = Fixture()
        f.start()
        f.acquire()
        f.flows.single().closeFails = true
        f.controller.configure(false, .5f)
        f.vision.drain()
        assertEquals(LivePhase.STOPPED, f.controller.state.value.phase)
        assertNull(f.controller.state.value.tracking)
        f.start()
        assertEquals(LivePhase.STARTING, f.controller.state.value.phase)
    }

    @Test fun `signal scales LK geometry to full upright crop without rotating again`() {
        val f = Fixture()
        f.start()
        f.acquire()
        val signal = f.controller.state.value.tracking!!.copy(width = 200, height = 300)
        assertEquals(64.0, signal.center!!.x, 0.0001)
        assertEquals(90.0, signal.center!!.y, 0.0001)
        assertEquals(40.0, signal.box!!.width, 0.0001)
        assertEquals(60.0, signal.box!!.height, 0.0001)
    }

    @Test fun `truncation keeps update counters and stale recording tokens cannot append`() {
        val f = Fixture(trackingCapacity = 1)
        val id = f.diagnostic.start(f.now)
        f.start()
        f.acquire()
        f.frame(100)
        val snapshot = f.diagnostic.stop(id, f.now, false, null)!!.tracking!!
        assertEquals(4L, snapshot.observedFrames)
        assertEquals(1L, snapshot.trackUpdates)
        assertEquals(1L, snapshot.corrections)
        assertEquals(4L, snapshot.unstoredSamples)
        val next = f.diagnostic.start(f.now)
        f.diagnostic.tracking(id, f.now, f.controller.state.value.tracking!!)
        assertNull(f.diagnostic.stop(next, f.now, false, null)!!.tracking)
    }
}
