package ru.university.dronecv.weact

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SlcanCloseRegressionReviewTest {
    private val profile = ClassicStreamProfile(500_000, 0x321, 0x322)

    private class Port : SerialIo {
        var time = 0L
        var probeCost = 0L
        var closed = false
        val input = ArrayDeque<ByteArray>()
        val writes = mutableListOf<String>()
        val delivered = mutableListOf<String>()
        var txBehavior: (Port, String) -> Unit = { p, _ -> p.input.addLast(byteArrayOf(13)) }
        override fun read(timeoutNs: Long): ByteArray? {
            if (input.isNotEmpty()) return input.removeFirst()
            time += timeoutNs
            return null
        }
        override fun pollAvailable(timeoutNs: Long): ByteArray? {
            if (input.isNotEmpty()) return input.removeFirst()
            time += minOf(probeCost, timeoutNs)
            return null
        }
        override fun write(bytes: ByteArray, timeoutNs: Long) {
            val text = bytes.toString(Charsets.US_ASCII)
            writes.add(text)
            if (text.startsWith('t')) txBehavior(this, text)
            else { delivered.add(text); input.addLast(byteArrayOf(13)) }
        }
        override fun close() { closed = true }
    }

    @Test fun invalidByteDuringIdleMustPreventCloseCommand() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        p.input.addLast(byteArrayOf(1))
        try { transport.serviceInputFor(1); fail("invalid input must fail") }
        catch (_: IOException) { }
        val beforeClose = p.writes.size
        try { transport.close() } catch (_: IOException) { }
        assertEquals("parse error must prevent C", beforeClose, p.writes.size)
    }

    @Test fun partialWriteRuntimeFailureMustPreventCloseCommand() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        transport.prepareReceive()
        p.txBehavior = { port, text ->
            port.delivered.add(text.take(4)) // first bulk OUT completed; suffix throws
            throw IllegalStateException("simulated bulkTransfer failure")
        }
        try { transport.write(ByteArray(8)); fail("partial write must fail") }
        catch (_: IllegalStateException) { }
        assertTrue("a partial command reached USB", p.delivered.last().startsWith("t321"))
        val beforeClose = p.writes.size
        try { transport.close() } catch (_: IOException) { }
        assertEquals("ambiguous partial OUT must prevent C", beforeClose, p.writes.size)
    }

    @Test fun separateQueuedAckMustNotAcknowledgeNextFragment() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        transport.prepareReceive()
        var fragments = 0
        p.txBehavior = { port, _ ->
            fragments++
            if (fragments == 1) {
                port.input.addLast(byteArrayOf(13))
                port.input.addLast(byteArrayOf(13))
            }
        }
        try { transport.write(ByteArray(16)) } catch (_: IOException) { }
        try { transport.close() } catch (_: IOException) { }
        assertEquals("queued unexpected ACK must stop before second OUT", 1, fragments)
    }
    @Test fun cancellationAfterConsumedAckDoesNotAllowClose() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        p.input.addLast(byteArrayOf(13))
        var checks = 0
        try {
            transport.serviceInputFor(1) { if (++checks > 1) throw InterruptedException() }
            fail("unsolicited ACK must fail")
        } catch (_: IOException) { }
        val count = p.writes.size
        transport.close()
        assertEquals(count, p.writes.size)
    }

    @Test fun interruptedPartialWritePreservesExceptionAndForbidsClose() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        transport.prepareReceive()
        val failure = java.io.InterruptedIOException("interrupted after partial OUT")
        p.txBehavior = { port, text -> port.delivered.add(text.take(4)); throw failure }
        try { transport.write(ByteArray(8)); fail("must fail") }
        catch (error: SlcanCanTransmitUnconfirmed) { assertSame(failure, error.cause) }
        val count = p.writes.size
        transport.close()
        assertEquals(count, p.writes.size)
    }

    @Test fun unsolicitedAckIsDetectedAcrossChunkPartitions() {
        for (split in listOf(false, true)) {
            val p = Port()
            val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
            transport.open()
            transport.prepareReceive()
            var fragments = 0
            p.txBehavior = { port, _ ->
                fragments++
                if (split) { port.input.addLast(byteArrayOf(13)); port.input.addLast(byteArrayOf(13)) }
                else port.input.addLast(byteArrayOf(13, 13))
            }
            try { transport.write(ByteArray(16)); fail("extra ACK") } catch (_: IOException) { }
            transport.close()
            assertEquals(1, fragments)
        }
    }

    @Test fun malformedLineWhileReceivingPreventsClose() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        transport.prepareReceive()
        p.input.addLast("t322\n".toByteArray())
        try { transport.receive(1_000_000L); fail("invalid line") } catch (_: IOException) { }
        val count = p.writes.size
        transport.close()
        assertEquals(count, p.writes.size)
    }

    @Test fun pollingConsumesTheOriginalWriteDeadline() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 100, { p.time })
        transport.open()
        transport.prepareReceive()
        p.probeCost = 60
        var fragments = 0
        p.txBehavior = { port, _ -> fragments++; port.input.addLast(byteArrayOf(13)) }
        try { transport.write(ByteArray(16)); fail("deadline must not be extended") }
        catch (_: IOException) { }
        assertEquals(1, fragments)
        assertEquals(100L, p.time)
        val count = p.writes.size
        transport.close()
        assertEquals(count, p.writes.size)
    }

    @Test fun failedPartialWriteStillReleasesOwnedSerialWithoutCloseCommand() {
        val p = Port()
        val failure = IllegalStateException("partial USB OUT")
        p.txBehavior = { _, _ -> throw failure }
        try {
            p.use { serial ->
                SlcanDjiRsTransport(serial, profile, 1_000_000L, { p.time }).use { transport ->
                    transport.open()
                    transport.prepareReceive()
                    transport.write(ByteArray(8))
                }
            }
            fail("write must fail")
        } catch (error: IllegalStateException) { assertSame(failure, error) }
        assertTrue(p.closed)
        assertEquals(1, p.writes.count { it == "C\r" })
    }

    @Test fun threadCancellationAfterAckPreventsNextFragmentAndClose() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, profile, 1_000_000L, { p.time })
        transport.open()
        transport.prepareReceive()
        var fragments = 0
        p.txBehavior = { port, _ ->
            fragments++
            port.input.addLast(byteArrayOf(13))
            Thread.currentThread().interrupt()
        }
        try {
            transport.write(ByteArray(16))
            fail("interrupted")
        } catch (_: IOException) {
            val count = p.writes.size
            transport.close()
            assertEquals(count, p.writes.size)
            assertEquals(1, fragments)
        } finally {
            Thread.interrupted()
        }
    }

}
