package ru.university.dronecv.gimbal

import java.nio.ByteBuffer
import java.nio.ByteOrder

internal sealed interface DjiRsSpeedReply {
    data object Accepted : DjiRsSpeedReply
    data class DeviceError(val code: Int) : DjiRsSpeedReply
    data class Invalid(val reason: DjiRsAttitudeReply.InvalidReason) : DjiRsSpeedReply
}

/** Packet encoding only; it does not transmit or establish safe motion limits. */
internal object DjiRsSpeedCodec {
    private const val SPEED_COMMAND = 0x01
    const val MAX_TENTHS_PER_SECOND = 3600

    /** Values are tenths of a degree per second; negative values need hardware verification. */
    fun encodeTakeover(
        sequence: Int,
        yaw: Int,
        roll: Int,
        pitch: Int,
        ignoreFocalLength: Boolean,
    ): ByteArray {
        require(listOf(yaw, roll, pitch).all { it in -MAX_TENTHS_PER_SECOND..MAX_TENTHS_PER_SECOND })
        return encode(sequence, yaw, roll, pitch, 0x80 or if (ignoreFocalLength) 0x08 else 0)
    }

    /** Release carries zero rates and is distinct from a zero-rate takeover. */
    fun encodeRelease(sequence: Int): ByteArray = encode(sequence, 0, 0, 0, 0)

    fun decodeReply(frame: ByteArray, expectedSequence: Int): DjiRsSpeedReply {
        val invalid = DjiRsGimbalPackets.validateReply(frame, expectedSequence, SPEED_COMMAND, payloadSize = 1)
        if (invalid != null) return DjiRsSpeedReply.Invalid(invalid)
        val code = frame[DjiRsGimbalPackets.PAYLOAD_OFFSET].toInt() and 0xFF
        return if (code == 0) DjiRsSpeedReply.Accepted else DjiRsSpeedReply.DeviceError(code)
    }

    private fun encode(sequence: Int, yaw: Int, roll: Int, pitch: Int, control: Int): ByteArray {
        val payload = ByteBuffer.allocate(7).order(ByteOrder.LITTLE_ENDIAN)
            .putShort(yaw.toShort()).putShort(roll.toShort()).putShort(pitch.toShort())
            .put(control.toByte()).array()
        return DjiRsGimbalPackets.encodeRequest(sequence, SPEED_COMMAND, payload)
    }
}
