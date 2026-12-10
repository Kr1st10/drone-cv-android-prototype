package ru.university.dronecv.diagnostics

import ru.university.dronecv.follow.FollowProfile

internal data class PlanarPracticalProfileCandidate(
    val measurement: BenchPlanarFitCandidate,
    val control: FollowProfile,
    val workspace: PracticalOperatorLimits,
)
internal data class PlanarPracticalProfileResult(val profile: PlanarPracticalProfileCandidate?, val issues: List<String>)

internal fun validatePlanarPracticalProfile(measurement: BenchPlanarFitCandidate?, operator: PracticalOperatorLimits,
    confirmedWorkspaceAndMount: Boolean): PlanarPracticalProfileResult {
    fun reject(reason: String) = PlanarPracticalProfileResult(null, listOf(reason))
    if (!confirmedWorkspaceAndMount) return reject("workspace_and_mount_not_confirmed")
    val m = measurement ?: return reject("measurement_missing")
    val g = m.geometry
    if (g.source < 0 || g.captureNs < 0 || g.result.logicalId.isNullOrBlank() || g.result.physicalId.isNullOrBlank() ||
        g.result.zoom?.let { !it.isFinite() || it <= 0 } != false || g.result.sensorCrop.isNullOrBlank() || !g.result.stabilizationOff ||
        g.width !in 1..100000 || g.height !in 1..100000 || g.rotation !in listOf(0, 90, 180, 270) || g.crop.size != 4 ||
        g.crop[0] < 0 || g.crop[1] < 0 || g.crop[2] > g.width || g.crop[3] > g.height || g.crop[0] >= g.crop[2] || g.crop[1] >= g.crop[3])
        return reject("geometry_invalid")
    if (kotlin.math.abs(m.jacobian.xx) < 1e-9 || m.pulses.size != 8) return reject("measurement_invalid")
    if (m.recordingId.isBlank() || m.sensor.isBlank() || m.device.isBlank() || m.bias.size != 3 ||
        m.bias.any { !it.isFinite() } || !m.quietRms.isFinite() || m.quietRms < 0 ||
        !m.observedMaxRate.isFinite() || m.observedMaxRate <= 0 ||
        !m.observedMaxVectorAcceleration.isFinite() || m.observedMaxVectorAcceleration <= 0 ||
        !m.maxStopPathRad.isFinite() || m.maxStopPathRad < 0 || m.maxTestedSpeedTenths !in 2..300 ||
        !m.fitResidual.isFinite() || m.fitResidual < 0) return reject("measurement_invalid")
    val refit = refitPlanarEvidence(m.pulses) ?: return reject("planar_evidence_invalid")
    val first = m.pulses.first().times.firstOutStartNs
    val last = m.pulses.last()
    val horizon = m.analysisEndNs
    if (first <= 1_000_000_000L || horizon <= 0 || m.sealGapNs !in 0..50_000_000L ||
        horizon > Long.MAX_VALUE - m.sealGapNs || !m.referenceRms.isFinite() || m.referenceRms < 0 ||
        m.referenceRms > 0.02 || m.quietRms < m.referenceRms || g.captureNs > horizon ||
        last.times.zeroAcceptedNs > horizon || horizon - last.times.zeroAcceptedNs < 300_000_000L ||
        m.pulses.any { it.visualStartNs > horizon || it.visualEndNs > horizon || it.times.zeroAcceptedNs > horizon } ||
        m.pulses.first().visualStartNs < first - 300_000_000L ||
        horizon - last.visualEndNs > 300_000_000L ||
        m.pulses.zipWithNext().any { (a, b) -> a.visualEndNs != b.visualStartNs ||
            b.times.firstOutStartNs < a.visualEndNs || b.times.firstOutStartNs - a.visualEndNs > 300_000_000L })
        return reject("planar_timing_invalid")
    val tested = m.pulses.minOf { e -> kotlin.math.sqrt((e.times.yawTenths * e.times.yawTenths +
        e.times.pitchTenths * e.times.pitchTenths).toDouble()).toInt() }
    if (refit.jacobian != m.jacobian || refit.residual != m.fitResidual || tested != m.maxTestedSpeedTenths ||
        m.pulses.maxOf { it.stopPathRad } != m.maxStopPathRad) return reject("planar_summary_inconsistent")
    if (!operator.maxTravelRad.isFinite() || operator.maxTravelRad <= 0 || operator.maxDurationNs <= 0 ||
        operator.maxSpeedTenths !in 1..m.maxTestedSpeedTenths ||
        !operator.maxCommandAcceleration.isFinite() || operator.maxCommandAcceleration <= 0 ||
        !operator.lambda.isFinite() || operator.lambda <= 0 || !operator.deadEnter.isFinite() ||
        !operator.deadExit.isFinite() || operator.deadEnter < 0 || operator.deadExit <= operator.deadEnter)
        return reject("operator_limits_invalid")
    val rateError = maxOf(0.0005, m.quietRms * 2)
    val quietRate = maxOf(0.005, m.quietRms * 5, rateError * 2)
    val maxRate = maxOf(m.observedMaxRate * 2, quietRate * 2)
    if (!maxRate.isFinite() || !(m.observedMaxVectorAcceleration * 2).isFinite() ||
        operator.maxTravelRad <= maxOf(maxRate * 0.45, m.maxStopPathRad + rateError * 0.45))
        return reject("workspace_too_small_for_stop_margin")
    val control = FollowProfile("practical2d:${m.recordingId}", practicalGeometryKey(m.geometry),
        "recording:${m.recordingId}", m.jacobian.xx, operator.lambda, operator.maxSpeedTenths / 10.0,
        operator.maxCommandAcceleration, operator.deadEnter, operator.deadExit, m.jacobian)
    return PlanarPracticalProfileResult(PlanarPracticalProfileCandidate(m, control, operator), emptyList())
}
