package ru.university.dronecv.weact

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.gimbal.DjiRsAttitudeCodec
import ru.university.dronecv.gimbal.DjiRsAttitudeReply

class SlcanAssemblerBoundaryReviewTest {
    private class Port : SerialIo {
        var time = 0L
        val input = ArrayDeque<ByteArray>()
        override fun read(timeoutNs: Long): ByteArray? {
            if (input.isNotEmpty()) return input.removeFirst()
            time += timeoutNs
            return null
        }
        override fun write(bytes: ByteArray, timeoutNs: Long) { input.addLast(byteArrayOf(13)) }
        override fun close() = Unit
        fun frame(bytes: ByteArray) {
            input.addLast((ClassicCanFrame(0x322, bytes).encode() + "\r").toByteArray())
        }
    }

    @Test fun previousPartialPacketMustNotCorruptNewReply() {
        val p = Port()
        val transport = SlcanDjiRsTransport(p, ClassicStreamProfile(500_000, 0x321, 0x322), 1_000_000L, { p.time })
        transport.open()
        transport.prepareReceive()
        // Valid fixture from WeActProbeTest; take only the first frame from the old reply.
        val reply = "AA1A0020000000003412FEE10E020001FBF87B0081FC3859F589"
            .chunked(2).map { it.toInt(16).toByte() }.toByteArray()
        assertTrue(DjiRsAttitudeCodec.decodeReply(reply, 0x1234) is DjiRsAttitudeReply.Angles)
        p.frame(reply.copyOfRange(0, 8))
        transport.serviceInputFor(1)
        transport.prepareReceive()
        transport.write(byteArrayOf(1))
        reply.asList().chunked(8).forEach { p.frame(it.toByteArray()) }
        val actual = transport.receive(1_000_000L)
        assertArrayEquals("new reply must not be joined to old partial reply", reply, actual)
    }
}
