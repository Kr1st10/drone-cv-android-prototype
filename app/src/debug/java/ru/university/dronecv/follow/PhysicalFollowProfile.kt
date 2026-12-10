package ru.university.dronecv.follow

/** Calibration records describe the installation and the exact values tested; a digest identifies
 * the supporting artifact, but does not prove that the experiment took place. */
internal enum class CalibrationKind { PHYSICAL, TEST_ONLY }
internal enum class MeasurementKind { GEOMETRY, AXIS_RESPONSE, OPERATING_ENVELOPE, TIMING, STOPPING }
internal data class Crop(val left: Int, val top: Int, val right: Int, val bottom: Int)
internal data class AxisRange(val min: Double, val max: Double) {
    fun valid() = min.isFinite() && max.isFinite() && min <= max
    fun contains(value: Double) = value.isFinite() && value in min..max
}
internal data class Installation(
    val equipmentModel: String, val firmware: String, val mount: String,
    val cameraId: String, val physicalCameraId: String, val uprightCrop: Crop,
    val rotation: Int, val zoom: Double, val geometry: String,
)
/** Stable, unambiguous identity of the complete calibrated installation. */
internal fun Installation.geometryKey(): String = listOf(
    equipmentModel, firmware, mount, cameraId, physicalCameraId,
    uprightCrop.left.toString(), uprightCrop.top.toString(), uprightCrop.right.toString(), uprightCrop.bottom.toString(),
    rotation.toString(), java.lang.Double.doubleToLongBits(zoom).toString(), geometry,
).joinToString("") { "${it.length}:$it" }

internal enum class StopProtocol { ZERO_TAKEOVER, RELEASE }
internal data class FollowCalibrationValues(
    val yaw: AxisRange, val pitch: AxisRange, val roll: AxisRange,
    val gain: Double, val lambda: Double, val maxSpeed: Double, val maxAcceleration: Double,
    val deadEnter: Double, val deadExit: Double,
    val angleUnit: String, val speedUnit: String, val accelerationUnit: String,
    val sdkMode: String, val focalBit: Boolean,
    val bitrate: Int, val txId: Int, val rxId: Int, val intervalMs: Long,
    val ioTimeoutNs: Long, val yawIntervalNs: Long, val yawBudgetNs: Long,
    val latencyMarginNs: Long, val maxMetadataAgeNs: Long, val stopCondition: String,
    val stopMaxNs: Long, val stopMaxDegrees: Double,
    val gainUnit: String, val lambdaUnit: String, val errorUnit: String,
    val stopProtocol: StopProtocol?,
)
internal data class CalibrationArtifact(val uri: String, val sha256: String)
internal enum class CalibrationMetric { GAIN, SPEED, ACCELERATION, IO_NS, YAW_NS, UPDATE_NS, STOP_NS, STOP_DEGREES, YAW_MIN, YAW_MAX, PITCH_MIN, PITCH_MAX, ROLL_MIN, ROLL_MAX }
/** GAIN is observed error delta divided by measured yaw delta; other metrics use observed. */
internal data class CalibrationSample(val metric: CalibrationMetric, val observed: Double, val reference: Double = 1.0)
internal data class CalibrationMeasurement(
    val kind: MeasurementKind, val installation: Installation, val values: FollowCalibrationValues,
    val method: String, val measuredAt: String, val artifact: CalibrationArtifact,
    val samples: List<CalibrationSample> = emptyList(),
)
internal data class PoseBounds(
    val maxSensorAgeNs: Long, val yawRate: Double, val pitchRate: Double, val rollRate: Double,
    val yawError: Double, val pitchError: Double, val rollError: Double,
    val artifact: CalibrationArtifact, val conditions: String,
)
internal data class BoundedPoseEvidence(
    val receivedNs: Long, val yaw: Double, val pitch: Double, val roll: Double,
)
internal data class CalibrationPackage(
    val schemaVersion: Int?, val kind: CalibrationKind?, val id: String?,
    val installation: Installation?, val values: FollowCalibrationValues?,
    val measurements: List<CalibrationMeasurement>,
    val poseBounds: PoseBounds? = null,
)
internal enum class ProfileIssueCode {
    MISSING, SCHEMA, TEST_ONLY, INVALID_INSTALLATION, INVALID_RANGE, INVALID_NUMBER,
    INVALID_UNITS, INVALID_MODE, INVALID_TIMING, MISSING_MEASUREMENT, MEASUREMENT_MISMATCH,
    INVALID_ARTIFACT, INSTALLATION_CHANGED, METADATA_UNKNOWN, METADATA_STALE,
    EXPOSURE_MISMATCH, POSE_OUTSIDE_RANGE, POSE_TIME_UNKNOWN,
}
internal data class ProfileIssue(val code: ProfileIssueCode, val field: String, val detail: String)
internal data class ProfileValidation(val profile: PhysicalFollowProfile?, val issues: List<ProfileIssue>)
internal class SimulationProfile internal constructor(val profile: FollowProfile, val transport: FollowTransportConfig, internal val calibration: CalibrationPackage) {
    fun checkApplicability(snapshot: ApplicabilitySnapshot?, captureNs: Long, nowNs: Long): List<ProfileIssue> = checkCalibrationApplicability(calibration, snapshot, captureNs, nowNs)
}
internal data class SimulationProfileValidation(val profile: SimulationProfile?, val issues: List<ProfileIssue>)

