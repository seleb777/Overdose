package com.overdose.player.ui

import android.app.Application
import android.content.Context
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import com.overdose.player.audio.AlbumArtLoader
import com.overdose.player.audio.AiStemEngine
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.LyricsRepository
import com.overdose.player.audio.LyricsState
import com.overdose.player.audio.MediaLibraryScanner
import com.overdose.player.audio.OverdoseNative
import com.overdose.player.audio.PlayerUiState
import com.overdose.player.audio.PlaybackQueue
import com.overdose.player.audio.StemPresetUi
import com.overdose.player.audio.StemQualityUi
import com.overdose.player.audio.defaultStems
import com.overdose.player.audio.aiThreadLimit
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.Job
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import kotlinx.coroutines.withContext
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.isActive
import kotlinx.coroutines.launch
import java.io.File
import java.util.Locale

class PlayerViewModel(application: Application) : AndroidViewModel(application) {
    private val native = OverdoseNative(sampleRate = 48000)
    private val audioManager = application.getSystemService(Context.AUDIO_SERVICE) as AudioManager
    private var focusRequest: AudioFocusRequest? = null

    private val sourceLock = Mutex()
    private var selection = 0L
    private val queue = PlaybackQueue<LocalTrack>()
    private var lyricsJob: Job? = null
    private var trackLoadJob: Job? = null
    private var waveformJob: Job? = null
    private var prefetchJob: Job? = null
    private val waveforms = android.util.LruCache<String, List<Float>>(128)
    private var stemSeparationJob: Job? = null
    private var modelDownloadJob: Job? = null
    private var loadedStemKey: String? = null
    private var activeReadablePath: String? = null

    private val aiPreferences = application.getSharedPreferences("ai_separation", Context.MODE_PRIVATE)
    private val playbackPreferences = application.getSharedPreferences("playback", Context.MODE_PRIVATE)
    private val _uiState = MutableStateFlow(PlayerUiState(
        preferVhq = playbackPreferences.getBoolean("sox_vhq", false),
        shuffle = playbackPreferences.getBoolean("shuffle", false),
        customOverlap = aiPreferences.getInt("overlap", 15).coerceIn(5, 40),
        customThreads = aiPreferences.getInt("threads", 4).coerceIn(1, aiThreadLimit)
    ))
    val uiState: StateFlow<PlayerUiState> = _uiState.asStateFlow()

    // Keep playback ticks separate from library and player state.
    private val _positionMs = MutableStateFlow(0L)
    val positionMs: StateFlow<Long> = _positionMs.asStateFlow()

    init {
        _uiState.update {
            it.copy(
                hasSoxBackend = native.hasSoxBackend(),
                hasNeonSimd = native.hasNeonSimd(),
                outputSampleRate = native.outputSampleRate(),
                outputDeviceName = native.outputDeviceName(),
                isAiModelDownloaded = AiStemEngine.isModelDownloaded(application),
                statusMessage = null
            )
        }
        startProgressLoop()
    }

