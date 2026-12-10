package ru.university.dronecv.weact

internal data class UsbTraceContext(
    val operationId: Long? = null,
    val phase: String? = null,
    val fragment: Int? = null,
    val djiSequence: Int? = null,
)

internal data class UsbTraceEntry(
    val startNs: Long,
    val endNs: Long,
    val kind: String,
    val context: UsbTraceContext,
    val requested: Int? = null,
    val actual: Int? = null,
    val bytes: ByteArray = byteArrayOf(),
    val truncatedBytes: Int = 0,
    val detail: String? = null,
)

internal data class UsbTraceSnapshot(val dropped: Long, val entries: List<UsbTraceEntry>)

/** Fixed memory budget; payload formatting and file I/O happen only after snapshot. */
internal class UsbTrace(private val capacity: Int = 2048, private val maxBytes: Int = 512) {
    init { require(capacity > 0 && maxBytes > 0) }
    private val entries = ArrayDeque<UsbTraceEntry>()
    private var dropped = 0L

    @Synchronized fun add(entry: UsbTraceEntry) {
        val copied = entry.bytes.copyOf(minOf(entry.bytes.size, maxBytes))
        if (entries.size == capacity) { entries.removeFirst(); dropped++ }
        entries.addLast(entry.copy(bytes = copied,
            truncatedBytes = entry.truncatedBytes + entry.bytes.size - copied.size,
            kind = entry.kind.take(64), detail = entry.detail?.take(512),
            context = entry.context.copy(phase = entry.context.phase?.take(64))))
    }

    @Synchronized fun snapshot(): UsbTraceSnapshot = UsbTraceSnapshot(dropped, entries.map {
        it.copy(bytes = it.bytes.copyOf())
    })
}

internal fun UsbTraceSnapshot.toJsonLines(clock: String = "monotonic_ns"): String = buildString {
    fun quote(value: String?): String = if (value == null) "null" else buildString {
        append('"')
        value.forEach { c -> when (c) {
            '"' -> append("\\\"")
            '\\' -> append("\\\\")
            '\n' -> append("\\n")
            '\r' -> append("\\r")
            '\t' -> append("\\t")
            else -> if (c.code < 32) append("\\u%04x".format(c.code)) else append(c)
        } }
        append('"')
    }
    append("{\"type\":\"usb_trace\",\"version\":1,\"clock\":${quote(clock)},\"dropped\":$dropped}\n")
    for (entry in entries) {
        val context = entry.context
        val hex = entry.bytes.joinToString("") { "%02x".format(it.toInt() and 0xff) }
        append("{\"start_ns\":${entry.startNs},\"end_ns\":${entry.endNs},\"kind\":${quote(entry.kind)},")
        append("\"operation_id\":${context.operationId},\"phase\":${quote(context.phase)},")
        append("\"fragment\":${context.fragment},\"dji_sequence\":${context.djiSequence},")
        append("\"requested\":${entry.requested},\"actual\":${entry.actual},\"hex\":${quote(hex)},")
        append("\"truncated_bytes\":${entry.truncatedBytes},\"detail\":${quote(entry.detail)}}\n")
    }
}
