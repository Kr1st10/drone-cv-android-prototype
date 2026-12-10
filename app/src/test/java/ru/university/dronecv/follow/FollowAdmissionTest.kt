package ru.university.dronecv.follow

import org.junit.Assert.*
import org.junit.Test

class FollowAdmissionTest {
    @Test fun revokedBeforeCommitCannotStartEvenIfNewSessionExists() {
        val gate = FollowAdmission()
        val first = gate.enable()!!
        gate.revoke()
        val second = gate.enable()!!
        assertNull(gate.begin(first) { true })
        assertNotNull(gate.begin(second) { true })
    }

    @Test fun revokeAfterCommitKeepsSeparateOutcomeAndBlocksFurtherStarts() {
        val gate = FollowAdmission()
        val epoch = gate.enable()!!
        val ticket = gate.begin(epoch) { true }!!
        gate.revoke()
        assertNull(gate.enable())
        assertNull(gate.begin(epoch) { true })
        assertTrue(gate.finish(ticket, FollowAdmission.Outcome.UNCERTAIN))
        assertNull(gate.enable())
        assertFalse(gate.finish(ticket, FollowAdmission.Outcome.COMPLETED))
    }

    @Test fun rejectsInvalidCurrentSnapshotAndSerializesAttempts() {
        val gate = FollowAdmission()
        val epoch = gate.enable()!!
        assertNull(gate.begin(epoch) { false })
        val ticket = gate.begin(epoch) { true }!!
        assertNull(gate.begin(epoch) { true })
        assertTrue(gate.finish(ticket, FollowAdmission.Outcome.COMPLETED))
        assertNotNull(gate.begin(epoch) { true })
    }

    @Test fun revocationInsideValidationCannotCommit() {
        val gate = FollowAdmission()
        val epoch = gate.enable()!!
        assertNull(gate.begin(epoch) { gate.revoke(); true })
    }
}
