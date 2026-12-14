package ru.university.dronecv.diagnostics

import java.io.InterruptedIOException
import java.util.concurrent.atomic.AtomicBoolean
import ru.university.dronecv.gimbal.DjiRsSpeedReply
import ru.university.dronecv.weact.ClassicStreamProfile
import ru.university.dronecv.weact.DjiRsSpeedExchange
import ru.university.dronecv.weact.DjiRsYawExchange
import ru.university.dronecv.weact.SerialIo
import ru.university.dronecv.weact.SlcanDjiRsTransport
import ru.university.dronecv.weact.SlcanInvalidCanFrame

/** Project caps for one operator-supervised bench pulse, not measured hardware limits. */
internal data class BenchPulseRequest(val yawTenths: Int, val durationMs: Int,
    val pitchTenths: Int = 0, val planar: Boolean = false) {
    init {
        require(durationMs in 1..250)
        if (planar) {
            require(yawTenths in -300..300 && pitchTenths in -300..300 &&
                yawTenths * yawTenths + pitchTenths * pitchTenths in 1..90_000)
        } else require(yawTenths in -100..100 && yawTenths != 0 && pitchTenths == 0)
    }
}
internal data class BenchPulseResult(val releaseLease: Boolean, val detail: String, val success: Boolean = false)
private class BenchAbort(message: String) : InterruptedIOException(message)

