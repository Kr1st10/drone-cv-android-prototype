package ru.university.dronecv.weact

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SlcanServiceInputTest {
    private val profile = ClassicStreamProfile(500_000, 0x321, 0x322)
    private val capturedCorruption = "t20280001AFE3550D043t531800014449550D0433\r"

    private class Port : SerialIo {
        var time = 0L
        val input = ArrayDeque<ByteArray>()
        val writes = mutableListOf<String>()
        var nextAck = "\r"
        var reachDeadline = false
        var pollCount = 0
        var missPollAt = -1
        var nextReadDelayNs = 0L
        override fun read(timeoutNs: Long): ByteArray? {
            if (nextReadDelayNs > 0) { time += nextReadDelayNs; nextReadDelayNs = 0 }
            if (input.isNotEmpty()) return input.removeFirst()
            time += timeoutNs
            return null
        }
        override fun pollAvailable(timeoutNs: Long): ByteArray? {
            if (pollCount++ == missPollAt) return null
            if (input.isEmpty()) return null
            if (reachDeadline) { reachDeadline = false; time += (timeoutNs - 23).coerceAtLeast(0) }
            return input.removeFirst()
        }
        override fun write(bytes: ByteArray, timeoutNs: Long) {
            writes += bytes.toString(Charsets.US_ASCII)
            if (nextAck.isNotEmpty()) input.addLast(nextAck.toByteArray())
            nextAck = "\r"
        }
        override fun close() = Unit
        fun enqueue(text: String) { input.addLast(text.toByteArray()) }
    }

    @Test fun capturedShortPrefixAcrossPollTimeoutIsRejectedBeforeCanOut() {
        val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 10_000_000, { port.time }, allowInitialForeignResync = true)
        transport.open()
        port.pollCount = 0; port.missPollAt = 14
        listOf(
            "t4268554504DEE506B36E\rt4268001CA00000000000\rt4268000000000000000",
            "0\rt42680000000000000000\rt42680000000000000000\rt42680000000000000",
            "000\rt42680000000000000000\rt42680000000000000000\rt426800000036765",
            "54504\r",
            "t4268DEE506B46E001CA0\rt42680000000000000000\rt4268000000000000000",
            "0\rt42680000000000000000\rt42680000000000000000\rt42680000000000000",
            "000\rt42680000000000000000\rt42680000000000000000\rt42681338554504D",
            "EE506\rt4268B56E001CA0000000\rt42680000000000000000\rt4268000000000",
            "0000000\rt42680000000000000000\rt42680000000000000000\rt42680000000",
            "000000000\rt42680000000000000000\rt42680000000000AF4F55\rt42684504D",
            "EE506B66E00\rt42681CA0000000000000\rt42680000000000000000\rt4268000",
            "0000000000000\rt42680000000000000000\rt42680000000000000000\rt42680",
            "000000000000000\rt42680000000000000000\rt426800006BD7554504DE\rt426",
            "8E506B76E001CA000\rt42680000000000000000\rt42680000000000000000\rt4",
            "t42680000000000000000\rt426800000000000000D7\rt4268A0554504DEE506B",
        ).forEach(port::enqueue)
        assertThrows(SlcanInvalidCanFrame::class.java) { transport.prepareReceive() }
        assertEquals(5, port.writes.size)
        transport.close()
    }

    @Test fun initialPartialForeignFrameWaitsForCompletionWithinOriginalDeadline() {
        val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 10_000_000, { port.time }, allowInitialForeignResync = true)
        transport.open()
        port.pollCount = 0; port.missPollAt = 1; port.nextReadDelayNs = 2_000_000
        port.enqueue("t4268000000000000000")
        port.enqueue("0\r")
        transport.prepareReceive()
        assertEquals(2_000_000L, port.time)
        transport.write(byteArrayOf(1))
        assertEquals(6, port.writes.size)
        transport.close()
    }

    @Test fun initialPartialFrameExpiresAtOriginalDeadlineWithoutCanOut() {
        val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 10_000_000, { port.time }, allowInitialForeignResync = true)
        transport.open(); port.enqueue("t4268000000000000000")
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        assertEquals(10_000_000L, port.time)
        assertEquals(5, port.writes.size)
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        transport.close()
    }

    @Test fun capturedMalformedFrameRemainsStrictByDefault() {
        val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 1_000, { port.time })
        transport.open(); port.enqueue(capturedCorruption)
        assertThrows(SlcanInvalidCanFrame::class.java) { transport.prepareReceive() }
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        assertEquals(5, port.writes.size)
        transport.close()
    }

    @Test fun optedInTransportDoesNotResyncIdleOrAfterCanOut() {
        for (afterCan in listOf(false, true)) {
            val port = Port()
            val transport = SlcanDjiRsTransport(port, profile, 1_000, { port.time }, allowInitialForeignResync = true)
            transport.open()
            if (afterCan) { transport.prepareReceive(); transport.write(byteArrayOf(1)) }
            port.enqueue(capturedCorruption)
            assertThrows(SlcanInvalidCanFrame::class.java) {
                if (afterCan) transport.prepareReceive() else transport.serviceAvailable(100)
            }
            assertThrows(IOException::class.java) { transport.prepareReceive() }
            transport.close()
        }
    }

    @Test fun idleInputIsServicedAndUnexpectedAckPoisonsChannel() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, profile, 100, { port.time })
        transport.open()
        port.enqueue("\r")
        assertThrows(IOException::class.java) { transport.serviceAvailable(100) }
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        transport.close()
    }

    @Test fun setupDoesNotUseAnExtraAckForTheNextCommand() {
        val port = Port()
        port.nextAck = "\r\r"
        val transport = SlcanDjiRsTransport(port, profile, 100, { port.time })
        try {
            transport.open()
            fail("extra ACK must fail")
        } catch (_: IOException) { }
        assertEquals(listOf("C\r"), port.writes)
        transport.close()
    }

    @Test fun fragmentedFramesSurviveBothFixedPausesAndPreservePacketOrder() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, profile, 1_000_000_000L, { port.time })
        transport.open()
        transport.prepareReceive()
        port.enqueue("t3228AA1000000000")
        transport.serviceInputFor(1250)
        assertEquals(1_250_000_000L, port.time)
        port.enqueue("0000\rt32280000000000000000\r")
        transport.serviceInputFor(350)
        assertEquals(1_600_000_000L, port.time)
        assertArrayEquals(byteArrayOf(0xAA.toByte(), 0x10, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0, 0), transport.receive(1))
        transport.close()
    }

    @Test fun bufferedExtraAckCannotAcknowledgeNextFragment() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, profile, 100, { port.time })
        transport.open()
        transport.prepareReceive()
        port.nextAck = "\r\r"
        try {
            transport.write(ByteArray(16))
            fail("unexpected ACK must fail before second fragment")
        } catch (_: IOException) { }
        assertEquals(6, port.writes.size)
        try {
            transport.prepareReceive()
            fail("uncertain state must prevent another request")
        } catch (_: IOException) { }
        assertEquals(6, port.writes.size)
        transport.close()
    }

    @Test fun missingAckPoisonsTransportBeforeASecondRequest() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, profile, 100, { port.time })
        transport.open()
        transport.prepareReceive()
        port.nextAck = ""
        try {
            transport.write(ByteArray(8))
            fail("missing ACK must fail")
        } catch (_: SlcanCanTransmitUnconfirmed) { }
        port.enqueue("\r") // A late ACK cannot be matched to another request.
        try {
            transport.prepareReceive()
            fail("uncertain state must prevent another request")
        } catch (_: IOException) { }
        assertEquals(6, port.writes.size)
        transport.close()
        assertEquals(6, port.writes.size)
    }

    @Test fun pendingQueueOverflowIsExplicit() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, profile, 100, { port.time })
        transport.open()
        transport.prepareReceive()
        repeat(9) { port.enqueue("t3228AA10000000000000\rt32280000000000000000\r") }
        try {
            transport.serviceInputFor(1)
            fail("overflow must fail")
        } catch (error: IOException) { assertTrue(error.message!!.contains("pending")) }
        transport.close()
    }

    @Test fun cancellationIsCheckedBeforeReadingAndAfterDeadline() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, profile, 100, { port.time })
        transport.open()
        var calls = 0
        try {
            transport.serviceInputFor(350) { if (++calls == 2) throw InterruptedException() }
            fail("cancelled")
        } catch (_: InterruptedException) { }
        assertEquals(350_000_000L, port.time)
        transport.close()
    }
    @Test fun idleBudgetEndsNormallyOnRealForeignCanBurst() {
        val port = Port(); var ticking = false
        val transport = SlcanDjiRsTransport(port, profile, 1_000, { port.time.also { if (ticking) port.time++ } })
        transport.open()
        // Bytes from trace records 2045-2047, including a split t426 frame.
        port.enqueue("t4268554504DEE506D00B\rt4268001CA00000000000\r")
        port.enqueue("t42680000000000000000\rt42680000000000000000\rt4268000000000000000")
        port.enqueue("0\rt42680000000000000000\rt42680000000000000000\r")
        ticking = true; port.reachDeadline = true
        transport.serviceAvailable(100)
        ticking = false
        transport.serviceAvailable(1_000)
        transport.prepareReceive()
        transport.write(byteArrayOf(1))
        transport.close()
    }

    @Test fun idleQuotaPreservesUnreadChunkAndPartialFrame() {
        val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 1_000, { port.time })
        transport.open()
        port.enqueue("t42680000000000000000\r".repeat(256) + "t4268000000000000000")
        transport.serviceAvailable(100)
        port.enqueue("0\rt42680000000000000000\r")
        transport.serviceAvailable(100)
        transport.prepareReceive()
        transport.write(byteArrayOf(1))
        transport.close()
    }
    @Test fun idleMalformedAndBelStillPoisonChannel() {
        for (bad in listOf("t4269\r", "\u0007")) {
            val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 1_000, { port.time })
            transport.open(); port.enqueue(bad)
            assertThrows(IOException::class.java) { transport.serviceAvailable(100) }
            assertThrows(IOException::class.java) { transport.prepareReceive() }
            transport.close()
        }
    }

    @Test fun preTransmitDrainStillRejectsSustainedInput() {
        val port = Port(); val transport = SlcanDjiRsTransport(port, profile, 1_000, { port.time })
        transport.open()
        val before = port.writes.size
        port.enqueue("t42680000000000000000\r".repeat(256))
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        assertEquals(before, port.writes.size)
        transport.close()
    }

}
