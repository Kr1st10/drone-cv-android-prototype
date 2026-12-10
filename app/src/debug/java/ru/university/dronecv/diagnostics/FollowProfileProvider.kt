package ru.university.dronecv.diagnostics

import ru.university.dronecv.follow.ApplicabilitySnapshot
import ru.university.dronecv.follow.CalibrationPackage
import ru.university.dronecv.follow.PhysicalFollowProfile
import ru.university.dronecv.follow.ProfileIssue
import ru.university.dronecv.follow.ProfileIssueCode

/** Supplies calibrated data and independently established metadata for each exposure. */
internal interface FollowProfileProvider {
    fun revision(): Long = 0L
    fun packageData(): CalibrationPackage?
    fun snapshot(source: Long, captureNs: Long): ApplicabilitySnapshot?
}

internal object NoFollowProfileProvider : FollowProfileProvider {
    override fun packageData(): CalibrationPackage? = null
    override fun snapshot(source: Long, captureNs: Long): ApplicabilitySnapshot? = null
}

internal data class FollowProfileSelection(
    val packageData: CalibrationPackage?,
    val profile: PhysicalFollowProfile?,
    val issues: List<ProfileIssue>,
) {
    companion object {
        fun read(provider: FollowProfileProvider): FollowProfileSelection {
            val pkg = try { provider.packageData() } catch (_: Exception) {
                return FollowProfileSelection(null, null, listOf(providerFailure("package")))
            } ?: return FollowProfileSelection(null, null, listOf(ProfileIssue(
                    ProfileIssueCode.MISSING, "profile", "Калибровочный пакет отсутствует")))
            return try {
                val frozen = pkg.copy(measurements = java.util.Collections.unmodifiableList(
                    pkg.measurements.map { it.copy(samples = java.util.Collections.unmodifiableList(it.samples.toList())) }))
                val validation = PhysicalFollowProfile.validate(frozen)
                FollowProfileSelection(frozen, validation.profile, validation.issues)
            } catch (_: Exception) {
                FollowProfileSelection(null, null, listOf(providerFailure("package")))
            }
        }
    }
}

private fun providerFailure(field: String) = ProfileIssue(
    ProfileIssueCode.MISSING, "provider.$field", "Источник профиля или метаданных недоступен; запустите сеанс заново")

/** Once changed, an active session cannot regain its old profile epoch. */
internal class FollowProfileLease(private val provider: FollowProfileProvider) {
    private val initialRevision = provider.revision()
    val selection = FollowProfileSelection.read(provider)
    private val revoked = java.util.concurrent.atomic.AtomicBoolean(selection.issues.any { it.field == "provider.package" })
    private val failure = java.util.concurrent.atomic.AtomicReference<ProfileIssue?>(
        selection.issues.firstOrNull { it.field == "provider.package" })

    fun failureIssue(): ProfileIssue? = failure.get()

    fun changed(): Boolean {
        if (revoked.get()) return true
        try {
            if (provider.revision() != initialRevision || provider.packageData() != selection.packageData || provider.revision() != initialRevision) revoked.set(true)
        } catch (_: Exception) {
            fail("package")
        }
        return revoked.get()
    }

    fun snapshot(source: Long, captureNs: Long): ApplicabilitySnapshot? {
        if (changed()) return null
        return try {
            val result = provider.snapshot(source, captureNs)
            if (changed()) null else result
        } catch (_: Exception) {
            fail("snapshot")
            null
        }
    }

    private fun fail(field: String) {
        failure.compareAndSet(null, providerFailure(field))
        revoked.set(true)
    }
}

internal data class PoseAtExposure(val source: Long, val captureNs: Long, val yaw: Double, val pitch: Double, val roll: Double)
internal fun interface ExposurePoseSource { fun pose(source: Long, captureNs: Long): PoseAtExposure? }
internal class BoundedFollowPoseSource {
    private data class Sample(val source: Long, val evidence: ru.university.dronecv.follow.BoundedPoseEvidence)
    private val samples = ArrayDeque<Sample>()
    @Synchronized fun clear() { samples.clear() }
    @Synchronized fun publish(source: Long, receivedNs: Long, yaw: Double, pitch: Double, roll: Double) {
        if (samples.isNotEmpty() && (samples.last().source != source || receivedNs <= samples.last().evidence.receivedNs)) {
            samples.clear()
            return
        }
        samples.addLast(Sample(source, ru.university.dronecv.follow.BoundedPoseEvidence(receivedNs, yaw, pitch, roll)))
        while (samples.size > 32) samples.removeFirst()
    }
    @Synchronized fun read(source: Long, captureNs: Long) =
        samples.lastOrNull { it.source == source && it.evidence.receivedNs <= captureNs }?.evidence
}

