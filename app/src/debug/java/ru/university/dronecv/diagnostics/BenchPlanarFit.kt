package ru.university.dronecv.diagnostics

import kotlin.math.abs
import kotlin.math.sqrt
import ru.university.dronecv.camera.ExposureEvidence
import ru.university.dronecv.follow.FollowPlaneControl

internal data class PlanarPulseEvidence(val times: PlanarPulseTimes, val visualStartNs: Long, val visualEndNs: Long,
    val deltaX: Double, val deltaY: Double, val commandYawDegrees: Double, val commandPitchDegrees: Double,
    val stopPathRad: Double)
internal data class BenchPlanarFitCandidate(val recordingId: String, val device: String, val sensor: String,
    val geometry: ExposureEvidence, val bias: List<Double>, val quietRms: Double, val jacobian: FollowPlaneControl,
    val observedMaxRate: Double, val observedMaxVectorAcceleration: Double, val maxStopPathRad: Double,
    val maxTestedSpeedTenths: Int, val pulses: List<PlanarPulseEvidence>, val fitResidual: Double,
    val analysisEndNs: Long, val sealGapNs: Long, val referenceRms: Double)
internal data class BenchPlanarFitResult(val candidate: BenchPlanarFitCandidate?, val issues: List<String>)

internal data class PlanarRefit(val jacobian: FollowPlaneControl, val residual: Double)
internal fun refitPlanarEvidence(pulses: List<PlanarPulseEvidence>, maxRelativeSpread: Double = 0.4): PlanarRefit? {
    if (!maxRelativeSpread.isFinite() || maxRelativeSpread <= 0 || pulses.size != 8 ||
        pulses.zipWithNext().any { (a, b) -> a.visualEndNs > b.visualStartNs }) return null
    val sequences = mutableSetOf<Int>()
    val directions = pulses.map { e ->
        val p = e.times
        if (e.visualStartNs <= 0 || p.sequence !in 1..65533 ||
            (p.sequence - 1..p.sequence + 2).any { !sequences.add(it) } || p.yawTenths !in -300..300 || p.pitchTenths !in -300..300 ||
            p.yawTenths * p.yawTenths + p.pitchTenths * p.pitchTenths !in 1..90000 || p.durationMs !in 1..250 ||
            !(e.visualStartNs <= p.firstOutStartNs && p.firstOutStartNs <= p.lastOutEndNs && p.lastOutEndNs <= p.acceptedNs &&
              p.acceptedNs <= p.zeroFirstOutStartNs && p.zeroFirstOutStartNs <= p.zeroLastOutEndNs &&
              p.zeroLastOutEndNs <= p.zeroAcceptedNs && p.zeroAcceptedNs <= e.visualEndNs) ||
            listOf(e.deltaX, e.deltaY, e.commandYawDegrees, e.commandPitchDegrees, e.stopPathRad).any { !it.isFinite() } || e.stopPathRad < 0) return null
        val duration = (p.zeroFirstOutStartNs - p.firstOutStartNs) / 1e9
        if (duration <= 0 || duration > p.durationMs / 1000.0 + 0.05 || abs(e.commandYawDegrees - p.yawTenths / 10.0 * duration) > 1e-9 ||
            abs(e.commandPitchDegrees - p.pitchTenths / 10.0 * duration) > 1e-9) return null
        (if (p.yawTenths > 0) 1 else if (p.yawTenths < 0) -1 else 0) to
            (if (p.pitchTenths > 0) 1 else if (p.pitchTenths < 0) -1 else 0)
    }.toSet()
    if (!directions.containsAll(setOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1))) return null
    // Fit only cardinal pulses; diagonals independently check the joint response.
    val axes = pulses.filter { it.times.yawTenths == 0 || it.times.pitchTenths == 0 }
    val sy = axes.sumOf { it.commandYawDegrees * it.commandYawDegrees }
    val sp = axes.sumOf { it.commandPitchDegrees * it.commandPitchDegrees }
    if (sy <= 0 || sp <= 0) return null
    val xx = axes.sumOf { it.commandYawDegrees * it.deltaX } / sy
    val yx = axes.sumOf { it.commandYawDegrees * it.deltaY } / sy
    val xy = axes.sumOf { it.commandPitchDegrees * it.deltaX } / sp
    val yy = axes.sumOf { it.commandPitchDegrees * it.deltaY } / sp
    val plane = try { FollowPlaneControl(xx, xy, yx, yy) } catch (_: IllegalArgumentException) { return null }
    val residuals = pulses.map { e ->
        val px = xx * e.commandYawDegrees + xy * e.commandPitchDegrees
        val py = yx * e.commandYawDegrees + yy * e.commandPitchDegrees
        val error = sqrt((e.deltaX - px) * (e.deltaX - px) + (e.deltaY - py) * (e.deltaY - py))
        val response = sqrt(px * px + py * py)
        if (!error.isFinite() || response < 1e-6 || error > response * maxRelativeSpread) return null
        error / response
    }
    return PlanarRefit(plane, residuals.max())
}

