package ru.university.dronecv.weact

import java.io.IOException
import org.junit.Assert.*
import org.junit.Test

class SlcanServiceInputTest {
    private val profile = ClassicStreamProfile(500_000, 0x321, 0x322)

    private class Port : SerialIo {
        var time = 0L
        val input = ArrayDeque<ByteArray>()
        val writes = mutableListOf<String>()
        var nextAck = "\r"
        override fun read(timeoutNs: Long): ByteArray? {
            if (input.isNotEmpty()) return input.removeFirst()
            time += timeoutNs
            return null
        }
        override fun pollAvailable(timeoutNs: Long): ByteArray? = if (input.isEmpty()) null else input.removeFirst()
        override fun write(bytes: ByteArray, timeoutNs: Long) {
            writes += bytes.toString(Charsets.US_ASCII)
            if (nextAck.isNotEmpty()) input.addLast(nextAck.toByteArray())
            nextAck = "\r"
        }
        override fun close() = Unit
        fun enqueue(text: String) { input.addLast(text.toByteArray()) }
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
}
