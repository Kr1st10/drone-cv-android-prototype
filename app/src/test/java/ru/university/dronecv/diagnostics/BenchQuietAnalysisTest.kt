package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.weact.UsbTraceContext
import ru.university.dronecv.weact.UsbTraceEntry
import ru.university.dronecv.weact.UsbTraceSnapshot

class BenchQuietAnalysisTest {
    private fun sample(t: Long, x: Float = 0f) = BenchRecord.Gyro(t, t + 1, x, 0f, 0f, 3)
    @Test fun computesBiasAndNoiseForCoveredQuietWindow() {
        val result = analyzeQuietWindow(listOf(sample(10, 0.1f), sample(20, 0.1f), sample(30, 0.1f)), 10, 30, 10, 5, 3, 0.01, 0.5, true)
        assertTrue(result.issues.isEmpty())
        assertEquals(0.1, result.biasRadPerSecond!![0], 1e-6)
        assertEquals(0.0, result.rmsRadPerSecond!!, 1e-9)
    }
    @Test fun rejectsGapAndMotion() {
        assertTrue(analyzeQuietWindow(listOf(sample(10), sample(30)), 10, 30, 10, 5, 2, 0.01, 0.5, true).issues.contains("coverage_gap"))
        assertTrue(analyzeQuietWindow(listOf(sample(10, -1f), sample(20, 1f), sample(30, -1f)), 10, 30, 10, 5, 3, 0.01, 0.5, true).issues.contains("not_quiet"))
    }
    @Test fun rejectsConstantMotionAsQuietBias() {
        val result = analyzeQuietWindow(listOf(sample(10, 1f), sample(20, 1f), sample(30, 1f)), 10, 30, 10, 5, 3, 0.01, 0.5, true)
        assertTrue(result.issues.contains("mean_rate_too_high"))
        assertNull(result.biasRadPerSecond)
    }
    @Test fun requiresOperatorConfirmation() {
        val result = analyzeQuietWindow(listOf(sample(10), sample(20), sample(30)), 10, 30, 10, 5, 3, 0.01, 0.5, false)
        assertTrue(result.issues.contains("stillness_not_confirmed"))
        assertNull(result.biasRadPerSecond)
    }
    @Test fun bufferReportsOverflowAndSnapshotIsIndependent() {
        val buffer = BenchRecordBuffer(2)
        buffer.add(sample(1)); buffer.add(sample(2))
        val first = buffer.snapshot()
        buffer.add(sample(3))
        assertEquals(0L, first.first)
        assertEquals(listOf(sample(1), sample(2)), first.second)
        assertEquals(1L, buffer.snapshot().first)
        assertEquals(listOf(sample(2), sample(3)), buffer.snapshot().second)
    }
    @Test fun usbLossCountsOnlyEntriesCreatedDuringRecording() {
        assertEquals(0L, usbRecordingDropped(1000, 1100, 300))
        assertEquals(50L, usbRecordingDropped(1000, 1350, 300))
        assertNull(usbRecordingDropped(1000, 999, 300))
    }
    @Test fun sealedBufferRejectsLateCallbacks() {
        val buffer = BenchRecordBuffer(2)
        buffer.add(sample(1))
        val sealed = buffer.seal()
        buffer.add(sample(2))
        assertEquals(sealed, buffer.seal())
        assertEquals(listOf(sample(1)), buffer.snapshot().second)
    }
    @Test fun usbSuffixKeepsOnlyNewEntriesAndOriginalDropCount() {
        val entries = (1L..4L).map { UsbTraceEntry(it, it, "in", UsbTraceContext()) }
        val usb = UsbTraceSnapshot(10, entries)
        val suffix = usbRecordingSuffix(12, 14, usb)
        assertEquals(10L, suffix.dropped)
        assertEquals(entries.takeLast(2), suffix.entries)
        assertTrue(usbRecordingSuffix(15, 14, usb).entries.isEmpty())
        assertTrue(usbRecordingSuffix(12, 13, usb).entries.isEmpty())
    }
}
