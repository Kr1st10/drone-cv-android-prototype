package ru.university.dronecv.diagnostics

import kotlin.math.abs
import kotlin.math.sqrt
import ru.university.dronecv.camera.ExposureEvidence

internal data class BenchFitLimits(
    val quietNs: Long = 300_000_000L,
    val maxGapNs: Long = 50_000_000L,
    val maxReceiveDelayNs: Long = 100_000_000L,
    val maxVisualGapNs: Long = 250_000_000L,
    val maxQuietRms: Double = 0.02,
    val maxQuietMean: Double = 0.05,
    val onsetRate: Double = 0.003,
    val minAngle: Double = 0.002,
    val maxOffAxisFraction: Double = 0.35,
    val maxRelativeSpread: Double = 0.4,
)

internal data class BenchInterval(val fromNs: Long, val toNs: Long)
internal data class BenchFitPulse(val yawTenths: Int, val angleRad: Double, val visualChange: Double,
    val onset: BenchInterval, val stop: BenchInterval, val commandResponseRadPerSecond: Double, val stopTailRad: Double)
internal data class BenchFitCandidate(val recordingId: String, val sensor: String, val device: String,
    val geometry: ExposureEvidence, val gyroAxis: List<Double>, val bias: List<Double>,
    val normalizedPerRadian: Double, val maxTestedSpeedTenths: Int, val pulses: List<BenchFitPulse>,
    val quietRms: Double, val observedMaxRate: Double, val observedMaxAcceleration: Double)
internal data class BenchFitResult(val candidate: BenchFitCandidate?, val issues: List<String>)

