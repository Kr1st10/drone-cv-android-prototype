package ru.university.dronecv.follow

import kotlin.math.abs
import kotlin.math.sqrt

internal data class GyroVector(val x: Double, val y: Double, val z: Double) {
    fun finite() = x.isFinite() && y.isFinite() && z.isFinite()
    fun norm() = sqrt(x * x + y * y + z * z)
    operator fun minus(other: GyroVector) = GyroVector(x - other.x, y - other.y, z - other.z)
    fun dot(other: GyroVector) = x * other.x + y * other.y + z * other.z
}

internal enum class PracticalGyroMode { YAW_AXIS, TOTAL_ROTATION }

/** Explicit practical limits; integration error is empirical, not a bound or physical certification. */
internal data class PracticalGyroLimits(
    val axis: GyroVector,
    val bias: GyroVector,
    val maxQuietRateRadS: Double,
    val maxRateRadS: Double,
    val rateErrorRadS: Double,
    val maxAccelerationRadS2: Double,
    val maxTravelRad: Double?,
    val maxGapNs: Long,
    val maxReceiveDelayNs: Long,
    val maxAgeNs: Long,
    val maxDurationNs: Long?,
    val maxOffAxisRateRadS: Double,
    val maxOffAxisTravelRad: Double?,
    val mode: PracticalGyroMode = PracticalGyroMode.YAW_AXIS,
) {
    init {
        require(axis.finite() && bias.finite())
        require(mode != PracticalGyroMode.YAW_AXIS || abs(axis.norm() - 1.0) < 1e-6)
        require(listOf(maxQuietRateRadS, maxRateRadS, rateErrorRadS, maxAccelerationRadS2, maxOffAxisRateRadS).all { it.isFinite() && it > 0 })
        require(listOfNotNull(maxTravelRad, maxOffAxisTravelRad).all { it.isFinite() && it > 0 })
        require(mode != PracticalGyroMode.TOTAL_ROTATION || maxOffAxisTravelRad == null)
        require(maxQuietRateRadS <= maxRateRadS && maxGapNs > 0 && maxReceiveDelayNs > 0 && maxAgeNs > 0 && (maxDurationNs == null || maxDurationNs > 0))
        require(maxGapNs <= maxAgeNs && maxReceiveDelayNs <= maxAgeNs)
        require(rateErrorRadS < maxQuietRateRadS && rateErrorRadS < maxOffAxisRateRadS)
    }
}

internal data class PracticalGyroSnapshot(val valid: Boolean, val reason: String?, val relativeRad: Double,
    val uncertaintyRad: Double, val offAxisPathRad: Double, val anchorEpoch: Long)

