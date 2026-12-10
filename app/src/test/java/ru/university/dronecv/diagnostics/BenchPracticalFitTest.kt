package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import ru.university.dronecv.gimbal.DjiRsSpeedCodec
import ru.university.dronecv.weact.ClassicCanFrame
import ru.university.dronecv.weact.UsbTraceContext
import ru.university.dronecv.weact.UsbTraceEntry
import ru.university.dronecv.weact.UsbTraceSnapshot

class BenchPracticalFitTest {
    private fun fixture(): BenchMeasurementSnapshot {
        fun event(t: Long, detail: String) = UsbTraceEntry(t, t, "bench", UsbTraceContext(), detail = detail)
        fun writes(t: Long, seq: Int, speed: Int): List<UsbTraceEntry> {
            val packet = DjiRsSpeedCodec.encodeTakeover(seq, speed, 0, 0, false)
            return packet.indices.step(8).mapIndexed { i, offset ->
                val bytes = (ClassicCanFrame(0x223, packet.copyOfRange(offset, minOf(offset + 8, packet.size))).encode() + "\r").toByteArray()
                UsbTraceEntry(t + i * 2, t + i * 2 + 1, "out", UsbTraceContext(phase = "write", fragment = i, djiSequence = seq),
                    requested = bytes.size, actual = bytes.size, bytes = bytes)
            }
        }
        fun pulse(t: Long, seq: Int, speed: Int): List<UsbTraceEntry> =
            listOf(event(t - 1, "event=bench_commit sequence=$seq yaw_tenths=$speed pitch_tenths=0 roll_tenths=0 duration_ms=200")) +
                writes(t, seq, speed) + event(t + 20_000_000, "event=bench_ack sequence=$seq") +
                event(t + 199_999_999, "event=bench_zero_commit sequence=${seq + 1} cancelled=false") +
                writes(t + 200_000_000, seq + 1, 0) + event(t + 260_000_000, "event=bench_zero_ack sequence=${seq + 1}") +
                event(t + 270_000_000, "event=bench_end cancelled=false nonzero_ack=true zero_ack=true channel_known=true error=null")
        val first = 1_500_000_000L
        val second = 3_000_000_000L
        val records = mutableListOf<BenchRecord>()
        val result = ExposureResult("0", "0", 1f, "0,0,100,100", true)
        for (i in 0..200) {
            val t = 1_000_000_000L + i * 20_000_000L
            val rate = when { t > first && t <= first + 200_000_000 -> 0.1f
                t > second && t <= second + 200_000_000 -> -0.1f; else -> 0f }
            records += BenchRecord.Gyro(t, t + 1_000_000, rate, 0f, 0f, 3)
            val error = when { t <= first -> 0.0; t <= first + 200_000_000 -> -0.04 * (t - first) / 200_000_000
                t <= second -> -0.04; t <= second + 200_000_000 -> -0.04 + 0.04 * (t - second) / 200_000_000; else -> 0.0 }
            val geometry = ExposureEvidence(1, t, result, 100, 100, listOf(0, 0, 100, 100), 0)
            records += BenchRecord.Visual(t, t + 1_000_000, 1, 2, i + 1L, 3, 50.0, 100, 100,
                "ELAPSED_REALTIME", null, t, error, null, geometry)
        }
        return BenchMeasurementSnapshot("test", "sensor", "device", 1_000_000_000L, 5_000_000_000L,
            "operator", 0, records, 0, UsbTraceSnapshot(0, pulse(first, 5, 10) + pulse(second, 9, -10)))
    }
    @Test fun signedSeriesProducesMeasuredGainAndBoundedIntervals() {
        val result = fitBenchSeries(fixture(), true)
        assertEquals(emptyList<String>(), result.issues)
        val candidate = result.candidate!!
        assertEquals(-2.0, candidate.normalizedPerRadian, 0.02)
        assertEquals(10, candidate.maxTestedSpeedTenths)
        assertEquals(listOf(10, -10), candidate.pulses.map { it.yawTenths })
        assertEquals(1_500_000_000L, candidate.pulses.first().onset.fromNs)
    }
    @Test fun recordingFiltersCachedPreStartSamplesButRetainsSubsequentLoss() {
        val input = fixture()
        val buffer = BenchRecordBuffer(1000, input.startedNs)
        val visual = input.records.filterIsInstance<BenchRecord.Visual>().first()
        val gyro = input.records.filterIsInstance<BenchRecord.Gyro>().first()
        buffer.add(visual.copy(timestampNs = input.startedNs - 1))
        buffer.add(gyro.copy(timestampNs = input.startedNs - 1))
        input.records.forEach(buffer::add)
        assertEquals(1L to 1L, buffer.excludedBeforeStart())
        val retained = input.copy(records = buffer.snapshot().second)
        assertNotNull(fitBenchSeries(retained, true).candidate)
        buffer.add(BenchRecord.Loss(input.startedNs + 1, "visual"))
        assertEquals("recorded_loss", fitBenchSeries(input.copy(records = buffer.snapshot().second), true).issues.single())
    }
    @Test fun invalidPreStartTimestampsRemainRejectable() {
        val input = fixture()
        for (timestamp in listOf(0L, -1L)) {
            val buffer = BenchRecordBuffer(1000, input.startedNs)
            val gyro = input.records.filterIsInstance<BenchRecord.Gyro>().first()
            buffer.add(gyro.copy(timestampNs = timestamp))
            input.records.forEach(buffer::add)
            assertEquals(0L to 0L, buffer.excludedBeforeStart())
            assertEquals("gyro_clock_or_gap", fitBenchSeries(input.copy(records = buffer.snapshot().second), true).issues.single())
            val visualBuffer = BenchRecordBuffer(1000, input.startedNs)
            visualBuffer.add(input.records.filterIsInstance<BenchRecord.Visual>().first().copy(timestampNs = timestamp))
            input.records.forEach(visualBuffer::add)
            assertEquals(0L to 0L, visualBuffer.excludedBeforeStart())
            assertEquals("visual_source_geometry_or_gap", fitBenchSeries(input.copy(records = visualBuffer.snapshot().second), true).issues.single())
        }
    }
    @Test fun practicalProfileConvertsRadiansAndCapsCommandSpeed() {
        val measured = fitBenchSeries(fixture(), true).candidate!!
        val limits = PracticalOperatorLimits(0.1, 2_000_000_000, 10, 1.0, 0.3, 0.01, 0.02)
        val result = validatePracticalProfile(measured, "geometry", limits, true)
        assertEquals(emptyList<String>(), result.issues)
        val p = result.profile!!
        assertEquals(measured.normalizedPerRadian * Math.PI / 180 * p.responseRatio, p.control.gain, 1e-12)
        assertEquals(1.0, p.control.maxSpeed, 1e-12)
        assertEquals("operator_limits_invalid", validatePracticalProfile(measured, "geometry", limits.copy(maxSpeedTenths = 11), true).issues.single())
        assertEquals("workspace_and_mount_not_confirmed", validatePracticalProfile(measured, "geometry", limits, false).issues.single())
    }
    @Test fun practicalValidatorRejectsMalformedEvidenceAndInsufficientWorkspace() {
        val measured = fitBenchSeries(fixture(), true).candidate!!
        val limits = PracticalOperatorLimits(0.1, 2_000_000_000, 10, 1.0, 0.3, 0.01, 0.02)
        assertEquals("gyro_measurement_invalid", validatePracticalProfile(measured.copy(gyroAxis = listOf(1.0)), "g", limits, true).issues.single())
        assertEquals("gyro_measurement_invalid", validatePracticalProfile(measured.copy(quietRms = Double.NaN), "g", limits, true).issues.single())
        assertEquals("workspace_too_small_for_stop_margin", validatePracticalProfile(measured, "g", limits.copy(maxTravelRad = 0.001), true).issues.single())
        val pulses = measured.pulses.toMutableList()
        pulses[1] = pulses[1].copy(commandResponseRadPerSecond = pulses[1].commandResponseRadPerSecond * 3)
        assertEquals("command_response_inconsistent", validatePracticalProfile(measured.copy(pulses = pulses), "g", limits, true).issues.single())
    }
    @Test fun onsetIntervalMayStraddleFirstOut() {
        val fixture = fixture()
        val entries = fixture.usb.entries.map { e ->
            if (e.kind == "out" && e.context.djiSequence == 5) e.copy(startNs = e.startNs + 10_000_000, endNs = e.endNs + 10_000_000) else e
        }
        val result = fitBenchSeries(fixture.copy(usb = fixture.usb.copy(entries = entries)), true)
        assertEquals(emptyList<String>(), result.issues)
        assertTrue(result.candidate!!.pulses.first().onset.fromNs < 1_510_000_000L)
        assertTrue(result.candidate!!.pulses.first().onset.toNs > 1_510_000_000L)
    }
    @Test fun sameExposureCorrectionKeepsCandidateAndCannotHideInvalidRecord() {
        val fixture = fixture()
        val records = fixture.records.toMutableList()
        val index = records.indexOfFirst { it is BenchRecord.Visual && it.sequence == 50L }
        val original = records[index] as BenchRecord.Visual
        records.add(index + 1, original.copy(receiveNs = original.receiveNs + 1, lastYoloNs = original.timestampNs, normalizedError = original.normalizedError!! + 0.00001))
        assertNotNull(fitBenchSeries(fixture.copy(records = records), true).candidate)
        records[index] = original.copy(issue = "bad_clock")
        assertEquals("visual_source_geometry_or_gap", fitBenchSeries(fixture.copy(records = records), true).issues.single())
    }
    @Test fun rejectsMissingConfirmationLossAndChangedGeometry() {
        val fixture = fixture()
        assertEquals("stillness_not_confirmed", fitBenchSeries(fixture, false).issues.single())
        assertEquals("recorded_loss", fitBenchSeries(fixture.copy(records = fixture.records + BenchRecord.Loss(1, "visual")), true).issues.single())
        val changed = fixture.records.map { if (it is BenchRecord.Visual && it.sequence == 50L) it.copy(source = 9) else it }
        assertEquals("visual_source_geometry_or_gap", fitBenchSeries(fixture.copy(records = changed), true).issues.single())
    }
    @Test fun rejectsDriftAndClockGaps() {
        val fixture = fixture()
        val spin = fixture.records.map { if (it is BenchRecord.Gyro) it.copy(x = it.x + 0.1f) else it }
        assertEquals("quiet_window_invalid", fitBenchSeries(fixture.copy(records = spin), true).issues.single())
        val missing = fixture.records.filterNot { it is BenchRecord.Gyro && it.timestampNs == 2_000_000_000L || it is BenchRecord.Gyro && it.timestampNs == 2_020_000_000L }
        assertEquals("gyro_clock_or_gap", fitBenchSeries(fixture.copy(records = missing), true).issues.single())
    }
}
