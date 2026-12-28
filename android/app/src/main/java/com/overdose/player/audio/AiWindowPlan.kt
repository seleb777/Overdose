package com.overdose.player.audio

internal const val N_SAMPLES = 343_980 // HTDemucs, 7.8 seconds at 44.1 kHz

// Use the minimum number of runs for the requested overlap, then spread the
// spare context across seams instead of padding the last input with silence.
internal class AiWindowPlan(totalFrames: Long, overlapPercent: Int) {
    init {
        require(totalFrames > 0 && overlapPercent in 5..40)
    }

    private val maxStride = N_SAMPLES - N_SAMPLES * overlapPercent / 100
    private val remaining = (totalFrames - N_SAMPLES).coerceAtLeast(0)
    private val steps = (remaining + maxStride - 1) / maxStride
    val count = Math.toIntExact(steps + 1)

    // At most two predictions may cover a sample. Very short tracks still need padding.
    private val span = maxOf(remaining, steps * (N_SAMPLES / 2))
    private val stride = if (steps == 0L) 0L else span / steps
    private val extra = if (steps == 0L) 0L else span % steps

    fun start(index: Int): Long {
        require(index in 0 until count)
        return index * stride + minOf(index.toLong(), extra)
    }

    fun overlap(index: Int): Int =
        if (index == 0) 0 else N_SAMPLES - (start(index) - start(index - 1)).toInt()
}

internal val aiThreadLimit = (Runtime.getRuntime().availableProcessors() - 1).coerceIn(1, 8)
