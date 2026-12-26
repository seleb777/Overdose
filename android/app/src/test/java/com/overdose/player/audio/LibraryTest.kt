package com.overdose.player.audio

import org.junit.Assert.*
import org.junit.Test

class LibraryTest {
    @Test fun manualQueueWraps() {
        val queue = listOf("a", "b", "c")
        assertEquals("a", queue.adjacent("c", 1, true))
        assertEquals("c", queue.adjacent("a", -1, true))
    }

    @Test fun autoAdvanceStopsAtEnd() {
        assertNull(listOf(1).adjacent(1, 1, false))
        assertEquals(2, listOf(1, 2).adjacent(1, 1, false))
        assertNull(emptyList<Int>().adjacent(1, 1, true))
        assertNull(listOf(2).adjacent(1, 1, true))
    }

    @Test fun playlistOrderAndRemoval() {
        val original = listOf("a", "b")
        assertEquals(listOf("b", "a"), original.toggle("a").toggle("a"))
        assertEquals(listOf("a", "b"), original)
    }

    @Test fun memoryCheckDistinguishesModelFromDsp() {
        val threeGiB = 3L shl 30
        assertTrue(separationBudget(45000, 44100, true) > threeGiB)
        assertTrue(separationBudget(45000, 44100, false) < threeGiB)
        assertTrue(separationBudget(3600000, 96000, false) > threeGiB)
        assertTrue(separationBudget(Long.MAX_VALUE, Int.MAX_VALUE, true) > 0L)
    }

    @Test fun timeFormats() {
        assertEquals("0:00", formatTimeMs(-1000))
        assertEquals("61:01", formatTimeMs(3661999))
    }

    @Test fun lyricsOrderedAndScaled() {
        val lines = LyricsRepository.parseLrc("[ar:Artist]\n[00:04.029]four\n[00:01.9]one\n[00:03.02]three")
        assertEquals(listOf(1900L, 3020L, 4029L), lines.map { it.timeMs })
    }

    @Test fun unsyncedLyricsHaveNoSeek() {
        assertEquals(listOf(LyricLine(-1, "Строка")), LyricsRepository.parseLrc("  Строка\n"))
    }
}
