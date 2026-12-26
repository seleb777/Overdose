package com.overdose.player.ui

import org.junit.Assert.assertEquals
import org.junit.Test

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
}
