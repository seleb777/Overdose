package com.overdose.player.ui

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.MediaLibraryScanner
import com.overdose.player.audio.OverdoseNative
import com.overdose.player.audio.PlayerUiState
import com.overdose.player.audio.StemPresetUi
import com.overdose.player.audio.defaultStems
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch

class PlayerViewModel(application: Application) : AndroidViewModel(application) {
    private val native = OverdoseNative(sampleRate = 48000)

    private val _uiState = MutableStateFlow(PlayerUiState())
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    init {
        val started = native.startOutput(exclusive = true)
        _uiState.update {
            it.copy(
                hasSoxBackend = native.hasSoxBackend(),
                outputSampleRate = native.outputSampleRate(),
                outputDeviceName = native.outputDeviceName(),
                statusMessage = if (started) null else "Не удалось запустить Oboe AAudio"
            )
        }
        startProgressLoop()
    }

    private fun startProgressLoop() {
        viewModelScope.launch {
            while (isActive) {
                val sr = native.outputSampleRate().coerceAtLeast(1)
                val cursor = native.cursorFrame()
                val total = native.totalFrames()
                val posMs = (cursor * 1000L) / sr
                val durMs = (total * 1000L) / sr
                val playing = native.isPlaying()

                _uiState.update { s ->
                    if (s.positionMs != posMs || s.isPlaying != playing || (durMs > 0L && s.durationMs != durMs)) {
                        s.copy(
                            positionMs = posMs,
                            durationMs = if (durMs > 0L) durMs else s.durationMs,
                            isPlaying = playing,
                            isStemModeActive = native.isStemModeActive()
                        )
                    } else {
                        s
                    }
                }
                delay(100L)
            }
        }
    }

    fun onPermissionUpdated(granted: Boolean) {
        _uiState.update { it.copy(permissionGranted = granted) }
        if (granted) {
            refreshLibrary()
        }
    }

    fun refreshLibrary() {
        viewModelScope.launch(Dispatchers.IO) {
            val found = MediaLibraryScanner.scanDeviceAudio(getApplication())
            _uiState.update { it.copy(tracks = found) }
        }
    }

    fun setSearchQuery(query: String) {
        _uiState.update { it.copy(searchQuery = query) }
    }

    fun setFormatFilter(format: String) {
        _uiState.update { it.copy(selectedFormatFilter = format) }
    }

    fun playPickedUri(uri: Uri) {
        val track = MediaLibraryScanner.buildTrackFromPickedUri(getApplication(), uri)
        _uiState.update { s ->
            val updatedList = if (s.tracks.any { it.contentUri == uri }) s.tracks else listOf(track) + s.tracks
            s.copy(tracks = updatedList)
        }
        playTrack(track)
    }

    fun playTrack(track: LocalTrack) {
        viewModelScope.launch(Dispatchers.IO) {
            _uiState.update { it.copy(isLoading = true, statusMessage = null) }
            val readablePath = MediaLibraryScanner.resolveNativeReadablePath(getApplication(), track)
            if (readablePath == null) {
                _uiState.update {
                    it.copy(isLoading = false, statusMessage = "Не удалось прочитать файл ${track.title}")
                }
                return@launch
            }

            val loaded = native.loadTrack(readablePath)
            if (!loaded) {
                _uiState.update {
                    it.copy(isLoading = false, statusMessage = "Ошибка декодирования ${track.formatTag}")
                }
                return@launch
            }

            native.play()
            val sr = native.outputSampleRate().coerceAtLeast(1)
            val totalMs = (native.totalFrames() * 1000L) / sr
            _uiState.update {
                it.copy(
                    currentTrack = track,
                    isLoading = false,
                    isPlaying = true,
                    positionMs = 0L,
                    durationMs = if (totalMs > 0L) totalMs else track.durationMs,
                    sourceSampleRate = native.sourceSampleRate(),
                    outputSampleRate = native.outputSampleRate(),
                    outputDeviceName = native.outputDeviceName(),
                    isStemModeActive = false,
                    activePreset = StemPresetUi.ORIGINAL,
                    stems = defaultStems()
                )
            }
        }
    }

    fun togglePlayPause() {
        if (native.isPlaying()) {
            native.pause()
            _uiState.update { it.copy(isPlaying = false) }
        } else {
            native.play()
            _uiState.update { it.copy(isPlaying = true) }
        }
    }

