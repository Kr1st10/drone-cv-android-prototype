package ru.university.dronecv.follow

/** Receipt chronology only: the device response contains no sensor measurement timestamp. */
internal class FollowYawHistory(private val commandCapacity: Int = 64) {
    data class Command(val committedNs: Long, val speedTenths: Int)
    data class Sample(val receivedNs: Long, val yawDegrees: Double, val unwrappedDegrees: Double,
                      val commandsSincePreviousReceipt: List<Command>, val recentCommands: List<Command>)

    private val commands = ArrayDeque<Command>()
    private var previous: Sample? = null
    init { require(commandCapacity > 0) }

    fun command(committedNs: Long, speedTenths: Int) {
        require(committedNs > 0 && (commands.lastOrNull()?.committedNs ?: 0L) <= committedNs)
        commands.addLast(Command(committedNs, speedTenths))
        while (commands.size > commandCapacity) commands.removeFirst()
    }

    fun received(receivedNs: Long, yawDegrees: Double): Sample {
        require(receivedNs > 0 && yawDegrees.isFinite() && yawDegrees in -180.0..180.0)
        val old = previous
        require(old == null || receivedNs >= old.receivedNs)
        val delta = if (old == null) 0.0 else ((yawDegrees - old.yawDegrees + 540.0) % 360.0) - 180.0
        val sample = Sample(receivedNs, yawDegrees, (old?.unwrappedDegrees ?: yawDegrees) + delta,
            commands.filter { it.committedNs > (old?.receivedNs ?: 0L) && it.committedNs <= receivedNs },
            commands.filter { it.committedNs <= receivedNs })
        previous = sample
        return sample
    }
}
