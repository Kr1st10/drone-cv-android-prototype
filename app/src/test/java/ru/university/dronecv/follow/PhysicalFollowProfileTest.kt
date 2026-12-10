package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class PhysicalFollowProfileTest {
    private val installation = Installation("test model", "test firmware", "test mount", "camera", "physical camera", Crop(0, 0, 100, 80), 90, 1.0, "test geometry")
    private val values = FollowCalibrationValues(AxisRange(-10.0, 10.0), AxisRange(-5.0, 5.0), AxisRange(-3.0, 3.0), 1.0, 0.5, 10.0, 5.0, 0.01, 0.02, "degree", "degree/s", "degree/s2", "speed", false, 500000, 0x321, 0x322, 100, 20_000_000, 1_000_000_000, 20_000_000, 10_000_000, 200_000_000, "test stop", 200_000_000, 1.0, "normalized/degree", "1/s", "normalized", StopProtocol.ZERO_TAKEOVER)
    private val artifact = CalibrationArtifact("test://artifact", "a".repeat(64))
    private fun pkg() = CalibrationPackage(1, CalibrationKind.TEST_ONLY, "test", installation, values,
        MeasurementKind.entries.map { kind ->
            val samples = when (kind) {
                MeasurementKind.GEOMETRY -> emptyList()
                MeasurementKind.AXIS_RESPONSE -> listOf(CalibrationSample(CalibrationMetric.GAIN, 1.0), CalibrationSample(CalibrationMetric.SPEED, 10.0), CalibrationSample(CalibrationMetric.ACCELERATION, 5.0))
                MeasurementKind.OPERATING_ENVELOPE -> listOf(CalibrationSample(CalibrationMetric.YAW_MIN, -10.0), CalibrationSample(CalibrationMetric.YAW_MAX, 10.0), CalibrationSample(CalibrationMetric.PITCH_MIN, -5.0), CalibrationSample(CalibrationMetric.PITCH_MAX, 5.0), CalibrationSample(CalibrationMetric.ROLL_MIN, -3.0), CalibrationSample(CalibrationMetric.ROLL_MAX, 3.0))
                MeasurementKind.TIMING -> listOf(CalibrationSample(CalibrationMetric.IO_NS, 100.0), CalibrationSample(CalibrationMetric.YAW_NS, 100.0), CalibrationSample(CalibrationMetric.UPDATE_NS, 100.0))
                MeasurementKind.STOPPING -> listOf(CalibrationSample(CalibrationMetric.STOP_NS, 100.0), CalibrationSample(CalibrationMetric.STOP_DEGREES, 0.5))
            }
            CalibrationMeasurement(kind, installation, values, "test method", "test date", artifact, samples)
        })
    private fun codes(p: CalibrationPackage) = PhysicalFollowProfile.validate(p).issues.map { it.code }.toSet()

    @Test fun testOnlyNeverProducesPhysicalProfile() {
        val result = PhysicalFollowProfile.validate(pkg())
        assertNull(result.profile)
        assertTrue(result.issues.any { it.code == ProfileIssueCode.TEST_ONLY })
    }

    @Test fun missingFieldsAndMeasurementsAreStructured() {
        val codes = codes(CalibrationPackage(null, null, null, null, null, emptyList()))
        assertTrue(ProfileIssueCode.SCHEMA in codes)
        assertTrue(ProfileIssueCode.MISSING in codes)
        assertTrue(ProfileIssueCode.MISSING_MEASUREMENT in codes)
    }

    @Test fun invalidControlUnitsRangesAndTimingAreRejected() {
        val v = values.copy(gain = Double.NaN, maxSpeed = 361.0, yaw = AxisRange(1.0, -1.0), speedUnit = "radians/s", ioTimeoutNs = Long.MAX_VALUE)
        val codes = codes(pkg().copy(values = v))
        assertTrue(ProfileIssueCode.INVALID_NUMBER in codes)
        assertTrue(ProfileIssueCode.INVALID_RANGE in codes)
        assertTrue(ProfileIssueCode.INVALID_UNITS in codes)
        assertTrue(ProfileIssueCode.INVALID_TIMING in codes)
        assertTrue(ProfileIssueCode.MEASUREMENT_MISMATCH in codes)
    }

    @Test fun measurementsBindExactInstallationAndValuesAndArtifact() {
        val p = pkg()
        val altered = p.measurements.mapIndexed { index, m -> if (index == 0) m.copy(installation = installation.copy(zoom = 2.0), artifact = artifact.copy(sha256 = "bad")) else m }
        val codes = codes(p.copy(measurements = altered))
        assertTrue(ProfileIssueCode.MEASUREMENT_MISMATCH in codes)
        assertTrue(ProfileIssueCode.INVALID_ARTIFACT in codes)
        val changed = codes(p.copy(installation = installation.copy(firmware = "other")))
        assertTrue(ProfileIssueCode.MEASUREMENT_MISMATCH in changed)
    }
    @Test fun completeTestPackageWorksOnlyInSimulation() {
        val validated = PhysicalFollowProfile.validateForSimulation(pkg())
        assertTrue(validated.issues.toString(), validated.issues.isEmpty())
        val simulation = checkNotNull(validated.profile)
        assertNull(PhysicalFollowProfile.validate(pkg()).profile)
        val serial = SimulatedFollowSerial()
        var snapshot: ApplicabilitySnapshot? = null
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
        val session = FollowSession.simulatedProfile(clock::get, serial, simulation, { _ -> snapshot }, manualCycles = true)
        try {
            val context = FollowContext(1, 2, 3, installation.geometryKey())
            val start = session.start(simulation.profile, context)
            val now = clock.get()
            snapshot = ApplicabilitySnapshot(installation, context.source, now, now, MetadataTimeBasis.EXPOSURE, 0.0, 0.0, 0.0)
            session.observe(FollowObservation(context, start.epoch, 1, now, now, true, true, true, .5), 0)
            clock.addAndGet(100_000_000)
            session.runTestCycle()
            assertTrue(serial.packets > 0)
            val packet = checkNotNull(serial.lastSpeedPacket)
            assertTrue("nonzero speed was not transmitted", packet[14].toInt() != 0 || packet[15].toInt() != 0)
        } finally { session.close(); session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) }
    }

    @Test fun applicabilityRejectsChangedInstallationUnknownStaleAndPose() {
        val profile = checkNotNull(PhysicalFollowProfile.validateForSimulation(pkg()).profile)
        val snapshot = ApplicabilitySnapshot(installation, 2, 1_000_000_000, 1_000_000_000, MetadataTimeBasis.EXPOSURE, 0.0, 0.0, 0.0)
        fun issues(s: ApplicabilitySnapshot?, now: Long = 1_000_000_001) = profile.checkApplicability(s, 1_000_000_000, now).map { it.code }
        assertTrue(issues(snapshot).isEmpty())
        for (changed in listOf(installation.copy(equipmentModel = "different"), installation.copy(firmware = "different"), installation.copy(mount = "different"), installation.copy(cameraId = "different"), installation.copy(physicalCameraId = "different"), installation.copy(zoom = 2.0), installation.copy(uprightCrop = Crop(0, 0, 99, 80)), installation.copy(rotation = 180))) {
            assertTrue(ProfileIssueCode.INSTALLATION_CHANGED in issues(snapshot.copy(installation = changed)))
        }
        assertTrue(ProfileIssueCode.METADATA_UNKNOWN in issues(null))
        assertTrue(ProfileIssueCode.METADATA_STALE in issues(snapshot, 1_300_000_000))
        assertTrue(ProfileIssueCode.EXPOSURE_MISMATCH in issues(snapshot.copy(metadataNs = 999_999_999)))
        assertTrue(ProfileIssueCode.POSE_TIME_UNKNOWN in issues(snapshot.copy(basis = MetadataTimeBasis.YAW_RECEIPT)))
        assertTrue(ProfileIssueCode.METADATA_UNKNOWN in issues(snapshot.copy(yaw = null)))
        assertTrue(ProfileIssueCode.POSE_OUTSIDE_RANGE in issues(snapshot.copy(pitch = 6.0)))
        assertTrue(ProfileIssueCode.METADATA_UNKNOWN in issues(snapshot.copy(basis = MetadataTimeBasis.VERIFIED_FIXED)))
        val fixed = FixedModeAttestation("test", installation, 2, 900_000_000, 1_100_000_000, 0.0, 0.0, 0.0, artifact)
        val inFixedMode = snapshot.copy(basis = MetadataTimeBasis.VERIFIED_FIXED, fixedMode = fixed)
        assertTrue(issues(inFixedMode).isEmpty())
        assertTrue(ProfileIssueCode.METADATA_UNKNOWN in issues(inFixedMode.copy(fixedMode = fixed.copy(source = 3))))
        assertTrue(ProfileIssueCode.METADATA_UNKNOWN in issues(inFixedMode.copy(fixedMode = fixed.copy(validUntilNs = 1_000_000_000))))
    }

    @Test fun numericalObservationsMustSupportProposedValues() {
        val p = pkg()
        val altered = p.measurements.map { m -> if (m.kind == MeasurementKind.AXIS_RESPONSE) m.copy(samples = m.samples.map { if (it.metric == CalibrationMetric.GAIN) it.copy(observed = -1.0) else it }) else m }
        val result = PhysicalFollowProfile.validateForSimulation(p.copy(measurements = altered))
        assertNull(result.profile)
        assertTrue(result.issues.any { it.code == ProfileIssueCode.MEASUREMENT_MISMATCH && it.field == "GAIN" })
    }

    private enum class BarrierChange { NEW_EXPOSURE, CHANGED_INSTALLATION, POSE_OUTSIDE }

    /** Stops at a CAN fragment boundary without interrupting the I/O worker. */
    private fun exerciseBoundary(fragment: Int, change: BarrierChange) {
        val simulation = checkNotNull(PhysicalFollowProfile.validateForSimulation(pkg()).profile)
        val serial = SimulatedFollowSerial()
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000)
        val context = FollowContext(1, 2, 3, installation.geometryKey())
        val oldCapture = clock.get()
        val snapshots = java.util.concurrent.ConcurrentHashMap<Long, ApplicabilitySnapshot>()
        snapshots[oldCapture] = ApplicabilitySnapshot(installation, context.source, oldCapture, oldCapture, MetadataTimeBasis.EXPOSURE, 0.0, 0.0, 0.0)
        val reached = java.util.concurrent.CountDownLatch(1)
        val release = java.util.concurrent.CountDownLatch(1)
        serial.onTrace = { phase, index ->
            if (phase == "write" && index == fragment && reached.count != 0L) {
                reached.countDown()
                check(release.await(3, java.util.concurrent.TimeUnit.SECONDS))
            }
        }
        val session = FollowSession.simulatedProfile(clock::get, serial, simulation, { capture -> snapshots[capture] }, manualCycles = true)
        val testExecutor = java.util.concurrent.Executors.newSingleThreadExecutor()
        try {
            val start = session.start(simulation.profile, context)
            session.observe(FollowObservation(context, start.epoch, 1, oldCapture, oldCapture, true, true, true, .5), 0)
            val newCapture = clock.addAndGet(100_000_000)
            val future = testExecutor.submit { session.runTestCycle() }
            assertTrue("fragment boundary not reached", reached.await(3, java.util.concurrent.TimeUnit.SECONDS))
            when (change) {
                BarrierChange.NEW_EXPOSURE -> {
                    snapshots[newCapture] = snapshots.getValue(oldCapture).copy(captureNs = newCapture, metadataNs = newCapture)
                    session.observe(FollowObservation(context, start.epoch, 2, newCapture, newCapture, true, true, true, .5), 0)
                }
                BarrierChange.CHANGED_INSTALLATION -> snapshots[oldCapture] = snapshots.getValue(oldCapture).copy(installation = installation.copy(zoom = 2.0))
                BarrierChange.POSE_OUTSIDE -> snapshots[oldCapture] = snapshots.getValue(oldCapture).copy(pitch = 8.0)
            }
            release.countDown()
            future.get(3, java.util.concurrent.TimeUnit.SECONDS)
            if (change == BarrierChange.NEW_EXPOSURE) {
                assertEquals(1, serial.packets)
                assertNotEquals(FollowState.FAULT, session.current().state)
            } else if (fragment == 0) {
                assertEquals(0, serial.fragments)
                assertEquals(FollowState.STOPPED, session.current().state)
            } else {
                assertTrue(serial.fragments > 0)
                assertEquals(FollowState.FAULT, session.current().state)
            }
        } finally {
            release.countDown()
            session.close()
            try {
                session.closeCompletion.get(3, java.util.concurrent.TimeUnit.SECONDS)
                if (change != BarrierChange.NEW_EXPOSURE && fragment > 0) fail("Partial transmission must remain faulted")
            } catch (error: java.util.concurrent.ExecutionException) {
                if (change == BarrierChange.NEW_EXPOSURE || fragment == 0) throw error
            }
            testExecutor.shutdownNow()
        }
    }

    @Test fun newExposureDuringPacketKeepsCommittedExposure() = exerciseBoundary(1, BarrierChange.NEW_EXPOSURE)
    @Test fun installationChangeBeforeFirstOutRejects() = exerciseBoundary(0, BarrierChange.CHANGED_INSTALLATION)
    @Test fun installationChangeAfterFragmentFaults() = exerciseBoundary(1, BarrierChange.CHANGED_INSTALLATION)
    @Test fun poseChangeBeforeFirstOutRejects() = exerciseBoundary(0, BarrierChange.POSE_OUTSIDE)
    @Test fun poseChangeAfterFragmentFaults() = exerciseBoundary(1, BarrierChange.POSE_OUTSIDE)

    @Test fun timingAndStopProtocolMustMatchImplementedSafetyBudget() {
        fun reasons(v: FollowCalibrationValues) = codes(pkg().copy(values = v))
        assertTrue(ProfileIssueCode.INVALID_TIMING in reasons(values.copy(intervalMs = 251)))
        assertTrue(ProfileIssueCode.INVALID_TIMING in reasons(values.copy(intervalMs = Long.MAX_VALUE)))
        assertTrue(ProfileIssueCode.INVALID_TIMING in reasons(values.copy(latencyMarginNs = 120_000_000)))
        assertTrue(ProfileIssueCode.INVALID_TIMING in reasons(values.copy(stopMaxNs = 100_000_000)))
        assertTrue(ProfileIssueCode.INVALID_MODE in reasons(values.copy(stopProtocol = StopProtocol.RELEASE)))
        assertTrue(ProfileIssueCode.INVALID_MODE in reasons(values.copy(stopProtocol = null)))
    }

    @Test fun boundedPoseCoversExposureAndAdmissionAndRejectsWrapOrMissingBounds() {
        val bounds = PoseBounds(20_000_000L, 2.0, 2.0, 2.0, .1, .1, .1, artifact, "test-only conditions")
        val simulation = checkNotNull(PhysicalFollowProfile.validateForSimulation(pkg().copy(schemaVersion = 2, poseBounds = bounds)).profile)
        val evidence = BoundedPoseEvidence(1_000_000_000L, 0.0, 0.0, 0.0)
        val snapshot = ApplicabilitySnapshot(installation, 2, 1_100_000_000L, evidence.receivedNs,
            MetadataTimeBasis.BOUNDED_ESTIMATE, null, null, null, boundedPose = evidence)
        assertTrue(simulation.checkApplicability(snapshot, snapshot.captureNs, 1_120_000_000L).isEmpty())
        assertTrue(simulation.checkApplicability(snapshot.copy(boundedPose = evidence.copy(yaw = 9.5)), snapshot.captureNs, 1_120_000_000L)
            .any { it.code == ProfileIssueCode.POSE_OUTSIDE_RANGE })
        assertTrue(simulation.checkApplicability(snapshot, snapshot.captureNs, Long.MAX_VALUE - 1)
            .any { it.code == ProfileIssueCode.POSE_TIME_UNKNOWN })
        assertTrue(simulation.checkApplicability(snapshot.copy(boundedPose = evidence.copy(yaw = 9.9)), snapshot.captureNs, 1_120_000_000L)
            .any { it.code == ProfileIssueCode.POSE_OUTSIDE_RANGE })
        assertTrue(simulation.checkApplicability(snapshot.copy(boundedPose = evidence.copy(yaw = 179.99)), snapshot.captureNs, 1_120_000_000L)
            .any { it.code == ProfileIssueCode.POSE_OUTSIDE_RANGE })
        assertTrue(simulation.checkApplicability(snapshot.copy(captureNs = 999_999_999L), 999_999_999L, 1_120_000_000L)
            .any { it.code == ProfileIssueCode.POSE_TIME_UNKNOWN })
        assertNull(PhysicalFollowProfile.validateForSimulation(pkg().copy(schemaVersion = 2)).profile)
    }

    @Test fun bootstrapRequiresNewFrameAndLossAfterMotionRequestsZero() {
      for (mode in listOf("metadata", "ttl", "loss")) {
        val bounds = PoseBounds(20_000_000L, 2.0, 2.0, 2.0, .1, .1, .1, artifact, "test-only conditions")
        val simulation = checkNotNull(PhysicalFollowProfile.validateForSimulation(pkg().copy(schemaVersion = 2, poseBounds = bounds)).profile)
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val serial = SimulatedFollowSerial()
        var sample: BoundedPoseEvidence? = null
        var metadata = true
        val session = FollowSession.simulatedProfile(clock::get, serial, simulation, { capture ->
            if (!metadata) null else {
                val evidence = sample?.takeIf { it.receivedNs <= capture }
                ApplicabilitySnapshot(installation, 2, capture, evidence?.receivedNs ?: capture,
                    if (evidence == null) MetadataTimeBasis.EXPOSURE else MetadataTimeBasis.BOUNDED_ESTIMATE,
                    if (evidence == null) 0.0 else null, if (evidence == null) 0.0 else null,
                    if (evidence == null) 0.0 else null, boundedPose = evidence)
            }
        }, manualCycles = true, bootstrap = true, onPose = { _, value ->
            sample = BoundedPoseEvidence(value.receivedNs, value.angles.yawDegrees, value.angles.pitchDegrees, value.angles.rollDegrees)
        })
        try {
            val context = FollowContext(1, 2, 3, installation.geometryKey())
            val start = session.start(simulation.profile, context)
            val capture = clock.get()
            session.observe(FollowObservation(context, start.epoch, 1, capture, capture, true, true, true, .5), 0)
            session.runTestCycle()
            assertNotNull(sample); assertNull(serial.lastSpeedPacket)
            session.runTestCycle(); assertNull(serial.lastSpeedPacket)
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, start.epoch, 2, clock.get(), capture, true, true, true, .5), 0)
            session.runTestCycle()
            val moving = checkNotNull(serial.lastSpeedPacket)
            assertTrue(moving[14].toInt() != 0 || moving[15].toInt() != 0)
            when (mode) {
                "metadata" -> metadata = false
                "ttl" -> clock.addAndGet(300_000_000L)
                "loss" -> session.invalidate(1)
            }
            session.runTestCycle(); session.runTestCycle()
            val zero = checkNotNull(serial.lastSpeedPacket)
            assertEquals(0, zero[14].toInt()); assertEquals(0, zero[15].toInt())
        } finally { session.close(); session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) }
      }
    }

    @Test fun lossDuringPartialBootstrapFaultsWithoutAnySpeed() {
        val bounds = PoseBounds(20_000_000L, 2.0, 2.0, 2.0, .1, .1, .1, artifact, "test-only conditions")
        val simulation = checkNotNull(PhysicalFollowProfile.validateForSimulation(pkg().copy(schemaVersion = 2, poseBounds = bounds)).profile)
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val serial = SimulatedFollowSerial()
        lateinit var session: FollowSession
        session = FollowSession.simulatedProfile(clock::get, serial, simulation, { capture ->
            ApplicabilitySnapshot(installation, 2, capture, capture, MetadataTimeBasis.EXPOSURE, 0.0, 0.0, 0.0)
        }, manualCycles = true, bootstrap = true)
        serial.onFragment = { if (it == 1) session.invalidate(1) }
        try {
            val context = FollowContext(1, 2, 3, installation.geometryKey())
            val start = session.start(simulation.profile, context)
            val capture = clock.get()
            session.observe(FollowObservation(context, start.epoch, 1, capture, capture, true, true, true, .5), 0)
            session.runTestCycle(); session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            assertNull(serial.lastSpeedPacket)
        } finally { session.close(); runCatching { session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) } }
    }

}
