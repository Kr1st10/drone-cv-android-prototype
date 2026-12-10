package ru.university.dronecv.follow

import java.util.concurrent.ConcurrentLinkedQueue
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit
import org.junit.Assert.*
import org.junit.Test

class DjiSequenceAllocatorTest {
    @Test fun mixedGroupsAndAbandonedReservationNeverRepeatOrWrap() {
        val a = DjiSequenceAllocator(65525)
        assertEquals(65525..65525, a.reserve(1)) // READ
        assertEquals(65526..65529, a.reserve(4)) // TURN, cancelled after allocation
        assertNull(a.reserve(7)) // CENTER is atomic
        assertEquals(65530..65531, a.reserve(2)) // FOLLOW and zero
        assertEquals(65532..65535, a.reserve(4))
        assertNull(a.reserve(1))
    }

    @Test fun concurrentGroupsAreDisjoint() {
        val a = DjiSequenceAllocator()
        val ranges = ConcurrentLinkedQueue<IntRange>()
        val pool = Executors.newFixedThreadPool(8)
        repeat(1000) { i -> pool.execute { ranges.add(checkNotNull(a.reserve(i % 7 + 1))) } }
        pool.shutdown()
        assertTrue(pool.awaitTermination(10, TimeUnit.SECONDS))
        val all = ranges.flatMap { it.toList() }
        assertEquals(1000, ranges.size)
        assertEquals(all.size, all.toSet().size)
        assertEquals((0 until all.size).toSet(), all.toSet())
    }
}