/** A verified fixed mode requires a measurement artifact matching the complete calibration. */
internal enum class MetadataTimeBasis { EXPOSURE, VERIFIED_FIXED, BOUNDED_ESTIMATE, YAW_RECEIPT, UNKNOWN }
internal data class FixedModeAttestation(
    val profileId: String, val installation: Installation, val source: Long,
    val validFromNs: Long, val validUntilNs: Long, val yaw: Double, val pitch: Double, val roll: Double,
    val artifact: CalibrationArtifact,
)
internal data class ApplicabilitySnapshot(
    val installation: Installation?, val source: Long, val captureNs: Long,
    val metadataNs: Long?, val basis: MetadataTimeBasis,
    val yaw: Double?, val pitch: Double?, val roll: Double?,
    val fixedMode: FixedModeAttestation? = null,
    val boundedPose: BoundedPoseEvidence? = null,
)

internal class PhysicalFollowProfile private constructor(
    internal val profile: FollowProfile,
    internal val transport: FollowTransportConfig,
    internal val calibration: CalibrationPackage,
) {
    fun checkApplicability(snapshot: ApplicabilitySnapshot?, captureNs: Long, nowNs: Long): List<ProfileIssue> = checkCalibrationApplicability(calibration, snapshot, captureNs, nowNs)

    companion object {
        fun validateForSimulation(pkg: CalibrationPackage): SimulationProfileValidation {
            if (pkg.kind != CalibrationKind.TEST_ONLY) return SimulationProfileValidation(null, listOf(ProfileIssue(ProfileIssueCode.INVALID_MODE, "kind", "Simulation requires TEST_ONLY")))
            val issues = validate(pkg).issues.filterNot { it.code == ProfileIssueCode.TEST_ONLY }
            if (issues.isNotEmpty()) return SimulationProfileValidation(null, issues)
            val i = checkNotNull(pkg.installation)
            val v = checkNotNull(pkg.values)
            return SimulationProfileValidation(SimulationProfile(
                FollowProfile(checkNotNull(pkg.id), i.geometryKey(), "TEST_ONLY", v.gain, v.lambda, v.maxSpeed, v.maxAcceleration, v.deadEnter, v.deadExit),
                FollowTransportConfig(v.bitrate, v.txId, v.rxId, v.intervalMs, v.ioTimeoutNs, v.yawIntervalNs, v.yawBudgetNs), pkg.copy(measurements = java.util.Collections.unmodifiableList(pkg.measurements.map { it.copy(samples = java.util.Collections.unmodifiableList(it.samples.toList())) })),
            ), emptyList())
        }
        fun validate(pkg: CalibrationPackage): ProfileValidation {
            val issues = mutableListOf<ProfileIssue>()
            fun bad(code: ProfileIssueCode, field: String, detail: String) { issues += ProfileIssue(code, field, detail) }
            if (pkg.schemaVersion !in setOf(1, 2)) bad(ProfileIssueCode.SCHEMA, "schemaVersion", "Expected schema version 1 or 2")
            if (pkg.kind == CalibrationKind.PHYSICAL && pkg.schemaVersion != 2)
                bad(ProfileIssueCode.SCHEMA, "schemaVersion", "Physical profiles require version 2 pose bounds")
            if (pkg.schemaVersion == 2) {
                val b = pkg.poseBounds
                if (b == null) bad(ProfileIssueCode.MISSING, "poseBounds", "Measured pose bounds are required")
                else if (b.maxSensorAgeNs <= 0 || listOf(b.yawRate, b.pitchRate, b.rollRate, b.yawError, b.pitchError, b.rollError).any { !it.isFinite() || it <= 0 } ||
                    listOf(b.yawError, b.pitchError, b.rollError).any { it < 0.1 } ||
                    b.conditions.isBlank() || b.artifact.uri.isBlank() || !b.artifact.sha256.matches(Regex("[0-9a-fA-F]{64}")))
                    bad(ProfileIssueCode.INVALID_ARTIFACT, "poseBounds", "Finite positive bounds, conditions and evidence are required")
            }
            if (pkg.kind == null) bad(ProfileIssueCode.MISSING, "kind", "Package origin is unknown")
            if (pkg.kind == CalibrationKind.TEST_ONLY) bad(ProfileIssueCode.TEST_ONLY, "kind", "Test packages cannot authorize physical transport")
            if (pkg.id.isNullOrBlank()) bad(ProfileIssueCode.MISSING, "id", "Profile ID is required")
            val i = pkg.installation
            val v = pkg.values
            if (i == null) bad(ProfileIssueCode.MISSING, "installation", "Installation is unknown")
            if (v == null) bad(ProfileIssueCode.MISSING, "values", "Calibration values are unknown")
            if (i != null && (listOf(i.equipmentModel, i.firmware, i.mount, i.cameraId, i.physicalCameraId, i.geometry).any { it.isBlank() } || i.rotation !in setOf(0, 90, 180, 270) || !i.zoom.isFinite() || i.zoom <= 0 || i.uprightCrop.left < 0 || i.uprightCrop.top < 0 || i.uprightCrop.right <= i.uprightCrop.left || i.uprightCrop.bottom <= i.uprightCrop.top)) bad(ProfileIssueCode.INVALID_INSTALLATION, "installation", "Incomplete or invalid installation")
            if (v != null) {
                if (!v.yaw.valid() || !v.pitch.valid() || !v.roll.valid()) bad(ProfileIssueCode.INVALID_RANGE, "pose", "Axis ranges must be finite and ordered")
                if (!v.gain.isFinite() || kotlin.math.abs(v.gain) < 1e-9 || !v.lambda.isFinite() || v.lambda <= 0 || !v.maxSpeed.isFinite() || v.maxSpeed <= 0 || v.maxSpeed > 360 || !v.maxAcceleration.isFinite() || v.maxAcceleration <= 0 || !v.deadEnter.isFinite() || !v.deadExit.isFinite() || v.deadEnter < 0 || v.deadExit <= v.deadEnter) bad(ProfileIssueCode.INVALID_NUMBER, "control", "Invalid gain, limits or hysteresis")
                if (v.angleUnit != "degree" || v.speedUnit != "degree/s" || v.accelerationUnit != "degree/s2" || v.gainUnit != "normalized/degree" || v.lambdaUnit != "1/s" || v.errorUnit != "normalized") bad(ProfileIssueCode.INVALID_UNITS, "units", "Expected degree, degree/s and degree/s2")
                if (v.sdkMode != "speed" || v.focalBit) bad(ProfileIssueCode.INVALID_MODE, "sdkMode", "Only speed mode with focal bit clear is implemented")
                if (v.stopProtocol != StopProtocol.ZERO_TAKEOVER) bad(ProfileIssueCode.INVALID_MODE, "stopProtocol", "Only zero-speed takeover is implemented")
                if (runCatching { ru.university.dronecv.weact.ClassicStreamProfile(v.bitrate, v.txId, v.rxId) }.isFailure || v.intervalMs <= 0 || v.ioTimeoutNs <= 0 || v.yawIntervalNs <= 0 || v.yawBudgetNs <= 0 || v.latencyMarginNs <= 0 || v.maxMetadataAgeNs <= 0 || v.stopCondition.isBlank() || v.stopMaxNs <= 0 || !v.stopMaxDegrees.isFinite() || v.stopMaxDegrees <= 0 || v.ioTimeoutNs > Long.MAX_VALUE - v.yawBudgetNs || v.ioTimeoutNs + v.yawBudgetNs > Long.MAX_VALUE - v.latencyMarginNs || v.intervalMs > Long.MAX_VALUE / 1_000_000L || v.ioTimeoutNs + v.yawBudgetNs + v.latencyMarginNs > v.intervalMs * 1_000_000L) bad(ProfileIssueCode.INVALID_TIMING, "timing", "Invalid transport or timing budget")
                // Bound the scheduled delay and one in-flight cycle by the controller's frame TTL.
                // This is a software budget, not a guarantee that a native USB call returns.
                val ttlNs = 250_000_000L
                val bounded = v.intervalMs in 1..250 && v.ioTimeoutNs in 1..ttlNs &&
                    v.yawBudgetNs in 1..ttlNs && v.latencyMarginNs in 1..ttlNs
                if (!bounded || v.intervalMs * 1_000_000L + v.ioTimeoutNs + v.yawBudgetNs + v.latencyMarginNs > ttlNs ||
                    v.stopMaxNs < v.intervalMs * 1_000_000L + 2 * v.ioTimeoutNs + v.yawBudgetNs + v.latencyMarginNs)
                    bad(ProfileIssueCode.INVALID_TIMING, "reactionBudget", "Cycle and stop budgets exceed the frame TTL or omit zero-command IO")
            }
            for (kind in MeasurementKind.entries) {
                val records = pkg.measurements.filter { it.kind == kind }
                if (records.isEmpty()) bad(ProfileIssueCode.MISSING_MEASUREMENT, kind.name, "Measurement is missing")
                for (m in records) {
                    if (m.installation != i || m.values != v) bad(ProfileIssueCode.MEASUREMENT_MISMATCH, kind.name, "Measurement does not bind this installation and values")
                    if (m.method.isBlank() || m.measuredAt.isBlank() || m.artifact.uri.isBlank() || !m.artifact.sha256.matches(Regex("[0-9a-fA-F]{64}"))) bad(ProfileIssueCode.INVALID_ARTIFACT, kind.name, "Method, date, URI and SHA-256 are required")
                }
            }
            if (v != null) {
                val expected = mapOf(
                    CalibrationMetric.GAIN to (MeasurementKind.AXIS_RESPONSE to v.gain),
                    CalibrationMetric.SPEED to (MeasurementKind.AXIS_RESPONSE to v.maxSpeed),
                    CalibrationMetric.ACCELERATION to (MeasurementKind.AXIS_RESPONSE to v.maxAcceleration),
                    CalibrationMetric.IO_NS to (MeasurementKind.TIMING to v.ioTimeoutNs.toDouble()),
                    CalibrationMetric.YAW_NS to (MeasurementKind.TIMING to v.yawBudgetNs.toDouble()),
                    CalibrationMetric.UPDATE_NS to (MeasurementKind.TIMING to v.intervalMs.toDouble() * 1_000_000),
                    CalibrationMetric.STOP_NS to (MeasurementKind.STOPPING to v.stopMaxNs.toDouble()),
                    CalibrationMetric.STOP_DEGREES to (MeasurementKind.STOPPING to v.stopMaxDegrees),
                    CalibrationMetric.YAW_MIN to (MeasurementKind.OPERATING_ENVELOPE to v.yaw.min), CalibrationMetric.YAW_MAX to (MeasurementKind.OPERATING_ENVELOPE to v.yaw.max),
                    CalibrationMetric.PITCH_MIN to (MeasurementKind.OPERATING_ENVELOPE to v.pitch.min), CalibrationMetric.PITCH_MAX to (MeasurementKind.OPERATING_ENVELOPE to v.pitch.max),
                    CalibrationMetric.ROLL_MIN to (MeasurementKind.OPERATING_ENVELOPE to v.roll.min), CalibrationMetric.ROLL_MAX to (MeasurementKind.OPERATING_ENVELOPE to v.roll.max),
                )
                for ((metric, requirement) in expected) {
                    val samples = pkg.measurements.filter { it.kind == requirement.first }.flatMap { it.samples }.filter { it.metric == metric }
                    if (samples.isEmpty()) { bad(ProfileIssueCode.MISSING_MEASUREMENT, metric.name, "Numerical observation is missing"); continue }
                    val limit = requirement.second
                    val ok = samples.all { sample ->
                        val x = sample.observed
                        if (!x.isFinite() || !sample.reference.isFinite()) false else when (metric) {
                            CalibrationMetric.GAIN -> kotlin.math.abs(sample.reference) >= 1e-9 && kotlin.math.abs(x / sample.reference - limit) <= kotlin.math.abs(limit) * 0.05
                            CalibrationMetric.SPEED, CalibrationMetric.ACCELERATION, CalibrationMetric.YAW_MAX, CalibrationMetric.PITCH_MAX, CalibrationMetric.ROLL_MAX -> x >= limit
                            CalibrationMetric.YAW_MIN, CalibrationMetric.PITCH_MIN, CalibrationMetric.ROLL_MIN -> x <= limit
                            CalibrationMetric.IO_NS, CalibrationMetric.YAW_NS, CalibrationMetric.UPDATE_NS, CalibrationMetric.STOP_NS -> x > 0 && x <= limit
                            else -> x >= 0 && x <= limit
                        }
                    }
                    if (!ok) bad(ProfileIssueCode.MEASUREMENT_MISMATCH, metric.name, "Observed value does not support the proposed limit")
                }
            }
            if (issues.isNotEmpty() || i == null || v == null) return ProfileValidation(null, issues)
            val p = FollowProfile(checkNotNull(pkg.id), i.geometryKey(), "calibration:${pkg.id}", v.gain, v.lambda, v.maxSpeed, v.maxAcceleration, v.deadEnter, v.deadExit)
            val transport = FollowTransportConfig(v.bitrate, v.txId, v.rxId, v.intervalMs, v.ioTimeoutNs, v.yawIntervalNs, v.yawBudgetNs)
            return ProfileValidation(PhysicalFollowProfile(p, transport, pkg.copy(measurements = java.util.Collections.unmodifiableList(pkg.measurements.map { it.copy(samples = java.util.Collections.unmodifiableList(it.samples.toList())) }))), emptyList())
        }
    }
}

