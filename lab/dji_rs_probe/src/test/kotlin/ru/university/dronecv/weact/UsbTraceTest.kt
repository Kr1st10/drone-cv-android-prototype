package ru.university.dronecv.weact

import org.junit.Test
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue

class UsbTraceTest {
    @Test fun exportsFollowEventWithOriginalAndInsertionTimes() {
        val trace = UsbTrace()
        val max = Long.MAX_VALUE
        val detail = "time_ns=$max event=observation sequence=$max error=${-Double.MAX_VALUE} " +
            "capture_ns=$max publication_ns=$max confirmation_ns=$max source=$max " +
            "generation=$max track=$max revision=$max"
        assertTrue(detail.length > 256)
        assertTrue(detail.length <= 512)
        trace.add(UsbTraceEntry(200, 200, "follow", UsbTraceContext(), detail = detail))
        val json = trace.snapshot().toJsonLines("elapsed_realtime_ns")
        assertTrue(json.contains("\"clock\":\"elapsed_realtime_ns\""))
        assertTrue(json.contains("\"start_ns\":200"))
        assertTrue(json.contains(detail))
        assertTrue(trace.snapshot().toJsonLines().contains("\"clock\":\"monotonic_ns\""))
    }

    @Test fun boundedRingCopiesBytesAndExportsOverflowAndContext() {
        val trace = UsbTrace(capacity = 2, maxBytes = 2)
        val bytes = byteArrayOf(0, 0x7f, 0xff.toByte())
        trace.add(UsbTraceEntry(1, 2, "in", UsbTraceContext()))
        trace.add(UsbTraceEntry(3, 4, "out", UsbTraceContext(9, "ack", 2, 42), 3, 3, bytes))
        bytes[0] = 9
        trace.add(UsbTraceEntry(5, 6, "parse_error", UsbTraceContext(), detail = "bad\nline"))
        val snapshot = trace.snapshot()
        assertEquals(1L, snapshot.dropped)
        assertEquals(listOf(0.toByte(), 0x7f.toByte()), snapshot.entries.first().bytes.toList())
        assertEquals(1, snapshot.entries.first().truncatedBytes)
        val json = snapshot.toJsonLines()
        assertTrue(json.contains("\"dropped\":1"))
        assertTrue(json.contains("\"hex\":\"007f\""))
        assertTrue(json.contains("\"operation_id\":9,\"phase\":\"ack\",\"fragment\":2,\"dji_sequence\":42"))
        assertTrue(json.contains("bad\\nline"))
        snapshot.entries.first().bytes[0] = 8
        assertEquals(0, trace.snapshot().entries.first().bytes[0].toInt())
    }
}
