package ru.university.dronecv.follow

/** Orders revocation and logical TX start. The caller still owns USB and its deadline. */
internal class FollowAdmission {
    enum class Outcome { COMPLETED, REJECTED, UNCERTAIN }
    class Ticket internal constructor(val epoch: Long, val ordinal: Long)
    private var epoch = 0L
    private var ordinal = 0L
    private var enabled = false
    private var fault = false
    private var inFlight: Ticket? = null

    @Synchronized fun enable(): Long? {
        if (fault || inFlight != null || epoch == Long.MAX_VALUE) return null
        epoch++
        enabled = true
        return epoch
    }

    /** Does not cancel a TX which was already committed. */
    @Synchronized fun revoke(): Long {
        enabled = false
        if (epoch == Long.MAX_VALUE) fault = true else epoch++
        return epoch
    }

    /** Validation must use a current snapshot; it must not perform I/O or block. */
    @Synchronized fun begin(expectedEpoch: Long, valid: () -> Boolean): Ticket? {
        if (!enabled || fault || expectedEpoch != epoch || inFlight != null) return null
        if (!valid() || !enabled || fault || expectedEpoch != epoch || inFlight != null) return null
        if (ordinal == Long.MAX_VALUE) { fault = true; enabled = false; return null }
        val ticket = Ticket(epoch, ++ordinal)
        inFlight = ticket
        return ticket
    }

    /** A partial or unknown transmission permanently poisons this instance. */
    @Synchronized fun finish(ticket: Ticket, outcome: Outcome): Boolean {
        if (inFlight != ticket) return false
        inFlight = null
        if (outcome == Outcome.UNCERTAIN) { fault = true; enabled = false }
        return true
    }
}
