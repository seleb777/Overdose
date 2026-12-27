package com.overdose.player.audio

/** UAC2 Type I stereo PCM with a direct terminal clock and synchronous OUT.
 * Asynchronous endpoints require a feedback reader and must not use this clock. */
internal data class Uac2Profile(
    val control: Int, val clock: Int, val stream: Int, val alternate: Int,
    val endpoint: Int, val maxPacket: Int
) {
    companion object {
        fun parse(bytes: ByteArray): Uac2Profile? {
            var control = -1
            var id = -1
            var alt = 0
            var subclass = 0
            var terminal = -1
            var pcm24 = false
            val clocks = mutableSetOf<Int>()
            val inputs = mutableMapOf<Int, Int>()
            var at = 0
            while (at + 2 <= bytes.size) {
                fun b(index: Int) = bytes[at + index].toInt() and 255
                val size = b(0)
                if (size < 2 || at + size > bytes.size) return null
                when (b(1)) {
                    4 -> {
                        if (size < 9) return null
                        id = b(2)
                        alt = b(3)
                        subclass = if (b(5) == 1 && b(7) == 0x20) b(6) else 0
                        if (subclass == 1) {
                            control = id
                            inputs.clear()
                            clocks.clear()
                        }
                        terminal = -1
                        pcm24 = false
                    }
                    0x24 -> if (size >= 3) when (subclass) {
                        1 -> when (b(2)) {
                            10 -> if (size >= 8 && b(5) and 3 == 3) clocks.add(b(3))
                            2 -> if (size >= 17 && b(4) == 1 && b(5) == 1) inputs[b(3)] = b(7)
                        }
                        2 -> when (b(2)) {
                            1 -> if (size >= 16 && b(5) == 1 && b(6) and 1 == 1 && b(10) == 2)
                                terminal = b(3)
                            2 -> pcm24 = size >= 6 && b(3) == 1 && b(4) == 3 && b(5) == 24
                        }
                    }
                    5 -> if (size >= 7 && subclass == 2 && alt > 0 && pcm24 &&
                        b(2) in 1..15 && b(3) and 0x3f == 0x0d && b(6) == 1) {
                        val clock = inputs[terminal]
                        val max = b(4) or (b(5) shl 8)
                        if (clock != null && clock in clocks && max in 6..1024)
                            return Uac2Profile(control, clock, id, alt, b(2), max)
                    }
                }
                at += size
            }
            return null
        }
    }
}
