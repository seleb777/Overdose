package com.overdose.player.audio

import android.net.Uri
import java.util.Locale

data class LocalTrack(
    val id: Long,
    val title: String,
    val artist: String,
    val album: String,
    val formatTag: String,
    val durationMs: Long,
    val contentUri: Uri,
    val directPath: String? = null,
    val modified: Long = 0,
    val year: Int = 0,
    // Keep the granted SAF URI for reading, use the MediaStore identity for membership.
    val key: String = contentUri.toString()
)

data class StemChannelState(
    val index: Int,
    val label: String,
    val gain: Float = 1.0f,
    val muted: Boolean = false,
    val solo: Boolean = false
)

enum class StemPresetUi(val id: Int, val label: String) {
    ORIGINAL(0, "Оригинал"),
    INSTRUMENTAL(1, "Минус"),
    ACAPELLA(2, "Акапелла"),
    RHYTHM(3, "Ритм")
}

enum class StemQualityUi(val tierId: Int, val title: String, val subtitle: String) {
    ECO(0, "Быстрый", "DSP · без модели"),
    AI_BALANCED(1, "AI Баланс", "HTDemucs · 10%"),
    AI_STUDIO(2, "AI Студия", "HTDemucs · 25%")
}

enum class CrossfeedPresetUi(val id: Int, val label: String, val note: String) {
    OFF(0, "Выкл", "Прямое стерео"),
    DEFAULT(1, "Стандарт", "BS2B · 700 Гц / 4.5 дБ"),
    CMOY(2, "Chu Moy", "700 Гц / 6.0 дБ"),
    JMEIER(3, "Jan Meier", "650 Гц / 9.5 дБ");

    companion object {
        fun fromId(id: Int): CrossfeedPresetUi = entries.firstOrNull { it.id == id } ?: OFF
    }
}

enum class ResamplerPhaseUi(val id: Int, val label: String, val note: String) {
    LINEAR(0, "Линейная (Rubato VHQ)", "BlackmanHarris2 FFT · f64"),
    MINIMUM(1, "Минимальная (FIR f64)", "Без предзвона на атаках");

    companion object {
        fun fromId(id: Int): ResamplerPhaseUi = entries.firstOrNull { it.id == id } ?: LINEAR
    }
}

data class LyricLine(
    val timeMs: Long, // -1 for plain unsynced lyrics
    val text: String
)

data class LyricsState(
    val isLoading: Boolean = false,
    val sourceLabel: String = "",
    val lines: List<LyricLine> = emptyList(),
    val error: String? = null
)

data class PlayerUiState(
    val tracks: List<LocalTrack> = emptyList(),
    val favorites: Set<String> = emptySet(),
    val playlists: Map<String, List<String>> = emptyMap(),
    val queue: List<LocalTrack> = emptyList(),
    val scanning: Boolean = false,
    val amoled: Boolean = false,
    val reactive: Boolean = false,
    val dynamicColor: Boolean = true,
    val eqEnabled: Boolean = false,
    val preamp: Float = 0f,
    val peqBands: List<PeqBand> = defaultPeqBands(),
    val peqProfileName: String = "",
    val savedPeqProfiles: List<PeqProfile> = emptyList(),
    val crossfeedPreset: CrossfeedPresetUi = CrossfeedPresetUi.OFF,
    val resamplerPhase: ResamplerPhaseUi = ResamplerPhaseUi.LINEAR,
    val stemsReady: Boolean = false,
    val searchQuery: String = "",
    val selectedFormatFilter: String = "Все",
    val currentTrack: LocalTrack? = null,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val durationMs: Long = 0L,
    val waveformPeaks: List<Float> = emptyList(),
    val sourceSampleRate: Int = 0,
    val sourceBitsPerSample: Int = 0,
    val sourceBitrateKbps: Int = 0,
    val outputSampleRate: Int = 48000,
    val hasHqResampler: Boolean = false,
    val hasNeonSimd: Boolean = false,
    val outputDeviceName: String = "Выход закрыт",
    val exclusiveMode: Boolean = false,
    val usbGainDb: Float = -40f,
    val playbackSpeed: Float = 1.0f,
    val preservePitch: Boolean = true,
    val isStemModeActive: Boolean = false,
    val isSeparatingStems: Boolean = false,
    val separationProgress: Float = 0f,
    val separationStage: String = "",
    val selectedStemQuality: StemQualityUi = StemQualityUi.AI_STUDIO,
    val isAiModelDownloaded: Boolean = false,
    val isDownloadingModel: Boolean = false,
    val modelDownloadProgress: Float = 0f,
    val modelDownloadLabel: String = "",
    val activePreset: StemPresetUi? = StemPresetUi.ORIGINAL,
    val stems: List<StemChannelState> = defaultStems(),
    val lyrics: LyricsState = LyricsState(),
    val statusMessage: String? = null,
    val permissionGranted: Boolean = false
)

fun defaultStems(): List<StemChannelState> = listOf(
    StemChannelState(0, "Вокал"),
    StemChannelState(1, "Барабаны"),
    StemChannelState(2, "Бас"),
    StemChannelState(3, "Инструменты")
)

fun formatTimeMs(ms: Long): String {
    val totalSec = (ms / 1000L).coerceAtLeast(0L)
    val min = totalSec / 60L
    val sec = totalSec % 60L
    return String.format(Locale.US, "%d:%02d", min, sec)
}

private val LOSSLESS_TAGS = setOf("FLAC", "WAV", "ALAC", "AIFF", "AIF")

fun isHiResAudio(formatTag: String, sampleRate: Int, bitsPerSample: Int): Boolean {
    if (formatTag.uppercase(Locale.US) !in LOSSLESS_TAGS) return false
    return bitsPerSample >= 24 || sampleRate > 48_000
}

fun formatSampleRateKhz(sampleRate: Int): String {
    if (sampleRate <= 0) return ""
    val khz = sampleRate / 1000.0
    return if (sampleRate % 1000 == 0) {
        String.format(Locale.US, "%.0f кГц", khz)
    } else {
        String.format(Locale.US, "%.1f кГц", khz)
    }
}

fun formatAudioSpec(
    formatTag: String,
    sampleRate: Int,
    bitsPerSample: Int,
    bitrateKbps: Int
): String {
    val parts = mutableListOf<String>()
    if (formatTag.isNotBlank()) parts.add(formatTag.uppercase(Locale.US))
    val rateStr = formatSampleRateKhz(sampleRate)
    val quality = when {
        bitsPerSample > 0 && rateStr.isNotEmpty() -> "$bitsPerSample бит / $rateStr"
        rateStr.isNotEmpty() -> rateStr
        bitsPerSample > 0 -> "$bitsPerSample бит"
        else -> ""
    }
    if (quality.isNotEmpty()) parts.add(quality)
    if (bitrateKbps > 0) parts.add("$bitrateKbps кбит/с")
    return parts.joinToString(" · ")
}
