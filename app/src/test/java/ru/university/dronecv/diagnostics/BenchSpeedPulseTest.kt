package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.follow.SimulatedFollowSerial
import ru.university.dronecv.weact.ClassicStreamProfile
import ru.university.dronecv.weact.SerialIo
import ru.university.dronecv.weact.UsbTrace
import ru.university.dronecv.weact.UsbTraceEntry
import ru.university.dronecv.weact.UsbTraceContext
import ru.university.dronecv.weact.toJsonLines
import java.util.concurrent.atomic.AtomicLong
import java.util.concurrent.atomic.AtomicBoolean

class BenchSpeedPulseTest {
    private val config = ClassicStreamProfile(500_000, 0x321, 0x322)
    @Test fun capturedForeignCorruptionResyncsBeforeOnePulseAndZero() {
        val peer = SimulatedFollowSerial(); val events = mutableListOf<String>(); val trace = mutableListOf<String>()
        val starts = mutableListOf<Int?>(); val clock = AtomicLong(1_000_000_000L)
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            private var injected = 0
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase
                if (phase == "write" && fragment == 0) starts.add(djiSequence)
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun traceEvent(kind: String, detail: String?) { trace.add("$kind $detail") }
            override fun pollAvailable(timeoutNs: Long): ByteArray? {
                if (phase == "prepare" && injected < 3) return when (injected++) {
                    0 -> "t53180D0433E5261E0040\rt42680000000000000000\rt20280001AFE3550D043".toByteArray()
                    1 -> "t531800014449550D0433\rt42680000000000000000\rt2028E58522004000011".toByteArray()
                    else -> "0\r".toByteArray() // Completion supplied by the simulated peer.
                }
                return peer.pollAvailable(timeoutNs)
            }
        }
        val result = BenchSpeedPulse({ serial }, config, clock::get, events::add, { clock.addAndGet(it) })
            .run(BenchPulseRequest(10, 200), 10..13)
        assertTrue(result.detail, result.releaseLease)
        assertTrue(result.success)
        assertEquals(listOf(10, 11, 12, 13), starts)
        assertEquals(1, trace.count { it.startsWith("initial_foreign_resync ") })
        assertEquals(1, events.count { it.contains("event=bench_commit") })
        assertEquals(1, events.count { it.contains("event=bench_zero_ack") })
        assertEquals(0, checkNotNull(peer.lastSpeedPacket)[14].toInt())
    }

    @Test fun unsafeInitialInputStopsBeforeCanAndOnlyParseFailuresAllowRetry() {
        val corrupt = "t20280001AFE3550D043t531800014449550D0433\r"
        val cases = listOf(
            "t32180001AFE3550D043t531800014449550D0433\r", // Own TX prefix.
            "t32280001AFE3550D043t531800014449550D0433\r", // Own RX prefix.
            "t20280001AFE3550D043t322800014449550D0433\r", // Own RX successor.
            "t20280001AFE3550D043t321800014449550D0433\r", // Own TX successor.
            "t20280001AFE3550D043t531800014449550D0433", // No CR.
            "t20280001AFE3550D043t531800014449550D04330\r", // Oversized complete frame.
            "t20280001AFE3550D043\rt531800014449550D0433\r", // CR ends bad prefix.
            "t20280001AFE3550D043\u0007t531800014449550D0433\r",
            corrupt + corrupt, // Only one recovery is allowed.
            corrupt + "\r", // Unexpected ACK after recovery.
            corrupt + "\u0007", // Unexpected rejection after recovery.
            "t20280001AFE3550D043t531800014449550D0433t1110\r",
        )
        val expectedRelease = listOf(true, true, true, true, false, true, true, false, true, false, false, true)
        for ((input, release) in cases.zip(expectedRelease)) {
            val peer = SimulatedFollowSerial(); val events = mutableListOf<String>()
            val serial = object : SerialIo by peer {
                private var phase: String? = null
                private var injected = false
                override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                    this.phase = phase; peer.traceContext(operationId, phase, fragment, djiSequence)
                }
                override fun pollAvailable(timeoutNs: Long): ByteArray? {
                    if (phase == "prepare" && !injected) { injected = true; return input.toByteArray() }
                    return peer.pollAvailable(timeoutNs)
                }
            }
            val result = BenchSpeedPulse({ serial }, config, System::nanoTime, events::add)
                .run(BenchPulseRequest(10, 200), 10..13)
            assertEquals(input, release, result.releaseLease)
            if (release) assertTrue(input, result.detail.contains("Ошибка SLCAN до передачи CAN"))
            assertTrue(input, peer.commands.none { it.startsWith("t321") })
            assertFalse(input, events.any { it.contains("event=bench_commit") })
        }
    }

    @Test fun malformedBeforeAnyCanWriteEndsRunAndAllowsOnlyAnOperatorRetry() {
        val peer = SimulatedFollowSerial(); val events = mutableListOf<String>()
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            private var injected = false
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase; peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun pollAvailable(timeoutNs: Long): ByteArray? {
                if (phase == "prepare" && !injected) { injected = true; return "t4t42680000000000000000\r".toByteArray() }
                return peer.pollAvailable(timeoutNs)
            }
        }
        val result = BenchSpeedPulse({ serial }, config, System::nanoTime, events::add)
            .run(BenchPulseRequest(10, 200), 10..13)
        assertTrue(result.detail, result.releaseLease)
        assertFalse(result.success)
        assertTrue(result.detail.contains("новым действием оператора"))
        assertTrue(peer.commands.none { it.startsWith("t321") })
        assertFalse(events.any { it.contains("event=bench_commit") })
        assertNull(peer.lastSpeedPacket)
    }

    @Test fun malformedBeforeCanWithCloseFailureKeepsLease() {
        val peer = SimulatedFollowSerial()
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase; peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun pollAvailable(timeoutNs: Long): ByteArray? = if (phase == "prepare") "t4t42680000000000000000\r".toByteArray() else peer.pollAvailable(timeoutNs)
            override fun close() { peer.close(); throw java.io.IOException("close failed") }
        }
        assertFalse(BenchSpeedPulse({ serial }, config, System::nanoTime, {}).run(BenchPulseRequest(10, 200), 10..13).releaseLease)
    }

    @Test fun optionalOpenRejectionCannotMakeMalformedInputRetriable() {
        val peer = SimulatedFollowSerial()
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            private var rejectH0 = false
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase; peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun write(bytes: ByteArray, timeoutNs: Long) {
                peer.write(bytes, timeoutNs)
                if (bytes.toString(Charsets.US_ASCII) == "H0\r") rejectH0 = true
            }
            override fun read(timeoutNs: Long): ByteArray? {
                val value = peer.read(timeoutNs)
                if (rejectH0 && value != null) { rejectH0 = false; return byteArrayOf(7) }
                return value
            }
            override fun pollAvailable(timeoutNs: Long): ByteArray? = if (phase == "prepare") "t4t42680000000000000000\r".toByteArray() else peer.pollAvailable(timeoutNs)
        }
        val result = BenchSpeedPulse({ serial }, config, System::nanoTime, {}).run(BenchPulseRequest(10, 200), 10..13)
        assertFalse(result.releaseLease)
        assertTrue(peer.commands.none { it.startsWith("t321") })
    }

    @Test fun corruptionAfterFirstCanFragmentIsNeverResynced() {
        val peer = SimulatedFollowSerial(); val trace = mutableListOf<String>(); var injected = false
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            private var fragment: Int? = null
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase; this.fragment = fragment
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun traceEvent(kind: String, detail: String?) { trace.add(kind) }
            override fun pollAvailable(timeoutNs: Long): ByteArray? {
                if (phase == "write" && fragment == 1 && !injected) {
                    injected = true
                    return "t20280001AFE3550D043t531800014449550D0433\r".toByteArray()
                }
                return peer.pollAvailable(timeoutNs)
            }
        }
        val result = BenchSpeedPulse({ serial }, config, System::nanoTime, {}).run(BenchPulseRequest(10, 200), 10..13)
        assertFalse(result.releaseLease)
        assertTrue(injected)
        assertFalse(trace.contains("initial_foreign_resync"))
        assertNull(peer.lastSpeedPacket)
        assertEquals(1, peer.fragments)
    }
    @Test fun closeFailureIsReportedAndKeepsLease() {
        val peer = SimulatedFollowSerial()
        val serial = object : SerialIo by peer {
            override fun close() { peer.close(); throw java.io.IOException("close failed") }
        }
        val clock = AtomicLong(1_000_000_000L)
        val result = BenchSpeedPulse({ serial }, config, clock::get, {}, { clock.addAndGet(it) })
            .run(BenchPulseRequest(10, 50), 10..13)
        assertFalse(result.releaseLease)
        assertTrue(result.detail.contains("close: IOException: close failed"))
        assertEquals(0, checkNotNull(peer.lastSpeedPacket)[14].toInt())
    }
    @Test fun simulatedPulseSendsOneSpeedAndZero() {
        val clock = AtomicLong(1_000_000_000L); val serial = SimulatedFollowSerial(); val events = mutableListOf<String>()
        val pulse = BenchSpeedPulse({ serial }, config, clock::get, events::add, { ns -> clock.addAndGet(ns) })
        val result = pulse.run(BenchPulseRequest(10, 50), 10..13)
        assertTrue(result.releaseLease)
        assertTrue(result.success)
        assertTrue(events.any { it.contains("event=bench_commit") })
        assertTrue(events.any { it.contains("event=bench_zero_ack") })
        val last = checkNotNull(serial.lastSpeedPacket)
        assertEquals(0, last[14].toInt()); assertEquals(0, last[15].toInt())
    }
    @Test fun sourceLossBeforeCanWriteCancelsWithoutSpeed() {
        val peer = SimulatedFollowSerial(); var valid = true
        val serial = object : SerialIo by peer {
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                if (phase == "write" && fragment == 0) valid = false
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
        }
        val result = BenchSpeedPulse({ serial }, config, System::nanoTime, {}, sourceValid = { valid })
            .run(BenchPulseRequest(10, 200), 10..13)
        assertFalse(result.success); assertTrue(result.releaseLease); assertEquals(0, peer.fragments)
    }
    @Test fun sourceLossAfterSpeedAckStillSendsZeroAndAborts() {
        val peer = SimulatedFollowSerial(); val clock = AtomicLong(1_000_000_000L); var valid = true
        val events = mutableListOf<String>()
        val pulse = BenchSpeedPulse({ peer }, config, clock::get, { line ->
            events += line
            if (line.contains("event=bench_ack")) valid = false
        }, { clock.addAndGet(it) }, sourceValid = { valid })
        val result = pulse.run(BenchPulseRequest(10, 100), 10..13)
        assertFalse(result.success); assertTrue(result.releaseLease)
        assertEquals(1, events.count { it.contains("event=bench_zero_ack") })
        assertEquals(0, checkNotNull(peer.lastSpeedPacket)[14].toInt())
    }
    @Test fun cancelledBeforeStartNeverOpensSerial() {
        var opened = false
        val pulse = BenchSpeedPulse({ opened = true; SimulatedFollowSerial() }, config, System::nanoTime, {})
        pulse.cancelled.set(true)
        assertTrue(pulse.run(BenchPulseRequest(10, 50), 10..13).releaseLease)
        assertFalse(opened)
    }
    @Test fun projectCapsRejectOutOfRange() {
        assertTrue(runCatching { BenchPulseRequest(101, 100) }.isFailure)
        assertTrue(runCatching { BenchPulseRequest(1, 251) }.isFailure)
        assertTrue(runCatching { BenchPulseRequest(0, 1) }.isFailure)
    }
    @Test fun planarPulseSendsPitchAndThenZero() {
        for ((yaw, pitch) in listOf(0 to 200, 141 to -141)) {
            val peer = SimulatedFollowSerial(); val clock = AtomicLong(1_000_000_000L); val events = mutableListOf<String>()
            var commanded: ByteArray? = null
            val result = BenchSpeedPulse({ peer }, config, clock::get, { line ->
                events += line
                if (line.contains("event=bench_ack")) commanded = peer.lastSpeedPacket?.copyOf()
            }, { clock.addAndGet(it) }).run(BenchPulseRequest(yaw, 200, pitch, true), 10..13)
            assertTrue(result.detail, result.success)
            assertArrayEquals(ru.university.dronecv.gimbal.DjiRsSpeedCodec.encodeTakeover(11, yaw, 0, pitch, false), commanded)
            assertArrayEquals(ru.university.dronecv.gimbal.DjiRsSpeedCodec.encodeTakeover(12, 0, 0, 0, false), peer.lastSpeedPacket)
        }
        assertTrue(runCatching { BenchPulseRequest(300, 200, 1, true) }.isFailure)
        assertTrue(runCatching { BenchPulseRequest(0, 200, 100) }.isFailure)
    }
    @Test fun planarLossAfterAckSendsZeroAndUnknownOutRetainsLease() {
        for ((yaw, pitch) in listOf(0 to 200, 141 to 141)) {
            val peer = SimulatedFollowSerial(); val clock = AtomicLong(1_000_000_000L); var valid = true
            val stopped = BenchSpeedPulse({ peer }, config, clock::get, { if (it.contains("event=bench_ack")) valid = false },
                { clock.addAndGet(it) }, sourceValid = { valid }).run(BenchPulseRequest(yaw, 200, pitch, true), 10..13)
            assertFalse(stopped.success); assertTrue(stopped.releaseLease)
            assertArrayEquals(ru.university.dronecv.gimbal.DjiRsSpeedCodec.encodeTakeover(12, 0, 0, 0, false), peer.lastSpeedPacket)
            val broken = SimulatedFollowSerial()
            broken.onFragment = { if (it == 4) broken.dropFragmentAck = true }
            val unknown = BenchSpeedPulse({ broken }, config, System::nanoTime, {})
                .run(BenchPulseRequest(yaw, 200, pitch, true), 20..23)
            assertFalse(unknown.success); assertFalse(unknown.releaseLease)
        }
    }
    @Test fun waitingServicesInputAndLocalFailureAttemptsZero() {
        val clock = AtomicLong(1_000_000_000L); val peer = SimulatedFollowSerial(); var idleReads = 0; var currentPhase: String? = null
        val serial = object : SerialIo by peer {
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) { currentPhase = phase; peer.traceContext(operationId, phase, fragment, djiSequence) }
            override fun pollAvailable(timeoutNs: Long): ByteArray? { if (currentPhase == "idle_input") idleReads++; return peer.pollAvailable(timeoutNs) }
        }
        val pulse = BenchSpeedPulse({ serial }, config, clock::get, {}, { _ -> error("local failure") })
        val result = pulse.run(BenchPulseRequest(10, 50), 10..13)
        assertTrue(idleReads > 0)
        assertTrue(result.releaseLease)
        val zero = checkNotNull(peer.lastSpeedPacket)
        assertEquals(0, zero[14].toInt()); assertEquals(0, zero[15].toInt())
    }
    @Test fun elapsedPulseDoesNotWaitAgainAfterAck() {
        val clock = AtomicLong(1_000_000_000L); val peer = SimulatedFollowSerial(); var pauses = 0
        val pulse = BenchSpeedPulse({ peer }, config, clock::get,
            { if (it.contains("event=bench_ack")) clock.addAndGet(60_000_000L) }, { _ -> pauses++ })
        assertTrue(pulse.run(BenchPulseRequest(10, 50), 10..13).releaseLease)
        assertEquals(0, pauses)
        assertEquals(0, checkNotNull(peer.lastSpeedPacket)[14].toInt())
    }
    @Test fun partialSpeedTransmissionKeepsLeaseAndDoesNotRetryZero() {
        val peer = SimulatedFollowSerial()
        peer.onFragment = { if (it == 4) peer.dropFragmentAck = true }
        val pulse = BenchSpeedPulse({ peer }, config, System::nanoTime, {})
        val result = pulse.run(BenchPulseRequest(10, 100), 10..13)
        assertFalse(result.releaseLease)
        assertNull(peer.lastSpeedPacket)
    }

    @Test fun cancelImmediatelyBeforeFirstSpeedOutReleasesLease() {
        val peer = SimulatedFollowSerial(); lateinit var pulse: BenchSpeedPulse
        val serial = object : SerialIo by peer {
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                if (phase == "write" && djiSequence == 11 && fragment == 0) pulse.cancelled.set(true)
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
        }
        pulse = BenchSpeedPulse({ serial }, config, System::nanoTime, {})
        val result = pulse.run(BenchPulseRequest(10, 100), 10..13)
        assertTrue(result.releaseLease)
        assertNull(peer.lastSpeedPacket)
    }

    @Test fun rejectedZeroIsNotRetriedWithSameSequence() {
        val clock = AtomicLong(1_000_000_000L); val peer = SimulatedFollowSerial(); peer.rejectSpeedSequence = 12
        var zeroAttempts = 0
        val serial = object : SerialIo by peer {
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                if (phase == "write" && djiSequence == 12 && fragment == 0) zeroAttempts++
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
        }
        val pulse = BenchSpeedPulse({ serial }, config, clock::get, {}, { ns -> clock.addAndGet(ns) })
        val result = pulse.run(BenchPulseRequest(10, 50), 10..13)
        assertFalse(result.releaseLease)
        assertEquals(1, zeroAttempts)
    }
    @Test fun cancelImmediatelyBeforeFirstYawOutIsClean() {
        val peer = SimulatedFollowSerial(); lateinit var pulse: BenchSpeedPulse
        val serial = object : SerialIo by peer {
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                if (phase == "write" && djiSequence == 10 && fragment == 0) pulse.cancelled.set(true)
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
        }
        pulse = BenchSpeedPulse({ serial }, config, System::nanoTime, {})
        assertTrue(pulse.run(BenchPulseRequest(10, 100), 10..13).releaseLease)
        assertNull(peer.lastSpeedPacket)
    }

    @Test fun traceForeignCanAtIdleDeadlineStillSendsExactlyOneZero() {
        val clock = AtomicLong(1_000_000_000L); val peer = SimulatedFollowSerial()
        val ticking = AtomicBoolean(false); var injected = false; var zeroStarts = 0
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase; ticking.set(phase == "idle_input")
                if (phase == "write" && fragment == 0 && djiSequence == 12) zeroStarts++
                peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun pollAvailable(timeoutNs: Long): ByteArray? {
                if (phase == "idle_input" && !injected) {
                    injected = true
                    clock.addAndGet((timeoutNs - 23).coerceAtLeast(0))
                    return "t4268554504DEE506D00B\rt4268001CA00000000000\r".toByteArray()
                }
                return peer.pollAvailable(timeoutNs)
            }
        }
        val now = { if (ticking.get()) clock.getAndIncrement() else clock.get() }
        val pulse = BenchSpeedPulse({ serial }, config, now, {}, { ns -> clock.addAndGet(ns) })
        assertTrue(pulse.run(BenchPulseRequest(100, 200), 10..13).releaseLease)
        assertTrue(injected)
        assertEquals(1, zeroStarts)
        val zero = checkNotNull(peer.lastSpeedPacket)
        assertEquals(0, zero[14].toInt()); assertEquals(0, zero[15].toInt())
    }

    @Test fun idleFaultExportsPhaseAndEscapedExceptionMessage() {
        val clock = AtomicLong(1_000_000_000L); val peer = SimulatedFollowSerial(); val trace = UsbTrace()
        val serial = object : SerialIo by peer {
            private var phase: String? = null
            override fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {
                this.phase = phase; peer.traceContext(operationId, phase, fragment, djiSequence)
            }
            override fun pollAvailable(timeoutNs: Long): ByteArray? {
                if (phase == "idle_input") throw java.io.IOException("bad \"frame\"\nnext")
                return peer.pollAvailable(timeoutNs)
            }
        }
        val pulse = BenchSpeedPulse({ serial }, config, clock::get,
            { trace.add(UsbTraceEntry(clock.get(), clock.get(), "bench", UsbTraceContext(), detail = it)) },
            { ns -> clock.addAndGet(ns) })
        assertFalse(pulse.run(BenchPulseRequest(10, 50), 10..13).releaseLease)
        val end = trace.snapshot().entries.first { it.detail?.contains("event=bench_end") == true }.detail!!
        assertTrue(end.contains("phase=idle_input error=IOException"))
        assertTrue(end.contains("message=bad \"frame\"\nnext"))
        val json = trace.snapshot().toJsonLines("elapsed_realtime_ns")
        assertTrue(json.contains("message=bad \\\"frame\\\"\\nnext"))
    }

}
