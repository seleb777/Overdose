package com.overdose.player.audio

import org.junit.Assert.*
import org.junit.Test

class Uac2ProfileTest {
    // AC clock 9 -> USB input terminal 1, plus the 24-bit AS alternate setting.
    private val descriptors = """
        09 04 00 00 00 01 01 20 00
        08 24 0a 09 03 07 00 00
        11 24 02 01 01 01 00 09 02 03 00 00 00 00 00 00 00
        09 04 01 00 00 01 02 20 00
        09 04 01 02 01 01 02 20 00
        10 24 01 01 00 01 01 00 00 00 02 03 00 00 00 00
        06 24 02 01 03 18
        07 05 01 0d 20 01 01
    """.trimIndent()

    private fun bytes(s: String) = s.split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun resolvesClockAndEndpoint() {
        assertEquals(Uac2Profile(0, 9, 1, 2, 1, 288), Uac2Profile.parse(bytes(descriptors)))
    }

    @Test fun rejectsUnknownClocksFormatsAndFeedbackModes() {
        for ((key, replacement) in listOf(
            "0a 09" to "0a 08", "03 18" to "02 10", "01 0d" to "01 05",
            "01 0d" to "81 0d", "20 01 01" to "20 01 02"
        )) assertNull(Uac2Profile.parse(bytes(descriptors.replace(key, replacement))))
    }

    @Test fun rejectsTruncatedAndZeroLengthDescriptors() {
        val data = bytes(descriptors)
        for (i in data.indices) assertNull(Uac2Profile.parse(data.copyOf(i)))
        data[9] = 0
        assertNull(Uac2Profile.parse(data))
    }
}
