package ru.university.dronecv.diagnostics

import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicReference

/** Process-wide reservation covering preparation, native calls and final close. */
internal class WeActLeaseRegistry {
    private val current = AtomicReference<Lease?>(null)

    fun acquire(): Lease? {
        val lease = Lease()
        return lease.takeIf { current.compareAndSet(null, it) }
    }

    fun busyMessage(): String = current.get()?.fault ?: "WeAct занят другой операцией"

    inner class Lease internal constructor() : AutoCloseable {
        private val released = AtomicBoolean(false)
        @Volatile internal var fault: String? = null
            private set

        fun retainForFault(detail: String) { fault = detail }
        override fun close() {
            if (released.compareAndSet(false, true)) current.compareAndSet(this, null)
        }
    }
}

internal val processWeActLease = WeActLeaseRegistry()
