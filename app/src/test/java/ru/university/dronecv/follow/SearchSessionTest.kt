package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test
import java.util.concurrent.TimeUnit
import java.util.concurrent.atomic.AtomicLong

class SearchSessionTest {
    private val plane=FollowPlaneControl(-.02,0.0,0.0,-.02)
    private val profile=FollowProfile("practical2d:test","geometry","test",plane.xx,.25,19.9,10.0,.02,.04,plane)
    private val cfg=FollowTransportConfig(500_000,0x321,0x322,50,80_000_000,1_000_000_000,80_000_000)
    private fun short(p:ByteArray,offset:Int)=((p[offset].toInt() and 255) or (p[offset+1].toInt() shl 8)).toShort().toInt()

    @Test fun targetDuringTransitZeroAcknowledgedBeforeNewFollowMotion() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1) { true })
            clock.incrementAndGet()
            session.observeSearchFrame(SearchFrame(1,2,1,clock.get(),clock.get(),"geometry"))
            session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry"))
            session.runTestCycle()
            clock.addAndGet(100_000_000)
            session.observeSearchFrame(SearchFrame(1,2,2,clock.get(),clock.get(),"geometry"))
            session.runTestCycle()
            assertTrue(short(checkNotNull(serial.lastSpeedPacket),14)>0)
            clock.incrementAndGet()
            session.observeSearchYolo(SearchVisionOutcome(1,2,2,clock.get()-1,clock.get(),SearchOutcomeKind.HIT,"geometry"))
            assertEquals(Long.MAX_VALUE,session.followCaptureBarrierNs())
            val prior=serial.packets;session.runTestCycle()
            assertEquals(prior+1,serial.packets);assertEquals(0,short(checkNotNull(serial.lastSpeedPacket),14));assertEquals(0,short(checkNotNull(serial.lastSpeedPacket),18))
            val barrier=session.followCaptureBarrierNs();assertEquals(clock.get(),barrier)
            val ctx=FollowContext(2,1,5,"geometry");val start=session.start(profile,ctx)
            clock.incrementAndGet()
            session.observe(FollowObservation(ctx,start.epoch,3,clock.get(),clock.get(),true,true,true,.2,verticalError=.1),0)
            session.runTestCycle() // pose bootstrap
            val before=serial.packets
            session.runTestCycle() // same capture cannot pass bootstrap
            assertEquals(before,serial.packets)
            clock.addAndGet(100_000_000)
            session.observe(FollowObservation(ctx,start.epoch,4,clock.get(),clock.get(),true,true,true,.2,verticalError=.1),0)
            session.runTestCycle()
            assertNotEquals(0,short(checkNotNull(serial.lastSpeedPacket),14))
        } finally { session.close();session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }
    @Test fun initialHitDoesNotInventZeroAck() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1){true})
            clock.incrementAndGet();session.observeSearchFrame(SearchFrame(1,2,1,clock.get(),clock.get(),"geometry"))
            session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.HIT,"geometry"))
            assertEquals(clock.get(),session.followCaptureBarrierNs());assertEquals(0,serial.packets)
        } finally { session.close();session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }
    @Test fun stopDuringSearchFragmentLatchesFaultWithoutFurtherOut() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1){true})
            clock.incrementAndGet();session.observeSearchFrame(SearchFrame(1,2,1,clock.get(),clock.get(),"geometry"))
            session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry"));session.runTestCycle()
            val nextFragment=serial.fragments+1
            serial.onFragment={ if(it==nextFragment) session.stop() }
            clock.addAndGet(100_000_000);session.observeSearchFrame(SearchFrame(1,2,2,clock.get(),clock.get(),"geometry"));session.runTestCycle()
            assertEquals(FollowState.FAULT,session.current().state)
            val fragments=serial.fragments;session.runTestCycle();assertEquals(fragments,serial.fragments)
        } finally { session.close();runCatching { session.closeCompletion.get(2,TimeUnit.SECONDS) } }
    }
    @Test fun unconfirmedSearchAckLatchesFaultAndDoesNotResume() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1){true})
            clock.incrementAndGet();session.observeSearchFrame(SearchFrame(1,2,1,clock.get(),clock.get(),"geometry"))
            session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry"));session.runTestCycle()
            serial.replayYawInsteadOfSpeedReply=true
            clock.addAndGet(100_000_000);session.observeSearchFrame(SearchFrame(1,2,2,clock.get(),clock.get(),"geometry"));session.runTestCycle()
            assertEquals(FollowState.FAULT,session.current().state)
            val fragments=serial.fragments;session.runTestCycle();assertEquals(fragments,serial.fragments)
        } finally { session.close();runCatching { session.closeCompletion.get(2,TimeUnit.SECONDS) } }
    }
    @Test fun searchSequenceExhaustionUsesReservedZeroWithoutWrap() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val seqs=DjiSequenceAllocator(0xfffc)
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},sequences=seqs,manualCycles=true)
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1){true})
            clock.incrementAndGet();session.observeSearchFrame(SearchFrame(1,2,1,clock.get(),clock.get(),"geometry"))
            session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry"));session.runTestCycle()
            clock.addAndGet(100_000_000);session.observeSearchFrame(SearchFrame(1,2,2,clock.get(),clock.get(),"geometry"));session.runTestCycle()
            session.runTestCycle();session.runTestCycle();assertEquals(FollowState.FAULT,session.current().state)
            session.runTestCycle();val p=checkNotNull(serial.lastSpeedPacket)
            assertEquals(0xfffe,(p[8].toInt() and 255) or ((p[9].toInt() and 255) shl 8));assertEquals(0,short(p,14));assertEquals(0,short(p,18))
        } finally { session.close();runCatching { session.closeCompletion.get(2,TimeUnit.SECONDS) } }
    }

    @Test fun hitInsideReadOnlyPoseRequestFinishesReadWithoutFaultOrMotion() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1){true})
            clock.incrementAndGet();session.observeSearchFrame(SearchFrame(1,2,1,clock.get(),clock.get(),"geometry"))
            session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry"))
            serial.onFragment={ if(it==1) session.observeSearchYolo(SearchVisionOutcome(1,2,1,clock.get(),clock.get(),SearchOutcomeKind.HIT,"geometry")) }
            session.runTestCycle()
            assertNotEquals(FollowState.FAULT,session.current().state)
            assertEquals(SearchPhase.HANDOFF,session.searchStatus()!!.phase)
            assertEquals(clock.get(),session.followCaptureBarrierNs())
            assertNull(serial.lastSpeedPacket)
        } finally { session.close();session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }

    @Test fun hitInDwellAfterPriorZeroDoesNotResumeSearch() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial()
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        var seq=0L
        fun frame() { seq++;session.observeSearchFrame(SearchFrame(1,2,seq,clock.get(),clock.get(),"geometry")) }
        fun empty() { session.observeSearchYolo(SearchVisionOutcome(1,2,seq,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry")) }
        try {
            assertTrue(session.startSearch(SearchRequest(10.0,0.0),1){true})
            clock.incrementAndGet();frame();empty();session.runTestCycle()
            clock.addAndGet(100_000_000);frame();session.runTestCycle();assertNotEquals(0,short(checkNotNull(serial.lastSpeedPacket),14))
            serial.yawTenths=100
            clock.addAndGet(100_000_000);frame();session.runTestCycle();session.runTestCycle()
            assertEquals(0,short(checkNotNull(serial.lastSpeedPacket),14))
            repeat(11) { if (session.searchStatus()!!.phase != SearchPhase.DWELL) { clock.addAndGet(200_000_000);frame();empty();session.runTestCycle() } }
            assertEquals(SearchPhase.DWELL,session.searchStatus()!!.phase)
            val packets=serial.packets
            clock.incrementAndGet();frame();session.observeSearchYolo(SearchVisionOutcome(1,2,seq,clock.get(),clock.get(),SearchOutcomeKind.HIT,"geometry"))
            assertEquals(SearchPhase.HANDOFF,session.searchStatus()!!.phase)
            assertEquals(clock.get(),session.followCaptureBarrierNs())
            session.runTestCycle();assertEquals(packets,serial.packets)
        } finally { session.close();session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }

    @Test fun dwellQuietIsRecheckedAfterPoseIoBeforeCountingPoint() {
        val clock=AtomicLong(10_000_000_000L);val serial=SimulatedFollowSerial();var quiet=true
        val session=FollowSession.practical(clock::get,{serial},PracticalFollowAuthorization(profile,cfg){_,_,_->null},manualCycles=true)
        var seq=0L
        fun frame() { seq++;session.observeSearchFrame(SearchFrame(1,2,seq,clock.get(),clock.get(),"geometry")) }
        fun empty() { session.observeSearchYolo(SearchVisionOutcome(1,2,seq,clock.get(),clock.get(),SearchOutcomeKind.EMPTY,"geometry")) }
        try {
            assertTrue(session.startSearch(SearchRequest(0.0,0.0),1){quiet})
            clock.incrementAndGet();frame();empty();session.runTestCycle()
            repeat(11) { if (session.searchStatus()!!.phase != SearchPhase.DWELL) { clock.addAndGet(200_000_000);frame();empty();session.runTestCycle() } }
            assertEquals(SearchPhase.DWELL,session.searchStatus()!!.phase)
            clock.addAndGet(10_000_000);frame();empty()
            clock.addAndGet(10_000_000);frame();empty()
            clock.addAndGet(200_000_000);frame()
            val nextFragment=serial.fragments+1
            serial.onFragment={ if(it==nextFragment) quiet=false }
            session.runTestCycle()
            assertEquals(SearchPhase.INCOMPLETE,session.searchStatus()!!.phase)
            assertEquals(0,session.searchStatus()!!.pointsCompleted)
        } finally { session.close();session.closeCompletion.get(2,TimeUnit.SECONDS) }
    }

}
