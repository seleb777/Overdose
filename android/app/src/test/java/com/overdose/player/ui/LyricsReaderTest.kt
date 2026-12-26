package com.overdose.player.ui

import com.overdose.player.audio.LyricsRepository.parseLrc
import org.junit.Assert.*
import org.junit.Test

class LyricsReaderTest {
    @Test fun exactBoundariesAndBackwardSeek() {
        val lines = parseLrc("[00:02.03]A\n[00:04.232]B\n[00:04.6]C")
        assertEquals(listOf(-1, 0, 0, 1, 2, 0, -1), listOf(2029L, 2030, 4231, 4232, 6100, 2031, 1)
            .map { activeLine(lines, it) })
        assertEquals(-1, activeLine(parseLrc("A\nB"), 10_000))
        assertEquals(-1, activeLine(emptyList(), 0))
    }

    @Test fun repeatedTimestampsAndBilingualLines() {
        val lines = parseLrc("\uFEFF[00:02.10][00:04.10]A\n[00:02.100]B\n[00:02.1]A\n[offset:+100]")
        assertEquals(listOf(2000L, 4000L), lines.map { it.timeMs })
        assertEquals(listOf("A\nB", "A"), lines.map { it.text })
        assertEquals(0L, parseLrc("[offset:300]\n[00:00.1]A").single().timeMs)
        assertEquals(1250L, parseLrc("[offset:-250]\n[00:01]A").single().timeMs)
    }

    @Test fun transitionAdaptsToCadence() {
        val lines = parseLrc("[00:01.00]A\n[00:01.4]B\n[00:01.45]C")
        assertEquals(220, lineTransitionMs(lines, 0, 1f))
        assertEquals(110, lineTransitionMs(lines, 0, 2f))
        assertEquals(65, lineTransitionMs(lines, 1, 1f))
        assertEquals(310, lineTransitionMs(lines, 2, 1f))
    }
}
