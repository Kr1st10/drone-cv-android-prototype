package ru.university.dronecv.diagnostics

import kotlin.math.sqrt

internal data class QuietWindowResult(val biasRadPerSecond: List<Double>?, val rmsRadPerSecond: Double?, val issues: List<String>)

/** A quiet window is useful only when the caller provides explicit coverage and noise limits. */
internal fun analyzeQuietWindow(samples: List<BenchRecord.Gyro>, startNs: Long, endNs: Long,
    maxGapNs: Long, maxReceiveDelayNs: Long, minSamples: Int, maxRmsRadPerSecond: Double,
    maxMeanRateRadPerSecond: Double, operatorConfirmedStill: Boolean): QuietWindowResult {
    require(startNs > 0 && endNs > startNs && maxGapNs > 0 && maxReceiveDelayNs > 0 && minSamples >= 2 &&
        maxRmsRadPerSecond.isFinite() && maxRmsRadPerSecond > 0 && maxMeanRateRadPerSecond.isFinite() && maxMeanRateRadPerSecond > 0)
    val issues = mutableListOf<String>()
    if (!operatorConfirmedStill) issues += "stillness_not_confirmed"
    val data = samples.filter { it.timestampNs in startNs..endNs }
    if (data.size < minSamples) issues += "insufficient_samples"
    if (data.isEmpty() || data.first().timestampNs - startNs > maxGapNs || endNs - data.last().timestampNs > maxGapNs ||
        data.zipWithNext().any { (a, b) -> b.timestampNs <= a.timestampNs || b.timestampNs - a.timestampNs > maxGapNs }) issues += "coverage_gap"
    if (data.any { it.receiveNs < it.timestampNs || it.receiveNs - it.timestampNs > maxReceiveDelayNs || it.accuracy <= 0 || !it.x.isFinite() || !it.y.isFinite() || !it.z.isFinite() }) issues += "invalid_sample"
    if (issues.isNotEmpty()) return QuietWindowResult(null, null, issues)
    val bias = listOf(data.map { it.x.toDouble() }.average(), data.map { it.y.toDouble() }.average(), data.map { it.z.toDouble() }.average())
    val rms = sqrt(data.sumOf { (it.x - bias[0]) * (it.x - bias[0]) + (it.y - bias[1]) * (it.y - bias[1]) + (it.z - bias[2]) * (it.z - bias[2]) } / data.size)
    if (sqrt(bias.sumOf { it * it }) > maxMeanRateRadPerSecond) issues += "mean_rate_too_high"
    if (!rms.isFinite() || rms > maxRmsRadPerSecond) issues += "not_quiet"
    return QuietWindowResult(bias.takeIf { issues.isEmpty() }, rms, issues)
}
