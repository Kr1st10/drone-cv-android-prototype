package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.gimbal.DjiRsSpeedCodec
import ru.university.dronecv.weact.ClassicCanFrame
import ru.university.dronecv.weact.UsbTraceContext
import ru.university.dronecv.weact.UsbTraceEntry
import ru.university.dronecv.weact.UsbTraceSnapshot

class BenchPulseEvidenceTest {
    private fun fixture(sequence: Int = 5, speed: Int = 10, timeOffset: Long = 0): BenchMeasurementSnapshot {
        fun event(t: Long, detail: String) = UsbTraceEntry(t, t, "bench", UsbTraceContext(), detail = detail)
        fun writes(t: Long, seq: Int, speed: Int): List<UsbTraceEntry> {
            val packet = DjiRsSpeedCodec.encodeTakeover(seq, speed, 0, 0, false)
            return packet.indices.step(8).mapIndexed { i, offset ->
                val bytes = (ClassicCanFrame(0x223, packet.copyOfRange(offset, minOf(offset + 8, packet.size))).encode() + "\r").toByteArray()
                UsbTraceEntry(t + i * 2, t + i * 2 + 1, "out", UsbTraceContext(phase = "write", fragment = i, djiSequence = seq),
                    requested = bytes.size, actual = bytes.size, bytes = bytes)
            }
        }
        val entries = listOf(event(110 + timeOffset, "event=bench_commit sequence=$sequence yaw_tenths=$speed pitch_tenths=0 roll_tenths=0 duration_ms=200")) +
            writes(120 + timeOffset, sequence, speed) + event(200 + timeOffset, "event=bench_ack sequence=$sequence") +
            event(300 + timeOffset, "event=bench_zero_commit sequence=${sequence + 1} cancelled=false") + writes(310 + timeOffset, sequence + 1, 0) +
            event(400 + timeOffset, "event=bench_zero_ack sequence=${sequence + 1}") + event(500 + timeOffset, "event=bench_end cancelled=false nonzero_ack=true zero_ack=true channel_known=true error=null")
        return BenchMeasurementSnapshot("test", "sensor", "device", 100, 600 + timeOffset, "operator", 0, emptyList(), 0, UsbTraceSnapshot(0, entries))
    }
    @Test fun acceptsOnlyTheCapturedSpeedAndZeroCommands() {
        val result = extractBenchPulse(fixture())
        assertTrue(result.issues.isEmpty())
        assertEquals(10, result.pulse!!.yawTenths)
        assertEquals(200L, result.pulse!!.acceptedNs)
    }
    @Test fun rejectsAlteredOrTruncatedRawOut() {
        val base = fixture()
        val entries = base.usb.entries.toMutableList()
        val index = entries.indexOfFirst { it.kind == "out" }
        entries[index] = entries[index].copy(bytes = byteArrayOf(1))
        assertEquals(listOf("raw_out_mismatch"), extractBenchPulse(base.copy(usb = base.usb.copy(entries = entries))).issues)
    }
    @Test fun rejectsInterruptionsAndMissingRecordingEntries() {
        val base = fixture()
        assertTrue(extractBenchPulse(base.copy(endReason = "source_invalidated")).issues.contains("recording_interrupted"))
        assertTrue(extractBenchPulse(base.copy(usb = base.usb.copy(dropped = 100))).issues.contains("usb_missing"))
    }
    @Test fun rejectsOtherOperationDuringRecording() {
        val base = fixture()
        val other = UsbTraceEntry(250, 251, "out", UsbTraceContext(phase = "write", fragment = 0, djiSequence = 100))
        val entries = base.usb.entries + other
        assertTrue(extractBenchPulse(base.copy(usb = base.usb.copy(entries = entries))).issues.contains("other_operation"))
    }
    @Test fun acceptsTwoSignedPulsesAndRejectsAnIncompleteSeries() {
        val first = fixture()
        val second = fixture(9, -10, 600)
        val all = first.copy(stoppedNs = second.stoppedNs, usb = first.usb.copy(entries = first.usb.entries + second.usb.entries))
        val series = extractBenchSeries(all)
        assertTrue(series.issues.isEmpty())
        assertEquals(listOf(10, -10), series.pulses.map { it.yawTenths })
        val incomplete = all.copy(usb = all.usb.copy(entries = all.usb.entries.dropLast(1)))
        assertTrue(extractBenchSeries(incomplete).issues.contains("incomplete_pulse"))
    }
}
