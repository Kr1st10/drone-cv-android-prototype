package ru.university.dronecv.diagnostics

import android.app.Application
import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.util.concurrent.Executor
import java.io.ByteArrayOutputStream
import org.json.JSONObject
import ru.university.dronecv.journals.JournalArchives
import ru.university.dronecv.journals.JournalKind
import ru.university.dronecv.journals.JournalState
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import ru.university.dronecv.camera.CaptureTimebase
import ru.university.dronecv.camera.FrameStamp
import ru.university.dronecv.camera.LiveBackend
import ru.university.dronecv.camera.LiveController
import ru.university.dronecv.camera.LiveInference
import ru.university.dronecv.camera.LiveFrameCapture
import ru.university.dronecv.camera.LivePhase
import ru.university.dronecv.camera.LiveTracking
import ru.university.dronecv.camera.PreparedLiveFrame
import ru.university.dronecv.detection.Detection
import ru.university.dronecv.detection.NormalizedBox
import ru.university.dronecv.tracking.GrayFrame
import ru.university.dronecv.tracking.TrackBox
import ru.university.dronecv.tracking.TrackEstimate
import ru.university.dronecv.tracking.TrackQuality
import ru.university.dronecv.tracking.TrackingSession
import ru.university.dronecv.tracking.VisualPhase
import ru.university.dronecv.tracking.VisualTracker

