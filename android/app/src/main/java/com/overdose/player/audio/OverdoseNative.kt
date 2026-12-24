package com.overdose.player.audio

import java.nio.FloatBuffer

class OverdoseNative(sampleRate: Int = 48000) {
    private var handle: Long = nativeCreate(sampleRate)

    fun startOutput(exclusive: Boolean): Boolean =
        withSession(false) { nativeStartOutput(it, exclusive) }

    fun ensureOutputStarted(exclusive: Boolean): Boolean =
        withSession(false) { nativeEnsureOutputStarted(it, exclusive) }

    fun stopOutput() {
        withSession(Unit) { nativeStopOutput(it) }
    }

    fun loadTrack(path: String, vhq: Boolean): Boolean =
        withSession(false) { nativeLoadTrack(it, path, vhq) }

    fun extractWaveform(path: String, barCount: Int = 72): FloatArray =
        nativeExtractWaveform(path, barCount)

    fun separateLoadedTrack(qualityTier: Int, cacheDir: String, trackKey: String): Boolean =
        withSession(false) { nativeSeparateLoadedTrack(it, qualityTier, cacheDir, trackKey) }

    fun prepareAiMix(path: String): Long =
        withSession(0L) { nativePrepareAiMix(it, path) }

    fun readAiChunkPlanar(startFrame: Long, chunkFrames: Int, outPlanar: FloatBuffer): Boolean =
        withSession(false) { nativeReadAiChunkPlanar(it, startFrame, chunkFrames, outPlanar) }

    fun accumulateAiChunkPlanar(startFrame: Long, chunkFrames: Int, overlapFrames: Int, stemsPlanar: FloatBuffer): Boolean =
        withSession(false) { nativeAccumulateAiChunkPlanar(it, startFrame, chunkFrames, overlapFrames, stemsPlanar) }

    fun finalizeAiStems(cacheDir: String, trackKey: String): Boolean =
        withSession(false) { nativeFinalizeAiStems(it, cacheDir, trackKey) }

    fun loadCachedAiStems(cacheDir: String, trackKey: String): Boolean =
        withSession(false) { nativeLoadCachedAiStems(it, cacheDir, trackKey) }

    fun releaseAiStaging() {
        withSession(Unit) { nativeReleaseAiStaging(it) }
    }

    fun separationProgress(): Float =
        withSession(0f) { nativeGetSeparationProgress(it) }

    fun loadDemoStems(): Boolean =
        withSession(false) { nativeLoadDemoStems(it) }

    fun play() {
        withSession(Unit) { nativePlay(it) }
    }

    fun pause() {
        withSession(Unit) { nativePause(it) }
    }

    fun stop() {
        withSession(Unit) { nativeStop(it) }
    }

    fun seekFrame(frame: Long) {
        withSession(Unit) { nativeSeekFrame(it, frame) }
    }

    fun setPlaybackSpeed(speed: Float) {
        withSession(Unit) { nativeSetPlaybackSpeed(it, speed) }
    }

    fun setPreservePitch(preserve: Boolean) {
        withSession(Unit) { nativeSetPreservePitch(it, preserve) }
    }

    fun setStemModeActive(enabled: Boolean) {
        withSession(Unit) { nativeSetStemModeActive(it, enabled) }
    }

    fun cursorFrame(): Long =
        withSession(0L) { nativeGetCursorFrame(it) }

    fun totalFrames(): Long =
        withSession(0L) { nativeGetTotalFrames(it) }

    fun sourceSampleRate(): Int =
        withSession(0) { nativeGetSourceSampleRate(it) }

    fun outputSampleRate(): Int =
        withSession(48000) { nativeGetOutputSampleRate(it) }

    fun hasEnded(): Boolean = withSession(false) { nativeHasEnded(it) }

    fun isPlaying(): Boolean =
        withSession(false) { nativeIsPlaying(it) }

    fun isStemModeActive(): Boolean =
        withSession(false) { nativeIsStemModeActive(it) }

    fun hasSoxBackend(): Boolean =
        withSession(false) { nativeHasSoxBackend(it) }

    fun hasNeonSimd(): Boolean = nativeHasNeonSimd()

    fun outputMetrics(): IntArray? = withSession<IntArray?>(null) { nativeOutputMetrics(it) }
    fun spectrum(bins: FloatArray) = withSession(Unit) { nativeSpectrum(it, bins) }
    private external fun nativeSpectrum(handle: Long, bins: FloatArray)
    private external fun nativeOutputMetrics(handle: Long): IntArray?

    fun outputDeviceName(): String =
        withSession("Oboe") { nativeGetOutputDeviceName(it) }

