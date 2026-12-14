package ru.university.dronecv.weact

import ru.university.dronecv.gimbal.DjiRsPacketTransport
import java.io.IOException
import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicLong

private val bitrateCodes = mapOf(
    10_000 to '0', 20_000 to '1', 50_000 to '2', 100_000 to '3', 125_000 to '4',
    250_000 to '5', 500_000 to '6', 800_000 to '7', 1_000_000 to '8', 75_000 to 'A', 5_000 to 'D',
)

private val nextOperationId = AtomicLong()

internal class SlcanCanTransmitUnconfirmed(cause: IOException) : IOException(cause.message, cause)

internal data class ClassicStreamProfile(val bitrate: Int, val txId: Int, val rxId: Int) {
    val bitrateCommand: String

    init {
        require(txId in 0..0x7FF && rxId in 0..0x7FF && txId != rxId) { "Use distinct 11-bit CAN IDs" }
        val code = requireNotNull(bitrateCodes[bitrate]) { "Unsupported WeAct CAN bitrate: $bitrate" }
        bitrateCommand = "S$code"
    }
}

/**
 * Diagnostic profile: the selected 11-bit RX ID carries contiguous RS SDK packet bytes with no
 * per-fragment header. Packets may span several classic CAN frames. This layout is tested in the
 * simulator; actual RS 5 hardware settings must be confirmed separately.
 */
