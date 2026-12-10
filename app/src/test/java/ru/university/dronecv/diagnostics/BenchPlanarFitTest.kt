package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.camera.ExposureResult
import ru.university.dronecv.gimbal.DjiRsSpeedCodec
import ru.university.dronecv.weact.*

class BenchPlanarFitTest {
    private val commands = listOf(100 to 0, -100 to 0, 0 to 100, 0 to -100, 70 to 70, -70 to -70, 70 to -70, -70 to 70)
    private fun fixture(): BenchMeasurementSnapshot {
        fun event(t: Long, detail: String) = UsbTraceEntry(t, t, "bench", UsbTraceContext(), detail = detail)
        fun writes(t: Long, seq: Int, yaw: Int, pitch: Int): List<UsbTraceEntry> {
            val packet = DjiRsSpeedCodec.encodeTakeover(seq, yaw, 0, pitch, false)
            return packet.indices.step(8).mapIndexed { i, offset ->
                val bytes = (ClassicCanFrame(0x223, packet.copyOfRange(offset, minOf(offset + 8, packet.size))).encode() + "\r").toByteArray()
                UsbTraceEntry(t + i * 2, t + i * 2 + 1, "out", UsbTraceContext(phase = "write", fragment = i, djiSequence = seq),
                    requested = bytes.size, actual = bytes.size, bytes = bytes)
            }
        }
        val first = 2_000_000_000L
        val step = 1_500_000_000L
        val entries = commands.flatMapIndexed { i, (yaw, pitch) ->
            val t = first + i * step; val seq = 5 + i * 4
            listOf(event(t - 1, "event=bench_commit sequence=$seq yaw_tenths=$yaw pitch_tenths=$pitch roll_tenths=0 duration_ms=200")) +
                writes(t, seq, yaw, pitch) + event(t + 20_000_000, "event=bench_ack sequence=$seq") +
                event(t + 199_999_999, "event=bench_zero_commit sequence=${seq + 1} cancelled=false") +
                writes(t + 200_000_000, seq + 1, 0, 0) + event(t + 260_000_000, "event=bench_zero_ack sequence=${seq + 1}") +
                event(t + 270_000_000, "event=bench_end cancelled=false nonzero_ack=true zero_ack=true channel_known=true error=null")
        }
        val result = ExposureResult("0", "0", 1f, "0,0,100,100", true)
        val records = mutableListOf<BenchRecord>()
        val start = 1_000_000_000L; val stop = first + 8 * step
        for (i in 0..((stop - start) / 20_000_000).toInt()) {
            val t = start + i * 20_000_000L
            var dx = 0.0; var dy = 0.0; var gx = 0f; var gy = 0f
            commands.forEachIndexed { index, (yaw, pitch) ->
                val pt = first + index * step
                val fraction = ((t - pt) / 200_000_000.0).coerceIn(0.0, 1.0)
                dx += (-0.02 * yaw / 10 + 0.005 * pitch / 10) * 0.2 * fraction
                dy += (0.003 * yaw / 10 - 0.015 * pitch / 10) * 0.2 * fraction
                if (t > pt && t <= pt + 200_000_000) { gx = yaw / 1000f; gy = pitch / 1000f }
            }
            records += BenchRecord.Gyro(t, t + 1_000_000, gx, gy, 0f, 3)
            val geometry = ExposureEvidence(1, t, result, 100, 100, listOf(0, 0, 100, 100), 0)
            records += BenchRecord.Visual(t, t + 1_000_000, 1, 2, i + 1L, 3, (dx + 0.5) * 100, 100, 100,
                "ELAPSED_REALTIME", null, t, dx, null, geometry, (dy + 0.5) * 100, dy)
        }
        return BenchMeasurementSnapshot("test", "sensor", "device", start, stop, "operator", 0, records, 0, UsbTraceSnapshot(0, entries))
    }
    @Test fun fitsAxesAndChecksDiagonals() {
        val result = fitPlanarBenchMeasurement(fixture(), true, true)
        assertEquals(emptyList<String>(), result.issues)
        val c = result.candidate!!
        assertEquals(-0.02, c.jacobian.xx, 1e-8); assertEquals(0.005, c.jacobian.xy, 1e-8)
        assertEquals(0.003, c.jacobian.yx, 1e-8); assertEquals(-0.015, c.jacobian.yy, 1e-8)
        assertEquals(8, c.pulses.size)
        assertNotNull(refitPlanarEvidence(c.pulses))
        val altered = c.pulses.toMutableList(); altered[4] = altered[4].copy(deltaX = altered[4].deltaX + 1)
        assertNull(refitPlanarEvidence(altered))
        assertNull(refitPlanarEvidence(c.pulses.drop(1)))
        val reused = c.pulses.toMutableList()
        reused[1] = reused[1].copy(times = reused[1].times.copy(sequence = reused[0].times.sequence + 1))
        assertNull(refitPlanarEvidence(reused))
        assertNull(refitPlanarEvidence(c.pulses.map { it.copy(deltaY = it.deltaX) }))
    }
    @Test fun rejectsMissingDataAndInvalidTransport() {
        val f = fixture()
        assertEquals("stillness_not_confirmed", fitPlanarBenchMeasurement(f, false, true).issues.single())
        assertEquals("mount_not_confirmed", fitPlanarBenchMeasurement(f, true, false).issues.single())
        assertEquals("recorded_loss", fitPlanarBenchMeasurement(f.copy(records = f.records + BenchRecord.Loss(1, "visual")), true, true).issues.single())
        assertEquals("visual_source_geometry_or_gap", fitPlanarBenchMeasurement(f.copy(records = f.records.map {
            if (it is BenchRecord.Visual && it.sequence == 50L) it.copy(normalizedErrorY = null) else it }), true, true).issues.single())
        val entries = f.usb.entries.toMutableList(); val index = entries.indexOfFirst { it.kind == "out" }
        entries[index] = entries[index].copy(actual = 1)
        assertEquals("raw_out_mismatch", fitPlanarBenchMeasurement(f.copy(usb = f.usb.copy(entries = entries)), true, true).issues.single())
        assertNull(extractBenchSeries(f).pulses.firstOrNull())
    }
    @Test fun rejectsClockSourceDropsAndIncompleteEvents() {
        val f = fixture()
        fun fit(snapshot: BenchMeasurementSnapshot) = fitPlanarBenchMeasurement(snapshot, true, true).issues.single()
        assertEquals("recording_incomplete", fit(f.copy(dropped = 1)))
        assertEquals("usb_missing", fit(f.copy(usbStartTotal = 1_000_000)))
        assertEquals("visual_source_geometry_or_gap", fit(f.copy(records = f.records.map {
            if (it is BenchRecord.Visual && it.sequence == 50L) it.copy(source = 9) else it })))
        assertEquals("gyro_clock_or_gap", fit(f.copy(records = f.records.map {
            if (it is BenchRecord.Gyro && it.timestampNs == 2_000_000_000L) it.copy(receiveNs = it.timestampNs - 1) else it })))
        val missingAck = f.usb.entries.filterNot { it.detail?.contains("event=bench_zero_ack") == true }
        assertEquals("pulse_events_missing_or_multiple", fit(f.copy(usb = f.usb.copy(entries = missingAck))))
        val unknownAck = f.usb.entries.map { if (it.detail?.contains("event=bench_end") == true)
            it.copy(detail = it.detail!!.replace("channel_known=true", "channel_known=false")) else it }
        assertEquals("pulse_invalid", fit(f.copy(usb = f.usb.copy(entries = unknownAck))))
        val partial = f.usb.entries.toMutableList(); partial.removeAt(partial.indexOfFirst { it.kind == "out" })
        assertEquals("raw_out_mismatch", fit(f.copy(usb = f.usb.copy(entries = partial))))
    }

