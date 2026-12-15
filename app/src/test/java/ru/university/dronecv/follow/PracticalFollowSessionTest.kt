package ru.university.dronecv.follow

import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong
import org.junit.Assert.*
import org.junit.Test

class PracticalFollowSessionTest {
    @Test fun waitsForAnchorAndNewFrameThenPendingRevokesMotion() {
        val clock = AtomicLong(1_000_000_000)
        val serial = SimulatedFollowSerial()
        var reason: String? = "anchor_pending"
        val profile = FollowProfile("practical:test", "test", "recording:test", 1.0, 1.0, 1.0, 10.0, 0.01, 0.02)
        val config = FollowTransportConfig(500_000, 0x321, 0x322, 50, 80_000_000, 1_000_000_000, 80_000_000)
        val session = FollowSession.practical(clock::get, { serial }, PracticalFollowAuthorization(profile, config) { _, _, _ -> reason }, manualCycles = true)
        try {
            val context = FollowContext(1, 2, 3, "test")
            val started = session.start(profile, context)
            val capture = clock.get()
            session.observe(FollowObservation(context, started.epoch, 1, capture, capture, true, true, true, 0.5), 0)
            session.runTestCycle()
            assertEquals(0, serial.packets)
            reason = null
            session.runTestCycle()
            assertNull(serial.lastSpeedPacket)
            session.runTestCycle()
            assertNull(serial.lastSpeedPacket)
            clock.addAndGet(100_000_000)
            session.observe(FollowObservation(context, started.epoch, 2, clock.get(), capture, true, true, true, 0.5), 0)
            session.runTestCycle()
            val speed = checkNotNull(serial.lastSpeedPacket)
            assertTrue(speed[14].toInt() != 0 || speed[15].toInt() != 0)
            reason = "anchor_pending"
            session.runTestCycle(); session.runTestCycle()
            assertEquals("anchor_pending", session.practicalFailureReason())
            assertEquals(0, serial.lastSpeedPacket!![14].toInt())
            assertEquals(0, serial.lastSpeedPacket!![15].toInt())
        } finally { session.close(); session.closeCompletion.get(2, TimeUnit.SECONDS) }
    }
    private class Fixture {
        val clock = AtomicLong(1_000_000_000)
        val serial = SimulatedFollowSerial()
        var reason: String? = null
        var healthySample = 0
        val profile = FollowProfile("practical:test", "test", "recording:test", 1.0, 1.0, 1.0, 10.0, 0.01, 0.02)
        val context = FollowContext(1, 2, 3, "test")
        val config = FollowTransportConfig(500_000, 0x321, 0x322, 50, 80_000_000, 1_000_000_000, 80_000_000)
        val session = FollowSession.practical(clock::get, { serial }, PracticalFollowAuthorization(profile, config) { _, _, _ -> reason }, manualCycles = true)
        val epoch: Long
        init {
            epoch = session.start(profile, context).epoch
            session.observe(FollowObservation(context, epoch, 1, clock.get(), clock.get(), true, true, true, .5), 0)
            session.runTestCycle() // yaw bootstrap, not speed
            clock.addAndGet(100_000_000)
            session.observe(FollowObservation(context, epoch, 2, clock.get(), clock.get(), true, true, true, .5), 0)
        }
        fun close() { session.close(); runCatching { session.closeCompletion.get(2, TimeUnit.SECONDS) } }
    }
    @Test fun visualLossDoesNotOverrideImuFaultAfterFirstFragment() {
        val f = Fixture()
        try {
            val before = f.serial.fragments
            f.serial.onTrace = { phase, fragment -> if (phase == "write" && fragment == 1) {
                f.serial.onTrace = null
                f.session.invalidate(1, visualLoss = true)
                f.reason = "sample_stale"
            } }
            f.session.runTestCycle()
            assertEquals(FollowState.FAULT, f.session.current().state)
            assertEquals(before + 1, f.serial.fragments)
        } finally { f.close() }
    }
    @Test fun healthySampleUpdatesDuringFragmentsDoNotRevoke() {
        val f = Fixture()
        try {
            f.serial.onFragment = { f.healthySample++ }
            f.session.runTestCycle()
            assertTrue(f.healthySample > 0)
            assertEquals(FollowState.FOLLOW, f.session.current().state)
            assertNotNull(f.serial.lastSpeedPacket)
        } finally { f.close() }
    }
    @Test fun invalidBeforeFirstOutRejectsAndPartialOutFaults() {
        for (partial in listOf(false, true)) {
            val f = Fixture()
            try {
                val before = f.serial.fragments
                if (partial) f.serial.onFragment = { if (it == before + 1) f.reason = "sample_stale" }
                else f.serial.onTrace = { phase, fragment -> if (phase == "write" && fragment == 0) { f.serial.onTrace = null; f.reason = "sample_stale" } }
                f.session.runTestCycle()
                if (partial) assertEquals(FollowState.FAULT, f.session.current().state)
                else { assertEquals(FollowState.STOPPED, f.session.current().state); assertEquals(before, f.serial.fragments) }
                val fragments = f.serial.fragments
                f.session.runTestCycle()
                if (partial) assertEquals(fragments, f.serial.fragments)
            } finally { f.close() }
        }
    }
    @Test fun eachPracticalRevocationAfterMovementRequestsOneZero() {
        for (reason in listOf("sample_stale", "duration_limit", "travel_limit", "source_changed", "profile_changed")) {
            val f = Fixture()
            try {
                f.session.runTestCycle()
                assertNotNull(f.serial.lastSpeedPacket)
                val before = f.serial.packets
                f.reason = reason
                f.session.runTestCycle(); f.session.runTestCycle(); f.session.runTestCycle()
                assertEquals(reason, f.session.practicalFailureReason())
                assertEquals(before + 1, f.serial.packets)
                assertEquals(0, f.serial.lastSpeedPacket!![14].toInt())
                assertEquals(0, f.serial.lastSpeedPacket!![15].toInt())
            } finally { f.close() }
        }
    }
    @Test fun stopDuringBootstrapCannotSendSpeed() {
        val clock = AtomicLong(1_000_000_000)
        val serial = SimulatedFollowSerial()
        val profile = FollowProfile("practical:test", "test", "recording:test", 1.0, 1.0, 1.0, 10.0, 0.01, 0.02)
        val config = FollowTransportConfig(500_000, 0x321, 0x322, 50, 80_000_000, 1_000_000_000, 80_000_000)
        val session = FollowSession.practical(clock::get, { serial }, PracticalFollowAuthorization(profile, config) { _, _, _ -> null }, manualCycles = true)
        try {
            val context = FollowContext(1, 2, 3, "test")
            val epoch = session.start(profile, context).epoch
            session.observe(FollowObservation(context, epoch, 1, clock.get(), clock.get(), true, true, true, .5), 0)
            serial.onFragment = { if (it == 1) session.stop() }
            session.runTestCycle(); session.runTestCycle()
            assertNull(serial.lastSpeedPacket)
        } finally { session.close(); runCatching { session.closeCompletion.get(2, TimeUnit.SECONDS) } }
    }

