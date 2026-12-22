package com.overdose.player.audio

class OverdoseNative(sampleRate: Int = 48000) {
    private var handle: Long = nativeCreate(sampleRate)

    fun startOutput(exclusive: Boolean): Boolean =
        if (handle != 0L) nativeStartOutput(handle, exclusive) else false

    fun stopOutput() {
        if (handle != 0L) nativeStopOutput(handle)
    }

    fun loadTrack(path: String): Boolean =
        if (handle != 0L) nativeLoadTrack(handle, path) else false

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

    fun cursorFrame(): Long =
        if (handle != 0L) nativeGetCursorFrame(handle) else 0L

    fun totalFrames(): Long =
        if (handle != 0L) nativeGetTotalFrames(handle) else 0L

    fun sourceSampleRate(): Int =
        if (handle != 0L) nativeGetSourceSampleRate(handle) else 0

    fun outputSampleRate(): Int =
        if (handle != 0L) nativeGetOutputSampleRate(handle) else 48000

    fun isPlaying(): Boolean =
        if (handle != 0L) nativeIsPlaying(handle) else false

    fun isStemModeActive(): Boolean =
        if (handle != 0L) nativeIsStemModeActive(handle) else false

    fun hasSoxBackend(): Boolean =
        if (handle != 0L) nativeHasSoxBackend(handle) else false

    fun outputDeviceName(): String =
        if (handle != 0L) nativeGetOutputDeviceName(handle) else "Oboe (inactive)"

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
    private external fun nativeStopOutput(handle: Long)
    private external fun nativeLoadTrack(handle: Long, path: String): Boolean
    private external fun nativeLoadDemoStems(handle: Long): Boolean
    private external fun nativePlay(handle: Long)
    private external fun nativePause(handle: Long)
    private external fun nativeStop(handle: Long)
    private external fun nativeSeekFrame(handle: Long, frame: Long)
    private external fun nativeGetCursorFrame(handle: Long): Long
    private external fun nativeGetTotalFrames(handle: Long): Long
    private external fun nativeGetSourceSampleRate(handle: Long): Int
    private external fun nativeGetOutputSampleRate(handle: Long): Int
    private external fun nativeIsPlaying(handle: Long): Boolean
    private external fun nativeIsStemModeActive(handle: Long): Boolean
    private external fun nativeHasSoxBackend(handle: Long): Boolean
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
