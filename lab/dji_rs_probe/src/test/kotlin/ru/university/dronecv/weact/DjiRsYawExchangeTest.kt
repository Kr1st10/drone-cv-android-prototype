package ru.university.dronecv.weact

import java.io.IOException
import java.net.SocketTimeoutException
import org.junit.Assert.*
import org.junit.Test

class DjiRsYawExchangeTest {
    private class Port : SerialIo {
        var time = 0L
        var fragments = 0
        var late = false
        val input = ArrayDeque<ByteArray>()
        override fun read(timeoutNs: Long): ByteArray? {
            if (input.isEmpty()) { time += timeoutNs; return null }
            if (late && fragments == 3 && input.first().first() != 13.toByte()) time += timeoutNs
            return input.removeFirst()
        }
        override fun pollAvailable(timeoutNs: Long): ByteArray? = if (input.isEmpty()) null else input.removeFirst()
        override fun write(bytes: ByteArray, timeoutNs: Long) {
            val text = bytes.toString(Charsets.US_ASCII)
            input.addLast("\r".toByteArray())
            if (text.startsWith("t321") && ++fragments == 3) {
                val hex = "AA1A0020000000003412FEE10E020001FBF87B0081FC3859F589"
                hex.chunked(16).forEach { input.addLast(("t322${it.length / 2}$it\r").toByteArray()) }
            }
        }
        override fun close() = Unit
    }

    @Test fun readsYawAndReportsReceiptTime() {
        val port = Port()
        val transport = SlcanDjiRsTransport(port, ClassicStreamProfile(500_000, 0x321, 0x322), 100, { port.time })
        transport.open()
        val result = DjiRsYawExchange(transport) { port.time }.read(0x1234, 50)
        assertEquals(-179.7, result.angles.yawDegrees, 0.001)
        assertEquals(0L, result.receivedNs)
        assertEquals(3, port.fragments)
    }

    @Test fun lateReadPoisonsChannel() {
        val port = Port().also { it.late = true }
        val transport = SlcanDjiRsTransport(port, ClassicStreamProfile(500_000, 0x321, 0x322), 100, { port.time })
        transport.open()
        assertThrows(SocketTimeoutException::class.java) { DjiRsYawExchange(transport) { port.time }.read(0x1234, 50) }
        assertThrows(IOException::class.java) { transport.prepareReceive() }
    }
}
