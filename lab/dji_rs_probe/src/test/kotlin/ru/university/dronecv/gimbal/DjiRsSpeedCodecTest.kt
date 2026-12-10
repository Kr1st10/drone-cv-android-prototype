package ru.university.dronecv.gimbal

import org.junit.Assert.assertArrayEquals
import org.junit.Assert.assertEquals
import org.junit.Assert.assertThrows
import org.junit.Test
import ru.university.dronecv.gimbal.DjiRsAttitudeReply.InvalidReason

class DjiRsSpeedCodecTest {
    @Test fun encodesSignedAxesAndFocalLengthFlag() {
        assertArrayEquals(bytes("AA 19 00 03 00 00 00 00 34 12 F8 D3 0E 01 7B 00 38 FE 10 0E 88 10 44 17 39"),
            DjiRsSpeedCodec.encodeTakeover(0x1234, 123, -456, 3600, true))
    }

    @Test fun distinguishesZeroTakeoverFromRelease() {
        assertArrayEquals(bytes("AA 19 00 03 00 00 00 00 34 12 F8 D3 0E 01 00 00 00 00 00 00 80 DE 54 EE AC"),
            DjiRsSpeedCodec.encodeTakeover(0x1234, 0, 0, 0, false))
        assertArrayEquals(bytes("AA 19 00 03 00 00 00 00 34 12 F8 D3 0E 01 00 00 00 00 00 00 00 FE D7 56 41"),
            DjiRsSpeedCodec.encodeRelease(0x1234))
    }

    @Test fun rejectsValuesOutsideBoundAndSequenceRange() {
        for (rate in listOf(-3601, 3601, Int.MIN_VALUE, Int.MAX_VALUE)) {
            assertThrows(IllegalArgumentException::class.java) { DjiRsSpeedCodec.encodeTakeover(0, rate, 0, 0, false) }
            assertThrows(IllegalArgumentException::class.java) { DjiRsSpeedCodec.encodeTakeover(0, 0, rate, 0, false) }
            assertThrows(IllegalArgumentException::class.java) { DjiRsSpeedCodec.encodeTakeover(0, 0, 0, rate, false) }
        }
        DjiRsSpeedCodec.encodeTakeover(0, -3600, 3600, 0, false)
        for (sequence in listOf(-1, 65536)) {
            assertThrows(IllegalArgumentException::class.java) { DjiRsSpeedCodec.encodeRelease(sequence) }
            assertThrows(IllegalArgumentException::class.java) { DjiRsSpeedCodec.decodeReply(reply(), sequence) }
        }
    }

    @Test fun checksAckSequenceCommandLengthAndCrc() {
        assertEquals(DjiRsSpeedReply.Accepted, DjiRsSpeedCodec.decodeReply(reply(), 0x1234))
        assertEquals(DjiRsSpeedReply.DeviceError(255), DjiRsSpeedCodec.decodeReply(bytes("AA 13 00 20 00 00 00 00 34 12 94 B1 0E 01 FF 37 32 8C A0"), 0x1234))
        assertInvalid(InvalidReason.SEQUENCE, reply(), 0x1235)
        assertInvalid(InvalidReason.COMMAND, bytes("AA 13 00 20 00 00 00 00 34 12 94 B1 0E 00 00 FB EC 95 94"))
        assertInvalid(InvalidReason.LENGTH, reply().copyOf(18))
        assertInvalid(InvalidReason.HEADER_CRC, reply().also { it[8] = 0 })
        assertInvalid(InvalidReason.FRAME_CRC, reply().also { it[14] = 1 })
    }

    private fun assertInvalid(reason: InvalidReason, frame: ByteArray, sequence: Int = 0x1234) =
        assertEquals(DjiRsSpeedReply.Invalid(reason), DjiRsSpeedCodec.decodeReply(frame, sequence))
    private fun reply() = bytes("AA 13 00 20 00 00 00 00 34 12 94 B1 0E 01 00 BA DD 8E 8D")
    private fun bytes(hex: String) = hex.split(' ').map { it.toInt(16).toByte() }.toByteArray()
}