internal class SlcanDjiRsTransport(
    private val serial: SerialIo,
    private val profile: ClassicStreamProfile,
    private val ioTimeoutNs: Long,
    private val nowNs: () -> Long = System::nanoTime,
    private val allowInitialForeignResync: Boolean = false,
) : DjiRsPacketTransport, AutoCloseable {
    private val wire = SlcanWire(serial, nowNs)
    private val assembler = RsPacketAssembler()
    private val pending = ArrayDeque<ByteArray>()
    private var closeNeeded = false
    private var opened = false
    private var prepared = false
    private var transmitUncertain = false
    private var operationId = 0L
    private var sequence: Int? = null
    private var initialPrepare = true
    private var inInitialPrepare = false
    private var canOutAttempted = false
    private var foreignResyncUsed = false
    private var openingAcknowledged = true
    val allOpeningCommandsAcknowledged: Boolean get() = opened && openingAcknowledged

    private fun trace(phase: String, fragment: Int? = null) =
        serial.traceContext(operationId, phase, fragment, sequence)

    init { require(ioTimeoutNs > 0) }

    fun version(): String {
        trace("version")
        return wire.version(ioTimeoutNs)
    }

    fun open() {
        check(!closeNeeded) { "CAN channel was already opened" }
        val deadline = nowNs() + ioTimeoutNs
        trace("open")
        fun command(value: String, allowRejection: Boolean = false) {
            drainBuffered(deadline)
            ensureThreadActive()
            try {
                if (!wire.expectAck(value, deadline, allowRejection = allowRejection)) openingAcknowledged = false
            } catch (error: Throwable) {
                transmitUncertain = true
                throw error
            }
        }
        command("C")
        // Firmware without the optional enhanced mode already uses text frames.
        command("H0", allowRejection = true)
        command("M0")
        command(profile.bitrateCommand)
        closeNeeded = true
        command("O")
        opened = true
    }

    override fun prepareReceive() = prepareReceiveUntil(nowNs() + ioTimeoutNs)

    internal fun prepareReceiveUntil(deadline: Long) {
        prepared = false
        if (!opened) throw IOException("CAN channel is closed")
        if (transmitUncertain) throw IOException("CAN transmission state is uncertain")
        trace("prepare")
        if (deadline - nowNs() <= 0) throw java.net.SocketTimeoutException("Deadline expired before receive preparation")
        inInitialPrepare = allowInitialForeignResync && initialPrepare && !canOutAttempted && openingAcknowledged
        initialPrepare = false
        try {
            drainBuffered(deadline)
            while (inInitialPrepare && wire.hasPartialLine()) {
                when (val event = nextSafely(deadline)) {
                    is SlcanEvent.Line -> onLine(event)
                    else -> {
                        transmitUncertain = true
                        throw IOException("Incomplete or unexpected SLCAN input during initial preparation")
                    }
                }
                drainBuffered(deadline)
            }
        } finally {
            inInitialPrepare = false
        }
        if (deadline - nowNs() <= 0) throw java.net.SocketTimeoutException("Deadline expired during receive preparation")
        pending.clear()
        assembler.reset()
        wire.markOperationBoundary()
        prepared = true
    }

    override fun write(packet: ByteArray) = writeUntil(packet, nowNs() + ioTimeoutNs)

    internal fun writeUntil(packet: ByteArray, deadline: Long, checkActive: () -> Unit = {}, beforeFirstOut: () -> Unit = {}) {
        if (!prepared) throw IOException("Prepare receive before writing the RS SDK request")
        if (transmitUncertain) throw IOException("CAN transmission state is uncertain")
        operationId = nextOperationId.incrementAndGet()
        sequence = if (packet.size >= 10) (packet[8].toInt() and 255) or ((packet[9].toInt() and 255) shl 8) else null
        var submitted = false
        for (start in packet.indices step CLASSIC_CAN_BYTES) {
            trace("write", start / CLASSIC_CAN_BYTES)
            val data = packet.copyOfRange(start, minOf(start + CLASSIC_CAN_BYTES, packet.size))
            try {
                checkActive()
                drainBuffered(deadline)
                ensureThreadActive()
                checkActive()
                if (deadline - nowNs() <= 0) throw java.net.SocketTimeoutException("Deadline expired before CAN fragment")
                if (!submitted) beforeFirstOut()
                submitted = true
                canOutAttempted = true
                wire.expectAck(ClassicCanFrame(profile.txId, data).encode(), deadline, ::onLine)
                if (deadline - nowNs() <= 0) throw java.net.SocketTimeoutException("CAN acknowledgement arrived after deadline")
            } catch (error: Throwable) {
                if (submitted) transmitUncertain = true
                serial.traceEvent("transmit_unconfirmed", error.message)
                if (submitted && error is IOException) throw SlcanCanTransmitUnconfirmed(error)
                throw error
            }
        }
    }

    override fun receive(timeoutNanos: Long): ByteArray? {
        if (!prepared) throw IOException("Prepare receive before waiting for an RS SDK response")
        trace("receive")
        val deadline = nowNs() + timeoutNanos
        while (deadline - nowNs() > 0) {
            ensureThreadActive()
            if (pending.isNotEmpty()) return pending.removeFirst()
            when (val event = nextSafely(deadline)) {
                is SlcanEvent.Line -> onLine(event)
                SlcanEvent.Rejected -> {
                    transmitUncertain = true
                    serial.traceEvent("unexpected_rejection")
                    throw IOException("WeAct reported a SLCAN error while receiving")
                }
                SlcanEvent.Ack -> {
                    transmitUncertain = true
                    serial.traceEvent("unexpected_ack")
                    throw IOException("Unexpected SLCAN acknowledgement while receiving")
                }
                null -> break
            }
        }
        return null
    }

    /** Poll queued input between requests on the same owning thread. */
    fun serviceAvailable(budgetNs: Long) {
        require(budgetNs > 0)
        if (!opened || transmitUncertain) throw IOException("CAN channel is unavailable")
        trace("idle_input")
        drainBuffered(nowNs() + budgetNs, requireIdle = false)
    }

    /** Service input until the absolute end of a mechanical settling interval. */
    fun serviceInputFor(durationMs: Long, checkActive: () -> Unit = {}) {
        require(durationMs >= 0)
        trace(if (durationMs == 1250L) "settling_first" else "settling_second")
        val deadline = nowNs() + durationMs * 1_000_000L
        while (deadline - nowNs() > 0) {
            ensureActive(checkActive)
            val event = nextSafely(deadline)
            when (event) {
                is SlcanEvent.Line -> onLine(event)
                SlcanEvent.Ack -> {
                    transmitUncertain = true
                    serial.traceEvent("unexpected_ack")
                    throw IOException("Unexpected SLCAN acknowledgement while idle")
                }
                SlcanEvent.Rejected -> {
                    transmitUncertain = true
                    serial.traceEvent("unexpected_rejection")
                    throw IOException("WeAct reported a SLCAN error while idle")
                }
                null -> Unit
            }
            ensureActive(checkActive)
        }
        ensureActive(checkActive)
    }

    private fun ensureThreadActive() {
        if (Thread.currentThread().isInterrupted) {
            transmitUncertain = true
            throw InterruptedIOException("SLCAN operation interrupted")
        }
    }

    private fun ensureActive(checkActive: () -> Unit) {
        try {
            ensureThreadActive()
            checkActive()
        } catch (error: Throwable) {
            transmitUncertain = true
            throw error
        }
    }

    private fun nextSafely(deadline: Long, pollAvailable: Boolean = false): SlcanEvent? = try {
        wire.next(deadline, pollAvailable = pollAvailable)
    } catch (error: Throwable) {
        transmitUncertain = true
        throw error
    }

    // Drain both the parser tail and immediately available backend chunks before issuing OUT.
    // A later untagged ACK remains indistinguishable from an ACK for the new command.
    private fun drainBuffered(deadline: Long = nowNs() + ioTimeoutNs, requireIdle: Boolean = true) {
        var count = 0
        while (true) {
            ensureThreadActive()
            when (val event = nextSafely(deadline, pollAvailable = true)) {
                is SlcanEvent.Line -> onLine(event)
                SlcanEvent.Ack -> {
                    transmitUncertain = true
                    serial.traceEvent("unexpected_ack")
                    throw IOException("Unexpected buffered SLCAN acknowledgement")
                }
                SlcanEvent.Rejected -> {
                    transmitUncertain = true
                    serial.traceEvent("unexpected_rejection")
                    throw IOException("Unexpected buffered SLCAN rejection")
                }
                null -> return
            }
            if (++count >= 256 || deadline - nowNs() <= 0) {
                if (requireIdle) {
                    transmitUncertain = true
                    throw IOException("SLCAN input did not become idle before transmit")
                }
                return
            }
        }
    }

    private fun onLine(event: SlcanEvent.Line) {
        val line = event.value
        if (!line.startsWith('t')) return
        val frame = try { ClassicCanFrame.parse(line) } catch (error: IOException) {
            if (inInitialPrepare && !canOutAttempted && !foreignResyncUsed && resyncForeign(line)) {
                foreignResyncUsed = true
                return
            }
            transmitUncertain = true
            serial.traceEvent("parse_error", error.message)
            throw error
        }
        if (!event.previousOperation && frame.id == profile.rxId) assembler.append(frame.data) {
            if (pending.size >= 8) {
                transmitUncertain = true
                serial.traceEvent("pending_overflow")
                throw IOException("Too many pending RS SDK packets")
            }
            pending.addLast(it)
        }
    }

    private fun resyncForeign(line: String): Boolean {
        val next = line.indexOf('t', 1)
        if (next < 5 || line.indexOf('t', next + 1) >= 0) return false
        val prefix = line.substring(0, next)
        if (prefix[0] != 't' || !prefix.substring(1).all { it in '0'..'9' || it in 'a'..'f' || it in 'A'..'F' }) return false
        val id = prefix.substring(1, 4).toIntOrNull(16) ?: return false
        val dlc = prefix[4].digitToIntOrNull() ?: return false
        if (id !in 0..0x7ff || dlc !in 1..8 || prefix.length >= 5 + 2 * dlc || id == profile.txId || id == profile.rxId) return false
        val second = try { ClassicCanFrame.parse(line.substring(next)) } catch (_: IOException) { return false }
        if (second.id == profile.txId || second.id == profile.rxId) return false
        serial.traceEvent("initial_foreign_resync", "first_id=$id prefix_bytes=${prefix.length} second_id=${second.id} frame_bytes=${line.length - next}")
        return true
    }

    /** Called by the owner when cancellation outlives or is swallowed by a native read. */
    fun invalidateTransmission() { transmitUncertain = true }

    override fun close() {
        prepared = false
        opened = false
        assembler.reset()
        pending.clear()
        if (closeNeeded) {
            closeNeeded = false
            if (!transmitUncertain && !Thread.currentThread().isInterrupted) {
                trace("close")
                drainBuffered()
                wire.expectAck("C", nowNs() + ioTimeoutNs)
            }
        }
    }
}

private const val SDK_SOF = 0xAA
private const val SDK_MAX_LENGTH = 0x03FF
private const val SDK_MIN_LENGTH = 16

private class RsPacketAssembler {
    private val buffer = ByteArray(SDK_MAX_LENGTH)
    private var size = 0
    private var length = 0

    fun append(data: ByteArray, emit: (ByteArray) -> Unit) {
        for (byte in data) {
            if (size == 0 && byte != SDK_SOF.toByte()) continue
            buffer[size++] = byte
            if (size == 3) {
                length = ((buffer[1].toInt() and 0xFF) or ((buffer[2].toInt() and 0xFF) shl 8)) and SDK_MAX_LENGTH
                if (length < SDK_MIN_LENGTH) reset()
            }
            if (size > 0 && size == length) {
                val packet = buffer.copyOf(size)
                reset()
                emit(packet)
            }
        }
    }

    fun reset() {
        size = 0
        length = 0
    }
}