internal fun planarBiasSpread(bias: List<Double>, windows: List<List<Double>>, quietRms: Double): Double? {
    if (bias.size != 3 || windows.isEmpty() || windows.any { it.size != 3 } ||
        (bias + windows.flatten() + quietRms).any { !it.isFinite() } || quietRms < 0) return null
    val spread = windows.maxOf { window -> sqrt(window.zip(bias).sumOf { (a, b) -> (a - b) * (a - b) }) }
    return spread.takeIf { it <= maxOf(0.001, 3 * quietRms) }
}

/** Empirical local response, valid only for this mount, scene, camera geometry and tested command envelope.
 * Commands are integrated from complete packet start to zero packet start; transport latency and mechanical
 * settling appear in the residual. This is not a measurement of absolute angle or travel limits. */
internal fun fitPlanarBenchMeasurement(snapshot: BenchMeasurementSnapshot, confirmedStationary: Boolean,
    confirmedMount: Boolean, limits: BenchFitLimits = BenchFitLimits()): BenchPlanarFitResult {
    fun reject(reason: String) = BenchPlanarFitResult(null, listOf(reason))
    if (!confirmedStationary) return reject("stillness_not_confirmed")
    if (!confirmedMount) return reject("mount_not_confirmed")
    if (snapshot.id.isBlank() || snapshot.device.isBlank() || snapshot.sensor.isBlank()) return reject("binding_missing")
    if (snapshot.startedNs <= 0 || snapshot.stoppedNs <= snapshot.startedNs) return reject("recording_time_invalid")
    val series = extractPlanarSeries(snapshot)
    if (series.issues.isNotEmpty()) return BenchPlanarFitResult(null, series.issues)
    val dirs = series.pulses.map { (if (it.yawTenths > 0) 1 else if (it.yawTenths < 0) -1 else 0) to
        (if (it.pitchTenths > 0) 1 else if (it.pitchTenths < 0) -1 else 0) }.toSet()
    if (!dirs.containsAll(setOf(1 to 0, -1 to 0, 0 to 1, 0 to -1, 1 to 1, 1 to -1, -1 to 1, -1 to -1)))
        return reject("directions_missing")
    if (snapshot.records.any { it is BenchRecord.Loss }) return reject("recorded_loss")
    val gyro = snapshot.records.filterIsInstance<BenchRecord.Gyro>()
    val rawVisuals = snapshot.records.filterIsInstance<BenchRecord.Visual>()
    val visuals = mutableListOf<BenchRecord.Visual>()
    for (v in rawVisuals) {
        val previous = visuals.lastOrNull()
        if (previous != null && v.sequence == previous.sequence && v.timestampNs == previous.timestampNs) {
            if (v.source != previous.source || v.generation != previous.generation || v.track != previous.track ||
                v.width != previous.width || v.height != previous.height ||
                v.geometry != previous.geometry || v.receiveNs < previous.receiveNs ||
                (v.lastYoloNs ?: 0) < (previous.lastYoloNs ?: 0)) return reject("ambiguous_visual_correction")
            visuals[visuals.lastIndex] = v
        } else visuals += v
    }
    if (gyro.size < 2 || visuals.size < 2) return reject("insufficient_samples")
    if (gyro.any { it.timestampNs < snapshot.startedNs || it.timestampNs > snapshot.stoppedNs || it.receiveNs < it.timestampNs ||
            it.receiveNs - it.timestampNs > limits.maxReceiveDelayNs || it.accuracy <= 0 || !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() } ||
        gyro.zipWithNext().any { (a, b) -> b.timestampNs <= a.timestampNs || b.timestampNs - a.timestampNs > limits.maxGapNs }) return reject("gyro_clock_or_gap")
    val first = visuals.first()
    val geometry = first.geometry ?: return reject("geometry_missing")
    fun sameGeometry(g: ExposureEvidence): Boolean = g.result == geometry.result && g.width == geometry.width && g.height == geometry.height && g.crop == geometry.crop && g.rotation == geometry.rotation
    if (geometry.result.logicalId.isNullOrBlank() || geometry.result.physicalId.isNullOrBlank() || geometry.result.zoom == null ||
        !geometry.result.zoom.isFinite() || geometry.result.zoom <= 0 || geometry.result.sensorCrop.isNullOrBlank() || !geometry.result.stabilizationOff ||
        geometry.width <= 0 || geometry.height <= 0 || geometry.crop.size != 4) return reject("geometry_invalid")
    if (rawVisuals.any { v -> val t = v.timestampNs; val g = v.geometry
            t == null || t < snapshot.startedNs || t > snapshot.stoppedNs || v.receiveNs < t || v.receiveNs - t >= limits.maxVisualGapNs ||
                v.timebase != "ELAPSED_REALTIME" || v.issue != null || v.normalizedError?.isFinite() != true || v.normalizedErrorY?.isFinite() != true || v.track == null ||
                v.width <= 0 || v.height <= 0 || v.width != first.width || v.height != first.height ||
                v.x?.isFinite() != true || v.y?.isFinite() != true || v.x < 0 || v.x >= v.width || v.y < 0 || v.y >= v.height ||
                abs(v.normalizedError - (v.x - v.width / 2.0) / v.width) > 1e-9 ||
                abs(v.normalizedErrorY - (v.y - v.height / 2.0) / v.height) > 1e-9 ||
                v.lastYoloNs == null || v.lastYoloNs > t || t - v.lastYoloNs >= 1_000_000_000L ||
                v.source != first.source || v.generation != first.generation || v.track != first.track || g == null ||
                g.source != v.source || g.captureNs != t || !sameGeometry(g) } ||
        visuals.zipWithNext().any { (a, b) -> b.sequence <= a.sequence || b.timestampNs!! <= a.timestampNs!! || b.timestampNs - a.timestampNs > limits.maxVisualGapNs }) return reject("visual_source_geometry_or_gap")
    val horizon = gyro.last().timestampNs
    if (snapshot.stoppedNs < horizon || snapshot.stoppedNs - horizon > limits.maxGapNs ||
        rawVisuals.any { it.timestampNs == null || it.timestampNs > horizon } ||
        series.pulses.any { it.firstOutStartNs > horizon || it.lastOutEndNs > horizon || it.acceptedNs > horizon ||
            it.zeroFirstOutStartNs > horizon || it.zeroLastOutEndNs > horizon || it.zeroAcceptedNs > horizon } ||
        snapshot.usb.entries.any { it.kind == "out" && it.context.phase == "write" && it.endNs > horizon })
        return reject("analysis_horizon_invalid")
    val firstOut = series.pulses.first().firstOutStartNs
    if (firstOut <= 1_000_000_000L || firstOut - 1_000_000_000L < snapshot.startedNs) return reject("reference_window_missing")
    fun quiet(a: Long, b: Long) = analyzeQuietWindow(gyro, a, b, limits.maxGapNs, limits.maxReceiveDelayNs, 3,
        limits.maxQuietRms, limits.maxQuietMean, true)
    val reference = quiet(firstOut - 1_000_000_000L, firstOut - 1)
    if (reference.issues.isNotEmpty()) return reject("reference_window_invalid")
    val bias = checkNotNull(reference.biasRadPerSecond)
    val referenceRms = checkNotNull(reference.rmsRadPerSecond)
    val threshold = maxOf(limits.onsetRate, referenceRms * 4)
    val rateError = maxOf(0.0005, referenceRms * 2)
    if (!threshold.isFinite() || !rateError.isFinite()) return reject("reference_window_invalid")
    fun relativeRms(window: QuietWindowResult): Double {
        val mean = checkNotNull(window.biasRadPerSecond); val rms = checkNotNull(window.rmsRadPerSecond)
        return sqrt(rms * rms + mean.zip(bias).sumOf { (x, y) -> (x - y) * (x - y) })
    }
    fun vector(s: BenchRecord.Gyro) = listOf(s.x.toDouble(), s.y.toDouble(), s.z.toDouble())
    fun magnitude(s: BenchRecord.Gyro) = sqrt(vector(s).zip(bias).sumOf { (x, y) -> (x - y) * (x - y) })
    fun path(lo: Long, hi: Long): Double? {
        if (lo > hi || gyro.first().timestampNs > lo || gyro.last().timestampNs < hi) return null
        val result = gyro.zipWithNext().sumOf { (a, b) ->
            val left = maxOf(a.timestampNs, lo); val right = minOf(b.timestampNs, hi)
            if (left >= right) 0.0 else maxOf(magnitude(a), magnitude(b)) * (right - left) / 1e9
        }
        return result.takeIf { it.isFinite() }
    }
    data class Data(val evidence: PlanarPulseEvidence, val relativeBefore: Double, val relativeAfter: Double,
        val maxRate: Double, val maxAcceleration: Double)
    val data = mutableListOf<Data>()
    for ((i, pulse) in series.pulses.withIndex()) {
        val beforeEnd = pulse.firstOutStartNs
        val beforeStart = beforeEnd - limits.quietNs
        val terminalEnd = if (i + 1 < series.pulses.size) series.pulses[i + 1].firstOutStartNs else horizon
        val terminalStart = terminalEnd - limits.quietNs
        if (beforeStart < snapshot.startedNs || terminalStart < pulse.zeroAcceptedNs ||
            (i > 0 && beforeStart < series.pulses[i - 1].zeroAcceptedNs)) return reject("quiet_window_missing")
        val before = quiet(beforeStart, beforeEnd - 1)
        val terminal = quiet(terminalStart, if (i + 1 < series.pulses.size) terminalEnd - 1 else terminalEnd)
        if (before.issues.isNotEmpty() || terminal.issues.isNotEmpty()) return reject("quiet_window_invalid")
        val relBefore = relativeRms(before); val relAfter = relativeRms(terminal)
        if (!relBefore.isFinite() || !relAfter.isFinite() || relBefore >= threshold || relAfter >= threshold)
            return reject("quiet_relative_rms_exceeded")
        val start = visuals.lastOrNull { it.timestampNs!! >= beforeStart && it.timestampNs < beforeEnd }
            ?: return reject("visual_before_missing")
        val end = visuals.lastOrNull { it.timestampNs!! >= terminalStart &&
            if (i + 1 < series.pulses.size) it.timestampNs < terminalEnd else it.timestampNs <= terminalEnd }
            ?: return reject("visual_after_missing")
        val beginNs = checkNotNull(start.timestampNs); val endNs = checkNotNull(end.timestampNs)
        val observedPath = path(beforeEnd, terminalEnd) ?: return reject("gyro_boundary_missing")
        // Empirical excess above the reference-noise threshold; not a physical motion bound.
        val excessPath = gyro.zipWithNext().sumOf { (a, b) ->
            if (a.timestampNs < beforeEnd || b.timestampNs > terminalEnd) 0.0 else {
                maxOf(0.0, minOf(magnitude(a), magnitude(b)) - threshold) * (b.timestampNs - a.timestampNs) / 1e9
            }
        }
        if (!excessPath.isFinite() || excessPath < limits.minAngle) return reject("insufficient_motion")
        val startEdge = path(beginNs, beforeEnd)?.plus(rateError * (beforeEnd - beginNs) / 1e9)
            ?: return reject("gyro_boundary_missing")
        val endEdge = path(endNs, terminalEnd)?.plus(rateError * (terminalEnd - endNs) / 1e9)
            ?: return reject("gyro_boundary_missing")
        if (!startEdge.isFinite() || !endEdge.isFinite() || startEdge / observedPath > 0.05 || endEdge / observedPath > 0.05)
            return reject("visual_boundary_uncertain")
        val tail = path(pulse.zeroFirstOutStartNs, terminalEnd) ?: return reject("gyro_boundary_missing")
        val pairs = gyro.zipWithNext().filter { (a, b) -> a.timestampNs < terminalEnd && b.timestampNs > beforeStart }
        if (pairs.isEmpty()) return reject("gyro_boundary_missing")
        val maxRate = pairs.maxOf { (a, b) -> maxOf(magnitude(a), magnitude(b)) }
        val maxAcceleration = pairs.maxOf { (a, b) ->
            sqrt(vector(a).zip(vector(b)).sumOf { (x, y) -> (y - x) * (y - x) }) / ((b.timestampNs - a.timestampNs) / 1e9)
        }
        val duration = (pulse.zeroFirstOutStartNs - pulse.firstOutStartNs) / 1e9
        if (!duration.isFinite() || duration <= 0 || duration > pulse.durationMs / 1000.0 + 0.05) return reject("command_duration_invalid")
        val evidence = PlanarPulseEvidence(pulse, beginNs, endNs,
            checkNotNull(end.normalizedError) - checkNotNull(start.normalizedError),
            checkNotNull(end.normalizedErrorY) - checkNotNull(start.normalizedErrorY),
            pulse.yawTenths / 10.0 * duration, pulse.pitchTenths / 10.0 * duration, tail)
        data += Data(evidence, relBefore, relAfter, maxRate, maxAcceleration)
    }
    val refit = refitPlanarEvidence(data.map { it.evidence }, limits.maxRelativeSpread) ?: return reject("response_inconsistent")
    val maxRate = data.maxOf { it.maxRate }
    val maxAcceleration = data.maxOf { it.maxAcceleration }
    if (!maxRate.isFinite() || !maxAcceleration.isFinite() || maxRate <= 0 || maxAcceleration <= 0) return reject("gyro_dynamics_invalid")
    val maxTested = data.minOf { d -> sqrt((d.evidence.times.yawTenths * d.evidence.times.yawTenths +
        d.evidence.times.pitchTenths * d.evidence.times.pitchTenths).toDouble()).toInt() }
    val quietRms = maxOf(referenceRms, data.maxOf { maxOf(it.relativeBefore, it.relativeAfter) })
    return BenchPlanarFitResult(BenchPlanarFitCandidate(snapshot.id, snapshot.device, snapshot.sensor, geometry, bias,
        quietRms, refit.jacobian, maxRate, maxAcceleration, data.maxOf { it.evidence.stopPathRad }, maxTested,
        data.map { it.evidence }, refit.residual, horizon, snapshot.stoppedNs - horizon, referenceRms), emptyList())
}