    private fun requestAudioFocus(): Boolean {
        focusRequest?.let { return audioManager.requestAudioFocus(it) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED }
        val attrs = AudioAttributes.Builder()
            .setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC)
            .build()
        val req = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
            .setAudioAttributes(attrs)
            .setOnAudioFocusChangeListener { change ->
                if (change == AudioManager.AUDIOFOCUS_LOSS || change == AudioManager.AUDIOFOCUS_LOSS_TRANSIENT) {
                    native.pause()
                    _uiState.update { it.copy(isPlaying = false) }
                }
            }
            .build()
        focusRequest = req
        return audioManager.requestAudioFocus(req) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
    }

    private fun startProgressLoop() {
        viewModelScope.launch {
            while (isActive) {
                val snap = _uiState.value
                if (snap.currentTrack == null || snap.isLoading) {
                    delay(200L)
                    continue
                }
                val sr = native.outputSampleRate().coerceAtLeast(1)
                val cursor = native.cursorFrame()
                val total = native.totalFrames()
                val posMs = (cursor * 1000L) / sr
                val durMs = (total * 1000L) / sr
                val playing = native.isPlaying()
                if (snap.isPlaying && !playing && native.hasEnded() && cursor > 0) {
                    val next = queue.move(1, automatic = true)
                    if (next != null) {
                        loadSelection(next)
                        continue
                    }
                }

                if (_positionMs.value != posMs) {
                    _positionMs.value = posMs
                }

                val stemsActive = native.isStemModeActive()
                if (snap.isPlaying != playing ||
                    (durMs > 0L && snap.durationMs != durMs) ||
                    snap.isStemModeActive != stemsActive
                ) {
                    _uiState.update { s ->
                        s.copy(
                            isPlaying = playing,
                            durationMs = if (durMs > 0L) durMs else s.durationMs,
                            isStemModeActive = stemsActive
                        )
                    }
                }
                delay(if (playing) 100L else 400L)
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
        viewModelScope.launch {
            val previous = selection
            val track = withContext(Dispatchers.IO) {
                MediaLibraryScanner.buildTrackFromPickedUri(getApplication(), uri)
            }
            if (previous != selection) return@launch
            _uiState.update { s ->
                s.copy(tracks = listOf(track) + s.tracks.filterNot { it.contentUri == uri })
            }
            playTrack(track)
        }
    }

    fun playTrack(track: LocalTrack, tracks: List<LocalTrack> = filteredTracks()) {
        val chosen = if (track in tracks) tracks else listOf(track)
        loadSelection(queue.start(chosen, track, _uiState.value.shuffle))
    }

    private fun setShuffle(enabled: Boolean) {
        playbackPreferences.edit().putBoolean("shuffle", enabled).apply()
        _uiState.update { it.copy(shuffle = enabled) }
    }

    fun toggleShuffle() {
        val enabled = !_uiState.value.shuffle
        queue.changeMode(enabled)
        setShuffle(enabled)
    }

    fun playCollection(tracks: List<LocalTrack>, mix: Boolean) {
        if (tracks.isEmpty()) return
        setShuffle(mix)
        loadSelection(queue.start(tracks, null, mix))
    }

    private fun loadSelection(track: LocalTrack) {
        val request = ++selection
        trackLoadJob?.cancel()
        prefetchJob?.cancel()
        waveformJob?.cancel()
        stemSeparationJob?.cancel()
        lyricsJob?.cancel()
        native.pause()
        loadedStemKey = null
        activeReadablePath = null
        _uiState.update {
            it.copy(isLoading = true, isPlaying = false, isSeparatingStems = false, statusMessage = null)
        }
        trackLoadJob = viewModelScope.launch {
            try {
                sourceLock.withLock {
                    val path = withContext(Dispatchers.IO) {
                        MediaLibraryScanner.resolveNativeReadablePath(getApplication(), track)
                    } ?: error("Не удалось прочитать файл")
                    val settings = _uiState.value
                    val vhq = settings.hasSoxBackend && settings.preferVhq
                    withContext(Dispatchers.IO) {
                        ensureActive()
                        check(native.loadTrack(path, vhq)) { "Не удалось открыть формат " + track.formatTag }
                        ensureActive()
                        check(native.ensureOutputStarted(settings.exclusiveMode)) { "Недоступен аудиовыход" }
                    }
                    ensureActive()
                    if (selection != request) return@launch
                    check(requestAudioFocus()) { "Android не предоставил аудиофокус" }
                    native.setPlaybackSpeed(_uiState.value.playbackSpeed)
                    native.setPreservePitch(_uiState.value.preservePitch)
                    native.applyStemPreset(StemPresetUi.ORIGINAL.id)
                    val rate = native.outputSampleRate().coerceAtLeast(1)
                    val duration = native.totalFrames() * 1000L / rate
                    val device = native.outputDeviceName()
                    activeReadablePath = path
                    val chosen = queue.order
                    _positionMs.value = 0L
                    val waveKey = "$path:$duration"
                    val cachedWave = waveforms.get(waveKey)
                    native.play()
                    _uiState.update {
                        it.copy(
                            currentTrack = track, isLoading = false, isPlaying = true,
                            loadedWithVhq = vhq,
                            durationMs = duration.takeIf { ms -> ms > 0 } ?: track.durationMs,
                            sourceSampleRate = native.sourceSampleRate(), outputSampleRate = rate,
                            outputDeviceName = device, exclusiveMode = device == "Oboe Excl",
                            isStemModeActive = false, stemsReady = false, loadedStemLabel = "", stems = defaultStems(),
                            activePreset = StemPresetUi.ORIGINAL, waveformPeaks = cachedWave.orEmpty(),
                            separationProgress = 0f, separationStage = "", lyrics = LyricsState()
                        )
                    }
                    lyricsJob = viewModelScope.launch {
                        val local = withContext(Dispatchers.IO) {
                            runCatching { LyricsRepository.loadLocalOrCachedLyrics(getApplication(), track) }.getOrNull()
                        }
                        if (local != null && request == selection) {
                            _uiState.update { it.copy(lyrics = LyricsState(sourceLabel = local.first, lines = local.second)) }
                        }
                    }
                    prefetchJob = viewModelScope.launch(Dispatchers.IO) {
                        delay(450L)
                        val idx = chosen.indexOfFirst { it.contentUri == track.contentUri }
                        if (idx >= 0 && chosen.size > 1) {
                            for (offset in listOf(1, -1)) {
                                ensureActive()
                                val next = chosen[(idx + offset + chosen.size) % chosen.size]
                                AlbumArtLoader.load(getApplication(), next, 768)
                            }
                        }
                    }
                    if (cachedWave == null) waveformJob = viewModelScope.launch {
                        val peaks = withContext(Dispatchers.IO) { native.extractWaveform(path, 72) }
                        if (request == selection && peaks.isNotEmpty()) {
                            val bars = peaks.toList()
                            waveforms.put(waveKey, bars)
                            _uiState.update { it.copy(waveformPeaks = bars) }
                        }
                    }
                }
            } catch (e: Exception) {
                ensureActive()
                if (request != selection) return@launch
                native.stop()
                native.stopOutput()
                focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
                _positionMs.value = 0L
                _uiState.update {
                    it.copy(currentTrack = null, isLoading = false, isPlaying = false, durationMs = 0,
                        isStemModeActive = false, stemsReady = false, loadedStemLabel = "", waveformPeaks = emptyList(),
                        lyrics = LyricsState(), statusMessage = track.title + " · " + e.message)
                }
            }
        }
    }

    fun togglePlayPause() {
        if (_uiState.value.isLoading || _uiState.value.currentTrack == null) return
        if (native.isPlaying()) {
            native.pause()
            _uiState.update { it.copy(isPlaying = false) }
        } else {
            if (!requestAudioFocus() || !native.ensureOutputStarted(_uiState.value.exclusiveMode)) {
                _uiState.update { it.copy(statusMessage = "Недоступен аудиовыход или аудиофокус") }
                return
            }
            native.play()
            _uiState.update {
                it.copy(
                    isPlaying = true,
                    outputDeviceName = native.outputDeviceName()
                )
            }
        }
    }

    fun seekToFraction(fraction: Float) {
        val total = native.totalFrames()
        if (total <= 0L) {
            val duration = _uiState.value.durationMs
            if (duration > 0) seekToMs((duration * fraction.coerceIn(0f, 1f)).toLong())
            return
        }
        val targetFrame = (total * fraction.coerceIn(0f, 1f)).toLong()
        native.seekFrame(targetFrame)
        val sr = native.outputSampleRate().coerceAtLeast(1)
        _positionMs.value = (targetFrame * 1000L) / sr
    }

    fun seekToMs(targetMs: Long) {
        val sr = native.outputSampleRate().coerceAtLeast(1)
        val targetFrame = ((targetMs.coerceAtLeast(0L) * sr) / 1000L)
        native.seekFrame(targetFrame)
        _positionMs.value = targetMs.coerceAtLeast(0L)
    }

    fun setPlaybackSpeed(speed: Float) {
        val clamped = speed.coerceIn(0.5f, 2.0f)
        native.setPlaybackSpeed(clamped)
        _uiState.update { it.copy(playbackSpeed = clamped) }
    }

    fun togglePreservePitch() {
        val next = !_uiState.value.preservePitch
        native.setPreservePitch(next)
        _uiState.update { it.copy(preservePitch = next) }
    }

    private fun skip(delta: Int) {
        queue.move(delta)?.let(::loadSelection)
    }

    fun playNext() = skip(1)
    fun playPrevious() = skip(-1)

    fun spectrum(bins: FloatArray) = native.spectrum(bins)

    suspend fun outputMetrics(): Pair<IntArray, String>? = withContext(Dispatchers.IO) {
        val values = native.outputMetrics() ?: return@withContext null
        if (values[0] <= 0) return@withContext null
        val route = audioManager.getDevices(AudioManager.GET_DEVICES_OUTPUTS)
            .firstOrNull { it.id == values[4] }
        val name = when (route?.type) {
            android.media.AudioDeviceInfo.TYPE_BLUETOOTH_A2DP -> "Bluetooth A2DP"
            android.media.AudioDeviceInfo.TYPE_BUILTIN_SPEAKER -> "Динамик"
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADPHONES,
            android.media.AudioDeviceInfo.TYPE_WIRED_HEADSET -> "Проводные наушники"
            android.media.AudioDeviceInfo.TYPE_USB_DEVICE,
            android.media.AudioDeviceInfo.TYPE_USB_HEADSET -> "USB Audio"
            else -> route?.productName?.toString() ?: "Системный маршрут"
        }
        values to name
    }

    fun setResamplerVhq(vhq: Boolean) {
        playbackPreferences.edit().putBoolean("sox_vhq", vhq).apply()
        _uiState.update { it.copy(preferVhq = vhq) }
    }

    fun toggleExclusiveMode() {
        val nextExclusive = !_uiState.value.exclusiveMode
        if (_uiState.value.isLoading) return
        val opened = native.startOutput(exclusive = nextExclusive)
        if (!opened) native.pause()
        val actual = opened && native.outputDeviceName() == "Oboe Excl"
        _uiState.update {
            it.copy(
                exclusiveMode = actual,
                statusMessage = when {
                    !opened -> "Не удалось открыть аудиовыход"
                    nextExclusive && !actual -> "Эксклюзивный режим недоступен. Используется Shared."
                    else -> null
                },
                outputSampleRate = native.outputSampleRate(),
                outputDeviceName = native.outputDeviceName()
            )
        }
    }

    fun selectStemQuality(quality: StemQualityUi) {
        if (stemSeparationJob?.isActive != true) _uiState.update { it.copy(selectedStemQuality = quality) }
    }

    fun setCustomAi(overlap: Int, threads: Int) {
        if (stemSeparationJob?.isActive == true) return
        val percent = overlap.coerceIn(5, 40)
        val workers = threads.coerceIn(1, aiThreadLimit)
        _uiState.update { it.copy(customOverlap = percent, customThreads = workers) }
        aiPreferences.edit().putInt("overlap", percent).putInt("threads", workers).apply()
    }

    fun downloadAiModel() {
        if (_uiState.value.isDownloadingModel || modelDownloadJob?.isActive == true) return
        modelDownloadJob?.cancel()
        modelDownloadJob = viewModelScope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    isDownloadingModel = true,
                    modelDownloadProgress = 0.01f,
                    modelDownloadLabel = "Подключение к Hugging Face..."
                )
            }
            val result = AiStemEngine.downloadModel(getApplication()) { dlMb, totalMb, frac ->
                _uiState.update {
                    it.copy(
                        modelDownloadProgress = frac,
                        modelDownloadLabel = String.format(Locale.US, "%.1f / %.0f МБ", dlMb, totalMb)
                    )
                }
            }
            result.onSuccess {
                _uiState.update {
                    it.copy(
                        isDownloadingModel = false,
                        isAiModelDownloaded = true,
                        modelDownloadProgress = 1f,
                        modelDownloadLabel = "Модель HTDemucs готова"
                    )
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(
                        isDownloadingModel = false,
                        isAiModelDownloaded = AiStemEngine.isModelDownloaded(getApplication()),
                        modelDownloadProgress = 0f,
                        modelDownloadLabel = "Ошибка загрузки: ${err.message ?: "проверь сеть"}"
                    )
                }
            }
        }
    }

    fun deleteAiModel() {
        if (stemSeparationJob?.isActive == true || modelDownloadJob?.isActive == true) return
        AiStemEngine.deleteModel(getApplication())
        _uiState.update {
            it.copy(
                isAiModelDownloaded = false,
                modelDownloadProgress = 0f,
                modelDownloadLabel = "Модель удалена"
            )
        }
    }

    private val stemCacheDir get() = File(getApplication<Application>().cacheDir, "stems_cache")

    fun setStemCache(enabled: Boolean) {
        _uiState.update { it.copy(useStemCache = enabled) }
    }

    private fun measureCache() {
        val bytes = stemCacheDir.walkTopDown().filter { it.isFile }.sumOf { it.length() }
        _uiState.update { it.copy(stemCacheBytes = bytes) }
    }

    fun refreshCacheSize() {
        viewModelScope.launch(Dispatchers.IO) { sourceLock.withLock { measureCache() } }
    }

    fun clearStemCache() {
        if (_uiState.value.cacheBusy || stemSeparationJob?.isActive == true) return
        _uiState.update { it.copy(cacheBusy = true) }
        viewModelScope.launch(Dispatchers.IO) {
            try {
                sourceLock.withLock {
                    val dir = stemCacheDir
                    val cleared = !dir.exists() || dir.deleteRecursively()
                    measureCache()
                    _uiState.update {
                        it.copy(separationStage = if (cleared) "Кэш очищен" else "Часть файлов не удалось удалить")
                    }
                }
            } finally {
                _uiState.update { it.copy(cacheBusy = false) }
            }
        }
    }

    fun separateCurrentTrack() {
        val track = _uiState.value.currentTrack
        if (track == null || track.id == -99L) {
            _uiState.update { it.copy(statusMessage = "Сначала выбери реальный трек") }
            return
        }
        if (_uiState.value.isLoading || _uiState.value.cacheBusy || stemSeparationJob?.isActive == true) return
        val path = activeReadablePath
        if (path == null) {
            _uiState.update { it.copy(statusMessage = "Не удалось прочитать файл для разбивки") }
            return
        }

        val settings = _uiState.value
        val quality = settings.selectedStemQuality
        if (quality != StemQualityUi.ECO && !AiStemEngine.isModelDownloaded(getApplication())) {
            _uiState.update {
                it.copy(
                    isAiModelDownloaded = false,
                    statusMessage = "Сначала скачай AI-модель HTDemucs (166 МБ) кнопкой выше"
                )
            }
            return
        }

        stemSeparationJob?.cancel()
        stemSeparationJob = viewModelScope.launch(Dispatchers.Default) {
            sourceLock.withLock {
                ensureActive()
                val cacheDir = if (settings.useStemCache) stemCacheDir.apply { mkdirs() }.absolutePath else ""
                val file = File(path)
                val trackKey = "v2_${file.length()}_${file.lastModified()}_t_${track.id}_${track.title.hashCode().toUInt().toString(16)}"

                if (quality == StemQualityUi.ECO) {
                    _uiState.update {
                        it.copy(
                            isSeparatingStems = true,
                            separationProgress = 0.08f,
                            separationStage = "Быстрый DSP..."
                        )
                    }
                    val ok = native.separateLoadedTrack(0, cacheDir, trackKey)
                    measureCache()
                    ensureActive()
                    if (ok) {
                        loadedStemKey = null
                        _uiState.update {
                            it.copy(
                                isSeparatingStems = false,
                                separationProgress = 1f,
                                separationStage = "Готово (Быстрый DSP)", loadedStemLabel = quality.title,
                                stemsReady = true, isStemModeActive = true
                            )
                        }
                    } else {
                        _uiState.update {
                            it.copy(
                                isSeparatingStems = false,
                                separationProgress = 0f,
                                separationStage = "Ошибка DSP-разбивки"
                            )
                        }
                    }
                    return@launch
                }

                val (overlap, threads) = when (quality) {
                    StemQualityUi.AI_CUSTOM -> settings.customOverlap to settings.customThreads
                    StemQualityUi.AI_STUDIO -> 25 to 6
                    StemQualityUi.AI_BALANCED -> 10 to 4
                    StemQualityUi.ECO -> return@launch
                }
                val label = "${quality.title} · $overlap%"
                _uiState.update {
                    it.copy(
                        isSeparatingStems = true,
                        separationProgress = 0.02f,
                        separationStage = "Запуск HTDemucs AI..."
                    )
                }

                val aiKey = "${trackKey}_aligned_$overlap"
                if (settings.useStemCache && loadedStemKey == aiKey && settings.stemsReady) {
                    ensureActive()
                    native.setStemModeActive(true)
                    _uiState.update { it.copy(
                        isSeparatingStems = false, isStemModeActive = true, loadedStemLabel = label,
                        separationProgress = 1f, separationStage = "Из памяти · $label"
                    ) }
                    return@launch
                }
                var fromCache = false
                val res = AiStemEngine.separateWithHtDemucs(
                    context = getApplication(),
                    native = native,
                    trackPath = path,
                    cacheDir = cacheDir,
                    // Equivalent presets share audio. Thread count only affects scheduling.
                    trackKey = aiKey,
                    overlapPercent = overlap,
                    threads = threads
                ) { frac, stage ->
                    fromCache = stage == "Загружено из AI-кэша"
                    _uiState.update {
                        it.copy(separationProgress = frac, separationStage = stage)
                    }
                }

                ensureActive()
                measureCache()
                res.onSuccess {
                    loadedStemKey = aiKey
                    _uiState.update {
                        it.copy(
                            isSeparatingStems = false,
                            separationProgress = 1f,
                            separationStage = if (fromCache) "Из кэша · $label" else "Готово · $label", loadedStemLabel = label,
                            stemsReady = true, isStemModeActive = true
                        )
                    }
                }.onFailure { err ->
                    _uiState.update {
                        it.copy(
                            isSeparatingStems = false,
                            separationProgress = 0f,
                            separationStage = "Ошибка AI: ${err.message ?: "неизвестно"}"
                        )
                    }
                }
            }
        }
    }

    fun toggleStemMode(enabled: Boolean) {
        native.setStemModeActive(enabled)
        _uiState.update { it.copy(isStemModeActive = native.isStemModeActive()) }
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

    fun fetchLyricsForCurrentTrack(forceRefresh: Boolean = false) {
        val track = _uiState.value.currentTrack ?: return
        if (_uiState.value.isLoading) return
        lyricsJob?.cancel()
        lyricsJob = viewModelScope.launch {
            _uiState.update { it.copy(lyrics = it.lyrics.copy(isLoading = true, error = null)) }

            val local = if (forceRefresh) null else withContext(Dispatchers.IO) {
                runCatching { LyricsRepository.loadLocalOrCachedLyrics(getApplication(), track) }.getOrNull()
            }
            ensureActive()
            if (local != null) {
                _uiState.update {
                    it.copy(lyrics = LyricsState(isLoading = false, sourceLabel = local.first, lines = local.second))
                }
                return@launch
            }

            val fetched = withContext(Dispatchers.IO) { LyricsRepository.fetchFromLrclib(getApplication(), track) }
            ensureActive()
            fetched.onSuccess { (label, lines) ->
                _uiState.update {
                    it.copy(lyrics = LyricsState(isLoading = false, sourceLabel = label, lines = lines))
                }
            }.onFailure { err ->
                _uiState.update {
                    it.copy(lyrics = LyricsState(isLoading = false, error = err.message ?: "Не удалось загрузить текст"))
                }
            }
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
                track.artist.contains(q, ignoreCase = true) ||
                track.album.contains(q, ignoreCase = true)
            matchesFormat && matchesQuery
        }
    }

    override fun onCleared() {
        super.onCleared()
        focusRequest?.let { audioManager.abandonAudioFocusRequest(it) }
        native.pause()
        native.release()
    }
}
