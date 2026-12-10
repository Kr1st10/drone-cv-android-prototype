package ru.university.dronecv.diagnostics

import java.io.IOException

/** Single-owner state machine. A timed-out wait must leave the submitted buffer untouched. */
internal class PendingUsbInput(private val backend: Backend) {
    interface Backend {
        fun queue()
        fun waitForCompletion(timeoutMs: Int): ByteArray?
        fun cancel(): Boolean
        fun releaseRequest()
        fun closeConnection()
        fun releaseAfterConnectionClosed()
    }

    private var pending = false
    private var closed = false
    fun start() {
        checkOpen()
        check(!pending)
        backend.queue()
        pending = true
    }
    fun waitForCompletion(timeoutMs: Int): ByteArray? {
        checkOpen()
        check(pending)
        val bytes = backend.waitForCompletion(timeoutMs) ?: return null
        pending = false
        // Queue before returning bytes to the parser, preserving continuous ownership.
        start()
        return bytes
    }
    fun checkOpen() {
        if (closed) throw IOException("WeAct USB port is closed")
    }
    fun close() {
        if (closed) return
        closed = true
        var failure: Throwable? = null
        fun attempt(block: () -> Unit) {
            try { block() } catch (error: Throwable) {
                if (failure == null) failure = error else failure!!.addSuppressed(error)
            }
        }
        if (pending) {
            attempt { backend.cancel() }
            var reaped = false
            attempt { reaped = backend.waitForCompletion(100) != null }
            if (!reaped) {
                if (failure == null) failure = IOException("WeAct USB pending input did not complete during close")
                // The connection owns the outstanding request; never free its buffer here.
                var connectionClosed = false
                attempt { backend.closeConnection(); connectionClosed = true }
                if (connectionClosed) attempt { backend.releaseAfterConnectionClosed() }
            } else {
                pending = false
                attempt { backend.releaseRequest() }
                attempt { backend.closeConnection() }
            }
        } else {
            attempt { backend.releaseRequest() }
            attempt { backend.closeConnection() }
        }
        failure?.let { throw it }
    }
}