    fun seekToFraction(fraction: Float) {
        val total = native.totalFrames()
        if (total <= 0L) return
        val targetFrame = (total * fraction.coerceIn(0f, 1f)).toLong()
        native.seekFrame(targetFrame)
        val sr = native.outputSampleRate().coerceAtLeast(1)
        _uiState.update { it.copy(positionMs = (targetFrame * 1000L) / sr) }
    }

    fun playNext() {
        val list = filteredTracks()
        val current = _uiState.value.currentTrack ?: return
        val idx = list.indexOfFirst { it.id == current.id }
        if (idx >= 0 && list.isNotEmpty()) {
            playTrack(list[(idx + 1) % list.size])
        }
    }

    fun playPrevious() {
        val list = filteredTracks()
        val current = _uiState.value.currentTrack ?: return
        val idx = list.indexOfFirst { it.id == current.id }
        if (idx >= 0 && list.isNotEmpty()) {
            playTrack(list[(idx - 1 + list.size) % list.size])
        }
    }

    fun toggleExclusiveMode() {
        val nextExclusive = !_uiState.value.exclusiveMode
        native.startOutput(exclusive = nextExclusive)
        _uiState.update {
            it.copy(
                exclusiveMode = nextExclusive,
                outputSampleRate = native.outputSampleRate(),
                outputDeviceName = native.outputDeviceName()
            )
        }
    }

    fun startDemoStemMixer() {
        viewModelScope.launch(Dispatchers.IO) {
            val ok = native.loadDemoStems()
            if (ok) {
                native.applyStemPreset(StemPresetUi.ORIGINAL.id)
                native.play()
                val demoTrack = LocalTrack(
                    id = -99L,
                    title = "4-Stem Live Test",
                    artist = "Overdose C++ StemMixer",
                    album = "Vocals · Drums · Bass · Other",
                    formatTag = "STEMS",
                    durationMs = 8000L,
                    contentUri = Uri.EMPTY
                )
                _uiState.update {
                    it.copy(
                        currentTrack = demoTrack,
                        isPlaying = true,
                        isStemModeActive = true,
                        sourceSampleRate = native.outputSampleRate(),
                        outputSampleRate = native.outputSampleRate(),
                        outputDeviceName = native.outputDeviceName(),
                        activePreset = StemPresetUi.ORIGINAL,
                        stems = defaultStems(),
                        statusMessage = "Запущен 4-стемный тест-сигнал — крути фейдеры и пресеты в реальном времени!"
                    )
                }
            }
        }
    }

    fun applyStemPreset(preset: StemPresetUi) {
        native.applyStemPreset(preset.id)
        val updated = defaultStems().map { ch ->
            when (preset) {
                StemPresetUi.ORIGINAL -> ch
                StemPresetUi.INSTRUMENTAL -> ch.copy(muted = ch.index == 0)
                StemPresetUi.ACAPELLA -> ch.copy(solo = ch.index == 0)
                StemPresetUi.RHYTHM -> ch.copy(solo = ch.index == 1 || ch.index == 2)
            }
        }
        _uiState.update { it.copy(activePreset = preset, stems = updated) }
    }

    fun setStemGain(index: Int, gain: Float) {
        native.setStemGain(index, gain)
        _uiState.update { s ->
            s.copy(stems = s.stems.map { if (it.index == index) it.copy(gain = gain) else it })
        }
    }

    fun toggleStemMute(index: Int) {
        val current = _uiState.value.stems.firstOrNull { it.index == index } ?: return
        val next = !current.muted
        native.setStemMuted(index, next)
        _uiState.update { s ->
            s.copy(stems = s.stems.map { if (it.index == index) it.copy(muted = next) else it })
        }
    }

    fun toggleStemSolo(index: Int) {
        val current = _uiState.value.stems.firstOrNull { it.index == index } ?: return
        val next = !current.solo
        native.setStemSolo(index, next)
        _uiState.update { s ->
            s.copy(stems = s.stems.map { if (it.index == index) it.copy(solo = next) else it })
        }
    }

    fun filteredTracks(): List<LocalTrack> {
        val state = _uiState.value
        return state.tracks.filter { track ->
            val matchesFormat = state.selectedFormatFilter == "Все" ||
                track.formatTag.equals(state.selectedFormatFilter, ignoreCase = true)
            val q = state.searchQuery.trim()
            val matchesQuery = q.isEmpty() ||
                track.title.contains(q, ignoreCase = true) ||
                track.artist.contains(q, ignoreCase = true)
            matchesFormat && matchesQuery
        }
    }

    override fun onCleared() {
        super.onCleared()
        native.release()
    }
}
