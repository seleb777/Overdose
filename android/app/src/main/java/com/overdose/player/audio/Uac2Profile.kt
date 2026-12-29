package com.overdose.player.audio

internal enum class Uac2PcmFormat(
    val nativeCode: Int,
    val bitDepth: Int,
    val subslotBytes: Int
) {
    PCM16(0, 16, 2),
    PCM24_3(1, 24, 3),
    PCM24_4(2, 24, 4),
    PCM32(3, 32, 4);

    val frameBytes: Int get() = subslotBytes * 2
    val label: String get() = "PCM $bitDepth бит"
}

internal enum class Uac2SyncMode {
    SYNC,
    ADAPTIVE,
    ASYNC;

    val label: String
        get() = when (this) {
            ASYNC -> "USB Async"
            SYNC -> "USB Sync"
            ADAPTIVE -> "USB Adaptive"
        }
}

/**
 * UAC2 Type I stereo PCM profile supporting:
 * - Direct Clock Source (0x0A) and Clock Selector (0x0B) topologies (XMOS, ESS, AKM, Savitech, CX, etc.)
 * - Asynchronous OUT with explicit feedback IN endpoint, Synchronous OUT, and Adaptive OUT
 * - PCM 16-bit (S16_LE), 24-bit packed (S24_3LE), 24-bit in 32-bit slot (S24_LE), and 32-bit (S32_LE)
 * - High-Speed bInterval 1..4 (125 us .. 1 ms)
 */
