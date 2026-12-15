package ru.university.dronecv.diagnostics

import android.app.Application
import android.os.SystemClock
import androidx.lifecycle.viewModelScope
import androidx.test.ext.junit.runners.AndroidJUnit4
import androidx.test.platform.app.InstrumentationRegistry
import java.io.File
import java.util.ArrayDeque
import java.util.concurrent.Executor
import kotlinx.coroutines.cancel
import org.junit.Assert.*
import org.junit.Test
import org.junit.runner.RunWith
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import kotlin.math.sqrt

@RunWith(AndroidJUnit4::class)
class BenchRecordingCheckpointInstrumentedTest {
    private val instrumentation = InstrumentationRegistry.getInstrumentation()
    private val app = instrumentation.targetContext.applicationContext as Application

    private class Queue : Executor {
        private val jobs = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { synchronized(jobs) { jobs.add(command) } }
        fun drain() { while (true) { val next = synchronized(jobs) { jobs.pollFirst() } ?: return; next.run() } }
    }

    private fun yawCandidate(): PracticalProfileCandidate {
        val geometry = geometry()
        val pulses = listOf(10, -10, 10, -10).mapIndexed { i, yaw ->
            BenchFitPulse(yaw, yaw / 1000.0, yaw / 500.0, BenchInterval(100L + i * 10, 101L + i * 10),
                BenchInterval(105L + i * 10, 106L + i * 10), yaw / 100.0, 0.001)
        }
        val measurement = BenchFitCandidate("fixture", "sensor", "device", geometry, listOf(1.0, 0.0, 0.0),
            listOf(0.0, 0.0, 0.0), 2.0, 10, pulses, 0.001, 0.1, 0.5)
        return checkNotNull(validatePracticalProfile(measurement, practicalGeometryKey(geometry),
            PracticalOperatorLimits(0.3, 5_000_000_000, 10, 1.0, 0.3, 0.01, 0.02), true).profile)
    }

    private fun geometry() = ExposureEvidence(1, 200, ExposureResult("0", "1", 1f, "0,0,100,100", true),
        100, 100, listOf(0, 0, 100, 100), 0)

    private fun planarCandidate(): PlanarPracticalProfileCandidate {
        val commands = listOf(100 to 0, -100 to 0, 0 to 100, 0 to -100, 70 to 70, -70 to -70, 70 to -70, -70 to 70)
        val pulses = commands.mapIndexed { i, (yaw, pitch) ->
            val t = 2_000_000_000L + i * 1_000_000_000L
            val y = yaw / 10.0 * 0.2; val p = pitch / 10.0 * 0.2
            PlanarPulseEvidence(PlanarPulseTimes(yaw, pitch, 200, t, t + 10, t + 20,
                t + 200_000_000L, t + 200_000_010L, t + 200_000_020L, 5 + i * 4), t - 10,
                if (i < 7) t + 1_000_000_000L - 10 else t + 500_000_000L,
                -0.02 * y + 0.005 * p, 0.003 * y - 0.015 * p, y, p, 0.001)
        }
        val fit = checkNotNull(refitPlanarEvidence(pulses))
        val measurement = BenchPlanarFitCandidate("fixture", "device", "sensor", geometry(), listOf(0.0, 0.0, 0.0),
            0.001, fit.jacobian, 0.1, 0.5, 0.001, sqrt(9800.0).toInt(), pulses, fit.residual, 9_600_000_000L, 10_000_000L, 0.0005)
        return checkNotNull(validatePlanarPracticalProfile(measurement,
            PracticalOperatorLimits(0.3, 5_000_000_000, 98, 9.8, 0.25, 0.02, 0.04), true).profile)
    }

    private fun checkpoints(dir: File): Pair<File, File> {
        val yaw = File(dir, "practical-follow-profile.json")
        val planar = File(dir, "practical-follow-profile-2d.json")
        AndroidPracticalCheckpoint(yaw).save(yawCandidate())
        AndroidPlanarCheckpoint(planar).save(planarCandidate())
        return yaw to planar
    }

    private fun model(dir: File, worker: Executor = PracticalCheckpointWorker.executor): DjiAttitudeViewModel {
        lateinit var result: DjiAttitudeViewModel
        instrumentation.runOnMainSync {
            result = DjiAttitudeViewModel(app, { error("No USB access expected") }, checkpointDirectory = dir, checkpointWorker = worker)
        }
        return result
    }

    private fun await(condition: () -> Boolean) {
        val deadline = SystemClock.elapsedRealtime() + 10_000
        while (SystemClock.elapsedRealtime() < deadline) {
            instrumentation.waitForIdleSync()
            if (condition()) return
            Thread.sleep(20)
        }
        fail("Condition timed out")
    }

