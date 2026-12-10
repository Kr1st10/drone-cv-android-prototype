package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class FollowYawHistoryTest {
    @Test fun unwrapsAcrossBoundaryAndRetainsReversalsByReceiptTime() {
        val history = FollowYawHistory()
        assertEquals(179.0, history.received(10, 179.0).unwrappedDegrees, 0.001)
        history.command(11, 20)
        history.command(12, -30)
        val sample = history.received(20, -179.0)
        assertEquals(181.0, sample.unwrappedDegrees, 0.001)
        assertEquals(listOf(20, -30), sample.commandsSincePreviousReceipt.map { it.speedTenths })
        assertEquals(179.0, history.received(30, 179.0).unwrappedDegrees, 0.001)
    }
}
