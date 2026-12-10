package ru.university.dronecv.diagnostics

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class PendingUsbInputTest {
    private class Fake : PendingUsbInput.Backend {
        var queued = 0
        var cancelled = 0
        var cancelResult = true
        val completions = mutableListOf<ByteArray>()
        var released = 0
        var closed = 0
        var fallback = 0
        var failQueue = false
        var failWait = false
        var failClose = false
        val results = java.util.LinkedList<ByteArray?>()
        override fun queue() { if (failQueue) throw IOException("queue"); queued++ }
        override fun waitForCompletion(timeoutMs: Int): ByteArray? {
            if (failWait) throw IOException("wait")
            return (if (results.isEmpty()) null else results.removeFirst())?.also { completions.add(it) }
        }
        override fun cancel(): Boolean { cancelled++; return cancelResult }
        override fun releaseRequest() { released++; assertEquals(0, closed) }
        override fun closeConnection() { closed++; if (failClose) throw IOException("close") }
        override fun releaseAfterConnectionClosed() { assertEquals(1, closed); fallback++ }
    }
    @Test fun timeoutsPreservePendingAndDeliverFragmentsOnce() {
        val f = Fake(); val p = PendingUsbInput(f); p.start()
        assertNull(p.waitForCompletion(1)); assertNull(p.waitForCompletion(1)); assertEquals(1, f.queued)
        f.results.add(byteArrayOf(1, 2)); f.results.add(byteArrayOf(3))
        assertArrayEquals(byteArrayOf(1, 2), p.waitForCompletion(1)); assertArrayEquals(byteArrayOf(3), p.waitForCompletion(1))
        assertEquals(3, f.queued); assertEquals(0, f.cancelled)
        f.results.add(byteArrayOf()); p.close(); p.close()
        assertEquals(1, f.cancelled); assertEquals(1, f.released); assertEquals(1, f.closed)
        try { p.waitForCompletion(1); fail() } catch (_: IOException) { }
    }
    @Test fun emptyCompletionRequeuesAndTimeoutDoesNotRequeue() {
        val f=Fake(); val p=PendingUsbInput(f); p.start(); f.results.add(byteArrayOf())
        assertArrayEquals(byteArrayOf(), p.waitForCompletion(1)); assertEquals(2,f.queued)
        assertNull(p.waitForCompletion(1)); assertEquals(2,f.queued)
        f.results.add(byteArrayOf()); p.close()
    }
    @Test fun closeTimeoutClosesConnectionBeforeReleasingRequestAndReportsFault() {
        val f=Fake(); val p=PendingUsbInput(f); p.start()
        try { p.close(); fail() } catch (_: IOException) { }
        assertEquals(1,f.cancelled); assertEquals(0,f.released); assertEquals(1,f.closed); assertEquals(1,f.fallback)
        p.close(); assertEquals(1,f.closed)
    }
    @Test fun queueFailureAndWaitFailureAreNotSilentlyRecovered() {
        val f=Fake(); val p=PendingUsbInput(f); f.failQueue=true
        try { p.start(); fail() } catch (_: IOException) { }
        p.close(); assertEquals(1,f.released); assertEquals(1,f.closed)
        val g=Fake(); val q=PendingUsbInput(g); q.start(); g.failWait=true
        try { q.waitForCompletion(1); fail() } catch (_: IOException) { }
        try { q.close(); fail() } catch (_: IOException) { }
        assertEquals(1,g.closed); assertEquals(1,g.fallback)
    }
    @Test fun closeBeforeStartIsSafe() {
        val f=Fake(); val p=PendingUsbInput(f); p.close(); p.close()
        assertEquals(0,f.cancelled); assertEquals(1,f.released); assertEquals(1,f.closed)
    }
    @Test fun failedRequeueDoesNotPretendRequestIsStillPending() {
        val f=Fake(); val p=PendingUsbInput(f); p.start(); f.results.add(byteArrayOf(7)); f.failQueue=true
        try { p.waitForCompletion(1); fail() } catch (_: IOException) { }
        assertEquals(1, f.completions.size); assertArrayEquals(byteArrayOf(7), f.completions.single())
        p.close(); assertEquals(0, f.cancelled); assertEquals(1, f.released); assertEquals(1, f.closed)
    }
    @Test fun closeCleansEvenWhenInterrupted() {
        val f=Fake(); val p=PendingUsbInput(f); p.start(); f.results.add(byteArrayOf())
        Thread.currentThread().interrupt()
        try { p.close(); assertTrue(Thread.currentThread().isInterrupted) }
        finally { Thread.interrupted() }
        assertEquals(1,f.released); assertEquals(1,f.closed)
    }

    @Test fun cancelFalseAndNaturalCompletionClosesCleanly() {
        val f=Fake(); val p=PendingUsbInput(f); p.start(); f.cancelResult=false; f.results.add(byteArrayOf(1))
        p.close(); assertEquals(1,f.released); assertEquals(1,f.closed); assertEquals(0,f.fallback)
    }
    @Test fun cancelFalseWithoutCompletionReportsFaultAndClosesFirst() {
        val f=Fake(); val p=PendingUsbInput(f); p.start(); f.cancelResult=false
        try { p.close(); fail() } catch (_: IOException) { }
        assertEquals(0,f.released); assertEquals(1,f.closed); assertEquals(1,f.fallback)
    }

    @Test fun failedConnectionCloseNeverFreesUnreapedRequest() {
        val f=Fake(); val p=PendingUsbInput(f); p.start(); f.failClose=true
        try { p.close(); fail() } catch (error: IOException) { assertEquals(1,error.suppressed.size) }
        assertEquals(1,f.closed); assertEquals(0,f.released); assertEquals(0,f.fallback)
        p.close(); assertEquals(1,f.closed)
    }

}