@RunWith(AndroidJUnit4::class)
class SimulationModeBInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as Application

    @Test fun bRunsFromControllerThroughViewModelToSimulatedStepAndCenter() {
        val fixture = Fixture()
        val model = CenteringSimulationViewModel(app, CenteringSimulationScenario(stepDelayMs = 80))
        try {
            start(fixture, model)
            until {
                onMain {
                    if (model.ui.value.completedSteps == 0 && model.ui.value.running) fixture.publish()
                }
                model.ui.value.completedSteps == 1 || !model.ui.value.running
            }
            assertEquals(1, model.ui.value.completedSteps)
            onMain { fixture.centerX = 50.0 }
            until {
                onMain { if (model.ui.value.running) fixture.publish() }
                model.ui.value.phase == CenteringSimulationPhase.FINISHED
            }
            assertEquals(CenteringStop.CENTERED, model.ui.value.reason)
            assertEquals(1, model.ui.value.completedSteps)
        } finally {
            onMain { model.stop(); fixture.controller.close() }
        }
    }

    @Test fun bStopsForPublishedLossEvenIfTrackReturnsDuringStep() {
        val fixture = Fixture()
        val archive = JournalArchives.get(app)
        val existing = archive.inventory().entries.map { it.id }.toSet()
        val model = CenteringSimulationViewModel(app, CenteringSimulationScenario(stepDelayMs = 2_000, stepTimeoutMs = 4_000, stepLimit = 2))
        try {
            start(fixture, model)
            until {
                onMain {
                    if (model.ui.value.phase == CenteringSimulationPhase.WAITING_FRAME && model.ui.value.completedSteps == 0) {
                        fixture.publish()
                    }
                }
                model.ui.value.phase == CenteringSimulationPhase.STEPPING
            }

            val stepObservedNs = SystemClock.elapsedRealtimeNanos()
            onMain {
                fixture.visible = false
                fixture.publish()
                assertEquals(VisualPhase.LOST, fixture.controller.state.value.tracking?.observation?.phase)
            }
            Thread.sleep(180)
            onMain { fixture.visible = true }
            until {
                onMain { fixture.publish() }
                fixture.controller.state.value.tracking?.observation?.phase == VisualPhase.TRACKING
            }
            assertEquals(fixture.source, fixture.controller.state.value.tracking?.observation?.key?.source)
            assertTrue("The track must return within the first step's 2 s delay",
                SystemClock.elapsedRealtimeNanos() - stepObservedNs < 1_500_000_000L)
            assertEquals(0, model.ui.value.completedSteps)

            until {
                onMain { if (model.ui.value.running) fixture.publish() }
                model.ui.value.phase == CenteringSimulationPhase.FINISHED
            }
            assertEquals(CenteringStop.TARGET_LOST, model.ui.value.reason)
            assertTrue(model.ui.value.completedSteps <= 1)
            until { archive.inventory().entries.any { it.id !in existing && it.kind == JournalKind.DIAGNOSTIC && it.state == JournalState.COMPLETE } }
            val entry = archive.inventory().entries.single { it.id !in existing && it.kind == JournalKind.DIAGNOSTIC }
            val output = ByteArrayOutputStream()
            archive.selectExport(entry.id).use { it.copy(openOutput = { output }) }
            val rows = output.toString(Charsets.UTF_8.name()).lineSequence().filter(String::isNotBlank).map(::JSONObject).toList()
            val events = rows.filter { it.getString("type") == "centering_simulation" }.map { it.getJSONObject("data") }
            assertEquals(1, events.count { it.getString("kind") == "step_requested" })
            assertEquals("target_lost", events.last().getString("reason"))
            assertEquals("target_lost", rows.last().getJSONObject("data").getString("reason"))
        } finally {
            onMain { model.stop(); fixture.controller.close() }
        }
    }

    private fun start(fixture: Fixture, model: CenteringSimulationViewModel) {
        onMain {
            fixture.source = fixture.controller.newSource()
            check(fixture.controller.setTrackingEnabled(true))
            fixture.controller.configure(true, .5f)
        }
        until {
            onMain { fixture.publish() }
            fixture.controller.state.value.phase == LivePhase.RUNNING &&
                fixture.controller.state.value.tracking?.observation?.phase == VisualPhase.TRACKING
        }
        onMain { model.start(fixture.controller) }
    }

    private fun onMain(action: () -> Unit) = instrumentation.runOnMainSync { action() }

    private fun until(condition: () -> Boolean) {
        val expires = SystemClock.elapsedRealtime() + 7000
        do {
            if (condition()) return
            Thread.sleep(24)
        } while (SystemClock.elapsedRealtime() < expires)
        check(condition()) { "Timed out waiting for the simulator or tracker" }
    }

    private class Frame : AutoCloseable {
        override fun close() = Unit
    }

    private class Fixture {
        var visible = true
        var centerX = 75.0
        var source = 0L
        private val serial = Executor { it.run() }
        private val tracker = TrackingSession({
            object : VisualTracker {
                override fun initialize(frame: GrayFrame, box: TrackBox): TrackEstimate = estimate(box)
                override fun update(frame: GrayFrame): TrackEstimate? = if (visible) estimate(box()) else null
                override fun close() = Unit
            }
        })
        private val backend = object : LiveBackend<Frame> {
            override fun infer(frame: Frame, confidence: Float): LiveInference {
                val detections = if (visible) listOf(Detection("drone", .95f,
                    NormalizedBox(((centerX - 12) / 100).toFloat(), .3f, ((centerX + 12) / 100).toFloat(), .6f))) else emptyList()
                return LiveInference(detections, width = 100, height = 100, inferenceMs = 1.0)
            }
            override fun close() = Unit
        }
        val controller = LiveController(backend, serial, eventTime = SystemClock::elapsedRealtimeNanos,
            tracking = LiveTracking(serial, tracker) { _, key, stamp ->
                GrayFrame.copyOf(key, stamp, 100, 100, ByteArray(10000))
            })

        private val capture = LiveFrameCapture<Frame, Frame>(controller) { PreparedLiveFrame(Frame(), 0.0) }

        fun publish() {
            val now = SystemClock.elapsedRealtimeNanos()
            capture.analyze(Frame(), source, FrameStamp(now - 500_000L, CaptureTimebase.ELAPSED_REALTIME, now))
        }

        private fun box() = TrackBox(centerX - 12, 30.0, centerX + 12, 60.0)
        private fun estimate(box: TrackBox) = TrackEstimate(box, TrackQuality(8, 8, 0.1, 0.9))
    }
}
