package ru.university.dronecv.follow

import java.io.IOException
import java.util.concurrent.CountDownLatch
import java.util.concurrent.TimeUnit
import java.util.concurrent.CompletableFuture
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test
import ru.university.dronecv.diagnostics.effectivePracticalFollowControl

class FollowTransportFailureTest {
    private val context = FollowContext(1, 2, 3, "test")
    private val profile = effectivePracticalFollowControl(
        FollowProfile("test", "test", "synthetic", 1.0, 1.0, 30.0, 1000.0, .01, .02), true)

    private fun start(session: FollowSession, now: Long = System.nanoTime()) {
        val started = session.start(profile, context)
        session.observe(FollowObservation(context, started.epoch, 1, now, now, true, true, true, .5), 0)
    }

    private fun waitFor(condition: () -> Boolean) {
        val end = System.nanoTime() + 2_000_000_000L
        while (!condition() && System.nanoTime() < end) Thread.sleep(2)
        assertTrue("condition timed out", condition())
    }

    private inline fun withCleanup(cleanup: () -> Unit, body: () -> Unit) {
        var primary: Throwable? = null
        try { body() } catch (error: Throwable) { primary = error; throw error }
        finally { try { cleanup() } catch (error: Throwable) {
            if (primary == null) throw error else primary.addSuppressed(error)
        } }
    }

