package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class SearchControllerTest {
    private val t=10_000_000_000L
    private val plane=FollowPlaneControl(-.02,0.0,0.0,-.02)
    private val profile=FollowProfile("practical2d:test","geometry","test",plane.xx,.25,19.9,10.0,.02,.04,plane)
    private fun frame(c:SearchController,n:Long,seq:Long) = c.acceptFrame(SearchFrame(1,2,seq,n,n,"geometry"),n)
    private fun outcome(c:SearchController,n:Long,seq:Long,kind:SearchOutcomeKind) = c.acceptYolo(SearchVisionOutcome(1,2,seq,n,n,kind,"geometry"),n)

    @Test fun signedMappingAndYawUnwrapPreserveRequestedDirection() {
        val c=SearchController(SearchRequest(4.0,4.0),1,profile,t)
        frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY)
        c.pose(179.0,0.0,t+2)
        c.pose(-179.0,-1.0,t+100_000_000)
        frame(c,t+100_000_000,2)
        val command=c.step(t+100_000_000)!!
        assertTrue(command.first>0);assertTrue(command.second<0)
        assertTrue(kotlin.math.hypot(command.first.toDouble(),command.second.toDouble())<=100.0)
    }
    @Test fun validatesOrientationAndPitchExtremes() {
        try { SearchController(SearchRequest(0.0,0.0),1,profile.copy(plane=FollowPlaneControl(-.0001,0.0,0.0,-.02),gain=-.0001),t);fail() } catch (_:IllegalArgumentException) { }
        val c=SearchController(SearchRequest(0.0,60.0),1,profile,t)
        frame(c,t+1,1);c.pose(0.0,-21.0,t+2)
        assertEquals(SearchPhase.INCOMPLETE,c.status().phase);assertEquals("pitch_limit",c.status().reason)
    }
    @Test fun arrivalWaitsForZeroSettlingAndTwoFreshDistinctEmptyFrames() {
        val c=SearchController(SearchRequest(0.0,0.0),1,profile,t)
        frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+2)
        assertNull(c.step(t+3));assertTrue(c.zeroRequested);assertEquals(SearchPhase.SETTLING,c.status().phase)
        c.zeroAcknowledged(t+4);c.setQuiet(true)
        c.pose(0.0,0.0,t+100_000_000);c.pose(0.0,0.0,t+300_000_000)
        frame(c,t+300_000_000,2);outcome(c,t+300_000_000,2,SearchOutcomeKind.EMPTY)
        c.step(t+300_000_005);assertEquals(SearchPhase.DWELL,c.status().phase)
        frame(c,t+300_000_010,3);outcome(c,t+300_000_010,3,SearchOutcomeKind.EMPTY)
        outcome(c,t+300_000_010,3,SearchOutcomeKind.EMPTY)
        assertEquals(0,c.status().pointsCompleted)
        frame(c,t+300_000_020,4);outcome(c,t+300_000_020,4,SearchOutcomeKind.EMPTY)
        c.step(t+300_000_020)
        assertEquals(1,c.status().pointsCompleted);assertEquals(SearchPhase.TRANSIT,c.status().phase)
        c.pose(0.0,0.0,t+350_000_000);frame(c,t+350_000_000,5)
        val next=checkNotNull(c.step(t+350_000_000))
        assertTrue("first movement must respect 50ms acceleration budget", kotlin.math.hypot(next.first.toDouble(),next.second.toDouble())<=6.0)
    }
    @Test fun hitCancelsAndStaleOrOtherSourceCannotCancel() {
        val c=SearchController(SearchRequest(10.0,0.0),1,profile,t)
        frame(c,t+1,1);c.pose(0.0,0.0,t+2)
        c.acceptYolo(SearchVisionOutcome(2,2,2,t+3,t+3,SearchOutcomeKind.HIT,"geometry"),t+3)
        assertEquals(SearchPhase.TRANSIT,c.status().phase)
        frame(c,t+4,2);outcome(c,t+4,2,SearchOutcomeKind.HIT)
        assertEquals(SearchPhase.HANDOFF,c.status().phase);assertTrue(c.handoff);assertTrue(c.zeroRequested)
        assertNull(c.step(t+5))
    }
    @Test fun allNinePointsRequireTwoFreshEmptyResultsEach() {
        val c=SearchController(SearchRequest(0.0,0.0),1,profile,t)
        var now=t+1;var seq=1L
        fun tickFrame() { frame(c,now,seq);outcome(c,now,seq,SearchOutcomeKind.EMPTY);seq++ }
        tickFrame();c.pose(0.0,0.0,++now)
        val goals=listOf(0.0 to 0.0, -5.0 to 5.0, 0.0 to 5.0, 5.0 to 5.0,
            5.0 to 0.0, -5.0 to 0.0, -5.0 to -5.0, 0.0 to -5.0, 5.0 to -5.0)
        for ((index,goal) in goals.withIndex()) {
            now+=10_000_000;tickFrame();c.pose(goal.first,goal.second,now);assertNull(c.step(now))
            assertEquals(SearchPhase.SETTLING,c.status().phase);c.zeroAcknowledged(now);c.setQuiet(true)
            now+=100_000_000;tickFrame();c.pose(goal.first,goal.second,now)
            now+=200_000_000;tickFrame();c.pose(goal.first,goal.second,now);c.step(now)
            assertEquals(SearchPhase.DWELL,c.status().phase)
            now+=10_000_000;tickFrame();now+=10_000_000;tickFrame();c.step(now)
            assertEquals(index+1,c.status().pointsCompleted)
        }
        assertEquals(SearchPhase.COMPLETE,c.status().phase);assertEquals(18,c.status().emptyFrames)
    }

    @Test fun dwellDoesNotCountSecondFrameIfQuietOrPoseIsLost() {
        fun make(): SearchController {
            val c=SearchController(SearchRequest(0.0,0.0),1,profile,t)
            frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+2);c.step(t+3)
            c.zeroAcknowledged(t+4);c.setQuiet(true);c.pose(0.0,0.0,t+100_000_000);c.pose(0.0,0.0,t+300_000_000)
            frame(c,t+300_000_000,2);outcome(c,t+300_000_000,2,SearchOutcomeKind.EMPTY);c.step(t+300_000_005)
            frame(c,t+300_000_010,3);outcome(c,t+300_000_010,3,SearchOutcomeKind.EMPTY)
            frame(c,t+300_000_020,4);outcome(c,t+300_000_020,4,SearchOutcomeKind.EMPTY)
            return c
        }
        val quiet=make();quiet.setQuiet(false);quiet.step(t+300_000_020)
        assertEquals(SearchPhase.INCOMPLETE,quiet.status().phase);assertEquals(0,quiet.status().pointsCompleted)
        val pose=make();pose.pose(1.0,0.0,t+300_000_030);pose.step(t+300_000_030)
        assertEquals(SearchPhase.INCOMPLETE,pose.status().phase);assertEquals(0,pose.status().pointsCompleted)
    }

    @Test fun settlingRequiresCurrentAckTwoFreshPosesQuietAndMinimumTime() {
        fun make(): SearchController {
            val c=SearchController(SearchRequest(0.0,0.0),1,profile,t)
            frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+2);c.step(t+3)
            return c
        }
        val oldAck=make();oldAck.zeroAcknowledged(t+2);oldAck.setQuiet(true)
        oldAck.pose(0.0,0.0,t+100_000_000);oldAck.pose(0.0,0.0,t+300_000_000)
        frame(oldAck,t+300_000_000,2);oldAck.step(t+300_000_000)
        assertEquals(SearchPhase.SETTLING,oldAck.status().phase);assertTrue(oldAck.zeroRequested)

        val oldPose=make();oldPose.zeroAcknowledged(t+4);oldPose.setQuiet(true)
        oldPose.pose(0.0,0.0,t+10);oldPose.pose(0.0,0.0,t+600_000_000)
        frame(oldPose,t+600_000_000,2);oldPose.step(t+600_000_000)
        assertEquals(SearchPhase.SETTLING,oldPose.status().phase)

        val c=make();c.zeroAcknowledged(t+4);c.setQuiet(true)
        c.pose(0.0,0.0,t+100_000_000)
        frame(c,t+300_000_000,2);c.step(t+300_000_000)
        assertEquals(SearchPhase.SETTLING,c.status().phase)
        c.pose(0.0,0.0,t+300_000_001);c.setQuiet(false);c.step(t+300_000_001)
        assertEquals(SearchPhase.SETTLING,c.status().phase)
        c.setQuiet(true);c.step(t+300_000_002)
        assertEquals(SearchPhase.SETTLING,c.status().phase)
        c.step(t+300_000_004)
        assertEquals(SearchPhase.DWELL,c.status().phase)
    }

    @Test fun noMotionUsesItsOwnBoundaryWithTheSameSettlingChecks() {
        val c=SearchController(SearchRequest(0.0,0.0),1,profile,t)
        frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+2);c.step(t+3)
        c.beginSettlingWithoutMotion(t+4);c.setQuiet(true)
        c.pose(0.0,0.0,t+100_000_000);c.pose(0.0,0.0,t+300_000_000)
        frame(c,t+300_000_000,2);c.step(t+300_000_000)
        assertEquals(SearchPhase.SETTLING,c.status().phase)
        c.step(t+300_000_004)
        assertEquals(SearchPhase.DWELL,c.status().phase)
    }

    @Test fun settlingStillRejectsStalePoseFrameAndYolo() {
        fun make(): SearchController {
            val c=SearchController(SearchRequest(0.0,0.0),1,profile,t)
            frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+2);c.step(t+3)
            c.zeroAcknowledged(t+4);c.setQuiet(true)
            c.pose(0.0,0.0,t+10);c.pose(0.0,0.0,t+20)
            return c
        }
        val staleFrame=make();staleFrame.step(t+300_000_005)
        assertEquals("frame_stale",staleFrame.status().reason)
        val stalePose=make();frame(stalePose,t+600_000_000,2);stalePose.step(t+600_000_000)
        assertEquals("pose_stale",stalePose.status().reason)
        val staleYolo=make();frame(staleYolo,t+2_000_000_002,2);staleYolo.pose(0.0,0.0,t+2_000_000_002);staleYolo.step(t+2_000_000_002)
        assertEquals("yolo_stale",staleYolo.status().reason)
    }

    @Test fun speedGainIncreasesResponseWithinExistingSpeedAndAccelerationLimits() {
        val c=SearchController(SearchRequest(10.0,0.0),1,profile,t)
        frame(c,t+1,1);outcome(c,t+1,1,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+2)
        frame(c,t+1_000_000_000,2);outcome(c,t+1_000_000_000,2,SearchOutcomeKind.EMPTY);c.pose(0.0,0.0,t+1_000_000_000)
        val first=checkNotNull(c.step(t+1_000_000_000))
        assertTrue(kotlin.math.hypot(first.first.toDouble(),first.second.toDouble()) <= 100.0)
        c.pose(8.0,0.0,t+1_100_000_000);frame(c,t+1_100_000_000,3)
        val next=checkNotNull(c.step(t+1_100_000_000))
        assertTrue(kotlin.math.hypot((next.first-first.first).toDouble(),(next.second-first.second).toDouble()) <= 11.0)
        val near=SearchController(SearchRequest(2.0,0.0),1,profile,t)
        frame(near,t+1,1);outcome(near,t+1,1,SearchOutcomeKind.EMPTY);near.pose(0.0,0.0,t+2)
        frame(near,t+1_000_000_000,2);outcome(near,t+1_000_000_000,2,SearchOutcomeKind.EMPTY);near.pose(0.0,0.0,t+1_000_000_000)
        assertEquals(32,checkNotNull(near.step(t+1_000_000_000)).first)
        assertEquals(2.7 + 47.0/5.0 + 5.0/10.0,searchMinimumRouteSeconds(SearchRequest(3.0,4.0),19.9),1e-9)
    }

}
