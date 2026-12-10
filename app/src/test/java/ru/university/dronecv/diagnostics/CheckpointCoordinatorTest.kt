package ru.university.dronecv.diagnostics

import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class CheckpointCoordinatorTest {
    private class Queue : Executor {
        val jobs = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { jobs.add(command) }
        fun next() { jobs.removeFirst().run() }
    }
    private class Store(var value: String? = null) : CheckpointBackend<String> {
        override fun load() = value
        override fun save(value: String) { this.value = value }
        override fun clear() { value = null }
    }
    @Test fun delayedLoadCannotOverrideNewSelection() {
        val worker=Queue(); val owner=Queue(); val store=Store("old"); val c=CheckpointCoordinator(store,worker,owner)
        var loaded: String? = null
        c.load { loaded=it.getOrThrow() }; worker.next()
        c.save("new") {}; owner.next(); assertNull(loaded)
        worker.next(); owner.next(); assertEquals("new",store.value)
    }
    @Test fun staleSaveCannotResurrectClearedSelection() {
        val worker=Queue(); val owner=Queue(); val store=Store("old"); val c=CheckpointCoordinator(store,worker,owner)
        var called=false
        c.save("new") { called=true }; c.clear()
        worker.next(); worker.next(); owner.next()
        assertFalse(called); assertNull(store.value)
    }
    @Test fun completedOldSaveCallbackCannotOverwriteNewSelection() {
        val worker=Queue(); val owner=Queue(); val store=Store(); val c=CheckpointCoordinator(store,worker,owner)
        var first=false; var second=false
        c.save("one") { first=true }; worker.next(); c.save("two") { second=true }
        owner.next(); assertFalse(first); worker.next(); owner.next()
        assertTrue(second); assertEquals("two",store.value)
    }
}