private fun checkCalibrationApplicability(calibration: CalibrationPackage, snapshot: ApplicabilitySnapshot?, captureNs: Long, nowNs: Long): List<ProfileIssue> {
        fun issue(code: ProfileIssueCode, field: String, detail: String) = ProfileIssue(code, field, detail)
        if (snapshot == null) return listOf(issue(ProfileIssueCode.METADATA_UNKNOWN, "snapshot", "No installation and pose metadata"))
        val issues = mutableListOf<ProfileIssue>()
        val install = checkNotNull(calibration.installation)
        val v = checkNotNull(calibration.values)
        if (snapshot.installation != install) issues += issue(ProfileIssueCode.INSTALLATION_CHANGED, "installation", "Equipment, mount, camera or geometry differs")
        if (snapshot.captureNs != captureNs || captureNs <= 0) issues += issue(ProfileIssueCode.EXPOSURE_MISMATCH, "captureNs", "Metadata does not belong to this exposure")
        val t = snapshot.metadataNs
        if (t == null || t <= 0 || t > nowNs || nowNs - t > v.maxMetadataAgeNs) issues += issue(ProfileIssueCode.METADATA_STALE, "metadataNs", "Metadata time is missing, future or expired")
        when (snapshot.basis) {
            MetadataTimeBasis.EXPOSURE -> if (t != captureNs) issues += issue(ProfileIssueCode.EXPOSURE_MISMATCH, "metadataNs", "Exposure timestamp differs")
            MetadataTimeBasis.VERIFIED_FIXED -> {
                val fixed = snapshot.fixedMode
                if (fixed == null || fixed.profileId != calibration.id || fixed.installation != install || fixed.source != snapshot.source || fixed.validFromNs <= 0 || fixed.validFromNs > captureNs || fixed.validUntilNs < nowNs || fixed.yaw != snapshot.yaw || fixed.pitch != snapshot.pitch || fixed.roll != snapshot.roll || calibration.measurements.none { it.kind == MeasurementKind.OPERATING_ENVELOPE && it.artifact == fixed.artifact }) issues += issue(ProfileIssueCode.METADATA_UNKNOWN, "fixedMode", "Fixed mode attestation does not cover this source, profile, pose and exposure")
            }
            MetadataTimeBasis.BOUNDED_ESTIMATE -> {
                val bounds = calibration.poseBounds
                val pose = snapshot.boundedPose
                if (bounds == null || pose == null || t != pose.receivedNs || pose.receivedNs <= 0 ||
                    pose.receivedNs > captureNs || captureNs > nowNs || pose.receivedNs <= bounds.maxSensorAgeNs ||
                    nowNs > Long.MAX_VALUE - v.stopMaxNs) {
                    issues += issue(ProfileIssueCode.POSE_TIME_UNKNOWN, "boundedPose", "Pose bounds or ordered timestamps are unavailable")
                } else {
                    // Cover exposure, admission and the measured stop horizon; this is not an IO guarantee.
                    val oldest = pose.receivedNs - bounds.maxSensorAgeNs
                    val horizon = nowNs + v.stopMaxNs
                    val seconds = (horizon - oldest).toDouble() / 1_000_000_000.0
                    fun covered(value: Double, rate: Double, error: Double, range: AxisRange): Boolean {
                        val radius = error + rate * seconds
                        return value.isFinite() && radius.isFinite() && radius > 0 &&
                            value - radius > -180.0 && value + radius < 180.0 &&
                            range.contains(value - radius) && range.contains(value + radius)
                    }
                    if (!covered(pose.yaw, bounds.yawRate, bounds.yawError, v.yaw) ||
                        !covered(pose.pitch, bounds.pitchRate, bounds.pitchError, v.pitch) ||
                        !covered(pose.roll, bounds.rollRate, bounds.rollError, v.roll))
                        issues += issue(ProfileIssueCode.POSE_OUTSIDE_RANGE, "boundedPose", "Uncertainty interval exceeds calibrated range or wraps")
                }
            }
            MetadataTimeBasis.YAW_RECEIPT, MetadataTimeBasis.UNKNOWN -> issues += issue(ProfileIssueCode.POSE_TIME_UNKNOWN, "basis", "Receipt time does not establish sensor measurement time")
        }
        if (snapshot.basis == MetadataTimeBasis.BOUNDED_ESTIMATE) return issues
        if (snapshot.yaw == null || snapshot.pitch == null || snapshot.roll == null) issues += issue(ProfileIssueCode.METADATA_UNKNOWN, "pose", "One or more axes are unknown")
        else if (!v.yaw.contains(snapshot.yaw) || !v.pitch.contains(snapshot.pitch) || !v.roll.contains(snapshot.roll)) issues += issue(ProfileIssueCode.POSE_OUTSIDE_RANGE, "pose", "Pose outside the calibrated range")
        return issues
    }

