package com.overdose.player.audio

import org.junit.Assert.*
import org.junit.Test
import kotlin.math.abs

class PeqModelsTest {
    @Test fun parsesStandardAutoEqParametricTxt() {
        val txt = """
            Preamp: -6.2 dB
            Filter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71
            Filter 2: ON PK Fc 210 Hz Gain -2.4 dB Q 1.80
            Filter 3: OFF PK Fc 1000 Hz Gain 4.0 dB Q 1.00
            Filter 4: ON HSC Fc 10000 Hz Gain -1.8 dB Q 0.70
        """.trimIndent()

        val profile = AutoEqParser.parse(txt, "Sennheiser HD 650")
        assertNotNull(profile)
        profile!!
        assertEquals("Sennheiser HD 650", profile.name)
        assertEquals(-6.2f, profile.preampDb, 0.01f)
        assertEquals(PEQ_BAND_COUNT, profile.bands.size)

        assertEquals(PeqFilterKind.LOW_SHELF, profile.bands[0].kind)
        assertEquals(105f, profile.bands[0].freqHz, 0.01f)
        assertEquals(5.5f, profile.bands[0].gainDb, 0.01f)
        assertEquals(0.71f, profile.bands[0].q, 0.01f)
        assertTrue(profile.bands[0].enabled)

        assertEquals(PeqFilterKind.PEAKING, profile.bands[1].kind)
        assertEquals(-2.4f, profile.bands[1].gainDb, 0.01f)

        assertFalse(profile.bands[2].enabled)

        assertEquals(PeqFilterKind.HIGH_SHELF, profile.bands[3].kind)
        assertEquals(10000f, profile.bands[3].freqHz, 0.01f)
        assertEquals(-1.8f, profile.bands[3].gainDb, 0.01f)
    }

    @Test fun computesAutoPreampWhenMissingFromAutoEq() {
        val txt = "Filter 1: ON PK Fc 1000 Hz Gain 6.0 dB Q 1.41"
        val profile = AutoEqParser.parse(txt)
        assertNotNull(profile)
        assertEquals(-6.0f, profile!!.preampDb, 0.01f)
    }

    @Test fun rejectsGarbageInput() {
        assertNull(AutoEqParser.parse("not a valid profile\njust random text"))
    }

    @Test fun biquadMagnitudeMatchesExpectedShelvesAndPeaks() {
        val lowShelf = listOf(PeqBand(PeqFilterKind.LOW_SHELF, 150f, 6f, 0.7071f))
        assertTrue(abs(PeqResponse.magnitudeDb(lowShelf, 25.0) - 6.0) < 0.2)
        assertTrue(abs(PeqResponse.magnitudeDb(lowShelf, 150.0) - 3.0) < 0.1)
        assertTrue(abs(PeqResponse.magnitudeDb(lowShelf, 8000.0)) < 0.05)

        val highShelf = listOf(PeqBand(PeqFilterKind.HIGH_SHELF, 5000f, -6f, 0.7071f))
        assertTrue(abs(PeqResponse.magnitudeDb(highShelf, 200.0)) < 0.05)
        assertTrue(abs(PeqResponse.magnitudeDb(highShelf, 5000.0) + 3.0) < 0.1)
        assertTrue(abs(PeqResponse.magnitudeDb(highShelf, 18000.0) + 6.0) < 0.25)

        val peak = listOf(PeqBand(PeqFilterKind.PEAKING, 1000f, 8f, 4.0f))
        assertTrue(abs(PeqResponse.magnitudeDb(peak, 1000.0) - 8.0) < 0.05)
        assertTrue(abs(PeqResponse.magnitudeDb(peak, 4000.0)) < 0.2)
    }

    @Test fun exportRoundTripsThroughAutoEqParser() {
        val original = PeqProfile(
            name = "Sennheiser HD 650",
            preampDb = -5.5f,
            bands = padPeqBands(
                listOf(
                    PeqBand(PeqFilterKind.LOW_SHELF, 105f, 5.5f, 0.71f, true),
                    PeqBand(PeqFilterKind.PEAKING, 250f, -2.0f, 1.80f, true),
                    PeqBand(PeqFilterKind.HIGH_SHELF, 10000f, 1.5f, 0.70f, false)
                )
            )
        )
        val exported = AutoEqParser.export(original)
        val reparsed = AutoEqParser.parse(exported, original.name)
        assertNotNull(reparsed)
        reparsed!!
        assertEquals(original.preampDb, reparsed.preampDb, 0.05f)
        assertEquals(PeqFilterKind.LOW_SHELF, reparsed.bands[0].kind)
        assertEquals(105f, reparsed.bands[0].freqHz, 0.1f)
        assertEquals(5.5f, reparsed.bands[0].gainDb, 0.05f)
        assertEquals(PeqFilterKind.PEAKING, reparsed.bands[1].kind)
        assertEquals(-2.0f, reparsed.bands[1].gainDb, 0.05f)
        assertEquals(PeqFilterKind.HIGH_SHELF, reparsed.bands[2].kind)
        assertFalse(reparsed.bands[2].enabled)
    }

    @Test fun hiResDetectionAndAudioSpecFormatting() {
        assertTrue(isHiResAudio("FLAC", 96_000, 24))
        assertTrue(isHiResAudio("FLAC", 48_000, 24))
        assertTrue(isHiResAudio("WAV", 88_200, 16))
        assertFalse(isHiResAudio("FLAC", 44_100, 16))
        assertFalse(isHiResAudio("OPUS", 48_000, 0))
        assertFalse(isHiResAudio("MP3", 48_000, 24))

        assertEquals(
            "FLAC · 24 бит / 96 кГц · 2840 кбит/с",
            formatAudioSpec("flac", 96_000, 24, 2840)
        )
        assertEquals(
            "OPUS · 48 кГц · 160 кбит/с",
            formatAudioSpec("opus", 48_000, 0, 160)
        )
    }
}