    @Test fun rejectsVisualMismatchAndInterWindowBiasDrift() {
        val f = fixture()
        fun issue(records: List<BenchRecord>) = fitPlanarBenchMeasurement(f.copy(records = records), true, true).issues.single()
        assertEquals("visual_source_geometry_or_gap", issue(f.records.map {
            if (it is BenchRecord.Visual && it.sequence == 50L) it.copy(y = it.y!! + 1) else it }))
        assertEquals("visual_source_geometry_or_gap", issue(f.records.map {
            if (it is BenchRecord.Visual && it.sequence == 50L) it.copy(width = 101) else it }))
        val drifting = f.records.map {
            if (it is BenchRecord.Gyro && it.timestampNs >= 7_500_000_000L) it.copy(z = 0.004f) else it
        }
        assertEquals("quiet_relative_rms_exceeded", issue(drifting))
    }

    @Test fun biasSpreadThresholdUsesAllWindows() {
        val bias = listOf(0.0, 0.0, 0.0)
        assertEquals(0.0009, planarBiasSpread(bias, listOf(listOf(0.0009, 0.0, 0.0)), 0.0)!!, 1e-12)
        assertNull(planarBiasSpread(bias, listOf(listOf(0.0011, 0.0, 0.0)), 0.0))
        assertNotNull(planarBiasSpread(bias, listOf(listOf(0.0029, 0.0, 0.0)), 0.001))
        assertNull(planarBiasSpread(bias, listOf(listOf(0.0031, 0.0, 0.0)), 0.001))
    }
    @Test fun vectorParserRequiresCompleteSignedBytesAndRetainedSuffix() {
        val f = fixture()
        fun issue(entries: List<UsbTraceEntry>) = extractPlanarSeries(f.copy(usb = f.usb.copy(entries = entries))).issues.single()
        val pitchCommit = f.usb.entries.indexOfFirst { it.detail?.contains("pitch_tenths=100") == true }
        val changedPitch = f.usb.entries.toMutableList()
        changedPitch[pitchCommit] = changedPitch[pitchCommit].copy(detail = changedPitch[pitchCommit].detail!!.replace("pitch_tenths=100", "pitch_tenths=-100"))
        assertEquals("raw_out_mismatch", issue(changedPitch))
        val pitchSeq = 13
        val fragment = f.usb.entries.indexOfFirst { it.kind == "out" && it.context.djiSequence == pitchSeq }
        val truncated = f.usb.entries.toMutableList()
        truncated[fragment] = truncated[fragment].copy(truncatedBytes = 1)
        assertEquals("raw_out_mismatch", issue(truncated))
        val outside = f.usb.entries.toMutableList()
        outside.add(0, outside[fragment])
        assertEquals("other_operation", issue(outside))
        val prefix = UsbTraceEntry(1, 1, "unrelated", UsbTraceContext())
        val withPrefix = f.copy(usbStartTotal = 1, usb = f.usb.copy(entries = listOf(prefix) + f.usb.entries))
        assertTrue(extractPlanarSeries(withPrefix).issues.isEmpty())
        val future = f.usb.entries.toMutableList()
        future[fragment] = future[fragment].copy(startNs = f.stoppedNs + 1, endNs = f.stoppedNs + 2)
        assertTrue(extractPlanarSeries(f.copy(usb = f.usb.copy(entries = future))).issues.isNotEmpty())
    }

