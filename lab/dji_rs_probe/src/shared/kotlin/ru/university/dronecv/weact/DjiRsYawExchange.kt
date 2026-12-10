package ru.university.dronecv.weact

import java.io.IOException
import java.net.SocketTimeoutException
import ru.university.dronecv.gimbal.DjiRsAttitudeCodec
import ru.university.dronecv.gimbal.DjiRsAttitudeReply

/** Single-owner attitude read. A response timestamp is receipt time, not sensor time. */
internal class DjiRsYawExchange(
    private val transport: SlcanDjiRsTransport,
    private val nowNs: () -> Long,
) {
    data class Sample(val angles: DjiRsAttitudeReply.Angles, val receivedNs: Long)

    fun read(sequence: Int, deadlineNs: Long, checkActive: () -> Unit = {}): Sample {
        val packet = DjiRsAttitudeCodec.encodeRequest(sequence)
        transport.prepareReceiveUntil(deadlineNs)
        checkActive()
        transport.writeUntil(packet, deadlineNs, checkActive)
        try {
            while (true) {
                val remaining = deadlineNs - nowNs()
                if (remaining <= 0) throw SocketTimeoutException("Yaw deadline expired")
                val frame = transport.receive(remaining) ?: throw SocketTimeoutException("Yaw response missing")
                val received = nowNs()
                if (received >= deadlineNs) throw SocketTimeoutException("Yaw response arrived after deadline")
                when (val reply = DjiRsAttitudeCodec.decodeReply(frame, sequence)) {
                    is DjiRsAttitudeReply.Angles -> return Sample(reply, received)
                    is DjiRsAttitudeReply.Invalid -> if (reply.reason != DjiRsAttitudeReply.InvalidReason.SEQUENCE)
                        throw IOException("Invalid yaw response: ${reply.reason}")
                    else -> throw IOException("Yaw unavailable: $reply")
                }
            }
        } catch (error: Throwable) {
            transport.invalidateTransmission()
            throw error
        }
    }
}
