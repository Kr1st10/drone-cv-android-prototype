package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.CountDownLatch
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

class WeActLeaseTest {
    @Test fun retainedFaultExplainsBusyWithoutReleasingReservation() {
        val registry = WeActLeaseRegistry()
        val lease = checkNotNull(registry.acquire())
        assertEquals("WeAct занят другой операцией", registry.busyMessage())
        lease.retainForFault("yaw_before: SlcanInvalidCanFrame")
        assertNull(registry.acquire())
        assertEquals("yaw_before: SlcanInvalidCanFrame", registry.busyMessage())
        lease.close()
        assertNotNull(registry.acquire())
        assertEquals("WeAct занят другой операцией", registry.busyMessage())
    }
    @Test fun reservationOutlivesOwnerAndStaleReleaseCannotReleaseSuccessor() {
        val registry = WeActLeaseRegistry()
        val first = checkNotNull(registry.acquire())
        assertNull(registry.acquire())
        first.close()
        val second = checkNotNull(registry.acquire())
        first.close()
        assertNull(registry.acquire())
        second.close()
        assertNotNull(registry.acquire())
    }

    @Test fun concurrentAttemptsHaveExactlyOneOwner() {
        val registry = WeActLeaseRegistry()
        val pool = Executors.newFixedThreadPool(8)
        val start = CountDownLatch(1)
        try {
            val attempts = (1..8).map { pool.submit<WeActLeaseRegistry.Lease?> { start.await(); registry.acquire() } }
            start.countDown()
            val leases = attempts.map { it.get(3, TimeUnit.SECONDS) }.filterNotNull()
            assertEquals(1, leases.size)
            leases.single().close()
            assertNotNull(registry.acquire())
        } finally { pool.shutdownNow() }
    }
}
