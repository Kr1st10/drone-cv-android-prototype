package ru.university.dronecv.follow

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder
import ru.university.dronecv.gimbal.DjiRsGimbalPackets
import ru.university.dronecv.weact.SerialIo

/** In-memory SLCAN peer; it has no reference to a system serial or USB port. */
internal class SimulatedFollowSerial : SerialIo {
    @Volatile var packets = 0
        private set
    @Volatile var lastPacket: ByteArray? = null
        private set
    @Volatile var lastSpeedPacket: ByteArray? = null
        private set
    val commands = java.util.concurrent.CopyOnWriteArrayList<String>()
    @Volatile var dropFragmentAck = false
    @Volatile var replayYawInsteadOfSpeedReply = false
    @Volatile var yawTenths: Short = 0
    @Volatile var pitchTenths: Short = 0
    @Volatile var rejectSpeedSequence: Int? = null
    private var lastYawResponse: ByteArray? = null
    @Volatile var onClose: (() -> Unit)? = null
    @Volatile var onTrace: ((String?, Int?) -> Unit)? = null
    override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) { onTrace?.invoke(phase, fragment) }
    @Volatile var onFragment: ((Int) -> Unit)? = null
    @Volatile var fragments = 0
        private set
    private val input = ArrayDeque<ByteArray>()
    private val packet = ByteArrayOutputStream()
    override fun read(timeoutNs: Long): ByteArray? = if (input.isEmpty()) null else input.removeFirst()
    override fun pollAvailable(timeoutNs: Long): ByteArray? = read(timeoutNs)
    override fun write(bytes: ByteArray, timeoutNs: Long) {
        val line = bytes.toString(Charsets.US_ASCII).trim()
        commands.add(line)
        if (line.startsWith("t321")) { fragments++; onFragment?.invoke(fragments) }
        if (line.startsWith("t321") && dropFragmentAck) return
        input.addLast("\r".toByteArray())
        if (!line.startsWith("t321")) return
        val count = line[4].digitToInt(16)
        repeat(count) { i -> packet.write(line.substring(5 + i * 2, 7 + i * 2).toInt(16)) }
        val data = packet.toByteArray()
        if (data.size < 3 || data.size < ((data[1].toInt() and 255) or ((data[2].toInt() and 3) shl 8))) return
        val sequence = (data[8].toInt() and 255) or ((data[9].toInt() and 255) shl 8)
        packet.reset()
        lastPacket = data.copyOf()
        packets++
        val command = data[13].toInt() and 255
        if (command == 1) lastSpeedPacket = data.copyOf()
        val payload = if (command == 2) ByteBuffer.allocate(8).order(ByteOrder.LITTLE_ENDIAN)
            .put(0).put(1).putShort(yawTenths).putShort(0).putShort(pitchTenths).array()
            else byteArrayOf(if (command == 1 && sequence == rejectSpeedSequence) 1 else 0)
        val response = DjiRsGimbalPackets.encodeRequest(sequence, command, payload)
        response[3] = 0x20
        val buffer = ByteBuffer.wrap(response).order(ByteOrder.LITTLE_ENDIAN)
        buffer.putShort(10, crc(response, 10, 0xA001).toShort())
        buffer.putInt(response.size - 4, crc(response, response.size - 4, 0xEDB88320.toInt()))
        val text = response.asList().chunked(8).joinToString("") { chunk ->
            "t322${chunk.size}" + chunk.joinToString("") { "%02X".format(it.toInt() and 255) } + "\r"
        }
        val encoded = text.toByteArray(Charsets.US_ASCII)
        if (command == 2) lastYawResponse = encoded
        if (command == 1 && replayYawInsteadOfSpeedReply) {
            lastYawResponse?.let { input.addLast(it) }
        } else input.addLast(encoded)
    }
    override fun close() { input.clear(); onClose?.invoke() }

    private fun crc(bytes: ByteArray, end: Int, poly: Int): Int {
        var value = 0x3AA3
        for (i in 0 until end) {
            value = value xor (bytes[i].toInt() and 255)
            repeat(8) { value = (value ushr 1) xor if (value and 1 != 0) poly else 0 }
        }
        return value
    }
}