    @Test fun stopWhileAnchorPendingNeverSendsSpeed() {
        val clock=AtomicLong(1_000_000_000); val serial=SimulatedFollowSerial()
        val profile=FollowProfile("practical:test","test","recording:test",1.0,1.0,1.0,10.0,0.01,0.02)
        val config=FollowTransportConfig(500_000,0x321,0x322,50,80_000_000,1_000_000_000,80_000_000)
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,config){ _,_,_ -> "anchor_pending" },manualCycles=true)
        try {
            val ctx=FollowContext(1,2,3,"test"); val epoch=session.start(profile,ctx).epoch
            session.observe(FollowObservation(ctx,epoch,1,clock.get(),clock.get(),true,true,true,.5),0)
            session.runTestCycle(); session.stop(); session.runTestCycle()
            assertEquals(0,serial.packets); assertNull(serial.lastSpeedPacket)
        } finally { session.close(); session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }

    @Test fun mismatchedGeometryCannotAdmitAnyPacketAndKeepsReason() {
        val clock=AtomicLong(1_000_000_000); val serial=SimulatedFollowSerial()
        val profile=FollowProfile("practical:test","1x","recording:test",1.0,1.0,1.0,10.0,0.01,0.02)
        val config=FollowTransportConfig(500_000,0x321,0x322,50,80_000_000,1_000_000_000,80_000_000)
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,config){ _,_,_ -> null },manualCycles=true)
        try {
            val ctx=FollowContext(1,2,3,"5x"); val start=session.start(profile,ctx)
            assertEquals(FollowState.STOPPED,start.state)
            assertEquals(FollowReason.CONTEXT_CHANGED,start.reason)
            session.observe(FollowObservation(ctx,start.epoch,1,clock.get(),clock.get(),true,true,true,.5),0)
            repeat(3) { session.runTestCycle() }
            assertEquals(0,serial.packets); assertEquals(0,serial.fragments)
        } finally { session.close(); session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }

}
