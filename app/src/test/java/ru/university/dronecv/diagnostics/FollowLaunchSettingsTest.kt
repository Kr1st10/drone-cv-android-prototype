package ru.university.dronecv.diagnostics

import java.util.ArrayDeque
import java.util.concurrent.Executor
import org.junit.Assert.*
import org.junit.Test

class FollowLaunchSettingsTest {
    private class Queue : Executor {
        val tasks = ArrayDeque<Runnable>()
        override fun execute(command: Runnable) { tasks.add(command) }
        fun next() { tasks.removeFirst().run() }
    }

    @Test fun reloadRetainsChoicesAndOtherProfileStartsUnchecked() {
        val disk = mutableMapOf<String, Any>()
        val io = Queue(); val ui = Queue()
        fun create() = FollowLaunchSettings(io, ui, { disk[it] }, { id, value -> disk[id] = value; true }, {})
        val first = create()
        first.select("2d:one"); io.next(); ui.next()
        val choices = FollowLaunchChoices(true, true, true, true)
        first.edit("2d:one") { choices }; io.next(); ui.next()
        // Starting or stopping a session never edits this store.
        val reopened = create()
        reopened.select("2d:one"); io.next(); ui.next()
        assertEquals(choices, reopened.state.choices)
        reopened.select("yaw:two"); io.next(); ui.next()
        assertEquals(FollowLaunchChoices(), reopened.state.choices)
    }

    @Test fun lateLoadAndCorruptDataCannotConfirmAnotherProfile() {
        val disk = mutableMapOf<String, Any>("old" to 15, "new" to "invalid")
        val io = Queue(); val ui = Queue()
        val store = FollowLaunchSettings(io, ui, { disk[it] }, { id, value -> disk[id] = value; true }, {})
        store.select("old"); io.next()
        store.select("new")
        store.edit("new") { it.copy(confirmed = true) }
        ui.next()
        assertFalse(store.state.loaded)
        assertFalse(store.state.choices.confirmed)
        io.next(); ui.next()
        assertTrue(store.state.loaded)
        assertFalse(store.state.choices.confirmed)
        assertEquals(FollowLaunchChoices(), store.state.choices)
    }

    @Test fun consecutiveEditsUseLatestStateBeforeSaveCallbacks() {
        val disk = mutableMapOf<String, Any>()
        val io = Queue(); val ui = Queue()
        val store = FollowLaunchSettings(io, ui, { disk[it] }, { id, value -> disk[id] = value; true }, {})
        store.select("a"); io.next(); ui.next()
        store.edit("a") { it.copy(confirmed = true) }
        store.edit("a") { it.copy(noFixedDuration = true) }
        assertEquals(FollowLaunchChoices(confirmed = true, noFixedDuration = true), store.state.choices)
        io.next(); io.next(); ui.next(); ui.next()
        store.select(null); store.select("a"); io.next(); ui.next()
        assertEquals(FollowLaunchChoices(confirmed = true, noFixedDuration = true), store.state.choices)
    }

    @Test fun pendingWritesPrecedeReloadAndStaleCallbacksCannotReplaceNewEdits() {
        val disk = mutableMapOf<String, Any>()
        val io = Queue(); val ui = Queue()
        val store = FollowLaunchSettings(io, ui, { disk[it] }, { id, value -> disk[id] = value; true }, {})
        store.select("a"); io.next(); ui.next()
        store.edit("a") { it.copy(confirmed = true) }
        store.select("b"); store.select("a")
        io.next(); io.next(); io.next()
        ui.next(); ui.next(); ui.next()
        assertTrue(store.state.loaded)
        assertTrue(store.state.choices.confirmed)
    }
}