internal class BenchSpeedPulse(
    private val open: () -> SerialIo,
    private val config: ClassicStreamProfile,
    private val nowNs: () -> Long,
    private val log: (String) -> Unit,
    private val pause: (Long) -> Unit = { ns -> Thread.sleep(ns / 1_000_000L, (ns % 1_000_000L).toInt()) },
    private val timeoutNs: Long = 2_000_000_000L,
    val cancelled: AtomicBoolean = AtomicBoolean(false),
    private val sourceValid: () -> Boolean = { true },
) {
    fun run(request: BenchPulseRequest, sequences: IntRange): BenchPulseResult {
        require(sequences.count() == 4)
        var serial: SerialIo? = null
        var transport: SlcanDjiRsTransport? = null
        var failure: Throwable? = null
        var phase = "initial"
        var failurePhase: String? = null
        var channelKnown = true
        var nonzeroAccepted = false
        var zeroAccepted = false
        var zeroAttempted = false
        var lastOutSequence: Int? = null
        var speedOutAttempted = false
        var anyCanOutAttempted = false
        var openingAcknowledged = false
        var closeSucceeded = true
        fun event(name: String, detail: String) = log("time_ns=${nowNs()} event=$name $detail")
        fun active() { if (!sourceValid()) cancelled.set(true); if (cancelled.get()) throw BenchAbort("Операция отменена") }
        fun yaw(sequence: Int, stage: String) {
            active(); channelKnown = false
            val result = try {
                DjiRsYawExchange(checkNotNull(transport), nowNs).read(sequence, nowNs() + timeoutNs, ::active)
            } catch (error: BenchAbort) {
                if (lastOutSequence != sequence) channelKnown = true
                throw error
            }
            channelKnown = true
            event("bench_yaw", "stage=$stage sequence=$sequence received_ns=${result.receivedNs} yaw=${result.angles.yawDegrees} pitch=${result.angles.pitchDegrees} roll=${result.angles.rollDegrees}")
        }
        fun zero() {
            check(!zeroAttempted)
            zeroAttempted = true
            val sequence = sequences.first + 2
            try { event("bench_zero_commit", "sequence=$sequence cancelled=${cancelled.get()}") }
            catch (error: Exception) { if (failure == null) { failure = error; failurePhase = "zero_log" } }
            channelKnown = false
            val reply = DjiRsSpeedExchange(checkNotNull(transport), nowNs).takeover(sequence, 0, 0, 0, false, nowNs() + timeoutNs)
            channelKnown = true
            if (reply != DjiRsSpeedReply.Accepted) error("DJI отклонил zero: $reply")
            zeroAccepted = true
            event("bench_zero_ack", "sequence=$sequence")
        }
        try {
            phase = "open_usb"
            active()
            val delegate = open()
            serial = object : SerialIo by delegate {
                private var phase: String? = null
                private var sequence: Int? = null
                override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                    this.phase = phase; this.sequence = djiSequence
                    delegate.traceContext(operationId, phase, fragment, djiSequence)
                }
                override fun write(bytes: ByteArray, timeoutNs: Long) {
                    if (phase == "write") {
                        anyCanOutAttempted = true
                        lastOutSequence = sequence
                        if (sequence == sequences.first + 1) speedOutAttempted = true
                    }
                    delegate.write(bytes, timeoutNs)
                }
            }
            active()
            transport = SlcanDjiRsTransport(serial, config, timeoutNs, nowNs, allowInitialForeignResync = true)
            phase = "open_can"
            channelKnown = false; transport.open(); channelKnown = true
            openingAcknowledged = transport.allOpeningCommandsAcknowledged
            phase = "yaw_before"
            yaw(sequences.first, "before")
            active()
            val sequence = sequences.first + 1
            val commit = nowNs()
            val until = commit + request.durationMs * 1_000_000L
            fun speedActive() { active(); if (nowNs() >= until) throw BenchAbort("Срок импульса истёк") }
            event("bench_commit", "sequence=$sequence yaw_tenths=${request.yawTenths} pitch_tenths=${request.pitchTenths} roll_tenths=0 duration_ms=${request.durationMs}")
            phase = "speed"
            channelKnown = false
            val speed = try {
                DjiRsSpeedExchange(transport, nowNs).takeover(sequence, request.yawTenths, 0, request.pitchTenths, false, minOf(commit + timeoutNs, until), checkActive = ::speedActive)
            } catch (error: BenchAbort) {
                if (!speedOutAttempted) channelKnown = true
                throw error
            }
            channelKnown = true
            if (speed != DjiRsSpeedReply.Accepted) error("DJI отклонил скорость: $speed")
            nonzeroAccepted = true
            event("bench_ack", "sequence=$sequence")
            while (!cancelled.get() && nowNs() < until) {
                if (!sourceValid()) { cancelled.set(true); break }
                val remaining = until - nowNs()
                if (remaining <= 0) break
                phase = "idle_input"
                channelKnown = false
                transport.serviceAvailable(minOf(remaining, 5_000_000L))
                channelKnown = true
                val remainingAfterRead = until - nowNs()
                if (!cancelled.get() && remainingAfterRead > 0) pause(minOf(remainingAfterRead, 5_000_000L))
            }
            phase = "zero"
            zero()
            if (!cancelled.get()) { phase = "yaw_after"; yaw(sequences.first + 3, "after") }
        } catch (error: Throwable) {
            failure = error
            failurePhase = phase
        } finally {
            if (nonzeroAccepted && !zeroAttempted && channelKnown) {
                try { zero() } catch (error: Throwable) { if (failure == null) { failure = error; failurePhase = "zero" } else failure?.addSuppressed(error) }
            }
            try { event("bench_end", "cancelled=${cancelled.get()} nonzero_ack=$nonzeroAccepted zero_ack=$zeroAccepted channel_known=$channelKnown phase=${failurePhase ?: phase} error=${failure?.javaClass?.simpleName} message=${failure?.message?.take(160)}") }
            catch (error: Throwable) { if (failure == null) failure = error else failure?.addSuppressed(error) }
            for (resource in listOf(transport, serial)) {
                try { resource?.close() } catch (error: Throwable) { closeSucceeded = false; channelKnown = false; if (failure == null) { failure = error; failurePhase = "close" } else failure?.addSuppressed(error) }
            }
        }
        val preCanParseFailure = failure is SlcanInvalidCanFrame && failurePhase == "yaw_before" &&
            openingAcknowledged && !anyCanOutAttempted && closeSucceeded
        val clean = (channelKnown && (!nonzeroAccepted || zeroAccepted)) || preCanParseFailure
        val cause = failure?.let { error ->
            val message = error.message?.replace(Regex("[\\r\\n\\t]+"), " ")?.take(160)
            "${failurePhase ?: phase}: ${error.javaClass.simpleName}${if (message.isNullOrBlank()) "" else ": $message"}"
        } ?: "${failurePhase ?: phase}: нет подтверждения"
        val detail = when {
            !clean -> "WeAct заблокирован: $cause. Не повторять движение, применить независимую остановку"
            preCanParseFailure -> "Ошибка SLCAN до передачи CAN; команда скорости не отправлена. Повтор возможен только новым действием оператора"
            zeroAccepted -> "Zero подтверждён; фактический покой проверить независимо${if (failure != null) "; журнал или операция завершились с ошибкой" else ""}"
            cancelled.get() -> "Отменено до принятой команды скорости"
            else -> "Команда скорости не принята: ${failure?.javaClass?.simpleName ?: "нет подтверждения"}"
        }
        return BenchPulseResult(clean, detail, clean && failure == null && nonzeroAccepted && zeroAccepted && !cancelled.get())
    }
}