/** Exact synthetic poses are used only by tests. Production uses a bounded receipt observation. */
internal class ImportedFollowProfileProvider(
    private val poseSource: ExposurePoseSource = ExposurePoseSource { _, _ -> null },
    private val boundedSource: BoundedFollowPoseSource? = null,
) : FollowProfileProvider {
    private data class State(val revision: Long, val packageData: CalibrationPackage?, val pending: Boolean)
    private val state = java.util.concurrent.atomic.AtomicReference(State(0, null, false))
    fun beginImport(): Long = state.updateAndGet { State(it.revision + 1, null, true) }.revision
    fun completeImport(revision: Long, pkg: CalibrationPackage): Boolean {
        val frozen = pkg.copy(measurements = java.util.Collections.unmodifiableList(pkg.measurements.map {
            it.copy(samples = java.util.Collections.unmodifiableList(it.samples.toList()))
        }))
        while (true) {
            val current = state.get()
            if (current.revision != revision || !current.pending) return false
            if (state.compareAndSet(current, State(revision, frozen, false))) return true
        }
    }
    fun cancelPending(): Boolean {
        while (true) {
            val current = state.get()
            if (!current.pending) return false
            if (state.compareAndSet(current, State(current.revision + 1, null, false))) return true
        }
    }
    fun failImport(revision: Long): Boolean {
        while (true) {
            val current = state.get()
            if (current.revision != revision || !current.pending) return false
            if (state.compareAndSet(current, State(revision, null, false))) return true
        }
    }
    override fun revision() = state.get().revision
    override fun packageData() = state.get().packageData
    override fun snapshot(source: Long, captureNs: Long): ApplicabilitySnapshot? {
        val installation = state.get().packageData?.installation ?: return null
        val frame = ru.university.dronecv.camera.ExposureEvidenceStore.get(source, captureNs) ?: return null
        val r = frame.result
        val logical = r.logicalId ?: return null
        val physical = r.physicalId ?: return null
        val zoom = r.zoom?.toDouble() ?: return null
        val sensorCrop = r.sensorCrop ?: return null
        if (!r.stabilizationOff || frame.crop.size != 4) return null
        val c = frame.crop
        val crop = when (frame.rotation) {
            0 -> ru.university.dronecv.follow.Crop(c[0], c[1], c[2], c[3])
            90 -> ru.university.dronecv.follow.Crop(frame.height-c[3], c[0], frame.height-c[1], c[2])
            180 -> ru.university.dronecv.follow.Crop(frame.width-c[2], frame.height-c[3], frame.width-c[0], frame.height-c[1])
            270 -> ru.university.dronecv.follow.Crop(c[1], frame.width-c[2], c[3], frame.width-c[0])
            else -> return null
        }
        val actual = installation.copy(cameraId = logical, physicalCameraId = physical, uprightCrop = crop,
            rotation = frame.rotation, zoom = zoom,
            geometry = "analysis=${frame.width}x${frame.height};sensor_crop=$sensorCrop;stabilization=off")
        // Static installation fields are operator declarations, not live verification. Pose is unknown:
        // DJI's latest yaw receipt cannot identify the sensor pose at this camera exposure.
        val pose = poseSource.pose(source, captureNs)?.takeIf { it.source == source && it.captureNs == captureNs }
        val bounded = boundedSource?.read(source, captureNs)
        return ru.university.dronecv.follow.ApplicabilitySnapshot(actual, source, captureNs, pose?.captureNs ?: bounded?.receivedNs,
            if (pose != null) ru.university.dronecv.follow.MetadataTimeBasis.EXPOSURE
            else if (bounded != null) ru.university.dronecv.follow.MetadataTimeBasis.BOUNDED_ESTIMATE
            else ru.university.dronecv.follow.MetadataTimeBasis.UNKNOWN,
            pose?.yaw, pose?.pitch, pose?.roll, boundedPose = bounded)
    }
}
