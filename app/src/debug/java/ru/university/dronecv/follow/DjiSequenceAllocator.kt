package ru.university.dronecv.follow

/** Process-lifetime allocation; reserved numbers are never returned, even after cancellation. */
internal class DjiSequenceAllocator(start: Int = 0, private val endInclusive: Int = 0xffff) {
    private var next = start
    init { require(start in 0..0x10000 && endInclusive in 0..0xffff && start <= endInclusive + 1) }

    @Synchronized fun reserve(count: Int): IntRange? {
        require(count > 0)
        if (count > endInclusive + 1 - next) return null
        val first = next
        next += count
        return first until next
    }
}

internal val processDjiSequenceAllocator = DjiSequenceAllocator()

internal enum class SdkSequenceOperation(val count: Int) { READ(1), TURN(4), CENTER(7) }

/** A complete reservation includes every sample, position and possible recovery request. */
internal class SdkSequencePlan private constructor(val operation: SdkSequenceOperation, val before: Int) {
    val after: Int get() { check(operation != SdkSequenceOperation.READ); return before + 1 }
    val settled: Int get() { check(operation == SdkSequenceOperation.CENTER); return before + 2 }
    val position: Int get() { check(operation != SdkSequenceOperation.READ); return before + if (operation == SdkSequenceOperation.TURN) 2 else 3 }
    val recovery: Int get() { check(operation != SdkSequenceOperation.READ); return before + if (operation == SdkSequenceOperation.TURN) 3 else 6 }

    companion object {
        fun reserve(allocator: DjiSequenceAllocator, operation: SdkSequenceOperation): SdkSequencePlan? =
            allocator.reserve(operation.count)?.let { SdkSequencePlan(operation, it.first) }
    }
}
