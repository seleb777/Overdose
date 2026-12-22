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
    val directPath: String? = null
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
    RHYTHM(3, "Бас + Барабаны")
}

enum class StemQualityUi(val tierId: Int, val title: String, val subtitle: String) {
    ECO(0, "Эко", "Слабые устройства · мгновенный DSP"),
    BALANCED(1, "Баланс", "Средние · STFT 1024-pt"),
    STUDIO(2, "Студия HQ", "Мощные (OnePlus 15) · STFT 2048-pt")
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
    val searchQuery: String = "",
    val selectedFormatFilter: String = "Все",
    val currentTrack: LocalTrack? = null,
    val isPlaying: Boolean = false,
    val isLoading: Boolean = false,
    val positionMs: Long = 0L,
    val durationMs: Long = 0L,
    val sourceSampleRate: Int = 0,
    val outputSampleRate: Int = 48000,
    val hasSoxBackend: Boolean = false,
    val outputDeviceName: String = "Oboe AAudio",
    val exclusiveMode: Boolean = false,
    val playbackSpeed: Float = 1.0f,
    val preservePitch: Boolean = true,
    val isStemModeActive: Boolean = false,
    val isSeparatingStems: Boolean = false,
    val separationProgress: Float = 0f,
    val selectedStemQuality: StemQualityUi = StemQualityUi.STUDIO,
    val activePreset: StemPresetUi = StemPresetUi.ORIGINAL,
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