internal data class Uac2Profile(
    val control: Int,
    val clock: Int,
    val clockProgrammable: Boolean,
    val stream: Int,
    val alternate: Int,
    val endpoint: Int,
    val maxPacket: Int,
    val interval: Int,
    val pcmFormat: Uac2PcmFormat,
    val syncMode: Uac2SyncMode,
    val feedbackEndpoint: Int = 0,
    val feedbackMaxPacket: Int = 0,
    val feedbackInterval: Int = 0
) {
    fun maxSupportedSampleRate(): Int {
        val stride = 1 shl (interval - 1).coerceIn(0, 3)
        val maxFramesPerPacket = maxPacket / pcmFormat.frameBytes
        // Allow 1 frame headroom for fractional rates & async clock drift
        val safeFrames = (maxFramesPerPacket - 1).coerceAtLeast(1)
        return ((safeFrames.toLong() * 8000L) / stride.toLong()).coerceAtMost(384_000L).toInt()
    }

    fun fitsSampleRate(rate: Int): Boolean {
        val stride = 1 shl (interval - 1).coerceIn(0, 3)
        val nominalFrames = ((rate.toLong() * stride + 7999L) / 8000L).toInt()
        val extra = if (syncMode == Uac2SyncMode.ASYNC) 1 else 0
        return (nominalFrames + extra) * pcmFormat.frameBytes <= maxPacket
    }

    companion object {
        private data class EndpointInfo(
            val address: Int,
            val maxPacket: Int,
            val interval: Int,
            val syncMode: Uac2SyncMode
        )

        private data class FeedbackInfo(
            val address: Int,
            val maxPacket: Int,
            val interval: Int
        )

        fun parse(bytes: ByteArray): Uac2Profile? {
            var control = -1
            var id = -1
            var alt = 0
            var subclass = 0
            var terminal = -1
            var pcmFormat: Uac2PcmFormat? = null
            var outEp: EndpointInfo? = null
            var fbEp: FeedbackInfo? = null

            // Clock ID -> programmable (bmControls bits 1..0 == 3)
            val clocks = mutableMapOf<Int, Boolean>()
            // Clock Selector ID -> list of input clock/selector IDs
            val selectors = mutableMapOf<Int, List<Int>>()
            // USB Streaming Input Terminal ID -> bCSourceID
            val inputs = mutableMapOf<Int, Int>()

            val candidates = mutableListOf<Uac2Profile>()

            fun resolveClock(sourceId: Int): Pair<Int, Boolean>? {
                val visited = mutableSetOf<Int>()
                val queue = ArrayDeque<Int>()
                queue.add(sourceId)
                var fallbackReadOnly: Pair<Int, Boolean>? = null
                while (queue.isNotEmpty()) {
                    val cur = queue.removeFirst()
                    if (!visited.add(cur)) continue
                    val prog = clocks[cur]
                    if (prog != null) {
                        if (prog) return cur to true
                        if (fallbackReadOnly == null) fallbackReadOnly = cur to false
                    }
                    selectors[cur]?.forEach { queue.add(it) }
                }
                return fallbackReadOnly
            }

            fun flushAlt() {
                val fmt = pcmFormat ?: return
                val out = outEp ?: return
                if (subclass != 2 || alt <= 0 || control < 0 || terminal < 0) return
                // Never drive an asynchronous endpoint blindly without explicit feedback.
                if (out.syncMode == Uac2SyncMode.ASYNC && fbEp == null) return
                if (out.maxPacket < fmt.frameBytes || out.maxPacket > 1024) return
                val sourceId = inputs[terminal] ?: return
                val (clockId, programmable) = resolveClock(sourceId) ?: return
                val fb = if (out.syncMode == Uac2SyncMode.ASYNC) fbEp else null
                candidates.add(
                    Uac2Profile(
                        control = control,
                        clock = clockId,
                        clockProgrammable = programmable,
                        stream = id,
                        alternate = alt,
                        endpoint = out.address,
                        maxPacket = out.maxPacket,
                        interval = out.interval,
                        pcmFormat = fmt,
                        syncMode = out.syncMode,
                        feedbackEndpoint = fb?.address ?: 0,
                        feedbackMaxPacket = fb?.maxPacket ?: 0,
                        feedbackInterval = fb?.interval ?: 0
                    )
                )
            }

            var at = 0
            while (at + 2 <= bytes.size) {
                fun b(index: Int) = bytes[at + index].toInt() and 255
                val size = b(0)
                if (size < 2 || at + size > bytes.size) return null
                when (b(1)) {
                    4 -> { // Interface Descriptor
                        flushAlt()
                        if (size < 9) return null
                        id = b(2)
                        alt = b(3)
                        subclass = if (b(5) == 1 && b(7) == 0x20) b(6) else 0
                        if (subclass == 1) {
                            control = id
                            inputs.clear()
                            clocks.clear()
                            selectors.clear()
                        }
                        terminal = -1
                        pcmFormat = null
                        outEp = null
                        fbEp = null
                    }
                    0x24 -> if (size >= 3) when (subclass) {
                        1 -> when (b(2)) {
                            10 -> { // Clock Source Descriptor
                                if (size >= 8) {
                                    val freqCtrl = b(5) and 3
                                    if (freqCtrl == 3) {
                                        clocks[b(3)] = true
                                    } else if (freqCtrl == 1) {
                                        clocks[b(3)] = false
                                    }
                                }
                            }
                            11 -> { // Clock Selector Descriptor
                                if (size >= 7) {
                                    val nrPins = b(4)
                                    if (nrPins > 0 && size >= 5 + nrPins) {
                                        selectors[b(3)] = (0 until nrPins).map { b(5 + it) }
                                    }
                                }
                            }
                            2 -> { // Input Terminal Descriptor (0x0101 = USB Streaming)
                                if (size >= 17 && b(4) == 1 && b(5) == 1) {
                                    inputs[b(3)] = b(7)
                                }
                            }
                        }
                        2 -> when (b(2)) {
                            1 -> { // AS General Descriptor: Type I, PCM bit 0, 2 channels
                                if (size >= 16 && b(5) == 1 && (b(6) and 1) == 1 && b(10) == 2) {
                                    terminal = b(3)
                                }
                            }
                            2 -> { // Format Type I Descriptor
                                pcmFormat = if (size >= 6 && b(3) == 1) {
                                    when (b(4) to b(5)) {
                                        2 to 16 -> Uac2PcmFormat.PCM16
                                        3 to 24 -> Uac2PcmFormat.PCM24_3
                                        4 to 24 -> Uac2PcmFormat.PCM24_4
                                        4 to 32 -> Uac2PcmFormat.PCM32
                                        else -> null
                                    }
                                } else null
                            }
                        }
                    }
                    5 -> if (size >= 7 && subclass == 2 && alt > 0) {
                        val addr = b(2)
                        val attr = b(3)
                        val rawMax = b(4) or (b(5) shl 8)
                        val packetSize = rawMax and 0x07FF
                        val interval = b(6)
                        val isIso = (attr and 0x03) == 0x01
                        if (isIso && (addr and 0x80) == 0 && addr in 1..15) {
                            // Isochronous OUT audio data endpoint
                            val usage = attr and 0x30
                            val syncMode = when (attr and 0x0C) {
                                0x04 -> Uac2SyncMode.ASYNC
                                0x08 -> Uac2SyncMode.ADAPTIVE
                                0x0C -> Uac2SyncMode.SYNC
                                else -> null
                            }
                            if (syncMode != null && (usage == 0x00 || usage == 0x20) && interval in 1..4) {
                                outEp = EndpointInfo(addr, packetSize, interval, syncMode)
                            }
                        } else if (isIso && (addr and 0x80) != 0 && (addr and 0x0F) in 1..15) {
                            // Explicit Feedback IN endpoint (usage == 0x10, or 3-4B feedback quirk with usage == 0)
                            val usage = attr and 0x30
                            val isExplicitFeedback = usage == 0x10 || (usage == 0x00 && packetSize in 3..4)
                            if (isExplicitFeedback && packetSize in 3..16 && interval in 1..16) {
                                fbEp = FeedbackInfo(addr, packetSize, interval)
                            }
                        }
                    }
                }
                at += size
            }
            if (at != bytes.size) return null
            flushAlt()

            // Pick the highest quality supported alternate setting:
            // programmable clock > higher bit depth > 32-bit aligned > Async w/ feedback > Sync > Adaptive > larger maxPacket.
            return candidates.maxWithOrNull(
                compareBy<Uac2Profile> { it.clockProgrammable }
                    .thenBy { it.pcmFormat.bitDepth }
                    .thenBy { it.pcmFormat.subslotBytes }
                    .thenBy {
                        when (it.syncMode) {
                            Uac2SyncMode.ASYNC -> 3
                            Uac2SyncMode.SYNC -> 2
                            Uac2SyncMode.ADAPTIVE -> 1
                        }
                    }
                    .thenBy { it.maxPacket }
            )
        }
    }
}
