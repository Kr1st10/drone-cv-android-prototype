package ru.university.dronecv.diagnostics

import kotlin.math.PI
import kotlin.math.abs
import ru.university.dronecv.follow.FollowProfile

/** Explicit operator limits describe the local workspace; pulse duration is not a workspace limit. */
internal data class PracticalOperatorLimits(val maxTravelRad: Double, val maxDurationNs: Long,
    val maxSpeedTenths: Int, val maxCommandAcceleration: Double, val lambda: Double,
    val deadEnter: Double, val deadExit: Double)
internal data class PracticalProfileCandidate(val measurement: BenchFitCandidate, val control: FollowProfile,
    val responseRatio: Double, val workspace: PracticalOperatorLimits)
internal data class PracticalProfileResult(val profile: PracticalProfileCandidate?, val issues: List<String>)

internal fun validatePracticalProfile(measurement: BenchFitCandidate?, geometryKey: String,
    operator: PracticalOperatorLimits, confirmedWorkspaceAndMount: Boolean): PracticalProfileResult {
    fun reject(reason: String) = PracticalProfileResult(null, listOf(reason))
    if (!confirmedWorkspaceAndMount) return reject("workspace_and_mount_not_confirmed")
    val m = measurement ?: return reject("measurement_missing")
    if (geometryKey.isBlank() || m.recordingId.isBlank() || m.sensor.isBlank() || m.device.isBlank() ||
        !m.normalizedPerRadian.isFinite() || abs(m.normalizedPerRadian) < 1e-6 || m.pulses.size < 2 ||
        m.pulses.none { it.yawTenths > 0 } || m.pulses.none { it.yawTenths < 0 } ||
        m.maxTestedSpeedTenths !in 1..100 || m.pulses.any { it.yawTenths == 0 || abs(it.yawTenths) < m.maxTestedSpeedTenths }) return reject("measurement_invalid")
    val axisNorm = kotlin.math.sqrt(m.gyroAxis.sumOf { it * it })
    if (m.gyroAxis.size != 3 || m.bias.size != 3 || m.gyroAxis.any { !it.isFinite() } || m.bias.any { !it.isFinite() } ||
        !axisNorm.isFinite() || abs(axisNorm - 1) >= 1e-6 || !m.quietRms.isFinite() || m.quietRms < 0 ||
        !m.observedMaxRate.isFinite() || m.observedMaxRate <= 0 || !m.observedMaxAcceleration.isFinite() || m.observedMaxAcceleration <= 0 ||
        m.pulses.any { !it.stopTailRad.isFinite() || it.stopTailRad < 0 }) return reject("gyro_measurement_invalid")
    if (!operator.maxTravelRad.isFinite() || operator.maxTravelRad <= 0 || operator.maxDurationNs <= 0 ||
        operator.maxSpeedTenths !in 1..m.maxTestedSpeedTenths || !operator.maxCommandAcceleration.isFinite() || operator.maxCommandAcceleration <= 0 ||
        !operator.lambda.isFinite() || operator.lambda <= 0 || !operator.deadEnter.isFinite() || !operator.deadExit.isFinite() ||
        operator.deadEnter < 0 || operator.deadExit <= operator.deadEnter) return reject("operator_limits_invalid")
    val rateError = maxOf(0.0005, m.quietRms * 2)
    val quietRate = maxOf(0.005, m.quietRms * 5, rateError * 2)
    val maxRate = maxOf(m.observedMaxRate * 2, quietRate * 2)
    if (!maxRate.isFinite() || !(m.observedMaxAcceleration * 2).isFinite() ||
        operator.maxTravelRad <= maxOf(maxRate * 0.45, m.pulses.maxOf { it.stopTailRad } + rateError * 0.45))
        return reject("workspace_too_small_for_stop_margin")
    // Response is measured physical angular rate divided by requested SDK speed in the same units.
    val ratios = m.pulses.map { it.commandResponseRadPerSecond / (it.yawTenths / 10.0 * PI / 180.0) }
    if (ratios.any { !it.isFinite() || it <= 0 }) return reject("command_response_invalid")
    val ratio = ratios.average()
    if (ratios.any { abs(it - ratio) > ratio * 0.4 }) return reject("command_response_inconsistent")
    val commandGain = m.normalizedPerRadian * PI / 180.0 * ratio
    if (!commandGain.isFinite() || abs(commandGain) < 1e-9) return reject("command_gain_invalid")
    val control = FollowProfile("practical:${m.recordingId}", geometryKey, "recording:${m.recordingId}",
        commandGain, operator.lambda, operator.maxSpeedTenths / 10.0, operator.maxCommandAcceleration,
        operator.deadEnter, operator.deadExit)
    return PracticalProfileResult(PracticalProfileCandidate(m, control, ratio, operator), emptyList())
}