/** Evidence from one operator-confirmed, stationary target and a complete signed series. */
internal fun fitBenchSeries(snapshot: BenchMeasurementSnapshot, operatorConfirmedStill: Boolean,
    limits: BenchFitLimits = BenchFitLimits()): BenchFitResult {
    fun reject(reason: String) = BenchFitResult(null, listOf(reason))
    require(limits.quietNs > 0 && limits.maxGapNs > 0 && limits.maxReceiveDelayNs > 0 && limits.maxVisualGapNs > 0 &&
        listOf(limits.maxQuietRms, limits.maxQuietMean, limits.onsetRate, limits.minAngle, limits.maxOffAxisFraction, limits.maxRelativeSpread).all { it.isFinite() && it > 0 })
    if (!operatorConfirmedStill) return reject("stillness_not_confirmed")
    val series = extractBenchSeries(snapshot)
    if (series.issues.isNotEmpty()) return BenchFitResult(null, series.issues)
    if (series.pulses.none { it.yawTenths > 0 } || series.pulses.none { it.yawTenths < 0 }) return reject("both_directions_required")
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
                v.timebase != "ELAPSED_REALTIME" || v.issue != null || v.normalizedError?.isFinite() != true || v.track == null ||
                v.lastYoloNs == null || v.lastYoloNs > t || t - v.lastYoloNs >= 1_000_000_000L ||
                v.source != first.source || v.generation != first.generation || v.track != first.track || g == null ||
                g.source != v.source || g.captureNs != t || !sameGeometry(g) } ||
        visuals.zipWithNext().any { (a, b) -> b.sequence <= a.sequence || b.timestampNs!! <= a.timestampNs!! || b.timestampNs - a.timestampNs > limits.maxVisualGapNs }) return reject("visual_source_geometry_or_gap")
    data class Data(val pulse: BenchPulseTimes, val before: QuietWindowResult, val after: QuietWindowResult,
        val angle: List<Double>, val delta: Double, val samples: List<BenchRecord.Gyro>)
    val data = mutableListOf<Data>()
    for ((i, pulse) in series.pulses.withIndex()) {
        val beforeEnd = pulse.firstOutStartNs
        val beforeStart = beforeEnd - limits.quietNs
        val nextLimit = if (i + 1 < series.pulses.size) series.pulses[i + 1].firstOutStartNs - limits.quietNs else snapshot.stoppedNs
        if (beforeStart < snapshot.startedNs || nextLimit <= pulse.zeroAcceptedNs ||
            (i > 0 && beforeStart < series.pulses[i - 1].zeroAcceptedNs + limits.quietNs)) return reject("quiet_window_missing")
        fun quiet(a: Long, b: Long) = analyzeQuietWindow(gyro, a, b, limits.maxGapNs, limits.maxReceiveDelayNs, 3,
            limits.maxQuietRms, limits.maxQuietMean, true)
        val before = quiet(beforeStart, beforeEnd)
        if (before.issues.isNotEmpty()) return reject("quiet_window_invalid")
        val bias = checkNotNull(before.biasRadPerSecond)
        val threshold = maxOf(limits.onsetRate, checkNotNull(before.rmsRadPerSecond) * 4)
        fun correctedMagnitude(s: BenchRecord.Gyro): Double = sqrt(listOf(s.x.toDouble(), s.y.toDouble(), s.z.toDouble())
            .zip(bias).sumOf { (x, b) -> (x - b) * (x - b) })
        val afterStart = gyro.asSequence().map { it.timestampNs }.filter { it >= pulse.zeroAcceptedNs && it <= nextLimit - limits.quietNs }
            .firstOrNull { start -> quiet(start, start + limits.quietNs).issues.isEmpty() &&
                gyro.filter { it.timestampNs in start..start + limits.quietNs }.all { correctedMagnitude(it) < threshold } }
            ?: return reject("quiet_window_missing")
        if (gyro.any { it.timestampNs > afterStart + limits.quietNs && it.timestampNs <= nextLimit && correctedMagnitude(it) >= threshold })
            return reject("motion_after_quiet")
        val afterEnd = afterStart + limits.quietNs
        val after = quiet(afterStart, afterEnd)
        if (checkNotNull(after.biasRadPerSecond).zip(bias).any { (a, b) -> abs(a - b) > limits.maxQuietRms * 2 }) return reject("bias_drift")
        val beforeVisual = visuals.lastOrNull { it.timestampNs!! <= beforeEnd && it.timestampNs >= beforeStart } ?: return reject("visual_before_missing")
        val afterVisual = visuals.firstOrNull { it.timestampNs!! >= afterStart && it.timestampNs <= afterEnd } ?: return reject("visual_after_missing")
        val begin = checkNotNull(beforeVisual.timestampNs); val end = checkNotNull(afterVisual.timestampNs)
        fun component(s: BenchRecord.Gyro, axis: Int) = when (axis) { 0 -> s.x.toDouble(); 1 -> s.y.toDouble(); else -> s.z.toDouble() }
        val angle = (0..2).map { axis -> gyro.zipWithNext().sumOf { (a, b) ->
            val lo = maxOf(begin, a.timestampNs); val hi = minOf(end, b.timestampNs)
            if (lo >= hi) 0.0 else {
                val span = (b.timestampNs - a.timestampNs).toDouble()
                fun at(t: Long) = component(a, axis) + (component(b, axis) - component(a, axis)) * (t - a.timestampNs) / span - bias[axis]
                (at(lo) + at(hi)) * 0.5 * (hi - lo) / 1e9
            }
        } }
        if (gyro.first().timestampNs > begin || gyro.last().timestampNs < end) return reject("gyro_boundary_missing")
        val samples = gyro.filter { it.timestampNs in beforeStart..afterEnd }
        data += Data(pulse, before, after, angle, checkNotNull(afterVisual.normalizedError) - checkNotNull(beforeVisual.normalizedError), samples)
    }
    val reference = data.first().angle
    val norm = sqrt(reference.sumOf { it * it })
    if (norm < limits.minAngle) return reject("insufficient_angle")
    // Orient the axis so positive SDK commands have positive measured rotation.
    val axis = reference.map { it / norm * if (data.first().pulse.yawTenths > 0) 1 else -1 }
    val pulses = mutableListOf<BenchFitPulse>()
    val gains = mutableListOf<Double>()
    for (d in data) {
        val angle = d.angle.zip(axis).sumOf { (a, b) -> a * b }
        val residual = sqrt(d.angle.zip(axis).sumOf { (a, b) -> (a - angle * b) * (a - angle * b) })
        if (abs(angle) < limits.minAngle || angle * d.pulse.yawTenths <= 0 || residual > abs(angle) * limits.maxOffAxisFraction) return reject("axis_or_direction_ambiguous")
        val bias = checkNotNull(d.before.biasRadPerSecond)
        val rates = d.samples.map { s -> listOf(s.x.toDouble(), s.y.toDouble(), s.z.toDouble()).zip(bias).zip(axis).sumOf { (pair, a) -> (pair.first - pair.second) * a } }
        val threshold = maxOf(limits.onsetRate, checkNotNull(d.before.rmsRadPerSecond) * 4)
        val active = rates.indices.filter { abs(rates[it]) >= threshold }
        if (active.isEmpty() || active.first() == 0 || active.last() == rates.lastIndex) return reject("onset_or_stop_unbounded")
        val onset = BenchInterval(d.samples[active.first() - 1].timestampNs, d.samples[active.first()].timestampNs)
        val stop = BenchInterval(d.samples[active.last()].timestampNs, d.samples[active.last() + 1].timestampNs)
        if (onset.toNs < d.pulse.firstOutStartNs || stop.toNs < d.pulse.zeroFirstOutStartNs) return reject("motion_outside_pulse")
        val gain = d.delta / angle
        if (!gain.isFinite() || abs(gain) < 1e-6) return reject("visual_response_insufficient")
        gains += gain
        val tail = d.samples.zipWithNext().mapIndexed { i, (a, b) ->
            val lo = maxOf(a.timestampNs, d.pulse.zeroFirstOutStartNs)
            val hi = minOf(b.timestampNs, stop.toNs)
            if (lo >= hi) 0.0 else {
                maxOf(abs(rates[i]), abs(rates[i + 1])) * (hi - lo) / 1e9
            }
        }.sum()
        pulses += BenchFitPulse(d.pulse.yawTenths, angle, d.delta, onset, stop,
            angle / ((d.pulse.zeroFirstOutStartNs - d.pulse.firstOutStartNs) / 1e9), tail)
    }
    val gain = gains.average()
    if (!gain.isFinite() || abs(gain) < 1e-6 || gains.any { it * gain <= 0 || abs(it - gain) > abs(gain) * limits.maxRelativeSpread }) return reject("visual_gain_inconsistent")
    val bias = (0..2).map { axisIndex -> data.map { checkNotNull(it.before.biasRadPerSecond)[axisIndex] }.average() }
    fun vector(s: BenchRecord.Gyro) = listOf(s.x.toDouble(), s.y.toDouble(), s.z.toDouble())
    val quietRms = data.maxOf { maxOf(checkNotNull(it.before.rmsRadPerSecond), checkNotNull(it.after.rmsRadPerSecond)) }
    val maxRate = data.flatMap { it.samples }.maxOf { sample -> sqrt(vector(sample).zip(bias).sumOf { (x, b) -> (x - b) * (x - b) }) }
    val maxAcceleration = data.maxOf { d -> d.samples.zipWithNext().maxOf { (a, b) ->
        sqrt(vector(a).zip(vector(b)).sumOf { (x, y) -> (y - x) * (y - x) }) / ((b.timestampNs - a.timestampNs) / 1e9)
    } }
    if (!maxRate.isFinite() || !maxAcceleration.isFinite() || maxRate <= 0 || maxAcceleration <= 0) return reject("gyro_dynamics_invalid")
    return BenchFitResult(BenchFitCandidate(snapshot.id, snapshot.sensor, snapshot.device, geometry, axis, bias, gain,
        data.minOf { abs(it.pulse.yawTenths) }, pulses, quietRms, maxRate, maxAcceleration), emptyList())
}
