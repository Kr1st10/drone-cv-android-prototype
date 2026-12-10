package ru.university.dronecv.camera

import org.junit.Assert.*
import org.junit.Test

class ExposurePhysicalIdTest {
    @Test fun logicalCameraIdIsUsedOnlyWhenNonLogicalIsProven() {
        assertEquals("physical", exposurePhysicalId("logical", "physical", null))
        assertEquals("logical", exposurePhysicalId("logical", null, true))
        assertNull(exposurePhysicalId("logical", null, false))
        assertNull(exposurePhysicalId("logical", null, null))
    }
}
