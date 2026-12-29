package com.overdose.player.ui

import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import kotlin.math.abs

class EqualizerCurveTest {
    @Test fun clampsAtEdges() {
        assertEquals(12f, gainAt(-10f, 100f))
        assertEquals(-12f, gainAt(250f, 100f))
    }

    @Test fun matchesEachDbAcrossDensities() {
        for (height in listOf(112f, 168f, 269f, 448f)) {
            for (db in -12..12) {
                assertEquals(db.toFloat(), gainAt((12 - db) * height / 24, height))
            }
        }
    }

    @Test fun logFrequencyMappingRoundTrips() {
        val width = 1000f
        assertEquals(0f, freqToX(20f, width), 0.5f)
        assertEquals(width, freqToX(20_000f, width), 0.5f)
        for (hz in floatArrayOf(32f, 100f, 1000f, 4000f, 16_000f)) {
            val back = xToFreq(freqToX(hz, width), width)
            assertTrue("Expected ~$hz Hz, got $back Hz", abs(back - hz) <= hz * 0.05f + 1f)
        }
    }
}
