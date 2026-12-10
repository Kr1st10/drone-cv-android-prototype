package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.camera.*
import ru.university.dronecv.follow.*
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class ImportedFollowProfileProviderTest {
    private fun fixture(): String {
        val lines = mutableListOf(
            "schemaVersion=1", "kind=TEST_ONLY", "id=test", "installation.equipmentModel=test", "installation.firmware=test",
            "installation.mount=test", "installation.cameraId=0", "installation.physicalCameraId=1",
            "installation.crop.left=0", "installation.crop.top=0", "installation.crop.right=100", "installation.crop.bottom=80",
            "installation.rotation=0", "installation.zoom=1.0", "installation.geometry=analysis=100x80;sensor_crop=0,0,100,80;stabilization=off",
            "yaw.min=-10", "yaw.max=10", "pitch.min=-5", "pitch.max=5", "roll.min=-3", "roll.max=3",
            "gain=1", "lambda=0.5", "maxSpeed=10", "maxAcceleration=5", "deadEnter=0.01", "deadExit=0.02",
            "angleUnit=degree", "speedUnit=degree/s", "accelerationUnit=degree/s2", "sdkMode=speed", "focalBit=false",
            "bitrate=500000", "txId=801", "rxId=802", "intervalMs=100", "ioTimeoutNs=20000000", "yawIntervalNs=1000000000",
            "yawBudgetNs=20000000", "latencyMarginNs=10000000", "maxMetadataAgeNs=200000000", "stopCondition=test",
            "stopMaxNs=200000000", "stopMaxDegrees=1", "gainUnit=normalized/degree", "lambdaUnit=1/s", "errorUnit=normalized",
            "stopProtocol=ZERO_TAKEOVER", "measurements.count=5")
        val samples = listOf(emptyList(), listOf("GAIN:1", "SPEED:10", "ACCELERATION:5"),
            listOf("YAW_MIN:-10", "YAW_MAX:10", "PITCH_MIN:-5", "PITCH_MAX:5", "ROLL_MIN:-3", "ROLL_MAX:3"),
            listOf("IO_NS:100", "YAW_NS:100", "UPDATE_NS:100"), listOf("STOP_NS:100", "STOP_DEGREES:0.5"))
        MeasurementKind.entries.forEachIndexed { n, kind ->
            val p = "measurement.$n"
            lines += listOf("$p.kind=$kind", "$p.method=test", "$p.measuredAt=test", "$p.artifact.uri=test://fixture",
                "$p.artifact.sha256=${"a".repeat(64)}", "$p.samples.count=${samples[n].size}")
            samples[n].forEachIndexed { j, sample ->
                val (metric, observed) = sample.split(':')
                lines += listOf("$p.sample.$j.metric=$metric", "$p.sample.$j.observed=$observed", "$p.sample.$j.reference=1")
            }
        }
        return lines.joinToString("\n")
    }
    private fun provider(poseSource: ExposurePoseSource = ExposurePoseSource { _, _ -> null }): ImportedFollowProfileProvider {
        val provider = ImportedFollowProfileProvider(poseSource)
        assertTrue(provider.completeImport(provider.beginImport(), FollowPackageFile.parse(fixture())))
        return provider
    }
    private fun result(zoom: Float = 1f) = ExposureResult("0", "1", zoom, "0,0,100,80", true)
    private fun record(token: Long, source: Long, capture: Long, zoom: Float = 1f) {
        ExposureEvidenceStore.result(token, capture, result(zoom))
        ExposureEvidenceStore.frame(token, source, capture, 100, 80, listOf(0, 0, 100, 80), 0)
    }
    @Test fun importedTestFixtureFlowsThroughSimulatedSerialOnly() {
        val provider = provider()
        val testProvider = provider(ExposurePoseSource { source, capture -> PoseAtExposure(source, capture, 0.0, 0.0, 0.0) })
        val pkg = checkNotNull(testProvider.packageData())
        assertNull(PhysicalFollowProfile.validate(pkg).profile)
        val sim = checkNotNull(PhysicalFollowProfile.validateForSimulation(pkg).profile)
        val clock = AtomicLong(1_000_000_000L); val source = 2L; val token = ExposureEvidenceStore.bind()
        ExposureEvidenceStore.activate(token, source); record(token, source, clock.get())
        val actual = checkNotNull(provider.snapshot(source, clock.get()))
        assertEquals(MetadataTimeBasis.UNKNOWN, actual.basis)
        assertTrue(sim.checkApplicability(actual, clock.get(), clock.get()).any { it.code == ProfileIssueCode.POSE_TIME_UNKNOWN })
        // Only the simulation fixture supplies synthetic pose-at-exposure, never the Android provider.
        val simulated = checkNotNull(testProvider.snapshot(source, clock.get()))
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulatedProfile(clock::get, serial, sim, { simulated }, manualCycles = true)
        try {
            val context = FollowContext(1, source, 3, checkNotNull(actual.installation).geometryKey())
            val start = session.start(sim.profile, context)
            session.observe(FollowObservation(context, start.epoch, 1, clock.get(), clock.get(), true, true, true, .5), 0)
            clock.addAndGet(100_000_000); session.runTestCycle()
            assertTrue(serial.packets > 0)
        } finally { session.close(); session.closeCompletion.get(2, TimeUnit.SECONDS); ExposureEvidenceStore.unbind(token) }
    }
    @Test fun exactSourceZoomAndBindingMustMatch() {
        val provider = provider(); val sim = checkNotNull(PhysicalFollowProfile.validateForSimulation(checkNotNull(provider.packageData())).profile)
        val token = ExposureEvidenceStore.bind(); ExposureEvidenceStore.activate(token, 2)
        record(token, 2, 100, 2f)
        ExposureEvidenceStore.frame(token, 2, 101, 100, 80, listOf(0, 0, 100, 80), 0)
        assertNull(provider.snapshot(2, 101))
        ExposureEvidenceStore.result(token, 101, result())
        assertNotNull(provider.snapshot(2, 101))
        assertNull(provider.snapshot(3, 100))
        val changed = checkNotNull(provider.snapshot(2, 100))
        assertTrue(sim.checkApplicability(changed, 100, 101).any { it.code == ProfileIssueCode.INSTALLATION_CHANGED })
        val newer = ExposureEvidenceStore.bind(); ExposureEvidenceStore.activate(newer, 3)
        record(token, 2, 200); assertNull(provider.snapshot(2, 200)); assertNull(provider.snapshot(3, 100))
        ExposureEvidenceStore.unbind(newer)
    }
    @Test fun reloadRevokesLeaseAndLateImportCannotRearm() {
        val provider = provider(); val old = FollowProfileLease(provider)
        val first = provider.beginImport(); val second = provider.beginImport()
        assertFalse(provider.completeImport(first, FollowPackageFile.parse(fixture())))
        assertTrue(provider.completeImport(second, FollowPackageFile.parse(fixture())))
        assertTrue(old.changed()); assertNull(old.snapshot(2, 100))
        val pending = provider.beginImport()
        assertTrue(provider.cancelPending())
        assertFalse(provider.completeImport(pending, FollowPackageFile.parse(fixture())))
        assertNull(provider.packageData())
    }
    @Test fun malformedAndDuplicateFilesAreRejected() {
        assertTrue(runCatching { FollowPackageFile.parse(fixture() + "\nkind=PHYSICAL") }.isFailure)
        assertTrue(runCatching { FollowPackageFile.parse(fixture().replace("gain=1", "gain=NaN")) }.isFailure)
        assertTrue(runCatching { FollowPackageFile.parse(fixture().replace("measurements.count=5", "measurements.count=500")) }.isFailure)
    }
    @Test fun boundedReceiptHistorySelectsOnlySamplesNoLaterThanExposure() {
        val source = BoundedFollowPoseSource()
        source.publish(2, 100, 1.0, 2.0, 3.0)
        source.publish(2, 300, 4.0, 5.0, 6.0)
        assertEquals(100L, source.read(2, 200)?.receivedNs)
        assertEquals(300L, source.read(2, 300)?.receivedNs)
        assertNull(source.read(2, 99)); assertNull(source.read(3, 300))
        source.clear(); assertNull(source.read(2, 300))
    }

}