    @Test fun visualLossAfterFirstFragmentAckCompletesPacketAndNeutralizesImmediately() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        try {
            start(session, clock.get())
            session.runTestCycle()
            clock.addAndGet(100_000_000L)
            val epoch = session.current().epoch
            session.observe(FollowObservation(context, epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            serial.onTrace = { phase, fragment ->
                if (phase == "write" && fragment == 1) {
                    serial.onTrace = null
                    session.invalidate(1, visualLoss = true)
                }
            }
            session.runTestCycle()
            assertNotEquals(FollowState.FAULT, session.current().state)
            assertEquals(3, session.acceptedExchanges())
            assertEquals(0, serial.lastSpeedPacket?.get(14)?.toInt())
            assertEquals(0, serial.lastSpeedPacket?.get(15)?.toInt())
        } finally {
            session.close()
            runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) }
        }
    }

    @Test fun hardRevocationCannotBeOverriddenByLaterVisualLoss() {
        for (stop in listOf(false, true)) {
            val clock = AtomicLong(10_000_000_000L)
            val serial = SimulatedFollowSerial()
            val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
            try {
                start(session, clock.get())
                session.runTestCycle()
                clock.addAndGet(100_000_000L)
                session.observe(FollowObservation(context, session.current().epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
                val before = serial.fragments
                serial.onTrace = { phase, fragment ->
                    if (phase == "write" && fragment == 1) {
                        serial.onTrace = null
                        if (stop) session.stop() else session.invalidate(1)
                        session.invalidate(2, visualLoss = true)
                    }
                }
                session.runTestCycle()
                assertEquals(FollowState.FAULT, session.current().state)
                assertEquals(before + 1, serial.fragments)
                session.runTestCycle()
                assertEquals(before + 1, serial.fragments)
            } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
        }
    }

    @Test fun visualLossAtFragmentBoundariesCompletesOnePacketAndOneZero() {
        for (plane in listOf(false, true)) for (boundary in 1..3) for (duringOut in listOf(false, true)) {
            val clock = AtomicLong(10_000_000_000L)
            val serial = SimulatedFollowSerial()
            val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
            val selected = if (plane) profile.copy(plane = FollowPlaneControl(profile.gain, 0.0, 0.0, 1.0)) else profile
            try {
                val epoch = session.start(selected, context).epoch
                session.observe(FollowObservation(context, epoch, 1, clock.get(), clock.get(), true, true, true, .5, verticalError = .5), 0)
                session.runTestCycle()
                clock.addAndGet(100_000_000L)
                session.observe(FollowObservation(context, epoch, 2, clock.get(), clock.get(), true, true, true, .5, verticalError = .5), 0)
                val beforePackets = serial.packets
                val beforeFragments = serial.fragments
                var fired = false
                if (duringOut) serial.onFragment = { count ->
                    if (!fired && count == beforeFragments + boundary) { fired = true; session.invalidate(1, visualLoss = true) }
                } else serial.onTrace = { phase, fragment ->
                    if (!fired && phase == "write" && fragment == boundary) { fired = true; session.invalidate(1, visualLoss = true) }
                }
                session.runTestCycle()
                assertTrue("plane=$plane boundary=$boundary duringOut=$duringOut", fired)
                assertNotEquals(FollowState.FAULT, session.current().state)
                assertEquals("plane=$plane boundary=$boundary duringOut=$duringOut", beforePackets + 2, serial.packets)
                assertEquals(0, serial.lastSpeedPacket?.get(14)?.toInt())
                assertEquals(0, serial.lastSpeedPacket?.get(15)?.toInt())
                assertEquals(0, serial.lastSpeedPacket?.get(18)?.toInt())
                assertEquals(0, serial.lastSpeedPacket?.get(19)?.toInt())
            } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
        }
    }

    @Test fun missingAckAfterVisualLossStillLatchesUncertainChannel() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        try {
            start(session, clock.get())
            session.runTestCycle()
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, session.current().epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            val before = serial.fragments
            serial.onFragment = { count -> if (count == before + 1) { session.invalidate(1, visualLoss = true); serial.dropFragmentAck = true } }
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            assertEquals(before + 1, serial.fragments)
            session.runTestCycle()
            assertEquals(before + 1, serial.fragments)
        } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
    }

    @Test fun visualLossBeforeFirstOutDoesNotSendTheRevokedPacket() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        try {
            start(session, clock.get())
            val before = serial.fragments
            serial.onTrace = { phase, fragment -> if (phase == "write" && fragment == 0) {
                serial.onTrace = null; session.invalidate(1, visualLoss = true)
            } }
            session.runTestCycle()
            assertEquals(before, serial.fragments)
            assertNotEquals(FollowState.FAULT, session.current().state)
        } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
    }

    @Test fun visualLossBlocksReacquisitionUntilZeroAckAndSetsCaptureBarrier() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        try {
            start(session, clock.get()); session.runTestCycle()
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, session.current().epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            var sawLoss = false
            var sawZero = false
            serial.onTrace = { phase, fragment ->
                if (phase == "write" && fragment == 1 && !sawLoss) {
                    sawLoss = true; session.invalidate(1, visualLoss = true)
                    assertEquals(Long.MAX_VALUE, session.followCaptureBarrierNs())
                } else if (phase == "write" && fragment == 0 && sawLoss && !sawZero) {
                    sawZero = true
                    assertEquals(Long.MAX_VALUE, session.followCaptureBarrierNs())
                    assertEquals(FollowState.STOPPED, session.start(profile, context).state)
                }
            }
            session.runTestCycle()
            assertTrue(sawLoss); assertTrue(sawZero)
            assertEquals(clock.get(), session.followCaptureBarrierNs())
        } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
    }

    @Test fun rejectedZeroAfterVisualLossKeepsFaultAndDoesNotRetry() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, initialSequence = 100, manualCycles = true)
        try {
            start(session, clock.get()); session.runTestCycle()
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, session.current().epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            serial.rejectSpeedSequence = 102
            serial.onTrace = { phase, fragment -> if (phase == "write" && fragment == 1) {
                serial.onTrace = null; session.invalidate(1, visualLoss = true)
            } }
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            val packets = serial.packets
            session.runTestCycle()
            assertEquals(packets, serial.packets)
            session.close()
            try { session.closeCompletion.get(3, TimeUnit.SECONDS); fail("Expected zero rejection") }
            catch (_: java.util.concurrent.ExecutionException) { }
        } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
    }

    @Test fun visualLossWhileAwaitingDjiReplyStillPrioritizesZero() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        try {
            start(session, clock.get()); session.runTestCycle()
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, session.current().epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            val before = serial.packets
            serial.onTrace = { phase, _ -> if (phase == "receive") {
                serial.onTrace = null; session.invalidate(1, visualLoss = true)
            } }
            session.runTestCycle()
            assertNotEquals(FollowState.FAULT, session.current().state)
            assertEquals(before + 2, serial.packets)
            assertEquals(clock.get(), session.followCaptureBarrierNs())
        } finally { session.close(); runCatching { session.closeCompletion.get(3, TimeUnit.SECONDS) } }
    }

    @Test fun stopBeforeFirstOutLeavesChannelUsable() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        serial.onTrace = { phase, fragment ->
            if (phase == "write" && fragment == 0) {
                serial.onTrace = null
                entered.countDown()
                check(release.await(2, TimeUnit.SECONDS))
            }
        }
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        withCleanup({ release.countDown(); session.close(); session.closeCompletion.get(3, TimeUnit.SECONDS) }) {
            start(session, clock.get())
            val running = CompletableFuture.runAsync { session.runTestCycle() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            session.stop()
            release.countDown()
            running.get(2, TimeUnit.SECONDS)
            session.runTestCycle()
            assertEquals(FollowState.STOPPED, session.current().state)
            assertEquals(0, serial.packets)
            assertEquals(0, serial.fragments)
            val restarted = session.start(profile, context)
            session.observe(FollowObservation(context, restarted.epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            assertEquals(1, session.acceptedExchanges())
        }
    }

    @Test fun stopBeforeNextOutStillNeutralizesPreviouslyAcceptedMotion() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withCleanup({ release.countDown(); session.close(); session.closeCompletion.get(3, TimeUnit.SECONDS) }) {
            val started = session.start(profile, context)
            session.observe(FollowObservation(context, started.epoch, 1, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            assertEquals(1, session.acceptedExchanges())
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, started.epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            assertNotEquals(0, serial.lastSpeedPacket?.get(14)?.toInt())
            clock.addAndGet(100_000_000L)
            session.observe(FollowObservation(context, started.epoch, 3, clock.get(), clock.get(), true, true, true, .5), 0)
            serial.onTrace = { phase, fragment ->
                if (phase == "write" && fragment == 0) {
                    serial.onTrace = null; entered.countDown(); check(release.await(2, TimeUnit.SECONDS))
                }
            }
            val before = serial.fragments
            val running = CompletableFuture.runAsync { session.runTestCycle() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            session.stop()
            release.countDown()
            running.get(2, TimeUnit.SECONDS)
            assertEquals(before, serial.fragments)
            assertEquals(FollowState.STOPPED, session.current().state)
            session.runTestCycle()
            assertEquals(3, session.acceptedExchanges())
            assertEquals(0, serial.lastSpeedPacket?.get(14)?.toInt())
            assertEquals(0, serial.lastSpeedPacket?.get(15)?.toInt())
            session.observe(FollowObservation(context, started.epoch, 4, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            assertEquals(FollowState.STOPPED, session.current().state)
            assertEquals(3, session.acceptedExchanges())
            val restarted = session.start(profile, context)
            assertNotEquals(started.epoch, restarted.epoch)
            session.observe(FollowObservation(context, restarted.epoch, 5, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            assertEquals(4, session.acceptedExchanges())
        }
    }

    @Test fun clockJumpDuringFirstOutExpiresAckDeadlineAndPoisonsChannel() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        serial.onFragment = { if (it == 1) clock.addAndGet(200_000_001L) }
        withCleanup({ session.close() }) {
            start(session, clock.get())
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            assertEquals(1, serial.fragments)
            val closesBefore = serial.commands.count { it == "C" }
            session.close()
            try { session.closeCompletion.get(3, TimeUnit.SECONDS); fail("Expected ACK timeout") }
            catch (error: java.util.concurrent.ExecutionException) {
                val cause = error.cause
                assertTrue(cause is ru.university.dronecv.weact.SlcanCanTransmitUnconfirmed)
                assertTrue(cause?.cause is ru.university.dronecv.weact.SlcanAckTimeout)
            }
            assertEquals(closesBefore, serial.commands.count { it == "C" })
        }
    }

    @Test fun missingFragmentAckLatchesFaultAndForbidsCloseCommand() {
        val serial = SimulatedFollowSerial()
        serial.dropFragmentAck = true
        val session = FollowSession.simulated(System::nanoTime, serial, manualCycles = true)
        start(session)
        session.runTestCycle()
        assertEquals(FollowState.FAULT, session.current().state)
        val fragments = serial.fragments
        assertEquals(1, fragments)
        assertEquals(FollowState.FAULT, session.invalidate(1).state)
        assertEquals(FollowState.FAULT, session.start(profile.copy(id = "replacement"), context).state)
        assertEquals(FollowState.FAULT, session.stop().state)
        session.runTestCycle()
        assertEquals(fragments, serial.fragments)
        val closesBefore = serial.commands.count { it == "C" }
        session.close()
        try { session.closeCompletion.get(3, TimeUnit.SECONDS); fail("Expected unconfirmed ACK") }
        catch (error: java.util.concurrent.ExecutionException) {
            assertTrue(error.cause is ru.university.dronecv.weact.SlcanCanTransmitUnconfirmed)
        }
        assertEquals(closesBefore, serial.commands.count { it == "C" })
    }

    @Test fun stopWhileFullySentYawAwaitsReplyCompletesThenRequestsZero() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withCleanup({ release.countDown(); session.close(); session.closeCompletion.get(3, TimeUnit.SECONDS) }) {
            val started = session.start(profile, context)
            session.observe(FollowObservation(context, started.epoch, 1, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            clock.addAndGet(1_000_000_000L)
            session.observe(FollowObservation(context, started.epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            serial.onTrace = { phase, _ ->
                if (phase == "receive" && serial.lastPacket?.get(13)?.toInt() == 2) {
                    serial.onTrace = null
                    entered.countDown()
                    check(release.await(2, TimeUnit.SECONDS))
                }
            }
            val running = CompletableFuture.runAsync { session.runTestCycle() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            assertEquals(2, serial.lastPacket?.get(13)?.toInt())
            session.stop()
            release.countDown()
            running.get(2, TimeUnit.SECONDS)
            assertEquals(FollowState.STOPPED, session.current().state)
            val before = session.acceptedExchanges()
            session.runTestCycle()
            assertEquals(before + 1, session.acceptedExchanges())
            assertEquals(0, serial.lastSpeedPacket?.get(14)?.toInt())
        }
    }

    @Test fun lateYawReplyCannotConfirmFollowingNeutral() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        withCleanup({ release.countDown(); session.close() }) {
            val started = session.start(profile, context)
            session.observe(FollowObservation(context, started.epoch, 1, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle()
            clock.addAndGet(1_000_000_000L)
            session.observe(FollowObservation(context, started.epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
            serial.onTrace = { phase, _ ->
                if (phase == "receive" && serial.lastPacket?.get(13)?.toInt() == 2) {
                    serial.onTrace = null; entered.countDown(); check(release.await(2, TimeUnit.SECONDS))
                }
            }
            val running = CompletableFuture.runAsync { session.runTestCycle() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            session.stop()
            release.countDown()
            running.get(2, TimeUnit.SECONDS)
            val before = session.acceptedExchanges()
            serial.replayYawInsteadOfSpeedReply = true
            session.runTestCycle()
            assertEquals(before, session.acceptedExchanges())
            assertEquals(FollowState.FAULT, session.current().state)
            assertEquals(FollowState.FAULT, session.start(profile, context).state)
            val closeCommands = serial.commands.count { it == "C" }
            session.close()
            try { session.closeCompletion.get(3, TimeUnit.SECONDS); fail("Expected missing neutral reply") }
            catch (error: java.util.concurrent.ExecutionException) {
                assertTrue(error.cause is java.net.SocketTimeoutException)
            }
            assertEquals(closeCommands, serial.commands.count { it == "C" })
        }
    }

    @Test fun stopDuringFirstOutPreventsNextFragmentAndLatchesFault() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val entered = CountDownLatch(1)
        val release = CountDownLatch(1)
        serial.onFragment = { if (it == 1) { entered.countDown(); release.await(2, TimeUnit.SECONDS) } }
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        withCleanup({
            release.countDown()
            val closeCommands = serial.commands.count { it == "C" }
            session.close()
            try { session.closeCompletion.get(3, TimeUnit.SECONDS); fail("Expected partial transmission failure") }
            catch (error: java.util.concurrent.ExecutionException) {
                val cause = error.cause
                assertTrue(cause is ru.university.dronecv.weact.SlcanCanTransmitUnconfirmed)
                assertTrue(cause?.cause is java.io.InterruptedIOException)
            }
            assertEquals(closeCommands, serial.commands.count { it == "C" })
        }) {
            start(session, clock.get())
            val running = CompletableFuture.runAsync { session.runTestCycle() }
            assertTrue(entered.await(2, TimeUnit.SECONDS))
            session.stop()
            release.countDown()
            running.get(2, TimeUnit.SECONDS)
            session.runTestCycle()
            waitFor { session.current().state == FollowState.FAULT }
            assertEquals(1, serial.fragments)
            assertEquals(FollowState.FAULT, session.start(profile, context).state)
        }
    }

    @Test fun partialWriteFaultCannotBeClearedByNewObservationOrStart() {
        val serial = SimulatedFollowSerial()
        serial.onFragment = { if (it == 2) throw IOException("partial fake OUT") }
        val session = FollowSession.simulated(System::nanoTime, serial)
        try {
            start(session)
            waitFor { session.current().state == FollowState.FAULT }
            val fragments = serial.fragments
            val now = System.nanoTime()
            session.observe(FollowObservation(context, 1, 2, now, now, true, true, true, .2), 0)
            assertEquals(FollowState.FAULT, session.start(profile, context).state)
            Thread.sleep(80)
            assertEquals(fragments, serial.fragments)
        } finally { session.close() }
    }

    @Test fun sequenceExhaustionLatchesFaultInsteadOfWrapping() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, initialSequence = 0xffff, manualCycles = true)
        try {
            start(session, clock.get())
            clock.addAndGet(100_000_000L)
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            assertEquals(0, serial.packets)
            assertEquals(FollowState.FAULT, session.start(profile, context).state)
        } finally { session.close() }
    }
    @Test fun exhaustionPreservesReservedZeroForAcceptedMotion() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(clock::get, serial, initialSequence = 0xfffe, manualCycles = true)
        try {
            start(session, clock.get())
            clock.addAndGet(100_000_000L)
            session.runTestCycle()
            assertEquals(1, serial.packets)
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            session.runTestCycle()
            assertEquals(2, serial.packets)
            val packet = checkNotNull(serial.lastSpeedPacket)
            assertEquals(0xffff, (packet[8].toInt() and 255) or ((packet[9].toInt() and 255) shl 8))
            assertEquals(0, packet[14].toInt())
            assertEquals(0, packet[15].toInt())
        } finally { session.close() }
    }

    @Test fun sessionsAndOtherOperationsShareAllocatorWithoutUsingStopReserve() {
        val clock = AtomicLong(10_000_000_000L)
        val sequences = DjiSequenceAllocator(100)
        val read = checkNotNull(SdkSequencePlan.reserve(sequences, SdkSequenceOperation.READ))
        val turn = checkNotNull(SdkSequencePlan.reserve(sequences, SdkSequenceOperation.TURN))
        assertEquals(100, read.before)
        assertEquals(listOf(101, 102, 103, 104), listOf(turn.before, turn.after, turn.position, turn.recovery))
        val firstSerial = SimulatedFollowSerial()
        val first = FollowSession.simulated(clock::get, firstSerial, manualCycles = true, sequences = sequences)
        try {
            start(first, clock.get())
            clock.addAndGet(100_000_000L)
            first.runTestCycle()
            assertEquals(105, packetSequence(checkNotNull(firstSerial.lastSpeedPacket)))
            first.runTestCycle()
            assertEquals(107, packetSequence(checkNotNull(firstSerial.lastSpeedPacket)))
            first.stop()
            first.runTestCycle()
            assertEquals(106, packetSequence(checkNotNull(firstSerial.lastSpeedPacket)))
        } finally { first.close() }
        val secondSerial = SimulatedFollowSerial()
        val second = FollowSession.simulated(clock::get, secondSerial, manualCycles = true, sequences = sequences)
        try {
            start(second, clock.get())
            clock.addAndGet(100_000_000L)
            second.runTestCycle()
            assertEquals(108, packetSequence(checkNotNull(secondSerial.lastSpeedPacket)))
            second.stop()
            second.runTestCycle()
            assertEquals(109, packetSequence(checkNotNull(secondSerial.lastSpeedPacket)))
            val center = checkNotNull(SdkSequencePlan.reserve(sequences, SdkSequenceOperation.CENTER))
            assertEquals(listOf(110, 111, 112, 113, 116),
                listOf(center.before, center.after, center.settled, center.position, center.recovery))
        } finally { second.close() }
    }

    private fun packetSequence(packet: ByteArray): Int =
        (packet[8].toInt() and 255) or ((packet[9].toInt() and 255) shl 8)

    @Test fun reservedZeroNeverUsesAnUncertainChannel() {
        val clock = AtomicLong(10_000_000_000L)
        val serial = SimulatedFollowSerial()
        serial.onFragment = { if (it == 2) throw IOException("partial OUT") }
        val session = FollowSession.simulated(clock::get, serial, initialSequence = 0xfffe, manualCycles = true)
        start(session, clock.get())
        clock.addAndGet(100_000_000L)
        session.runTestCycle()
        assertEquals(FollowState.FAULT, session.current().state)
        val fragments = serial.fragments
        session.stop()
        assertEquals(FollowState.FAULT, session.current().state)
        session.invalidate(1)
        assertEquals(FollowState.FAULT, session.current().state)
        session.close()
        try { session.closeCompletion.get(2, TimeUnit.SECONDS) } catch (_: java.util.concurrent.ExecutionException) { }
        assertEquals(fragments, serial.fragments)
    }

}
