package ru.university.dronecv.diagnostics

import org.junit.Assert.*
import org.junit.Test

class SearchQuietWindowTest {
    @Test fun `quiet requires continuous fresh accurate samples`() {
        val window = SearchQuietWindow(listOf(0.1, 0.2, 0.3), 0.001)
        for (i in 0..15) window.add(1_000_000_000L + i * 20_000_000L, 0.101, 0.2, 0.3, 3)
        assertTrue(window.isQuiet(1_300_000_000L))
        assertFalse(window.isQuiet(1_410_000_001L))
        window.add(1_320_000_000L, Double.NaN, 0.2, 0.3, 3)
        assertFalse(window.isQuiet(1_320_000_000L))
    }
    @Test fun `motion noise and gaps cannot prove quiet`() {
        val moving = SearchQuietWindow(listOf(0.0, 0.0, 0.0), 0.001)
        for (i in 0..15) moving.add(1_000_000_000L + i * 20_000_000L, 0.01, 0.0, 0.0, 3)
        assertFalse(moving.isQuiet(1_300_000_000L))
        val gap = SearchQuietWindow(listOf(0.0, 0.0, 0.0), 0.001)
        gap.add(1_000_000_000L, 0.0, 0.0, 0.0, 3)
        gap.add(1_300_000_000L, 0.0, 0.0, 0.0, 3)
        assertFalse(gap.isQuiet(1_300_000_000L))
    }
}
