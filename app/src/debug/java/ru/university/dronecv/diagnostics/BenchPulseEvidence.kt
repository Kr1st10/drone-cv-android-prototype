package ru.university.dronecv.diagnostics

import ru.university.dronecv.gimbal.DjiRsSpeedCodec
import ru.university.dronecv.weact.CLASSIC_CAN_BYTES
import ru.university.dronecv.weact.ClassicCanFrame
import ru.university.dronecv.weact.UsbTraceEntry

internal data class BenchPulseTimes(val yawTenths: Int, val durationMs: Int,
    val firstOutStartNs: Long, val lastOutEndNs: Long, val acceptedNs: Long,
    val zeroFirstOutStartNs: Long, val zeroLastOutEndNs: Long, val zeroAcceptedNs: Long)
internal data class BenchPulseEvidence(val pulse: BenchPulseTimes?, val issues: List<String>)

/** Verifies recorded command bytes and logged decoded ACK events, without inferring physical motion. */
internal fun extractBenchPulse(snapshot: BenchMeasurementSnapshot): BenchPulseEvidence {
    val issues = mutableListOf<String>()
    if (snapshot.dropped != 0L) issues += "measurement_dropped"
    if (snapshot.endReason != "operator") issues += "recording_interrupted"
    val endTotal = try { Math.addExact(snapshot.usb.dropped, snapshot.usb.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
    val dropped = usbRecordingDropped(snapshot.usbStartTotal, endTotal, snapshot.usb.entries.size)
    if (dropped == null || dropped != 0L) issues += "usb_missing"
    val entries = usbRecordingSuffix(snapshot.usbStartTotal, endTotal, snapshot.usb).entries
    fun events(name: String): List<UsbTraceEntry> = entries.filter { e ->
        e.kind == "bench" && e.detail?.split(' ')?.contains("event=$name") == true
    }
    fun field(entry: UsbTraceEntry, name: String): String? = entry.detail?.split(' ')
        ?.singleOrNull { it.startsWith("$name=") }?.substringAfter('=')
    val commit = events("bench_commit").singleOrNull()
    val ack = events("bench_ack").singleOrNull()
    val zero = events("bench_zero_commit").singleOrNull()
    val zeroAck = events("bench_zero_ack").singleOrNull()
    val end = events("bench_end").singleOrNull()
    if (commit == null || ack == null || zero == null || zeroAck == null || end == null) issues += "pulse_events_missing_or_multiple"
    if (issues.isNotEmpty()) return BenchPulseEvidence(null, issues)
    val c = checkNotNull(commit); val a = checkNotNull(ack); val z = checkNotNull(zero); val za = checkNotNull(zeroAck); val e = checkNotNull(end)
    val seq = field(c, "sequence")?.toIntOrNull()
    val zeroSeq = field(z, "sequence")?.toIntOrNull()
    val speed = field(c, "yaw_tenths")?.toIntOrNull()
    val duration = field(c, "duration_ms")?.toIntOrNull()
    if (seq == null || seq !in 1..65533 || zeroSeq != seq + 1 || field(a, "sequence")?.toIntOrNull() != seq ||
        field(za, "sequence")?.toIntOrNull() != zeroSeq || speed == null || speed !in -100..100 || speed == 0 ||
        duration == null || duration !in 1..250 || field(c, "pitch_tenths") != "0" || field(c, "roll_tenths") != "0" ||
        field(e, "cancelled") != "false" || field(e, "nonzero_ack") != "true" || field(e, "zero_ack") != "true" ||
        field(e, "channel_known") != "true" || field(e, "error") != "null") issues += "pulse_invalid"
    if (issues.isNotEmpty()) return BenchPulseEvidence(null, issues)
    if (entries.any { it.kind == "manual_start" || it.kind == "follow" ||
            (it.kind == "out" && it.context.phase == "write" && it.context.djiSequence !in setOf(seq!! - 1, seq, zeroSeq, zeroSeq!! + 1)) })
        return BenchPulseEvidence(null, listOf("other_operation"))
    fun writes(sequence: Int, yaw: Int): List<UsbTraceEntry>? {
        val packet = DjiRsSpeedCodec.encodeTakeover(sequence, yaw, 0, 0, false)
        val expected = packet.indices.step(CLASSIC_CAN_BYTES).map { offset ->
            (ClassicCanFrame(0x223, packet.copyOfRange(offset, minOf(offset + CLASSIC_CAN_BYTES, packet.size))).encode() + "\r").toByteArray(Charsets.US_ASCII)
        }
        val actual = entries.filter { it.kind == "out" && it.context.phase == "write" && it.context.djiSequence == sequence }
        if (actual.size != expected.size) return null
        if (actual.indices.any { i ->
            val entry = actual[i]
            entry.context.fragment != i || entry.truncatedBytes != 0 || entry.requested != expected[i].size ||
                entry.actual != expected[i].size || !entry.bytes.contentEquals(expected[i]) || entry.endNs < entry.startNs ||
                (i > 0 && entry.startNs < actual[i - 1].endNs)
        }) return null
        return actual
    }
    val speedWrites = writes(checkNotNull(seq), checkNotNull(speed))
    val zeroWrites = writes(checkNotNull(zeroSeq), 0)
    if (speedWrites == null || zeroWrites == null) return BenchPulseEvidence(null, listOf("raw_out_mismatch"))
    if (!(snapshot.startedNs <= c.startNs && c.startNs <= speedWrites.first().startNs && speedWrites.last().endNs <= a.startNs &&
        a.startNs <= z.startNs && z.startNs <= zeroWrites.first().startNs && zeroWrites.last().endNs <= za.startNs &&
        za.startNs <= e.startNs && e.startNs <= snapshot.stoppedNs)) return BenchPulseEvidence(null, listOf("event_order"))
    return BenchPulseEvidence(BenchPulseTimes(checkNotNull(speed), checkNotNull(duration), speedWrites.first().startNs,
        speedWrites.last().endNs, a.startNs, zeroWrites.first().startNs, zeroWrites.last().endNs, za.startNs), emptyList())
}

internal data class BenchSeriesEvidence(val pulses: List<BenchPulseTimes>, val issues: List<String>)

/** All pulses in one recording must be complete and unambiguous. */
internal fun extractBenchSeries(snapshot: BenchMeasurementSnapshot): BenchSeriesEvidence {
    if (snapshot.dropped != 0L || snapshot.endReason != "operator") return BenchSeriesEvidence(emptyList(), listOf("recording_incomplete"))
    val endTotal = try { Math.addExact(snapshot.usb.dropped, snapshot.usb.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
    if (usbRecordingDropped(snapshot.usbStartTotal, endTotal, snapshot.usb.entries.size) != 0L)
        return BenchSeriesEvidence(emptyList(), listOf("usb_missing"))
    val entries = usbRecordingSuffix(snapshot.usbStartTotal, endTotal, snapshot.usb).entries
    val groups = mutableListOf<List<UsbTraceEntry>>()
    var start: Int? = null
    for ((index, entry) in entries.withIndex()) {
        if (entry.kind != "bench") continue
        val parts = entry.detail?.split(' ') ?: emptyList()
        when {
            "event=bench_commit" in parts -> {
                if (start != null) return BenchSeriesEvidence(emptyList(), listOf("nested_pulse"))
                start = index
            }
            "event=bench_end" in parts -> {
                val begin = start ?: return BenchSeriesEvidence(emptyList(), listOf("unmatched_pulse_end"))
                groups += entries.subList(begin, index + 1)
                start = null
            }
            start == null && parts.any { it.startsWith("event=bench_") && it != "event=bench_yaw" } ->
                return BenchSeriesEvidence(emptyList(), listOf("unmatched_pulse_event"))
        }
    }
    if (start != null || groups.isEmpty()) return BenchSeriesEvidence(emptyList(), listOf("incomplete_pulse"))
    val pulses = mutableListOf<BenchPulseTimes>()
    val allowedSequences = mutableSetOf<Int>()
    for (group in groups) {
        // The global ring was checked above; the local view contains every entry of this pulse.
        val local = snapshot.copy(usbStartTotal = 0, usb = ru.university.dronecv.weact.UsbTraceSnapshot(0, group))
        val parsed = extractBenchPulse(local)
        if (parsed.pulse == null) return BenchSeriesEvidence(emptyList(), parsed.issues)
        val commit = group.first()
        val seq = commit.detail?.split(' ')?.singleOrNull { it.startsWith("sequence=") }?.substringAfter('=')?.toIntOrNull()
            ?: return BenchSeriesEvidence(emptyList(), listOf("pulse_invalid"))
        if ((seq - 1..seq + 2).any { it in allowedSequences }) return BenchSeriesEvidence(emptyList(), listOf("reused_sequence"))
        if (pulses.lastOrNull()?.let { it.zeroAcceptedNs > parsed.pulse.firstOutStartNs } == true)
            return BenchSeriesEvidence(emptyList(), listOf("pulse_order"))
        allowedSequences += (seq - 1..seq + 2)
        pulses += parsed.pulse
    }
    if (entries.any { it.kind == "manual_start" || it.kind == "follow" ||
            (it.kind == "out" && it.context.phase == "write" && it.context.djiSequence !in allowedSequences) })
        return BenchSeriesEvidence(emptyList(), listOf("other_operation"))
    return BenchSeriesEvidence(pulses, emptyList())
}

internal data class PlanarPulseTimes(val yawTenths: Int, val pitchTenths: Int, val durationMs: Int,
    val firstOutStartNs: Long, val lastOutEndNs: Long, val acceptedNs: Long,
    val zeroFirstOutStartNs: Long, val zeroLastOutEndNs: Long, val zeroAcceptedNs: Long, val sequence: Int)
internal data class PlanarExtractResult(val pulse: PlanarPulseTimes?, val issues: List<String>)

internal fun extractPlanarPulse(snapshot: BenchMeasurementSnapshot): PlanarExtractResult {
    val issues = mutableListOf<String>()
    if (snapshot.dropped != 0L) issues += "measurement_dropped"
    if (snapshot.endReason != "operator") issues += "recording_interrupted"
    val endTotal = try { Math.addExact(snapshot.usb.dropped, snapshot.usb.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
    val dropped = usbRecordingDropped(snapshot.usbStartTotal, endTotal, snapshot.usb.entries.size)
    if (dropped == null || dropped != 0L) issues += "usb_missing"
    val entries = usbRecordingSuffix(snapshot.usbStartTotal, endTotal, snapshot.usb).entries
    fun events(name: String): List<UsbTraceEntry> = entries.filter { e ->
        e.kind == "bench" && e.detail?.split(' ')?.contains("event=$name") == true
    }
    fun field(entry: UsbTraceEntry, name: String): String? = entry.detail?.split(' ')
        ?.singleOrNull { it.startsWith("$name=") }?.substringAfter('=')
    val commit = events("bench_commit").singleOrNull()
    val ack = events("bench_ack").singleOrNull()
    val zero = events("bench_zero_commit").singleOrNull()
    val zeroAck = events("bench_zero_ack").singleOrNull()
    val end = events("bench_end").singleOrNull()
    if (commit == null || ack == null || zero == null || zeroAck == null || end == null) issues += "pulse_events_missing_or_multiple"
    if (issues.isNotEmpty()) return PlanarExtractResult(null, issues)
    val c = checkNotNull(commit); val a = checkNotNull(ack); val z = checkNotNull(zero); val za = checkNotNull(zeroAck); val e = checkNotNull(end)
    val seq = field(c, "sequence")?.toIntOrNull()
    val zeroSeq = field(z, "sequence")?.toIntOrNull()
    val speed = field(c, "yaw_tenths")?.toIntOrNull()
    val pitch = field(c, "pitch_tenths")?.toIntOrNull()
    val duration = field(c, "duration_ms")?.toIntOrNull()
    if (seq == null || seq !in 1..65533 || zeroSeq != seq + 1 || field(a, "sequence")?.toIntOrNull() != seq ||
        field(za, "sequence")?.toIntOrNull() != zeroSeq || speed == null || speed !in -300..300 || pitch == null || pitch !in -300..300 || speed * speed + pitch * pitch !in 1..90000 ||
        duration == null || duration !in 1..250 || field(c, "roll_tenths") != "0" ||
        field(e, "cancelled") != "false" || field(e, "nonzero_ack") != "true" || field(e, "zero_ack") != "true" ||
        field(e, "channel_known") != "true" || field(e, "error") != "null") issues += "pulse_invalid"
    if (issues.isNotEmpty()) return PlanarExtractResult(null, issues)
    if (entries.any { it.kind == "manual_start" || it.kind == "follow" ||
            (it.kind == "out" && it.context.phase == "write" && it.context.djiSequence !in setOf(seq!! - 1, seq, zeroSeq, zeroSeq!! + 1)) })
        return PlanarExtractResult(null, listOf("other_operation"))
    fun writes(sequence: Int, yaw: Int, pitch: Int): List<UsbTraceEntry>? {
        val packet = DjiRsSpeedCodec.encodeTakeover(sequence, yaw, 0, pitch, false)
        val expected = packet.indices.step(CLASSIC_CAN_BYTES).map { offset ->
            (ClassicCanFrame(0x223, packet.copyOfRange(offset, minOf(offset + CLASSIC_CAN_BYTES, packet.size))).encode() + "\r").toByteArray(Charsets.US_ASCII)
        }
        val actual = entries.filter { it.kind == "out" && it.context.phase == "write" && it.context.djiSequence == sequence }
        if (actual.size != expected.size) return null
        if (actual.indices.any { i ->
            val entry = actual[i]
            entry.context.fragment != i || entry.truncatedBytes != 0 || entry.requested != expected[i].size ||
                entry.actual != expected[i].size || !entry.bytes.contentEquals(expected[i]) || entry.endNs < entry.startNs ||
                (i > 0 && entry.startNs < actual[i - 1].endNs)
        }) return null
        return actual
    }
    val speedWrites = writes(checkNotNull(seq), checkNotNull(speed), checkNotNull(pitch))
    val zeroWrites = writes(checkNotNull(zeroSeq), 0, 0)
    if (speedWrites == null || zeroWrites == null) return PlanarExtractResult(null, listOf("raw_out_mismatch"))
    if (!(snapshot.startedNs <= c.startNs && c.startNs <= speedWrites.first().startNs && speedWrites.last().endNs <= a.startNs &&
        a.startNs <= z.startNs && z.startNs <= zeroWrites.first().startNs && zeroWrites.last().endNs <= za.startNs &&
        za.startNs <= e.startNs && e.startNs <= snapshot.stoppedNs)) return PlanarExtractResult(null, listOf("event_order"))
    return PlanarExtractResult(PlanarPulseTimes(checkNotNull(speed), checkNotNull(pitch), checkNotNull(duration), speedWrites.first().startNs,
        speedWrites.last().endNs, a.startNs, zeroWrites.first().startNs, zeroWrites.last().endNs, za.startNs, checkNotNull(seq)), emptyList())
}

internal data class PlanarSeriesEvidence(val pulses: List<PlanarPulseTimes>, val issues: List<String>)

/** All pulses in one recording must be complete and unambiguous. */
internal fun extractPlanarSeries(snapshot: BenchMeasurementSnapshot): PlanarSeriesEvidence {
    if (snapshot.dropped != 0L || snapshot.endReason != "operator") return PlanarSeriesEvidence(emptyList(), listOf("recording_incomplete"))
    val endTotal = try { Math.addExact(snapshot.usb.dropped, snapshot.usb.entries.size.toLong()) } catch (_: ArithmeticException) { -1L }
    if (usbRecordingDropped(snapshot.usbStartTotal, endTotal, snapshot.usb.entries.size) != 0L)
        return PlanarSeriesEvidence(emptyList(), listOf("usb_missing"))
    val entries = usbRecordingSuffix(snapshot.usbStartTotal, endTotal, snapshot.usb).entries
    val groups = mutableListOf<List<UsbTraceEntry>>()
    var start: Int? = null
    for ((index, entry) in entries.withIndex()) {
        if (entry.kind != "bench") continue
        val parts = entry.detail?.split(' ') ?: emptyList()
        when {
            "event=bench_commit" in parts -> {
                if (start != null) return PlanarSeriesEvidence(emptyList(), listOf("nested_pulse"))
                start = index
            }
            "event=bench_end" in parts -> {
                val begin = start ?: return PlanarSeriesEvidence(emptyList(), listOf("unmatched_pulse_end"))
                groups += entries.subList(begin, index + 1)
                start = null
            }
            start == null && parts.any { it.startsWith("event=bench_") && it != "event=bench_yaw" } ->
                return PlanarSeriesEvidence(emptyList(), listOf("unmatched_pulse_event"))
        }
    }
    if (start != null || groups.isEmpty()) return PlanarSeriesEvidence(emptyList(), listOf("incomplete_pulse"))
    val pulses = mutableListOf<PlanarPulseTimes>()
    val allowedSequences = mutableSetOf<Int>()
    for (group in groups) {
        // The global ring was checked above; the local view contains every entry of this pulse.
        val local = snapshot.copy(usbStartTotal = 0, usb = ru.university.dronecv.weact.UsbTraceSnapshot(0, group))
        val parsed = extractPlanarPulse(local)
        if (parsed.pulse == null) return PlanarSeriesEvidence(emptyList(), parsed.issues)
        val commit = group.first()
        val seq = commit.detail?.split(' ')?.singleOrNull { it.startsWith("sequence=") }?.substringAfter('=')?.toIntOrNull()
            ?: return PlanarSeriesEvidence(emptyList(), listOf("pulse_invalid"))
        if ((seq - 1..seq + 2).any { it in allowedSequences }) return PlanarSeriesEvidence(emptyList(), listOf("reused_sequence"))
        if (pulses.lastOrNull()?.let { it.zeroAcceptedNs > parsed.pulse.firstOutStartNs } == true)
            return PlanarSeriesEvidence(emptyList(), listOf("pulse_order"))
        allowedSequences += (seq - 1..seq + 2)
        pulses += parsed.pulse
    }
    val speedSequences = groups.flatMap { group ->
        val seq = group.first().detail?.split(' ')?.singleOrNull { it.startsWith("sequence=") }
            ?.substringAfter('=')?.toIntOrNull() ?: return PlanarSeriesEvidence(emptyList(), listOf("pulse_invalid"))
        listOf(seq, seq + 1)
    }.toSet()
    for (sequence in speedSequences) {
        fun isWrite(entry: UsbTraceEntry) = entry.kind == "out" && entry.context.phase == "write" && entry.context.djiSequence == sequence
        if (entries.count(::isWrite) != groups.sumOf { group -> group.count(::isWrite) })
            return PlanarSeriesEvidence(emptyList(), listOf("other_operation"))
    }
    if (entries.any { it.kind == "manual_start" || it.kind == "follow" ||
            (it.kind == "out" && it.context.phase == "write" && it.context.djiSequence !in allowedSequences) })
        return PlanarSeriesEvidence(emptyList(), listOf("other_operation"))
    return PlanarSeriesEvidence(pulses, emptyList())
}
