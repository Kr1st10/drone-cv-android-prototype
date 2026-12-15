package ru.university.dronecv.weact

import java.io.IOException
import java.net.SocketTimeoutException
import ru.university.dronecv.gimbal.DjiRsSpeedCodec
import ru.university.dronecv.gimbal.DjiRsSpeedReply
import ru.university.dronecv.gimbal.DjiRsAttitudeReply.InvalidReason

/** One owner must serialize all uses of the transport, including sequence allocation. */
internal class DjiRsSpeedExchange(
    private val transport: SlcanDjiRsTransport,
    private val nowNs: () -> Long = System::nanoTime,
) {
    /** [deadline] is in the same monotonic clock domain as the transport. */
    fun takeover(sequence: Int, yaw: Int, roll: Int, pitch: Int, ignoreFocalLength: Boolean, deadline: Long,
                 beforeFirstOut: () -> Unit = {}, checkActive: () -> Unit = {}): DjiRsSpeedReply =
        exchange(DjiRsSpeedCodec.encodeTakeover(sequence, yaw, roll, pitch, ignoreFocalLength), sequence, deadline, checkActive, beforeFirstOut)

    fun release(sequence: Int, deadline: Long): DjiRsSpeedReply =
        exchange(DjiRsSpeedCodec.encodeRelease(sequence), sequence, deadline)

    private fun exchange(packet: ByteArray, sequence: Int, deadline: Long, checkActive: () -> Unit = {}, beforeFirstOut: () -> Unit = {}): DjiRsSpeedReply {
        transport.prepareReceiveUntil(deadline)
        checkActive()
        transport.writeUntil(packet, deadline, checkActive, beforeFirstOut)
        try {
            while (true) {
                val remaining = deadline - nowNs()
                if (remaining <= 0) throw SocketTimeoutException("Speed reply deadline expired")
                val frame = transport.receive(remaining) ?: throw SocketTimeoutException("Speed reply deadline expired")
                if (deadline - nowNs() <= 0) throw SocketTimeoutException("Speed reply arrived after deadline")
                val reply = DjiRsSpeedCodec.decodeReply(frame, sequence)
                if (reply is DjiRsSpeedReply.Invalid && reply.reason == InvalidReason.SEQUENCE) continue
                if (reply is DjiRsSpeedReply.Invalid) throw IOException("Invalid speed reply: ${reply.reason}")
                return reply
            }
        } catch (error: Throwable) {
            transport.invalidateTransmission()
            throw error
        }
    }
}
