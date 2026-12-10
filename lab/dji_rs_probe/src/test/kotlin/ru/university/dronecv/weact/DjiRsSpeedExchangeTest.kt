package ru.university.dronecv.weact

import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.gimbal.DjiRsSpeedReply

class DjiRsSpeedExchangeTest {
    private class Port : SerialIo {
        var time = 0L
        var speedFragments = 0
        var expireOnFragment = 0
        var reply = true
        val writes = mutableListOf<String>()
        val input = ArrayDeque<ByteArray>()
        override fun read(timeoutNs: Long): ByteArray? {
            if (input.isNotEmpty()) return input.removeFirst()
            time += timeoutNs
            return null
        }
        override fun pollAvailable(timeoutNs: Long): ByteArray? = if (input.isEmpty()) null else input.removeFirst()
        override fun write(bytes: ByteArray, timeoutNs: Long) {
            val text = bytes.toString(Charsets.US_ASCII)
            writes += text
            if (text.startsWith("t321")) {
                speedFragments++
                if (speedFragments == expireOnFragment) time += timeoutNs
            }
            input.addLast("\r".toByteArray())
            if (reply && speedFragments == 4 && text.startsWith("t321")) {
                input.addLast("t3228AA13002000000000\rt3228341294B10E0100BA\rt3223DD8E8D\r".toByteArray())
            }
        }
        override fun close() = Unit
    }

    private fun transport(port: Port) = SlcanDjiRsTransport(port, ClassicStreamProfile(500_000, 0x321, 0x322), 100, { port.time }).also { it.open() }

    @Test fun speedRoundTripUsesOneDeadline() {
        val port = Port()
        val transport = transport(port)
        assertEquals(DjiRsSpeedReply.Accepted, DjiRsSpeedExchange(transport) { port.time }.takeover(0x1234, 1, 0, 0, false, 50))
        assertEquals(4, port.speedFragments)
    }

    @Test fun expiredDeadlineBeforePreparationSendsNoFragments() {
        val port = Port()
        val transport = transport(port)
        assertThrows(SocketTimeoutException::class.java) { DjiRsSpeedExchange(transport) { port.time }.release(0x1234, 0) }
        assertEquals(0, port.speedFragments)
    }

    @Test fun expiryDuringFragmentPreventsFurtherTransmissionAndPoisonsTransport() {
        val port = Port().also { it.expireOnFragment = 2 }
        val transport = transport(port)
        assertThrows(IOException::class.java) { DjiRsSpeedExchange(transport) { port.time }.release(0x1234, 50) }
        assertEquals(2, port.speedFragments)
        assertThrows(IOException::class.java) { transport.prepareReceive() }
        transport.close()
        assertEquals(2, port.speedFragments)
    }

    @Test fun lateLastFragmentAckNeverReportsSuccess() {
        val port = Port().also { it.expireOnFragment = 4 }
        val transport = transport(port)
        assertThrows(IOException::class.java) { DjiRsSpeedExchange(transport) { port.time }.release(0x1234, 50) }
        assertEquals(4, port.speedFragments)
        assertThrows(IOException::class.java) { transport.prepareReceive() }
    }

    @Test fun failedPreparationInvalidatesEarlierPreparation() {
        val port = Port()
        val transport = transport(port)
        transport.prepareReceive()
        assertThrows(SocketTimeoutException::class.java) { transport.prepareReceiveUntil(0) }
        assertThrows(IOException::class.java) { transport.write(byteArrayOf(1)) }
        assertEquals(0, port.speedFragments)
    }

    @Test fun missingReplyPoisonsTransport() {
        val port = Port().also { it.reply = false }
        val transport = transport(port)
        assertThrows(SocketTimeoutException::class.java) { DjiRsSpeedExchange(transport) { port.time }.release(0x1234, 50) }
        assertEquals(4, port.speedFragments)
        assertThrows(IOException::class.java) { transport.prepareReceive() }
    }
}
