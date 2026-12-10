package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class FollowSessionTest {
    private val context = FollowContext(1, 2, 3, "test")
    private val profile = FollowProfile("simulation", "test", "simulation only", 1.0, 1.0, 30.0, 1000.0, .01, .02)

    @Test fun bObservationTraversesControllerAdmissionAndSlcan() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(System::nanoTime, serial)
        try {
            val start = session.start(profile, context)
            val now = System.nanoTime()
            val result = session.observe(FollowObservation(context, start.epoch, 1, now, now, true, true, true, .5), 0)
            assertEquals(FollowState.FOLLOW, result.state)
            val deadline = System.nanoTime() + 2_000_000_000L
            fun yaw(): Int = serial.lastPacket?.let { ((it[14].toInt() and 255) or (it[15].toInt() shl 8)).toShort().toInt() } ?: 0
            while ((session.acceptedExchanges() == 0L || yaw() == 0) && System.nanoTime() < deadline) Thread.sleep(5)
            assertTrue("SLCAN did not receive a packet", serial.packets > 0)
            assertTrue("Reply was not accepted", session.acceptedExchanges() > 0)
            assertNotEquals(FollowState.FAULT, session.current().state)
            val beforeStop = session.acceptedExchanges()
            session.stop()
            val end = System.nanoTime() + 1_000_000_000L
            while ((session.acceptedExchanges() <= beforeStop || yaw() != 0) && System.nanoTime() < end) Thread.sleep(5)
            assertTrue("zero request was not acknowledged", session.acceptedExchanges() > beforeStop)
            val stopped = serial.packets
            Thread.sleep(150)
            assertEquals(stopped, serial.packets)
            val last = checkNotNull(serial.lastPacket)
            assertEquals(0, last[14].toInt())
            assertEquals(0, last[15].toInt())
        } finally { session.close() }
    }

    @Test fun missingProfileAndOldLossRevisionNeverTransmit() {
        val serial = SimulatedFollowSerial()
        val session = FollowSession.simulated(System::nanoTime, serial)
        try {
            assertEquals(FollowReason.PROFILE_REQUIRED, session.start(null, context).reason)
            val start = session.start(profile, context)
            session.invalidate(1)
            val now = System.nanoTime()
            session.observe(FollowObservation(context, start.epoch, 1, now, now, true, true, true, .5), 0)
            Thread.sleep(150)
            assertEquals(0, serial.packets)
            assertEquals(FollowState.STOPPED, session.current().state)
        } finally { session.close() }
    }

    @Test fun calibrationEventsKeepObservationCommandAndReceiptTimes() {
        val clock = java.util.concurrent.atomic.AtomicLong(2_000_000_000L)
        val events = mutableListOf<String>()
        val session = FollowSession.simulated(clock::get, manualCycles = true, log = events::add)
        try {
            val start = session.start(profile, context)
            session.observe(FollowObservation(context, start.epoch, 7, clock.get(), clock.get(), true, true, true, .5), 0)
            clock.addAndGet(50_000_000L)
            session.runTestCycle()
            clock.addAndGet(1_000_000_000L)
            session.observe(FollowObservation(context, start.epoch, 8, clock.get(), clock.get(), true, true, true, .4), 0)
            session.runTestCycle()
            session.close()
            session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS)
            val observation = events.first { it.contains("event=observation") }
            assertTrue(observation.contains("sequence=7 error=0.5 error_y=null capture_ns=2000000000"))
            val command = events.first { it.contains("event=tx_commit") }
            assertTrue(command.contains("yaw_tenths="))
            assertTrue(command.contains("capture_ns=2000000000 observation_sequence=7"))
            val yaw = events.first { it.contains("event=yaw_received") }
            assertTrue(yaw.contains("received_ns=3050000000"))
            assertTrue(yaw.contains("yaw="))
        } finally { session.close() }
    }

    @Test fun planarObservationEventIncludesBothErrors() {
        val clock = java.util.concurrent.atomic.AtomicLong(2_000_000_000L)
        val events = mutableListOf<String>()
        val session = FollowSession.simulated(clock::get, manualCycles = true, log = events::add)
        try {
            val start = session.start(profile.copy(plane = FollowPlaneControl(1.0, 0.0, 0.0, 1.0)), context)
            session.observe(FollowObservation(context, start.epoch, 7, clock.get(), clock.get(),
                true, true, true, .125, verticalError = -.375), 0)
            session.close()
            session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS)
            val observation = events.single { it.contains("event=observation") }
            assertTrue(observation.contains("sequence=7 error=0.125 error_y=-0.375 capture_ns=2000000000"))
            assertTrue(observation.contains("source=2 generation=1 track=3 revision=0"))
            assertTrue(observation.length <= 512)
        } finally { session.close() }
    }

    @Test fun physicalSessionWithoutProfileNeverOpensSerial() {
        val opens = java.util.concurrent.atomic.AtomicInteger()
        val session = FollowSession.physical(System::nanoTime, serialFactory = { opens.incrementAndGet(); SimulatedFollowSerial() })
        try {
            assertEquals(FollowReason.PROFILE_REQUIRED, session.start(profile, context).reason)
            val now = System.nanoTime()
            session.observe(FollowObservation(context, 1, 1, now, now, true, true, true, .5), 0)
            Thread.sleep(100)
            assertEquals(0, opens.get())
        } finally { session.close(); session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) }
    }
    @Test fun pitchOnlyMotionReservesZeroAndLossStopsBothAxesBeforeFreshFrame() {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val serial = SimulatedFollowSerial()
        val plane = FollowPlaneControl(1.0, 0.0, 0.0, 1.0)
        val p = profile.copy(plane = plane)
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        fun pitch() = checkNotNull(serial.lastSpeedPacket).let { ((it[18].toInt() and 255) or (it[19].toInt() shl 8)).toShort().toInt() }
        try {
            val start = session.start(p, context)
            session.observe(FollowObservation(context, start.epoch, 1, clock.get(), clock.get(), true, true, true, 0.0, verticalError = 0.5), 0)
            clock.addAndGet(100_000_000)
            session.runTestCycle()
            assertNotEquals(0, pitch())
            val beforeLoss = serial.packets
            session.invalidate(1)
            session.runTestCycle()
            assertEquals(beforeLoss + 1, serial.packets)
            assertEquals(0, pitch())
            assertEquals(0, serial.lastSpeedPacket!![14].toInt())
            assertEquals(0, serial.lastSpeedPacket!![15].toInt())
            val beforeStale = serial.packets
            session.observe(FollowObservation(context, start.epoch, 2, clock.get(), clock.get(), true, true, true, 0.0, verticalError = 0.5), 0)
            session.runTestCycle()
            assertEquals(beforeStale, serial.packets)
        } finally { session.close(); session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) }
    }

    @Test fun startToStartDelaySkipsOverrunsAndNeverBursts() {
        val ms = 1_000_000L
        assertEquals(30 * ms, nextFollowDelayNs(100 * ms, 120 * ms, 50 * ms))
        assertEquals(50 * ms, nextFollowDelayNs(100 * ms, 150 * ms, 50 * ms))
        assertEquals(20 * ms, nextFollowDelayNs(100 * ms, 230 * ms, 50 * ms))
        assertEquals(50 * ms, nextFollowDelayNs(100 * ms, 99 * ms, 50 * ms))
        assertEquals(50 * ms, nextFollowDelayNs(Long.MIN_VALUE, Long.MAX_VALUE, 50 * ms))
    }

    @Test fun scheduledCyclesStartAtNextSlotAndQueueOnlyOneTask() {
        val ms = 1_000_000L
        var now = 0L
        var work = 20 * ms
        val starts = mutableListOf<Long>()
        val deadlines = mutableListOf<Long>()
        var active = true
        lateinit var timer: FollowCycleTiming
        timer = FollowCycleTiming({ now }, 50 * ms, { starts += now; now += work }, { delay ->
            if (active) deadlines += now + delay
        })
        timer.run()
        assertEquals(listOf(50 * ms), deadlines)
        now = deadlines.removeAt(0)
        work = 130 * ms
        timer.run()
        assertEquals(listOf(200 * ms), deadlines)
        now = deadlines.removeAt(0)
        work = 0
        active = false
        timer.run()
        assertTrue(deadlines.isEmpty())
        assertEquals(listOf(0L, 50 * ms, 200 * ms), starts)

        now = 0L
        work = 130 * ms
        active = true
        timer.run()
        assertEquals(listOf(150 * ms), deadlines)
    }

    @Test fun pitchOnlyPartialOutLatchesFaultAndCannotResume() {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val serial = SimulatedFollowSerial()
        serial.onFragment = { if (it == 2) throw java.io.IOException("partial pitch OUT") }
        val p = profile.copy(plane = FollowPlaneControl(1.0, 0.0, 0.0, 1.0))
        val session = FollowSession.simulated(clock::get, serial, manualCycles = true)
        try {
            val epoch = session.start(p, context).epoch
            session.observe(FollowObservation(context, epoch, 1, clock.get(), clock.get(), true, true, true, 0.0, verticalError = 0.5), 0)
            clock.addAndGet(100_000_000L)
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            val fragments = serial.fragments
            session.observe(FollowObservation(context, epoch, 2, clock.get(), clock.get(), true, true, true, 0.0, verticalError = 0.5), 0)
            assertEquals(FollowState.FAULT, session.start(p, context).state)
            session.runTestCycle()
            assertEquals(fragments, serial.fragments)
        } finally { session.close(); runCatching { session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) } }
    }

    @Test fun pitchOnlyExhaustionUsesReservedZeroAndNeverWraps() {
        val clock = java.util.concurrent.atomic.AtomicLong(1_000_000_000L)
        val serial = SimulatedFollowSerial()
        val p = profile.copy(plane = FollowPlaneControl(1.0, 0.0, 0.0, 1.0))
        val session = FollowSession.simulated(clock::get, serial, initialSequence = 0xfffe, manualCycles = true)
        try {
            val epoch = session.start(p, context).epoch
            session.observe(FollowObservation(context, epoch, 1, clock.get(), clock.get(), true, true, true, 0.0, verticalError = 0.5), 0)
            clock.addAndGet(100_000_000)
            session.runTestCycle()
            assertNotEquals(0, checkNotNull(serial.lastSpeedPacket)[18].toInt())
            session.runTestCycle()
            assertEquals(FollowState.FAULT, session.current().state)
            session.runTestCycle()
            val zero = checkNotNull(serial.lastSpeedPacket)
            assertEquals(0xffff, (zero[8].toInt() and 255) or ((zero[9].toInt() and 255) shl 8))
            assertEquals(0, zero[14].toInt()); assertEquals(0, zero[15].toInt())
            assertEquals(0, zero[18].toInt()); assertEquals(0, zero[19].toInt())
            assertEquals(2, serial.packets)
            session.runTestCycle()
            assertEquals(2, serial.packets)
        } finally { session.close(); runCatching { session.closeCompletion.get(2, java.util.concurrent.TimeUnit.SECONDS) } }
    }

}
