package ru.university.dronecv.diagnostics

import android.os.SystemClock
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import ru.university.dronecv.timeline.TimelineWriter
import java.util.concurrent.Executor
import kotlinx.coroutines.async
import kotlinx.coroutines.delay
import kotlinx.coroutines.runBlocking
import org.json.JSONObject
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.university.dronecv.camera.*
import ru.university.dronecv.detection.Detection
import ru.university.dronecv.detection.NormalizedBox
import ru.university.dronecv.tracking.*

@RunWith(AndroidJUnit4::class)
class TurnFramingInstrumentedTest {
    internal class Frame : AutoCloseable { override fun close() = Unit }
    internal class QueuedExecutor : Executor {
        private val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.addLast(command) }
        fun drain() { while (tasks.isNotEmpty()) tasks.removeFirst().run() }
    }
    internal class Fixture(delayedMl: Boolean = false, yoloPeriodNs: Long = 500_000_000L) {
        var visible = true
        var center = 75.0
        @Volatile var now = SystemClock.elapsedRealtimeNanos()
        private val executor = Executor { it.run() }
        val ml = QueuedExecutor()
        val diagnostics = DiagnosticFrames()
        private fun estimate(box: TrackBox) = TrackEstimate(box, TrackQuality(8, 8, .1, .9))
        private val tracker = TrackingSession({ object : VisualTracker {
            override fun initialize(frame: GrayFrame, box: TrackBox) = estimate(box)
            override fun update(frame: GrayFrame) = if (visible) estimate(TrackBox(center - 12, 30.0, center + 12, 60.0)) else null
            override fun close() = Unit
        } }, yoloPeriodNs = yoloPeriodNs)
        private val backend = object : LiveBackend<Frame> {
            override fun infer(frame: Frame, confidence: Float) = LiveInference(
                if (visible) listOf(Detection("drone", .95f, NormalizedBox(((center - 12) / 100).toFloat(), .3f, ((center + 12) / 100).toFloat(), .6f))) else emptyList(),
                width = 100, height = 100, inferenceMs = 1.0)
            override fun close() = Unit
        }
        val controller = LiveController(backend, if (delayedMl) ml else executor, diagnostics, eventTime = { now }, tracking = LiveTracking(executor, tracker) { _, key, stamp ->
            GrayFrame.copyOf(key, stamp, 100, 100, ByteArray(10000))
        })
        private val capture = LiveFrameCapture<Frame, Frame>(controller) { PreparedLiveFrame(Frame(), 0.0) }
        val source = controller.newSource()
        init { check(controller.setTrackingEnabled(true)); controller.configure(true, .5f); publish(); if (delayedMl) ml.drain() }
        fun publish(exposure: Long = now) {
            capture.analyze(Frame(), source, FrameStamp(exposure, CaptureTimebase.ELAPSED_REALTIME, now))
        }
        fun tick(ns: Long = 10_000_000) { now += ns }
    }

    @Test fun pairsOnlyAfterMeasuredYawAndWritesOriginalRecording() = runBlocking {
        val f = Fixture()
        val frames = DiagnosticFrames()
        val file = java.io.File.createTempFile("framing", ".ndjson", InstrumentationRegistry.getInstrumentation().targetContext.cacheDir)
        val writer = TimelineWriter(file, { f.now })
        frames.timeline = { type, payload, time -> writer.record(type, payload, time); Unit }
        frames.start(f.now)
        val framing = TurnFraming(frames) { f.now }.also { it.attach(f.controller) }
        val measured = f.now + 10_000_000
        f.tick(); f.center = 80.0; f.publish(measured)
        val result = async { framing.finish(2.7, measured) }
        delay(50)
        assertFalse(result.isCompleted)
        f.tick(); f.center = 85.0; f.publish()
        val value = result.await()
        assertEquals(25.0, value.before!!, .01)
        assertEquals(35.0, value.after!!, .01)
        writer.finish(f.now, false, null)
        writer.awaitFinished()
        val rows = file.readLines().map(::JSONObject).filter { it.getString("type") == "dji_turn_framing" }
        file.delete()
        val data = rows.single().getJSONObject("data")
        assertEquals("dji_turn_framing", rows.single().getString("type"))
        assertEquals(2.7, data.getDouble("yaw_delta_degrees"), .001)
        assertEquals(35.0, data.getDouble("x_after_percent"), .01)
        f.controller.close()
    }

    @Test fun classificationExpiryClearWaitsForCorrectionOfSameTrack() = runBlocking {
        val f = Fixture(delayedMl = true, yoloPeriodNs = 900_000_000L)
        val timeline = mutableListOf<Pair<String, String>>()
        f.controller.startDiagnostics {
            f.diagnostics.start(f.now)
            f.diagnostics.timeline = { type, payload, _ -> timeline += type to payload() }
        }
        repeat(9) { f.tick(100_000_000); f.publish() }
        val before = checkNotNull(f.controller.state.value.tracking)
        val framing = TurnFraming(f.diagnostics) { f.now }.also { it.attach(f.controller) }
        val measured = f.now + 25_000_000
        f.tick(50_000_000); f.center = 85.0; f.publish()
        val candidate = checkNotNull(f.controller.state.value.tracking)
        assertTrue(checkNotNull(candidate.observation.stamp.captureNs) > measured)
        val deadline = checkNotNull(before.observation.lastYoloStamp?.captureNs) + 1_000_000_000L
        f.now = deadline
        f.controller.expire(f.controller.state.value.revision)
        assertNull(f.controller.state.value.tracking)
        assertTrue(timeline.any { it.first == "state" && it.second.contains("classification_expired") })
        val result = async { framing.finish(2.7, measured) }
        delay(50)
        assertFalse("The cleared pre-expiry candidate must not be reused", result.isCompleted)
        f.ml.drain()
        val correction = checkNotNull(f.controller.state.value.tracking)
        assertEquals(TrackingSampleKind.CORRECTION, correction.kind)
        assertEquals(candidate.observation.key, correction.observation.key)
        assertEquals(before.observation.key.source, correction.observation.key.source)
        assertEquals(before.observation.key.generation, correction.observation.key.generation)
        assertEquals(before.observation.trackId, correction.observation.trackId)
        val pair = result.await()
        assertEquals(25.0, pair.before!!, .01)
        assertEquals(35.0, pair.after!!, .01)
        assertNull(pair.reason)
        f.controller.close(); f.ml.drain()
    }

    @Test fun clearWithoutNewFrameTimesOut() = runBlocking {
        val f = Fixture()
        val framing = TurnFraming(DiagnosticFrames()) { f.now }.also { it.attach(f.controller) }
        val measured = f.now
        f.tick(); f.publish()
        f.controller.expire(f.controller.state.value.revision)
        val result = framing.finish(2.0, measured)
        assertNull(result.after)
        assertTrue(result.reason!!.contains("Нет подходящего"))
        f.controller.close()
    }

    @Test fun lossCannotBePaired() = runBlocking {
        val f = Fixture()
        val frames = DiagnosticFrames()
        val first = TurnFraming(frames) { f.now }.also { it.attach(f.controller) }
        f.tick(); f.visible = false; f.publish()
        f.tick(250_000_000); f.visible = true; f.publish()
        assertEquals(VisualPhase.TRACKING, f.controller.state.value.tracking?.observation?.phase)
        assertTrue(first.finish(2.0, f.now - 1).reason!!.contains("Трек"))
        f.controller.close()
    }
    @Test fun sourceChangeAndYawFailureAreExplainedAndOldTokenCannotWrite() = runBlocking {
        val f = Fixture()
        val frames = DiagnosticFrames()
        val rows = mutableListOf<String>()
        frames.timeline = { type, _, _ -> rows.add(type) }
        val token = frames.start(f.now)
        val old = TurnFraming(frames) { f.now }.also { it.attach(f.controller) }
        frames.stop(token, f.now, false, null)
        frames.start(f.now)
        f.controller.newSource()
        assertTrue(old.finish(2.0, f.now).reason!!.contains("Источник"))
        assertTrue(rows.isEmpty())
        f.controller.close()

        val other = Fixture()
        val failed = TurnFraming(DiagnosticFrames()) { other.now }.also { it.attach(other.controller) }
        assertTrue(failed.finish(null, null).reason!!.contains("yaw"))
        other.controller.close()
    }

}