    @Test fun rejectedStartPreservesBothCheckpointsAndRestoredSelection() {
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "bench-checkpoint-").toFile()
        val (yaw, planar) = checkpoints(dir)
        val yawBytes = yaw.readBytes(); val planarBytes = planar.readBytes()
        val first = model(dir)
        try {
            await { first.practical.value.planarBankCount == 1 }
            val selected = first.practical.value.appliedPlanarCandidate
            instrumentation.runOnMainSync { first.startBenchRecording(null) }
            assertFalse(first.benchRecording.value.running)
            assertEquals(selected, first.practical.value.appliedPlanarCandidate)
            assertArrayEquals(yawBytes, yaw.readBytes()); assertArrayEquals(planarBytes, planar.readBytes())
            val fixture = TurnFramingInstrumentedTest.Fixture()
            try {
                instrumentation.runOnMainSync {
                    fixture.controller.configure(false, .5f)
                    first.startBenchRecording(fixture.controller)
                }
                assertFalse(first.benchRecording.value.running)
                assertEquals(selected, first.practical.value.appliedPlanarCandidate)
                assertArrayEquals(yawBytes, yaw.readBytes()); assertArrayEquals(planarBytes, planar.readBytes())
            } finally { fixture.controller.close() }
            val restarted = model(dir)
            try {
                await { restarted.practical.value.planarBankCount == 1 }
                assertEquals(selected, restarted.practical.value.appliedPlanarCandidate)
                assertArrayEquals(yawBytes, yaw.readBytes()); assertArrayEquals(planarBytes, planar.readBytes())
            } finally { restarted.viewModelScope.cancel() }
        } finally { first.viewModelScope.cancel(); dir.deleteRecursively() }
    }

    @Test fun legacyBankMigrationAndCorruptBankFailClosed() {
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "bank-").toFile()
        try {
            val legacy = File(dir, "legacy.json")
            val file = File(dir, "bank.json")
            val bank = AndroidPlanarProfileBank(file, legacy)
            val one = planarCandidate()
            AndroidPlanarCheckpoint(legacy).save(one)
            assertEquals(listOf(one), bank.load())
            val measurement = one.measurement.copy(recordingId = "five", geometry = one.measurement.geometry.copy(
                result = one.measurement.geometry.result.copy(zoom = 5f, physicalId = "five")))
            val five = checkNotNull(validatePlanarPracticalProfile(measurement, one.workspace, true).profile)
            bank.save(PlanarProfileBank.upsert(checkNotNull(bank.load()), five))
            assertEquals(listOf(one, five), AndroidPlanarProfileBank(file, legacy).load())
            file.writeText("corrupt")
            try { bank.load(); fail("corrupt bank fell back to legacy") } catch (_: Exception) { }
        } finally { dir.deleteRecursively() }
    }

    private fun flushRestores(worker: Queue) {
        worker.drain()
        instrumentation.waitForIdleSync()
        worker.drain()
        instrumentation.waitForIdleSync()
    }

    @Test fun rejectedStartDoesNotCancelPendingRestore() {
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "bench-checkpoint-").toFile()
        val (yaw, planar) = checkpoints(dir)
        val yawBytes = yaw.readBytes(); val planarBytes = planar.readBytes()
        val worker = Queue()
        val first = model(dir, worker)
        try {
            instrumentation.runOnMainSync { first.startBenchRecording(null) }
            assertFalse(first.benchRecording.value.running)
            flushRestores(worker)
            assertEquals(1, first.practical.value.planarBankCount)
            assertFalse(first.practical.value.planarApplied)
            assertNull(first.practical.value.appliedPlanarCandidate)
            assertArrayEquals(yawBytes, yaw.readBytes()); assertArrayEquals(planarBytes, planar.readBytes())
        } finally { first.viewModelScope.cancel(); dir.deleteRecursively() }
    }

    @Test fun pendingEvaluationSurvivesDelayedBankRestoreWithoutYawFallback() {
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "bench-evaluation-").toFile()
        checkpoints(dir)
        val worker = Queue()
        val first = model(dir, worker)
        val fixture = TurnFramingInstrumentedTest.Fixture()
        try {
            instrumentation.runOnMainSync {
                fixture.now = SystemClock.elapsedRealtimeNanos(); fixture.publish()
                first.startBenchRecording(fixture.controller)
                first.finishBenchRecording(force = true)
                first.evaluatePlanar(true, 15.0, 5.0)
                assertTrue(first.practical.value.evaluating)
                worker.drain()
                assertTrue(first.practical.value.evaluating)
                assertEquals(1, first.practical.value.planarBankCount)
                assertFalse(first.practical.value.applied)
            }
            await { !first.practical.value.evaluating }
            assertFalse(first.practical.value.applied)
            assertNull(first.practical.value.appliedPlanarCandidate)
        } finally {
            instrumentation.runOnMainSync { fixture.controller.close() }
            first.viewModelScope.cancel(); dir.deleteRecursively()
        }
    }

    @Test fun successfulStartPreservesBankAndDoesNotApplyDelayedRestore() {
        val dir = java.nio.file.Files.createTempDirectory(app.cacheDir.toPath(), "bench-checkpoint-").toFile()
        val (yaw, planar) = checkpoints(dir)
        val worker = Queue()
        val first = model(dir, worker)
        val fixture = TurnFramingInstrumentedTest.Fixture()
        try {
            instrumentation.runOnMainSync {
                fixture.now = SystemClock.elapsedRealtimeNanos(); fixture.publish()
                first.startBenchRecording(fixture.controller)
            }
            assertTrue(first.benchRecording.value.status, first.benchRecording.value.running)
            worker.drain()
            instrumentation.waitForIdleSync()
            assertFalse(first.practical.value.applied)
            assertFalse(yaw.exists()); assertTrue(planar.exists())
            val restartWorker = Queue()
            val restarted = model(dir, restartWorker)
            try {
                flushRestores(restartWorker)
                assertEquals(1, restarted.practical.value.planarBankCount)
                assertFalse(restarted.practical.value.applied)
                assertNull(restarted.practical.value.candidate)
                assertNull(restarted.practical.value.appliedPlanarCandidate)
            } finally { restarted.viewModelScope.cancel() }
        } finally {
            instrumentation.runOnMainSync { first.finishBenchRecording(force = true); fixture.controller.close() }
            first.viewModelScope.cancel(); dir.deleteRecursively()
        }
    }
}
