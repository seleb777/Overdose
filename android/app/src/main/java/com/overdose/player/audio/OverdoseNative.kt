package com.overdose.player.audio

class OverdoseNative(private val sampleRate: Int = 48000) {
    private var handle: Long = nativeCreate(sampleRate)

    fun startUsb(
        fd: Int,
        endpoint: Int,
        maxPacket: Int,
        interval: Int = 1,
        pcmFormat: Int = 1,
        fbEndpoint: Int = 0,
        fbMaxPacket: Int = 0,
        fbInterval: Int = 0
    ) = nativeStartUsb(handle, fd, endpoint, maxPacket, interval, pcmFormat, fbEndpoint, fbMaxPacket, fbInterval)
    fun stopUsb() = nativeStopUsb(handle)
    fun usbGain(db: Float) = nativeUsbGain(handle, db)
    private external fun nativeStartUsb(
        handle: Long,
        fd: Int,
        endpoint: Int,
        maxPacket: Int,
        interval: Int,
        pcmFormat: Int,
        fbEndpoint: Int,
        fbMaxPacket: Int,
        fbInterval: Int
    ): Int
    private external fun nativeStopUsb(handle: Long)
    private external fun nativeUsbGain(handle: Long, db: Float)

    fun peak() = nativePeak(handle)
    fun failed() = nativeFailed(handle)
    fun outputRunning() = nativeRunning(handle)
    fun configurePeq(enabled: Boolean, preamp: Float, bands: List<PeqBand>) {
        if (handle == 0L) return
        val count = bands.size.coerceAtMost(PEQ_BAND_COUNT)
        val kinds = IntArray(count) { bands[it].kind.id }
        val freqs = FloatArray(count) { bands[it].freqHz }
        val gains = FloatArray(count) { bands[it].gainDb }
        val qs = FloatArray(count) { bands[it].q }
        var mask = 0
        for (i in 0 until count) {
            if (bands[i].enabled) mask = mask or (1 shl i)
        }
        nativeConfigurePeq(handle, enabled, preamp, kinds, freqs, gains, qs, mask)
    }

    fun configureCrossfeed(presetId: Int) {
        if (handle != 0L) nativeConfigureCrossfeed(handle, presetId)
    }

    fun setResamplerPhase(phaseId: Int) {
        if (handle != 0L) nativeSetResamplerPhase(handle, phaseId)
    }

    private external fun nativePeak(handle: Long): Float
    private external fun nativeFailed(handle: Long): Boolean
    private external fun nativeRunning(handle: Long): Boolean
    private external fun nativeConfigurePeq(
        handle: Long,
        enabled: Boolean,
        preamp: Float,
        kinds: IntArray,
        freqs: FloatArray,
        gains: FloatArray,
        qs: FloatArray,
        enabledMask: Int
    )
    private external fun nativeConfigureCrossfeed(handle: Long, presetId: Int)
    private external fun nativeSetResamplerPhase(handle: Long, phaseId: Int)

    fun startOutput(exclusive: Boolean): Boolean =
        if (handle != 0L) nativeStartOutput(handle, exclusive) else false

    fun ensureOutputStarted(exclusive: Boolean): Boolean =
        if (handle != 0L) nativeEnsureOutputStarted(handle, exclusive) else false

    fun stopOutput() {
        if (handle != 0L) nativeStopOutput(handle)
    }

    fun loadTrack(path: String, followSourceRate: Boolean = false): Boolean =
        if (handle != 0L) nativeLoadTrack(handle, path, if (followSourceRate) 0 else sampleRate) else false

    fun loadTrackAtRate(path: String, rate: Int): Boolean =
        if (handle != 0L && rate > 0) nativeLoadTrack(handle, path, rate) else false

    fun prepareNext(path: String) = nativePrepareNext(handle, path)
    fun discardStandby() = nativeDiscardStandby(handle)
    fun armNext() = nativeArmNext(handle)
    fun takeTransition(cancel: Boolean = false) = nativeTakeTransition(handle, cancel)

    private external fun nativePrepareNext(handle: Long, path: String): Boolean
    private external fun nativeDiscardStandby(handle: Long)
    private external fun nativeArmNext(handle: Long): Boolean
    private external fun nativeTakeTransition(handle: Long, cancel: Boolean): Boolean

    fun extractWaveform(path: String, barCount: Int = 72): FloatArray =
        nativeExtractWaveform(path, barCount) ?: floatArrayOf()

    fun separateLoadedTrack(qualityTier: Int, cacheDir: String, trackKey: String): Boolean =
        if (handle != 0L) nativeSeparateLoadedTrack(handle, qualityTier, cacheDir, trackKey) else false

    fun prepareAiMix(path: String): Long =
        if (handle != 0L) nativePrepareAiMix(handle, path) else 0L

    fun readAiChunkPlanar(startFrame: Long, chunkFrames: Int, outPlanar: FloatArray): Boolean =
        if (handle != 0L) nativeReadAiChunkPlanar(handle, startFrame, chunkFrames, outPlanar) else false

