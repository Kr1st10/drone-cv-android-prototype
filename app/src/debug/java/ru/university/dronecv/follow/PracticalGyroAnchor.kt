package ru.university.dronecv.follow

import kotlin.math.sqrt

/** Bounded startup window; no motion may be used to replace calibration bias. */
internal class PracticalGyroAnchor(
    private val limits: PracticalGyroLimits,
    private val epoch: Long,
    private val startedNs: Long,
    private val windowNs: Long,
    private val timeoutNs: Long,
    private val maxRms: Double,
    private val maxBiasDifference: Double,
    private val minSamples: Int = 3,
    private val movingStart: Boolean = false,
    private val startupTravelRad: Double? = null,
    private val startupMaxRateRadS: Double? = null,
) {
    private data class Sample(val time: Long, val value: GyroVector)
    private val window = ArrayDeque<Sample>()
    private var lastTimestampNs = 0L
    private var guard: PracticalGyroGuard? = null
    private var failure: String? = null
    private var movingSamples = 0
    init {
        require(epoch > 0 && startedNs > 0 && windowNs > 0 && timeoutNs >= windowNs && minSamples >= 3 &&
            maxRms.isFinite() && maxRms > 0 && maxBiasDifference.isFinite() && maxBiasDifference > 0 &&
            (!movingStart || (startupTravelRad?.let { it.isFinite() && it > 0 } == true &&
                startupMaxRateRadS?.let { it.isFinite() && it > 0 } == true)))
    }
    @Synchronized fun sample(time: Long, receive: Long, raw: GyroVector, accuracy: Int): PracticalGyroSnapshot {
        failure?.let { return bad(it) }
        if (time <= 0 || receive < startedNs || receive < time || !raw.finite() || accuracy <= 0) return fail("invalid_sample")
        if (guard == null && receive - startedNs > timeoutNs) return fail("anchor_timeout")
        if (guard == null && time < startedNs) return bad("anchor_pending")
        if (time < startedNs || receive - time > limits.maxReceiveDelayNs) return fail("invalid_sample")
        if (movingStart) {
            val active = guard ?: PracticalGyroGuard(limits, epoch, startedNs, startupTravelRad, startupMaxRateRadS).also { guard = it }
            val result = active.sample(time, receive, raw)
            if (!result.valid) return fail(result.reason ?: "gyro_invalid")
            movingSamples++
            if (movingSamples == minSamples) active.finishStartup()
            return if (movingSamples < minSamples) bad("anchor_pending") else result
        }
        guard?.let { return it.sample(time, receive, raw) }
        if (lastTimestampNs != 0L && (time <= lastTimestampNs || time - lastTimestampNs > limits.maxGapNs)) return fail("timestamp_gap")
        lastTimestampNs = time
        if ((raw - limits.bias).norm() + limits.rateErrorRadS > limits.maxQuietRateRadS) {
            window.clear()
            return bad("anchor_pending")
        }
        if (window.size >= 512) return fail("anchor_sample_limit")
        window.addLast(Sample(time, raw))
        while (window.size > 2 && time - window.elementAt(1).time >= windowNs) window.removeFirst()
        if (window.size < minSamples || time - window.first().time < windowNs) return bad("anchor_pending")
        val mean = GyroVector(window.map { it.value.x }.average(), window.map { it.value.y }.average(), window.map { it.value.z }.average())
        val rms = sqrt(window.sumOf { val d = it.value - mean; d.dot(d) } / window.size)
        if (!rms.isFinite() || rms > maxRms || (mean - limits.bias).norm() > maxBiasDifference) {
            window.clear()
            return bad("anchor_pending")
        }
        // Keep the measured calibration bias: this window is evidence of rest, not an automatic rebias.
        val ready = PracticalGyroGuard(limits, epoch)
        guard = ready
        window.clear()
        return ready.sample(time, receive, raw)
    }
    @Synchronized fun checkCurrent(callerNow: Long, clock: () -> Long): PracticalGyroSnapshot =
        check(maxOf(callerNow, clock()))

    @Synchronized fun check(now: Long): PracticalGyroSnapshot {
        failure?.let { return bad(it) }
        guard?.let {
            val result = it.check(now)
            if (!result.valid) return fail(result.reason ?: "gyro_invalid")
            return if (movingStart && movingSamples < minSamples) bad("anchor_pending") else result
        }
        if (now < startedNs || now - startedNs > timeoutNs) return fail("anchor_timeout")
        return bad("anchor_pending")
    }
    private fun fail(reason: String): PracticalGyroSnapshot { if (failure == null) failure = reason; return bad(checkNotNull(failure)) }
    private fun bad(reason: String) = PracticalGyroSnapshot(false, reason, 0.0, 0.0, 0.0, epoch)
}