    fun setStemGain(stemIndex: Int, gain: Float) {
        withSession(Unit) { nativeSetStemGain(it, stemIndex, gain) }
    }

    fun setStemMuted(stemIndex: Int, muted: Boolean) {
        withSession(Unit) { nativeSetStemMuted(it, stemIndex, muted) }
    }

    fun setStemSolo(stemIndex: Int, solo: Boolean) {
        withSession(Unit) { nativeSetStemSolo(it, stemIndex, solo) }
    }

    fun applyStemPreset(presetId: Int) {
        withSession(Unit) { nativeApplyStemPreset(it, presetId) }
    }

    // A JNI call owns a lease until native code returns, even if its coroutine
    // has already been cancelled. Never block the UI waiting for DSP cleanup.
    private val lifecycle = Any()
    private var closing = false
    private var leases = 0

    private inline fun <T> withSession(fallback: T, call: (Long) -> T): T {
        val session = synchronized(lifecycle) {
            if (closing || handle == 0L) return fallback
            leases++
            handle
        }
        return try {
            call(session)
        } finally {
            val dispose = synchronized(lifecycle) {
                leases--
                takeClosedHandle()
            }
            if (dispose != 0L) nativeDestroy(dispose)
        }
    }

    private fun takeClosedHandle(): Long {
        if (!closing || leases != 0) return 0L
        return handle.also { handle = 0L }
    }

    fun release() {
        val dispose = synchronized(lifecycle) {
            closing = true
            takeClosedHandle()
        }
        if (dispose != 0L) nativeDestroy(dispose)
    }

    private external fun nativeCreate(sampleRate: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeStartOutput(handle: Long, exclusive: Boolean): Boolean
    private external fun nativeEnsureOutputStarted(handle: Long, exclusive: Boolean): Boolean
    private external fun nativeStopOutput(handle: Long)
    private external fun nativeLoadTrack(handle: Long, path: String, vhq: Boolean): Boolean
    private external fun nativeExtractWaveform(path: String, barCount: Int): FloatArray
    private external fun nativeSeparateLoadedTrack(handle: Long, qualityTier: Int, cacheDir: String, trackKey: String): Boolean
    private external fun nativePrepareAiMix(handle: Long, path: String): Long
    private external fun nativeReadAiChunkPlanar(handle: Long, startFrame: Long, chunkFrames: Int, outPlanar: FloatBuffer): Boolean
    private external fun nativeAccumulateAiChunkPlanar(handle: Long, startFrame: Long, chunkFrames: Int, overlapFrames: Int, stemsPlanar: FloatBuffer): Boolean
    private external fun nativeFinalizeAiStems(handle: Long, cacheDir: String, trackKey: String): Boolean
    private external fun nativeLoadCachedAiStems(handle: Long, cacheDir: String, trackKey: String): Boolean
    private external fun nativeReleaseAiStaging(handle: Long)
    private external fun nativeGetSeparationProgress(handle: Long): Float
    private external fun nativeLoadDemoStems(handle: Long): Boolean
    private external fun nativePlay(handle: Long)
    private external fun nativePause(handle: Long)
    private external fun nativeStop(handle: Long)
    private external fun nativeSeekFrame(handle: Long, frame: Long)
    private external fun nativeSetPlaybackSpeed(handle: Long, speed: Float)
    private external fun nativeSetPreservePitch(handle: Long, preserve: Boolean)
    private external fun nativeSetStemModeActive(handle: Long, enabled: Boolean)
    private external fun nativeGetCursorFrame(handle: Long): Long
    private external fun nativeGetTotalFrames(handle: Long): Long
    private external fun nativeGetSourceSampleRate(handle: Long): Int
    private external fun nativeGetOutputSampleRate(handle: Long): Int
    private external fun nativeIsPlaying(handle: Long): Boolean
    private external fun nativeHasEnded(handle: Long): Boolean
    private external fun nativeIsStemModeActive(handle: Long): Boolean
    private external fun nativeHasSoxBackend(handle: Long): Boolean
    private external fun nativeHasNeonSimd(): Boolean
    private external fun nativeGetOutputDeviceName(handle: Long): String
    private external fun nativeSetStemGain(handle: Long, stemIndex: Int, gain: Float)
    private external fun nativeSetStemMuted(handle: Long, stemIndex: Int, muted: Boolean)
    private external fun nativeSetStemSolo(handle: Long, stemIndex: Int, solo: Boolean)
    private external fun nativeApplyStemPreset(handle: Long, presetId: Int)

    companion object {
        init {
            System.loadLibrary("overdose_jni")
        }
    }
}