    fun accumulateAiChunkPlanar(startFrame: Long, chunkFrames: Int, overlapFrames: Int, stemsPlanar: FloatArray): Boolean =
        if (handle != 0L) nativeAccumulateAiChunkPlanar(handle, startFrame, chunkFrames, overlapFrames, stemsPlanar) else false

    fun finalizeAiStems(cacheDir: String, trackKey: String): Boolean =
        if (handle != 0L) nativeFinalizeAiStems(handle, cacheDir, trackKey) else false

    fun loadCachedAiStems(cacheDir: String, trackKey: String): Boolean =
        if (handle != 0L) nativeLoadCachedAiStems(handle, cacheDir, trackKey) else false

    fun releaseAiStaging() {
        if (handle != 0L) nativeReleaseAiStaging(handle)
    }

    fun separationProgress(): Float =
        if (handle != 0L) nativeGetSeparationProgress(handle) else 0f

    fun loadDemoStems(): Boolean =
        if (handle != 0L) nativeLoadDemoStems(handle) else false

    fun play() {
        if (handle != 0L) nativePlay(handle)
    }

    fun pause() {
        if (handle != 0L) nativePause(handle)
    }

    fun stop() {
        if (handle != 0L) nativeStop(handle)
    }

    fun seekFrame(frame: Long) {
        if (handle != 0L) nativeSeekFrame(handle, frame)
    }

    fun setPlaybackSpeed(speed: Float) {
        if (handle != 0L) nativeSetPlaybackSpeed(handle, speed)
    }

    fun setPreservePitch(preserve: Boolean) {
        if (handle != 0L) nativeSetPreservePitch(handle, preserve)
    }

    fun setStemModeActive(enabled: Boolean) {
        if (handle != 0L) nativeSetStemModeActive(handle, enabled)
    }

    fun cursorFrame(): Long =
        if (handle != 0L) nativeGetCursorFrame(handle) else 0L

    fun totalFrames(): Long =
        if (handle != 0L) nativeGetTotalFrames(handle) else 0L

    fun sourceSampleRate(): Int =
        if (handle != 0L) nativeGetSourceSampleRate(handle) else 0

    fun sourceBitsPerSample(): Int =
        if (handle != 0L) nativeGetSourceBitsPerSample(handle) else 0

    fun sourceBitrateKbps(): Int =
        if (handle != 0L) nativeGetSourceBitrateKbps(handle) else 0

    fun outputSampleRate(): Int =
        if (handle != 0L) nativeGetOutputSampleRate(handle) else 48000

    fun isPlaying(): Boolean =
        if (handle != 0L) nativeIsPlaying(handle) else false

    fun isStemModeActive(): Boolean =
        if (handle != 0L) nativeIsStemModeActive(handle) else false

    fun hasHqResampler(): Boolean =
        if (handle != 0L) nativeHasHqResampler(handle) else false

    fun hasNeonSimd(): Boolean = nativeHasNeonSimd()

    fun outputDeviceName(): String =
        if (handle != 0L) nativeGetOutputDeviceName(handle) else "AAudio"

    fun setStemGain(stemIndex: Int, gain: Float) {
        if (handle != 0L) nativeSetStemGain(handle, stemIndex, gain)
    }

    fun setStemMuted(stemIndex: Int, muted: Boolean) {
        if (handle != 0L) nativeSetStemMuted(handle, stemIndex, muted)
    }

    fun setStemSolo(stemIndex: Int, solo: Boolean) {
        if (handle != 0L) nativeSetStemSolo(handle, stemIndex, solo)
    }

    fun applyStemPreset(presetId: Int) {
        if (handle != 0L) nativeApplyStemPreset(handle, presetId)
    }

    fun release() {
        if (handle != 0L) {
            nativeDestroy(handle)
            handle = 0L
        }
    }

    private external fun nativeCreate(sampleRate: Int): Long
    private external fun nativeDestroy(handle: Long)
    private external fun nativeStartOutput(handle: Long, exclusive: Boolean): Boolean
    private external fun nativeEnsureOutputStarted(handle: Long, exclusive: Boolean): Boolean
    private external fun nativeStopOutput(handle: Long)
    private external fun nativeLoadTrack(handle: Long, path: String, rate: Int): Boolean
    private external fun nativeExtractWaveform(path: String, barCount: Int): FloatArray?
    private external fun nativeSeparateLoadedTrack(handle: Long, qualityTier: Int, cacheDir: String, trackKey: String): Boolean
    private external fun nativePrepareAiMix(handle: Long, path: String): Long
    private external fun nativeReadAiChunkPlanar(handle: Long, startFrame: Long, chunkFrames: Int, outPlanar: FloatArray): Boolean
    private external fun nativeAccumulateAiChunkPlanar(handle: Long, startFrame: Long, chunkFrames: Int, overlapFrames: Int, stemsPlanar: FloatArray): Boolean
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
    private external fun nativeGetSourceBitsPerSample(handle: Long): Int
    private external fun nativeGetSourceBitrateKbps(handle: Long): Int
    private external fun nativeGetOutputSampleRate(handle: Long): Int
    private external fun nativeIsPlaying(handle: Long): Boolean
    private external fun nativeIsStemModeActive(handle: Long): Boolean
    private external fun nativeHasHqResampler(handle: Long): Boolean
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