/** The owner must revoke admission outside this object's monitor when a check is invalid. */
internal class PracticalGyroGuard(private val limits: PracticalGyroLimits, private val anchorEpoch: Long,
    private val movingStartNs: Long? = null, private var startupTravelRad: Double? = null,
    private var startupMaxRateRadS: Double? = null) {
    private var startNs = 0L
    private var previousNs = 0L
    private var previousRate = 0.0
    private var previousVector = GyroVector(0.0, 0.0, 0.0)
    private var previousOffAxisRate = 0.0
    private var angle = 0.0
    private var offAxisPath = 0.0
    private var uncertainty = 0.0
    private var failure: String? = null
    init { require(anchorEpoch > 0 && (movingStartNs == null || movingStartNs > 0) &&
        (startupTravelRad == null || startupTravelRad!!.isFinite() && startupTravelRad!! > 0) &&
        (startupMaxRateRadS == null || startupMaxRateRadS!!.isFinite() && startupMaxRateRadS!! > 0)) }

    @Synchronized fun sample(timestampNs: Long, receiveNs: Long, raw: GyroVector): PracticalGyroSnapshot {
        if (failure != null) return result()
        if (timestampNs <= 0 || receiveNs < timestampNs || receiveNs - timestampNs > limits.maxReceiveDelayNs || !raw.finite()) return fail("invalid_sample")
        val corrected = raw - limits.bias
        if (!corrected.norm().isFinite() || corrected.norm() + limits.rateErrorRadS > limits.maxRateRadS ||
            startupMaxRateRadS?.let { corrected.norm() + limits.rateErrorRadS > it } == true) return fail("rate_limit")
        val total = limits.mode == PracticalGyroMode.TOTAL_ROTATION
        val rate = if (total) corrected.norm() else corrected.dot(limits.axis)
        val off = if (total) 0.0 else GyroVector(corrected.x - limits.axis.x * rate, corrected.y - limits.axis.y * rate,
            corrected.z - limits.axis.z * rate).norm()
        if (!off.isFinite() || (!total && off + limits.rateErrorRadS > limits.maxOffAxisRateRadS)) return fail("off_axis_rate_limit")
        if (previousNs == 0L) {
            if (movingStartNs == null && corrected.norm() + limits.rateErrorRadS > limits.maxQuietRateRadS) return fail("anchor_not_quiet")
            if (movingStartNs != null) {
                if (timestampNs < movingStartNs) return fail("invalid_sample")
                uncertainty = (limits.maxRateRadS + limits.rateErrorRadS) * ((timestampNs - movingStartNs) / 1e9)
                if (!uncertainty.isFinite() || startupTravelRad?.let { uncertainty >= it } == true) return fail("travel_limit")
            }
            startNs = movingStartNs ?: timestampNs
            previousNs = timestampNs
            previousRate = rate
            previousVector = corrected
            previousOffAxisRate = off
        } else {
            if (timestampNs <= previousNs || timestampNs - previousNs > limits.maxGapNs) return fail("timestamp_gap")
            val dt = (timestampNs - previousNs) / 1e9
            val change = if (total) (corrected - previousVector).norm() else abs(rate - previousRate)
            if (!change.isFinite() || change > limits.maxAccelerationRadS2 * dt + 2 * limits.rateErrorRadS) return fail("acceleration_limit")
            if (!total && abs(off - previousOffAxisRate) > limits.maxAccelerationRadS2 * dt + 2 * limits.rateErrorRadS) return fail("acceleration_limit")
            angle += (previousRate + rate) * 0.5 * dt
            offAxisPath += (previousOffAxisRate + off) * 0.5 * dt
            // Empirical estimate from bias/noise and changes observed at sample endpoints.
            // Unobserved between-sample peaks are not bounded by this estimate.
            uncertainty += limits.rateErrorRadS * dt +
                (change + if (total) 0.0 else abs(off - previousOffAxisRate)) * dt * 0.25
            previousNs = timestampNs
            previousRate = rate
            previousVector = corrected
            previousOffAxisRate = off
        }
        return check(receiveNs)
    }

    @Synchronized fun check(nowNs: Long): PracticalGyroSnapshot {
        if (failure != null) return result()
        if (previousNs == 0L) return PracticalGyroSnapshot(false, "anchor_pending", 0.0, 0.0, 0.0, anchorEpoch)
        if (nowNs < previousNs || nowNs - previousNs > limits.maxAgeNs) return fail("sample_stale")
        if (nowNs < startNs || limits.maxDurationNs?.let { nowNs - startNs > it } == true) return fail("duration_limit")
        val pending = limits.maxRateRadS * ((nowNs - previousNs) / 1e9)
        val travelBudget = abs(angle) + uncertainty + pending
        if (!angle.isFinite() || !uncertainty.isFinite() || !pending.isFinite() || !travelBudget.isFinite() ||
            limits.maxTravelRad?.let { travelBudget >= it } == true ||
            startupTravelRad?.let { travelBudget >= it } == true) return fail("travel_limit")
        val offPending = limits.maxOffAxisRateRadS * ((nowNs - previousNs) / 1e9)
        val offAxisBudget = offAxisPath + uncertainty + offPending
        if (!offAxisPath.isFinite() || !offPending.isFinite() || !offAxisBudget.isFinite() ||
            limits.maxOffAxisTravelRad?.let { offAxisBudget >= it } == true) return fail("off_axis_travel_limit")
        return result(uncertainty + pending)
    }
    @Synchronized fun finishStartup() { startupTravelRad = null; startupMaxRateRadS = null }

    private fun fail(reason: String): PracticalGyroSnapshot { if (failure == null) failure = reason; return result() }
    private fun result(bound: Double = uncertainty) = PracticalGyroSnapshot(failure == null, failure, angle, bound, offAxisPath, anchorEpoch)
}
