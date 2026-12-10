package ru.university.dronecv.diagnostics

import org.junit.Assert.assertEquals
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Test
import ru.university.dronecv.follow.*

class FollowProfileProviderTest {
    @Test fun defaultProviderReportsMissingCalibration() {
        val selected = FollowProfileSelection.read(NoFollowProfileProvider)
        assertNull(selected.profile)
        assertEquals(ProfileIssueCode.MISSING, selected.issues.single().code)
    }

    @Test fun changeRevokesLeaseEvenIfOriginalPackageReturns() {
        val first = CalibrationPackage(1, CalibrationKind.TEST_ONLY, "first", null, null, emptyList())
        val provider = object : FollowProfileProvider {
            var current = first
            override fun packageData() = current
            override fun snapshot(source: Long, captureNs: Long) = null
        }
        val lease = FollowProfileLease(provider)
        assertEquals(false, lease.changed())
        provider.current = first.copy(id = "second")
        assertTrue(lease.changed())
        provider.current = first
        assertTrue(lease.changed())
    }

    @Test fun suppliedPackageIsValidatedAndItsNameIsAvailable() {
        val provider = object : FollowProfileProvider {
            override fun packageData() = CalibrationPackage(1, CalibrationKind.TEST_ONLY, "installation-a", null, null, emptyList())
            override fun snapshot(source: Long, captureNs: Long) = null
        }
        val selected = FollowProfileSelection.read(provider)
        assertEquals("installation-a", selected.packageData?.id)
        assertNull(selected.profile)
        assertTrue(selected.issues.any { it.field == "installation" })
        assertTrue(selected.issues.any { it.field == "values" })
    }
    @Test fun installationKeyChangesWhenCameraGeometryChanges() {
        val original = Installation("model", "firmware", "mount", "camera", "physical", Crop(0, 0, 10, 10), 0, 1.0, "same")
        val variants = listOf(original.copy(cameraId = "other"), original.copy(physicalCameraId = "other"),
            original.copy(uprightCrop = Crop(1, 0, 10, 10)), original.copy(rotation = 90),
            original.copy(zoom = 2.0), original.copy(mount = "other"), original.copy(firmware = "other"))
        assertTrue(variants.all { it.geometryKey() != original.geometryKey() })
        assertTrue(original.copy(equipmentModel = "mo", firmware = "delfirmware").geometryKey() != original.geometryKey())
    }

    @Test fun changingNestedSamplesRevokesLease() {
        val install = Installation("test", "test", "test", "test", "test", Crop(0, 0, 10, 10), 0, 1.0, "test")
        val values = FollowCalibrationValues(AxisRange(-1.0, 1.0), AxisRange(-1.0, 1.0), AxisRange(-1.0, 1.0),
            1.0, 1.0, 1.0, 1.0, .01, .02, "degree", "degree/s", "degree/s2", "speed", false,
            500000, 0x321, 0x322, 500, 100_000_000, 1_000_000_000, 100_000_000, 50_000_000,
            200_000_000, "test", 200_000_000, 1.0, "normalized/degree", "1/s", "normalized", StopProtocol.ZERO_TAKEOVER)
        val samples = mutableListOf(CalibrationSample(CalibrationMetric.GAIN, 1.0))
        val measurement = CalibrationMeasurement(MeasurementKind.AXIS_RESPONSE, install, values, "test", "test",
            CalibrationArtifact("test://artifact", "a".repeat(64)), samples)
        val pkg = CalibrationPackage(1, CalibrationKind.TEST_ONLY, "test", install, values, listOf(measurement))
        val provider = object : FollowProfileProvider {
            override fun packageData() = pkg
            override fun snapshot(source: Long, captureNs: Long) = null
        }
        val lease = FollowProfileLease(provider)
        assertEquals(false, lease.changed())
        samples.add(CalibrationSample(CalibrationMetric.GAIN, 2.0))
        assertTrue(lease.changed())
        samples.removeAt(1)
        assertTrue(lease.changed())
        assertEquals(1, lease.selection.packageData!!.measurements.single().samples.size)
    }

    @Test fun providerFailureRevokesEvenWhenOriginalPackageWasNull() {
        val provider = object : FollowProfileProvider {
            var broken = false
            override fun packageData(): CalibrationPackage? {
                if (broken) error("unavailable")
                return null
            }
            override fun snapshot(source: Long, captureNs: Long) = null
        }
        val lease = FollowProfileLease(provider)
        assertEquals(false, lease.changed())
        provider.broken = true
        assertTrue(lease.changed())
        assertEquals("provider.package", lease.failureIssue()?.field)
        provider.broken = false
        assertTrue(lease.changed())
    }

    @Test fun snapshotFailureRevokesUntilNewLease() {
        val provider = object : FollowProfileProvider {
            var broken = true
            override fun packageData(): CalibrationPackage? = null
            override fun snapshot(source: Long, captureNs: Long): ApplicabilitySnapshot? {
                if (broken) error("unavailable")
                return null
            }
        }
        val lease = FollowProfileLease(provider)
        assertNull(lease.snapshot(2, 1))
        assertEquals("provider.snapshot", lease.failureIssue()?.field)
        provider.broken = false
        assertTrue(lease.changed())
        assertEquals(false, FollowProfileLease(provider).changed())
    }

    @Test fun initialPackageFailureIsReported() {
        val provider = object : FollowProfileProvider {
            override fun packageData(): CalibrationPackage? = error("unavailable")
            override fun snapshot(source: Long, captureNs: Long) = null
        }
        val lease = FollowProfileLease(provider)
        assertTrue(lease.changed())
        assertEquals("provider.package", lease.selection.issues.single().field)
    }

}
