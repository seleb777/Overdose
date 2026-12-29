package com.overdose.player.audio

import org.junit.Assert.*
import org.junit.Test
import java.nio.ByteBuffer
import java.nio.ByteOrder

class Uac2ProfileTest {
    // AC clock 9 -> USB input terminal 1, plus the 24-bit Sync AS alternate setting (CX31993 style).
    private val syncDescriptors = """
        09 04 00 00 00 01 01 20 00
        08 24 0a 09 03 07 00 00
        11 24 02 01 01 01 00 09 02 03 00 00 00 00 00 00 00
        09 04 01 00 00 01 02 20 00
        09 04 01 02 01 01 02 20 00
        10 24 01 01 00 01 01 00 00 00 02 03 00 00 00 00
        06 24 02 01 03 18
        07 05 01 0d 20 01 01
    """.trimIndent()

    // XMOS/FiiO/Topping style: Clock Source 41 -> Clock Selector 40 -> Input Terminal 1,
    // Alt 1 = 16-bit Async, Alt 2 = 32-bit Async with explicit feedback IN 0x81 (bmAttributes 0x11).
    private val asyncClockSelectorDescriptors = """
        09 04 00 00 00 01 01 20 00
        08 24 0a 29 03 07 00 00
        07 24 0b 28 01 29 00
        11 24 02 01 01 01 00 28 02 03 00 00 00 00 00 00 00
        09 04 01 00 00 01 02 20 00
        09 04 01 01 02 01 02 20 00
        10 24 01 01 00 01 01 00 00 00 02 03 00 00 00 00
        06 24 02 01 02 10
        07 05 01 05 c4 00 01
        07 05 81 11 04 00 04
        09 04 01 02 02 01 02 20 00
        10 24 01 01 00 01 01 00 00 00 02 03 00 00 00 00
        06 24 02 01 04 20
        07 05 01 05 88 01 01
        07 05 81 11 04 00 04
    """.trimIndent()

    private fun bytes(s: String) = s.split(Regex("\\s+")).map { it.toInt(16).toByte() }.toByteArray()

    @Test fun resolvesSyncClockAndEndpoint() {
        assertEquals(
            Uac2Profile(
                control = 0,
                clock = 9,
                clockProgrammable = true,
                stream = 1,
                alternate = 2,
                endpoint = 1,
                maxPacket = 288,
                interval = 1,
                pcmFormat = Uac2PcmFormat.PCM24_3,
                syncMode = Uac2SyncMode.SYNC
            ),
            Uac2Profile.parse(bytes(syncDescriptors))
        )
    }

    @Test fun resolvesAsyncWithClockSelectorAndPrefers32Bit() {
        assertEquals(
            Uac2Profile(
                control = 0,
                clock = 41,
                clockProgrammable = true,
                stream = 1,
                alternate = 2,
                endpoint = 1,
                maxPacket = 392,
                interval = 1,
                pcmFormat = Uac2PcmFormat.PCM32,
                syncMode = Uac2SyncMode.ASYNC,
                feedbackEndpoint = 0x81,
                feedbackMaxPacket = 4,
                feedbackInterval = 4
            ),
            Uac2Profile.parse(bytes(asyncClockSelectorDescriptors))
        )
    }

    @Test fun supportsPcm16And24In32AndInterval2() {
        val pcm16 = Uac2Profile.parse(bytes(syncDescriptors.replace("03 18", "02 10")))
        assertEquals(Uac2PcmFormat.PCM16, pcm16?.pcmFormat)

        val pcm24in32 = Uac2Profile.parse(bytes(syncDescriptors.replace("03 18", "04 18")))
        assertEquals(Uac2PcmFormat.PCM24_4, pcm24in32?.pcmFormat)

        val interval2 = Uac2Profile.parse(bytes(syncDescriptors.replace("20 01 01", "20 01 02")))
        assertEquals(2, interval2?.interval)
    }

    @Test fun rejectsUnknownClocksInvalidFormatsAndAsyncWithoutFeedback() {
        for ((key, replacement) in listOf(
            "0a 09" to "0a 08",       // missing clock ID
            "03 18" to "03 10",       // invalid subslot/bits mismatch
            "01 0d" to "01 05",       // Async OUT without feedback IN endpoint
            "01 0d" to "81 0d",       // IN endpoint instead of OUT
            "20 01 01" to "20 01 05"  // unsupported bInterval > 4
        )) assertNull("Expected null for $key -> $replacement",
            Uac2Profile.parse(bytes(syncDescriptors.replace(key, replacement))))
    }

    @Test fun rejectsTruncatedAndZeroLengthDescriptors() {
        val data = bytes(syncDescriptors)
        for (i in data.indices) assertNull(Uac2Profile.parse(data.copyOf(i)))
        data[9] = 0
        assertNull(Uac2Profile.parse(data))
    }

    @Test fun parsesSampleRateRangesAndPicksBestRate() {
        // 3 discrete rates: 48000, 96000, 192000
        val bb = ByteBuffer.allocate(2 + 3 * 12).order(ByteOrder.LITTLE_ENDIAN)
        bb.putShort(3)
        for (r in listOf(48_000, 96_000, 192_000)) {
            bb.putInt(r).putInt(r).putInt(0)
        }
        val rates = UsbDac.parseSampleRateRanges(bb.array())
        assertEquals(listOf(48_000, 96_000, 192_000), rates)

        val profile = Uac2Profile.parse(bytes(asyncClockSelectorDescriptors))!!
        assertEquals(48_000, UsbDac.pickBestRate(48_000, rates, profile))
        assertEquals(48_000, UsbDac.pickBestRate(44_100, rates, profile))
        assertEquals(192_000, UsbDac.pickBestRate(384_000, rates, profile))

        // Prefer exact integer multiple (44.1k -> 88.2k when 44.1k absent)
        assertEquals(88_200, UsbDac.pickBestRate(44_100, listOf(48_000, 88_200, 96_000), profile))
    }
}
