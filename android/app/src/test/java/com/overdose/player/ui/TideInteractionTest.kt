package com.overdose.player.ui

import com.overdose.player.audio.*
import org.junit.Assert.*
import org.junit.Test

class TideInteractionTest {
    @Test fun miniPlayerSeeksRelativeToDragStart() {
        assertEquals(75_000L, miniSeekPosition(45_000, 90f, 360, 120_000))
        assertEquals(15_000L, miniSeekPosition(45_000, -180f, 720, 120_000))
        assertEquals(0L, miniSeekPosition(45_000, -350f, 360, 120_000))
        assertEquals(120_000L, miniSeekPosition(45_000, 350f, 360, 120_000))
        assertEquals(45_000L, miniSeekPosition(45_000, 0f, 360, 120_000))
        assertEquals(45_000L, miniSeekPosition(45_000, 90f, 0, 120_000))
    }

    @Test fun deliberateAndFlickGestures() {
        assertTrue(shouldCollapse(.23f, 600f, 20f))
        assertTrue(shouldCollapse(.05f, 600f, 900f))
        assertFalse(shouldCollapse(.03f, 600f, 1700f))
        assertFalse(shouldCollapse(.3f, 600f, -920f))
        assertEquals(1, trackSwipe(-70f, 0f))
        assertEquals(-1, trackSwipe(24f, 1250f))
        assertEquals(0, trackSwipe(16f, 1700f))
        assertEquals(0, trackSwipe(-85f, 1100f))
    }

    @Test fun matchingAcceptsAlternateCreditsButRejectsUnrelatedResults() {
        assertTrue(matchesRelease("Midix", "HYPERPOP ATTACK", "Midix – HYPERPOP ATTACK | Риса за Творчество"))
        assertTrue(matchesRelease("MIDIX", "Твои фото", "Midix — Твои фото: рецензии и оценки | РЗТ"))
        assertTrue(matchesRelease("А feat. Б", "Ёж", "Б & А — еж | РЗТ"))
        assertTrue(matchesRelease("Big Baby Tape, kizaru", "Windows", "Big Baby Tape — Windows (ft. kizaru): рецензии и оценки | РЗТ"))
        assertFalse(matchesRelease("Big Baby Tape", "Windows", "Big Baby Tape — Windows (ft. kizaru) | РЗТ"))
        assertFalse(matchesRelease("Midix", "Твои фото", "Другой — Твои фото: рецензии и оценки"))
        assertFalse(matchesRelease("Midix", "Твои фото", "Midix — Твои фото (Remix) | РЗТ"))
        assertFalse(matchesRelease("Midix", "Твои фото", "Are you not a robot?"))
        assertEquals("tvoi-foto", releaseSlug("Твои фото"))
        assertEquals(1, artistNames("Tyler, The Creator").size)
    }

    @Test fun releaseTypesAndDates() {
        assertTrue(validType("ep", false))
        assertTrue(validType("single", true))
        assertFalse(validType("track", false))
        assertFalse(validType("album", true))
        assertEquals("2024-02-29", releaseTag("2024-02-29"))
        assertEquals("2023", releaseTag("2023-02-29"))
        assertNull(releaseTag("unknown"))
    }
}