    @Test fun initialReferenceNeedsFullCoverageAndFiniteSamples() {
        val f = fixture()
        val gaps=f.copy(records=f.records.filterNot { it is BenchRecord.Gyro && it.timestampNs in 1_000_000_000L..1_200_000_000L })
        assertEquals("reference_window_invalid", fitPlanarBenchMeasurement(gaps,true,true).issues.single())
        val bad=f.copy(records=f.records.map { if(it is BenchRecord.Gyro && it.timestampNs==1_200_000_000L) it.copy(x=Float.NaN) else it })
        assertEquals("gyro_clock_or_gap", fitPlanarBenchMeasurement(bad,true,true).issues.single())
    }

    @Test fun constantTerminalMotionAboveReferenceThresholdFails() {
        val f=fixture(); val changed=f.copy(records=f.records.map {
            if(it is BenchRecord.Gyro && it.timestampNs in 3_200_000_000L until 3_500_000_000L) it.copy(z=0.004f) else it
        })
        assertEquals("quiet_relative_rms_exceeded", fitPlanarBenchMeasurement(changed,true,true).issues.single())
    }

    @Test fun resumedMotionBeforeTerminalIsRetainedInTailAndDynamics() {
        val f=fixture(); val baseline=fitPlanarBenchMeasurement(f,true,true).candidate!!
        val changed=f.copy(records=f.records.map {
            if(it is BenchRecord.Gyro && it.timestampNs==2_800_000_000L) it.copy(z=0.2f) else it
        })
        val result=fitPlanarBenchMeasurement(changed,true,true)
        assertEquals(emptyList<String>(),result.issues)
        val c=result.candidate!!
        assertTrue(c.pulses.first().stopPathRad>baseline.pulses.first().stopPathRad)
        assertTrue(c.observedMaxVectorAcceleration>baseline.observedMaxVectorAcceleration)
        assertEquals(baseline.jacobian,c.jacobian)
        assertEquals(c.pulses.first().visualEndNs,c.pulses[1].visualStartNs)
    }

