package ru.university.dronecv.weact

/** The caller owns the port. Null means a read deadline expired; disconnect is an IOException. */
internal interface SerialIo : AutoCloseable {
    fun read(timeoutNs: Long): ByteArray?
    /** Bounded probe for input already queued by the serial backend. */
    fun pollAvailable(timeoutNs: Long): ByteArray? = read(minOf(timeoutNs, 1))
    fun write(bytes: ByteArray, timeoutNs: Long)
    fun traceContext(operationId: Long?, phase: String?, fragment: Int?, djiSequence: Int?) {}
    fun traceEvent(kind: String, detail: String? = null) {}
}