    @Test fun isolatedSpikeInSharedPreWindowIsRetainedWhenRmsStillPasses() {
        val f=fixture(); val baseline=fitPlanarBenchMeasurement(f,true,true).candidate!!
        val changed=f.copy(records=f.records.map {
            if(it is BenchRecord.Gyro && it.timestampNs==3_300_000_000L) it.copy(z=0.01f) else it
        })
        val result=fitPlanarBenchMeasurement(changed,true,true)
        assertEquals(emptyList<String>(),result.issues)
        val c=result.candidate!!
        assertTrue(c.pulses.first().stopPathRad>baseline.pulses.first().stopPathRad)
        assertTrue(c.quietRms>c.referenceRms)
        assertEquals(c.pulses.first().visualEndNs,c.pulses[1].visualStartNs)
    }

    @Test fun sealGapChangesOnlyMetadataUntilCoverageLimit() {
        val f=fixture(); val a=fitPlanarBenchMeasurement(f,true,true).candidate!!
        val b=fitPlanarBenchMeasurement(f.copy(stoppedNs=f.stoppedNs+50_000_000),true,true).candidate!!
        assertEquals(a.jacobian,b.jacobian);assertEquals(a.maxStopPathRad,b.maxStopPathRad,0.0)
        assertEquals(a.observedMaxRate,b.observedMaxRate,0.0);assertEquals(a.analysisEndNs,b.analysisEndNs)
        assertEquals(50_000_000L,b.sealGapNs)
        assertEquals("analysis_horizon_invalid",fitPlanarBenchMeasurement(f.copy(stoppedNs=f.stoppedNs+50_000_001),true,true).issues.single())
    }

    @Test fun visualAfterHorizonAndMissingBoundaryFrameAreRejected() {
        val f=fixture();val last=f.records.filterIsInstance<BenchRecord.Visual>().last()
        val shifted=last.copy(timestampNs=last.timestampNs!!+1,receiveNs=last.receiveNs+1,
            geometry=last.geometry!!.copy(captureNs=last.geometry!!.captureNs+1))
        val late=f.copy(stoppedNs=f.stoppedNs+1,records=f.records.map { if(it===last) shifted else it })
        assertEquals("analysis_horizon_invalid",fitPlanarBenchMeasurement(late,true,true).issues.single())
        val missing=f.copy(records=f.records.filterNot { it is BenchRecord.Visual && it.timestampNs!! in 3_200_000_000L until 3_500_000_000L })
        assertTrue(fitPlanarBenchMeasurement(missing,true,true).issues.isNotEmpty())
    }

    @Test fun referenceLikeGyroNoiseCannotSupplyMotionEvidenceEvenWithCoherentVisuals() {
        val f=fixture()
        fun noise(withSpike:Boolean)=f.copy(records=f.records.map {
            if(it is BenchRecord.Gyro) {
                val n=if ((it.timestampNs/20_000_000L)%2L==0L) 0.001f else -0.001f
                it.copy(x=if(withSpike && it.timestampNs==2_800_000_000L) 0.01f else n,y=0f,z=0f)
            } else it
        })
        assertEquals("insufficient_motion",fitPlanarBenchMeasurement(noise(false),true,true).issues.single())
        assertEquals("insufficient_motion",fitPlanarBenchMeasurement(noise(true),true,true).issues.single())
    }

    @Test fun nextPulseFirstMotionCannotSupplyPreviousPulseEvidence() {
        val f=fixture()
        val events=f.usb.entries.map { e -> if(e.kind=="out" && e.context.djiSequence==9 && e.context.fragment==0)
            e.copy(startNs=e.startNs+1) else e }
        val records=f.records.map { if(it is BenchRecord.Gyro && it.timestampNs<=3_500_000_000L) it.copy(x=0f,y=0f,z=0f) else it }
        assertEquals("insufficient_motion",fitPlanarBenchMeasurement(f.copy(records=records,usb=f.usb.copy(entries=events)),true,true).issues.single())
    }

    @Test fun invalidRecordTimesReturnIssueWithoutThrowing() {
        val f=fixture()
        for (invalid in listOf(f.copy(startedNs=0), f.copy(stoppedNs=f.startedNs))) {
            assertEquals("recording_time_invalid",fitPlanarBenchMeasurement(invalid,true,true).issues.single())
        }
        val shifted=f.usb.entries.map { e -> if(e.startNs<3_000_000_000L) e.copy(startNs=e.startNs-1_000_000_000L,endNs=e.endNs-1_000_000_000L) else e }
        val issue=fitPlanarBenchMeasurement(f.copy(usb=f.usb.copy(entries=shifted)),true,true).issues
        assertTrue(issue.isNotEmpty())
    }

}
