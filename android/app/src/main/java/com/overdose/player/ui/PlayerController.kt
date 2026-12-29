@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.overdose.player.ui

import android.app.Application
import android.content.Context
import android.content.Intent
import android.media.AudioAttributes
import android.media.AudioFocusRequest
import android.media.AudioManager
import android.net.Uri
import androidx.core.content.ContextCompat
import com.overdose.player.PlaybackService
import com.overdose.player.audio.*
import kotlinx.coroutines.*
import kotlinx.coroutines.flow.*
import kotlinx.coroutines.sync.Mutex
import kotlinx.coroutines.sync.withLock
import java.io.File
import java.util.Locale

/** Process-scoped controller shared by the activity and the media service. */
class PlayerController(private val app: Application) {
    private val scope = CoroutineScope(SupervisorJob() + Dispatchers.Main.immediate)
    private val serial = Dispatchers.IO.limitedParallelism(1)
    private val waveReader = Dispatchers.IO.limitedParallelism(1)
    private val engineLock = Mutex()
    private val manager = app.getSystemService(AudioManager::class.java)
    private val native = OverdoseNative(48000)
    private val usb = UsbDac(app, native)
    private val store = CollectionStore(app)
    private val prefs = app.getSharedPreferences("settings", Context.MODE_PRIVATE)
    private var trackLoadJob: Job? = null
    private var waveformJob: Job? = null
    private var stemSeparationJob: Job? = null
    private var modelDownloadJob: Job? = null
    private var lyricsJob: Job? = null
    private var pickJob: Job? = null
    private var scanJob: Job? = null
    private var ticker: Job? = null
    private var preload: Job? = null
    private var prepared: Pair<LocalTrack, String>? = null
    private var loaded = false
    private var activeReadablePath: String? = null
    private var hasFocus = false
    private var resumeAfterLoss = false
    private var visible = false
    private val _uiState = MutableStateFlow(PlayerUiState(
        amoled = prefs.getBoolean("amoled", false),
        reactive = prefs.getBoolean("reactive", false),
        dynamicColor = prefs.getBoolean("dynamic", true),
        exclusiveMode = prefs.getBoolean("strictUsb", false),
        favorites = store.favorites(), playlists = store.playlists(),
        eqEnabled = prefs.getBoolean("eq", false),
        preamp = prefs.getFloat("preamp", 0f),
        peqBands = PeqStore.loadBands(prefs),
        peqProfileName = PeqStore.loadProfileName(prefs),
        savedPeqProfiles = PeqStore.loadSavedProfiles(prefs),
        crossfeedPreset = CrossfeedPresetUi.fromId(prefs.getInt("crossfeed", 0)),
        resamplerPhase = ResamplerPhaseUi.fromId(prefs.getInt("srcPhase", 0)),
        hasHqResampler = native.hasHqResampler(), hasNeonSimd = native.hasNeonSimd()
    ))
    val uiState = _uiState.asStateFlow()
    private val _positionMs = MutableStateFlow(0L)
    val positionMs = _positionMs.asStateFlow()
    private val _peak = MutableStateFlow(0f)
    val peak = _peak.asStateFlow()

    init {
        with(uiState.value) {
            native.configurePeq(eqEnabled, preamp, peqBands)
            native.configureCrossfeed(crossfeedPreset.id)
            native.setResamplerPhase(resamplerPhase.id)
        }
        scope.launch {
            val model = withContext(Dispatchers.IO) { AiStemEngine.isModelDownloaded(app) }
            _uiState.update { it.copy(isAiModelDownloaded = model) }
        }
    }

    private val focus = AudioFocusRequest.Builder(AudioManager.AUDIOFOCUS_GAIN)
        .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
            .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
        .setWillPauseWhenDucked(true)
        .setOnAudioFocusChangeListener { change ->
            when (change) {
                AudioManager.AUDIOFOCUS_GAIN -> if (resumeAfterLoss) {
                    resumeAfterLoss = false
                    resume()
                }
                AudioManager.AUDIOFOCUS_LOSS -> pause()
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT,
                AudioManager.AUDIOFOCUS_LOSS_TRANSIENT_CAN_DUCK -> {
                    if (uiState.value.isPlaying || uiState.value.isLoading) {
                        pause(abandon = false)
                        resumeAfterLoss = true
                    }
                }
            }
        }.build()

    internal var followingLyrics = false
    private var motionAllowed = true
    fun setVisible(value: Boolean, motion: Boolean = true) {
        visible = value
        motionAllowed = motion
        if (!motion || !value) _peak.value = 0f
    }

    private fun loadTrackDetails(path: String) {
        waveformJob?.cancel()
        waveformJob = scope.launch {
            val peaks = withContext(waveReader) { native.extractWaveform(path, 96).toList() }
            _uiState.update { it.copy(waveformPeaks = peaks) }
        }
        fetchLyricsForCurrentTrack(online = false)
    }

    // Only the main dispatcher publishes a prepared decoder. Cancellation while
    // opening a file cannot arm an obsolete entry after an edit or manual skip.
    private fun preloadNext(state: PlayerUiState) {
        if (preload != null || stemSeparationJob?.isActive == true) return
        val next = state.queue.adjacent(state.currentTrack ?: return, 1, false) ?: return
        if (next.contentUri == Uri.EMPTY) return
        preload = scope.launch {
            val path = withContext(serial) {
                val file = runCatching { MediaLibraryScanner.resolveNativeReadablePath(app, next) }.getOrNull()
                ensureActive()
                file?.takeIf(native::prepareNext)
            } ?: return@launch
            if (native.armNext()) prepared = next to path
        }
    }

    private fun syncTransition(cancel: Boolean = false): Boolean {
        if (preload == null) return false
        if (cancel) preload?.cancel()
        val entry = prepared
        if (!cancel && entry == null) return false
        val changed = native.takeTransition(cancel)
        if (cancel || changed) {
            preload = null
            prepared = null
            scope.launch(serial) { native.discardStandby() }
        }
        if (!changed || entry == null) return false
        val (track, path) = entry
        activeReadablePath = path
        val rate = native.outputSampleRate().coerceAtLeast(1)
        val duration = native.totalFrames() * 1000 / rate
        native.applyStemPreset(StemPresetUi.ORIGINAL.id)
        _positionMs.value = native.cursorFrame() * 1000 / rate
        _uiState.update { it.copy(currentTrack = track, sourceSampleRate = native.sourceSampleRate(),
            sourceBitsPerSample = native.sourceBitsPerSample(),
            sourceBitrateKbps = native.sourceBitrateKbps(),
            durationMs = duration.takeIf { ms -> ms > 0 } ?: track.durationMs,
            waveformPeaks = emptyList(), lyrics = LyricsState(), stemsReady = false,
            isStemModeActive = false, isSeparatingStems = false, separationStage = "",
            separationProgress = 0f, activePreset = StemPresetUi.ORIGINAL, stems = defaultStems()) }
        loadTrackDetails(path)
        return true
    }

    private fun monitor() {
        ticker?.cancel()
        ticker = scope.launch {
            var startupPolls = 0
            while (isActive && uiState.value.isPlaying) {
                syncTransition()
                val state = uiState.value
                _positionMs.value = native.cursorFrame() * 1000 / state.outputSampleRate.coerceAtLeast(1)
                val meter = visible && state.reactive && motionAllowed && _peak.subscriptionCount.value > 0
                if (meter) _peak.value = native.peak()
                if (!native.isPlaying() || !native.outputRunning()) {
                    if (syncTransition()) continue
                    val next = state.queue.adjacent(state.currentTrack ?: break, 1, false)
                    when {
                        native.failed() -> fail("Ошибка декодирования")
                        !native.outputRunning() -> {
                            if (state.exclusiveMode) setUsbGain(-40f)
                            fail("Аудиоустройство отключено")
                        }
                        next != null -> playTrack(next, state.queue)
                        else -> pause()
                    }
                    break
                }
                val remaining = state.durationMs - _positionMs.value
                // Avoid keeping a second decoder awake for an entire album track.
                if (remaining <= 15_000 * state.playbackSpeed) preloadNext(state)
                delay(when {
                    _positionMs.value == 0L && visible && startupPolls++ < 80 -> 12L
                    remaining in 1..600 -> 25L
                    !visible -> 300L
                    followingLyrics -> 32L
                    meter -> 50L
                    else -> 100L
                })
            }
        }
    }

    private fun fail(message: String) {
        pause()
        _uiState.update { it.copy(statusMessage = message) }
    }

    fun clearMessage() = _uiState.update { it.copy(statusMessage = null) }

    fun onPermissionUpdated(granted: Boolean) {
        if (granted && uiState.value.permissionGranted) return
        _uiState.update { it.copy(permissionGranted = granted) }
        refreshLibrary()
    }

    fun refreshLibrary() {
        scanJob?.cancel()
        _uiState.update { it.copy(scanning = true) }
        scanJob = scope.launch {
            try {
                val allowed = uiState.value.permissionGranted
                val found = withContext(Dispatchers.IO) {
                    val picked = app.contentResolver.persistedUriPermissions.filter { it.isReadPermission }
                        .map { MediaLibraryScanner.buildTrackFromPickedUri(app, it.uri) }
                    val device = if (allowed) MediaLibraryScanner.scanDeviceAudio(app) else emptyList()
                    (device + picked).distinctBy { it.key }
                }
                _uiState.update { it.copy(tracks = found, scanning = false) }
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                _uiState.update { it.copy(scanning = false, statusMessage = "Не удалось прочитать медиатеку") }
            }
        }
    }

    fun setSearchQuery(query: String) = _uiState.update { it.copy(searchQuery = query) }
    fun setFormatFilter(format: String) = _uiState.update { it.copy(selectedFormatFilter = format) }

    fun playPickedUri(uri: Uri) {
        pickJob?.cancel()
        pickJob = scope.launch {
            val track = withContext(Dispatchers.IO) {
                runCatching { app.contentResolver.takePersistableUriPermission(uri, Intent.FLAG_GRANT_READ_URI_PERMISSION) }
                MediaLibraryScanner.buildTrackFromPickedUri(app, uri)
            }
            _uiState.update { it.copy(tracks = listOf(track) + it.tracks.filterNot { t -> t.key == track.key }) }
            pickJob = null
            playTrack(track)
        }
    }

    fun playTrack(track: LocalTrack, queue: List<LocalTrack> = uiState.value.tracks) {
        pickJob?.cancel()
        trackLoadJob?.cancel()
        waveformJob?.cancel()
        lyricsJob?.cancel()
        stemSeparationJob?.cancel()
        ticker?.cancel()
        native.pause()
        if (preload != null) {
            preload?.cancel()
            preload = null
            native.takeTransition(cancel = true)
            prepared = null
            scope.launch(serial) { native.discardStandby() }
        }
        loaded = false
        activeReadablePath = null
        _positionMs.value = 0
        _uiState.update {
            it.copy(currentTrack = track, queue = if (track in queue) queue else listOf(track),
                isLoading = true, isPlaying = false, durationMs = track.durationMs,
                sourceSampleRate = 0, sourceBitsPerSample = 0, sourceBitrateKbps = 0,
                waveformPeaks = emptyList(), isStemModeActive = false, stemsReady = false,
                isSeparatingStems = false, separationStage = "", separationProgress = 0f,
                activePreset = StemPresetUi.ORIGINAL, stems = defaultStems(),
                lyrics = LyricsState(), statusMessage = null)
        }
        trackLoadJob = scope.launch {
            try {
                val demo = track.contentUri == Uri.EMPTY
                val path = withContext(serial) {
                    engineLock.withLock {
                        ensureActive()
                        usb.close()
                        if (demo) {
                            check(native.loadDemoStems())
                            null
                        } else {
                            val file = checkNotNull(MediaLibraryScanner.resolveNativeReadablePath(app, track))
                            ensureActive()
                            check(native.loadTrack(file, uiState.value.exclusiveMode))
                            file
                        }
                    }
                }
                loaded = true
                with(uiState.value) {
                    native.configurePeq(eqEnabled, preamp, peqBands)
                    native.configureCrossfeed(crossfeedPreset.id)
                }
                activeReadablePath = path
                native.applyStemPreset(StemPresetUi.ORIGINAL.id)
                val duration = native.totalFrames() * 1000 / native.outputSampleRate().coerceAtLeast(1)
                _uiState.update { it.copy(sourceSampleRate = native.sourceSampleRate(),
                    sourceBitsPerSample = native.sourceBitsPerSample(),
                    sourceBitrateKbps = native.sourceBitrateKbps(),
                    durationMs = duration.takeIf { ms -> ms > 0 } ?: track.durationMs,
                    isStemModeActive = demo, stemsReady = demo) }
                startPlayback()
                if (path != null) loadTrackDetails(path)
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                fail("Не удалось открыть «${track.title}». Проверьте формат и доступ к файлу")
            }
        }
    }

    private suspend fun startPlayback() {
        val device = try {
            if (uiState.value.exclusiveMode) usb.requestDevice() else null
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail(e.message ?: "Нет доступа к USB-ЦАП")
        }
        if (!hasFocus) {
            hasFocus = manager.requestAudioFocus(focus) == AudioManager.AUDIOFOCUS_REQUEST_GRANTED
            if (!hasFocus) return fail("Другое приложение удерживает аудиофокус")
        }
        try {
            ContextCompat.startForegroundService(app, Intent(app, PlaybackService::class.java))
        } catch (_: Exception) {
            return fail("Не удалось запустить службу воспроизведения")
        }
        val output = try {
            withContext(serial) {
                if (device != null) {
                    native.usbGain(uiState.value.usbGainDb)
                    val trackPath = activeReadablePath
                    usb.open(device) { negotiatedRate ->
                        val ok = if (trackPath != null) native.loadTrackAtRate(trackPath, negotiatedRate) else true
                        if (ok) with(uiState.value) {
                            native.configurePeq(eqEnabled, preamp, peqBands)
                            native.configureCrossfeed(crossfeedPreset.id)
                        }
                        ok
                    }
                } else {
                    usb.close()
                    check(native.ensureOutputStarted(false)) { "Не удалось открыть аудиовыход" }
                    native.outputDeviceName()
                }
            }
        } catch (e: CancellationException) {
            throw e
        } catch (e: Exception) {
            return fail(e.message ?: "Не удалось открыть аудиовыход")
        }
        native.play()
        _uiState.update { it.copy(isPlaying = true, isLoading = false,
            outputSampleRate = native.outputSampleRate(), outputDeviceName = output, statusMessage = null) }
        monitor()
    }

    fun pause(abandon: Boolean = true) {
        resumeAfterLoss = false
        ticker?.cancel()
        trackLoadJob?.cancel()
        native.pause()
        syncTransition(cancel = true)
        if (abandon && hasFocus) {
            manager.abandonAudioFocusRequest(focus)
            hasFocus = false
        }
        _peak.value = 0f
        _uiState.update { it.copy(isPlaying = false, isLoading = false, outputDeviceName = "Выход закрыт") }
        scope.launch(serial) {
            usb.close()
            native.stopOutput()
        }
    }

    fun resume() {
        val state = uiState.value
        val current = state.currentTrack ?: return
        if (state.isLoading || state.isPlaying) return
        if (!loaded || native.failed() ||
            native.totalFrames() in 1..native.cursorFrame()) return playTrack(current, state.queue)
        _uiState.update { it.copy(isLoading = true) }
        trackLoadJob = scope.launch { startPlayback() }
    }

    fun togglePlayPause() = if (uiState.value.isPlaying || uiState.value.isLoading) pause() else resume()
    fun seekToFraction(fraction: Float) {
        if (!loaded) return
        syncTransition()
        val total = native.totalFrames()
        if (total <= 0L) return
        val targetFrame = (total * fraction.coerceIn(0f, 1f)).toLong()
        native.seekFrame(targetFrame)
        val sr = native.outputSampleRate().coerceAtLeast(1)
        _positionMs.value = (targetFrame * 1000L) / sr
    }

    fun seekToMs(targetMs: Long) {
        if (!loaded) return
        syncTransition()
        val sr = native.outputSampleRate().coerceAtLeast(1)
        val bounded = targetMs.coerceIn(0L, uiState.value.durationMs)
        native.seekFrame(bounded * sr / 1000L)
        _positionMs.value = bounded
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

    fun playNext() = move(1)
    fun playPrevious() = move(-1)
    private fun move(delta: Int) {
        syncTransition()
        val state = uiState.value
        val current = state.currentTrack ?: return
        state.queue.adjacent(current, delta, true)?.let { playTrack(it, state.queue) }
    }

    fun enqueue(track: LocalTrack, next: Boolean) {
        syncTransition(cancel = true)
        val s = uiState.value
        if (s.currentTrack == null) return playTrack(track, listOf(track))
        if (track.key == s.currentTrack.key) return
        val list = s.queue.filterNot { it.key == track.key }.toMutableList()
        list.add(if (next) list.indexOf(s.currentTrack) + 1 else list.size, track)
        _uiState.update { it.copy(queue = list, statusMessage = "Очередь обновлена") }
    }

    fun removeFromQueue(track: LocalTrack) {
        syncTransition(cancel = true)
        _uiState.update { if (track != it.currentTrack) it.copy(queue = it.queue - track) else it }
    }

    fun favorite(track: LocalTrack) {
        val keys = uiState.value.favorites
        val updated = if (track.key in keys) keys - track.key else keys + track.key
        store.saveFavorites(updated)
        _uiState.update { it.copy(favorites = updated) }
    }

    fun playlist(name: String, track: LocalTrack? = null, delete: Boolean = false) {
        val key = name.trim().takeIf { it.isNotEmpty() } ?: return
        val lists = uiState.value.playlists
        val old = lists[key].orEmpty()
        val updated = if (delete) lists - key else lists + (key to (track?.let { old.toggle(it.key) } ?: old))
        store.savePlaylists(updated)
        _uiState.update { it.copy(playlists = updated) }
    }

    fun setAppearance(amoled: Boolean, reactive: Boolean, dynamic: Boolean) {
        prefs.edit().putBoolean("amoled", amoled).putBoolean("reactive", reactive)
            .putBoolean("dynamic", dynamic).apply()
        _uiState.update { it.copy(amoled = amoled, reactive = reactive, dynamicColor = dynamic) }
    }

    fun setPeq(enabled: Boolean, preamp: Float, bands: List<PeqBand>, profileName: String = "") {
        val padded = padPeqBands(bands)
        val clampedPreamp = preamp.coerceIn(-18f, 0f)
        native.configurePeq(enabled, clampedPreamp, padded)
        PeqStore.save(prefs, enabled, clampedPreamp, padded, profileName)
        _uiState.update {
            it.copy(
                eqEnabled = enabled,
                preamp = clampedPreamp,
                peqBands = padded,
                peqProfileName = profileName
            )
        }
    }

    fun applyPeqProfile(profile: PeqProfile) {
        setPeq(true, profile.preampDb, profile.bands, profile.name)
    }

    fun importAutoEqText(text: String, sourceName: String = "AutoEQ"): Boolean {
        val profile = AutoEqParser.parse(text, sourceName)
        if (profile == null) {
            _uiState.update { it.copy(statusMessage = "Не удалось распознать формат AutoEQ / ParametricEQ") }
            return false
        }
        applyPeqProfile(profile)
        val activeCount = profile.bands.count { it.enabled && kotlin.math.abs(it.gainDb) >= 1e-4f }
        _uiState.update {
            it.copy(statusMessage = "Профиль «${profile.name}» ($activeCount пол., ${formatDb(profile.preampDb)})")
        }
        return true
    }

    fun importAutoEqUri(uri: Uri) {
        scope.launch {
            val loaded = withContext(Dispatchers.IO) {
                runCatching {
                    var name = "AutoEQ"
                    app.contentResolver.query(
                        uri,
                        arrayOf(android.provider.OpenableColumns.DISPLAY_NAME),
                        null,
                        null,
                        null
                    )?.use { c ->
                        if (c.moveToFirst()) {
                            val idx = c.getColumnIndex(android.provider.OpenableColumns.DISPLAY_NAME)
                            if (idx >= 0) {
                                name = c.getString(idx)?.substringBeforeLast('.')?.ifBlank { name } ?: name
                            }
                        }
                    }
                    val text = app.contentResolver.openInputStream(uri)?.use { stream ->
                        val buf = ByteArray(131_072)
                        val n = stream.read(buf)
                        if (n > 0) String(buf, 0, n, Charsets.UTF_8) else ""
                    }.orEmpty()
                    name to text
                }.getOrNull()
            }
            if (loaded == null || loaded.second.isBlank()) {
                _uiState.update { it.copy(statusMessage = "Не удалось прочитать файл AutoEQ") }
                return@launch
            }
            importAutoEqText(loaded.second, loaded.first)
        }
    }

    fun saveCurrentPeqProfile(name: String) {
        val trimmed = name.trim().take(48)
        if (trimmed.isEmpty()) return
        val s = uiState.value
        val profile = PeqProfile(trimmed, s.preamp, padPeqBands(s.peqBands))
        val updated = s.savedPeqProfiles.filterNot { it.name.equals(trimmed, ignoreCase = true) } + profile
        PeqStore.saveSavedProfiles(prefs, updated)
        PeqStore.save(prefs, s.eqEnabled, s.preamp, profile.bands, trimmed)
        _uiState.update {
            it.copy(
                savedPeqProfiles = updated,
                peqProfileName = trimmed,
                statusMessage = "Профиль «$trimmed» сохранён"
            )
        }
    }

    fun deleteSavedPeqProfile(name: String) {
        val s = uiState.value
        val updated = s.savedPeqProfiles.filterNot { it.name.equals(name, ignoreCase = true) }
        PeqStore.saveSavedProfiles(prefs, updated)
        val nextName = if (s.peqProfileName.equals(name, ignoreCase = true)) "" else s.peqProfileName
        PeqStore.save(prefs, s.eqEnabled, s.preamp, s.peqBands, nextName)
        _uiState.update {
            it.copy(
                savedPeqProfiles = updated,
                peqProfileName = nextName,
                statusMessage = "Профиль «$name» удалён"
            )
        }
    }

    fun exportCurrentPeqText(): String {
        val s = uiState.value
        val name = s.peqProfileName.ifBlank { "Custom PEQ" }
        return AutoEqParser.export(PeqProfile(name, s.preamp, s.peqBands))
    }

    fun exportCurrentPeqToUri(uri: Uri) {
        val text = exportCurrentPeqText()
        scope.launch {
            val ok = withContext(Dispatchers.IO) {
                runCatching {
                    app.contentResolver.openOutputStream(uri)?.use { stream ->
                        stream.write(text.toByteArray(Charsets.UTF_8))
                        stream.flush()
                    } != null
                }.getOrDefault(false)
            }
            _uiState.update {
                it.copy(statusMessage = if (ok) "Профиль PEQ экспортирован" else "Не удалось сохранить файл")
            }
        }
    }

    fun setCrossfeed(preset: CrossfeedPresetUi) {
        native.configureCrossfeed(preset.id)
        prefs.edit().putInt("crossfeed", preset.id).apply()
        _uiState.update { it.copy(crossfeedPreset = preset) }
    }

    fun setResamplerPhase(phase: ResamplerPhaseUi) {
        native.setResamplerPhase(phase.id)
        prefs.edit().putInt("srcPhase", phase.id).apply()
        val s = uiState.value
        val note = if (s.sourceSampleRate > 0 && s.sourceSampleRate != s.outputSampleRate) {
            "Фаза ресэмплера применится со следующего трека"
        } else null
        _uiState.update { it.copy(resamplerPhase = phase, statusMessage = note ?: it.statusMessage) }
    }

    fun toggleExclusiveMode() {
        val next = !uiState.value.exclusiveMode
        // A direct DAC may bypass Android volume. Never switch live or
        // silently promote the legacy Oboe preference to the new route.
        pause()
        prefs.edit().putBoolean("strictUsb", next).apply()
        _uiState.update { it.copy(exclusiveMode = next, usbGainDb = -40f) }
    }

    fun setUsbGain(db: Float) {
        val value = db.coerceIn(-60f, 0f)
        native.usbGain(value)
        _uiState.update { it.copy(usbGainDb = value) }
    }

    fun selectStemQuality(quality: StemQualityUi) {
        _uiState.update { it.copy(selectedStemQuality = quality) }
    }

    fun downloadAiModel() {
        if (modelDownloadJob?.isActive == true) return
        modelDownloadJob?.cancel()
        modelDownloadJob = scope.launch(Dispatchers.IO) {
            _uiState.update {
                it.copy(
                    isDownloadingModel = true,
                    modelDownloadProgress = 0.01f,
                    modelDownloadLabel = "Подключение к Hugging Face..."
                )
            }
            val result = AiStemEngine.downloadModel(app) { dlMb, totalMb, frac ->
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
                        isAiModelDownloaded = AiStemEngine.isModelDownloaded(app),
                        modelDownloadProgress = 0f,
                        modelDownloadLabel = "Ошибка загрузки: ${err.message ?: "проверь сеть"}"
                    )
                }
            }
        }
    }

    fun deleteAiModel() {
        if (modelDownloadJob?.isActive == true || stemSeparationJob?.isActive == true) return
        modelDownloadJob = scope.launch(Dispatchers.IO) {
            AiStemEngine.deleteModel(app)
            val exists = AiStemEngine.isModelDownloaded(app)
            _uiState.update {
                it.copy(isAiModelDownloaded = exists, modelDownloadProgress = 0f,
                    modelDownloadLabel = if (exists) "Не удалось удалить модель" else "Модель удалена")
            }
        }
    }

    fun separateCurrentTrack() {
        syncTransition()
        val track = _uiState.value.currentTrack
        if (track == null || track.id == -99L || uiState.value.isLoading) {
            _uiState.update { it.copy(statusMessage = "Сначала выбери реальный трек") }
            return
        }
        val path = activeReadablePath
        if (path == null) {
            _uiState.update { it.copy(statusMessage = "Не удалось прочитать файл для разбивки") }
            return
        }

        val quality = _uiState.value.selectedStemQuality
        if (quality != StemQualityUi.ECO && !uiState.value.isAiModelDownloaded) {
            _uiState.update {
                it.copy(
                    isAiModelDownloaded = false,
                    statusMessage = "Сначала скачайте модель HTDemucs"
                )
            }
            return
        }

        if (syncTransition(cancel = true)) return
        stemSeparationJob?.cancel()
        stemSeparationJob = scope.launch(Dispatchers.Default) {
            engineLock.withLock {
                ensureActive()
                val snapshot = uiState.value
                val neural = quality != StemQualityUi.ECO
                val memory = android.app.ActivityManager.MemoryInfo()
                app.getSystemService(android.app.ActivityManager::class.java).getMemoryInfo(memory)
                val budget = separationBudget(snapshot.durationMs, snapshot.sourceSampleRate, neural)
                val cacheDir = File(app.cacheDir, "stems_cache").apply { mkdirs() }
                val trackKey = "v2_${track.modified}_${File(path).length()}_${track.id}_${track.title.hashCode().toUInt().toString(16)}"
                val modelKey = "${trackKey}_${quality.name.lowercase(Locale.US)}"
                if (neural && snapshot.durationMs > 0 &&
                    separationBudget(snapshot.durationMs, snapshot.sourceSampleRate, false) < memory.availMem - memory.threshold &&
                    native.loadCachedAiStems(cacheDir.absolutePath, modelKey)) {
                    ensureActive()
                    native.applyStemPreset(StemPresetUi.ORIGINAL.id)
                    _uiState.update {
                        it.copy(isSeparatingStems = false, separationStage = "Стемы из кэша",
                            separationProgress = 1f, isStemModeActive = true, stemsReady = true,
                            activePreset = StemPresetUi.ORIGINAL, stems = defaultStems())
                    }
                    return@withLock
                }
                val warning = when {
                    neural && snapshot.hasNeonSimd && android.os.Build.SUPPORTED_ABIS.any { it.startsWith("x86") } ->
                        "На этом эмуляторе используйте сборку x86_64 или быстрый DSP"
                    snapshot.durationMs <= 0 -> "Для разделения нужна известная длительность"
                    memory.lowMemory || budget > memory.availMem - memory.threshold ->
                        if (neural) "Для HTDemucs мало свободной памяти. Выберите быстрый DSP"
                        else "Для разделения этого трека мало свободной памяти"
                    else -> null
                }
                if (warning != null) {
                    _uiState.update { it.copy(isSeparatingStems = false, separationStage = warning) }
                    return@withLock
                }
                if (quality == StemQualityUi.ECO) {
                    _uiState.update {
                        it.copy(
                            isSeparatingStems = true,
                            separationProgress = 0.08f,
                            separationStage = "Быстрый DSP…"
                        )
                    }
                    val ok = native.separateLoadedTrack(0, cacheDir.absolutePath, trackKey)
                    ensureActive()
                    if (ok) {
                        native.applyStemPreset(StemPresetUi.ORIGINAL.id)
                        _uiState.update {
                            it.copy(
                                isSeparatingStems = false,
                                separationProgress = 1f,
                                separationStage = "Готово (Быстрый DSP)",
                                isStemModeActive = true, stemsReady = true,
                                stems = defaultStems(), activePreset = StemPresetUi.ORIGINAL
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
                    return@withLock
                }

                val overlap = if (quality == StemQualityUi.AI_STUDIO) 0.25f else 0.10f
                val threads = if (quality == StemQualityUi.AI_STUDIO) 6 else 4
                _uiState.update {
                    it.copy(
                        isSeparatingStems = true,
                        separationProgress = 0.02f,
                        separationStage = "Запуск HTDemucs AI..."
                    )
                }

                val res = AiStemEngine.separateWithHtDemucs(
                    context = app,
                    native = native,
                    trackPath = path,
                    cacheDir = cacheDir.absolutePath,
                    trackKey = modelKey,
                    overlapRatio = overlap,
                    threads = threads
                ) { frac, stage ->
                    ensureActive()
                    _uiState.update {
                        it.copy(separationProgress = frac, separationStage = stage)
                    }
                }

                ensureActive()
                res.onSuccess {
                    native.applyStemPreset(StemPresetUi.ORIGINAL.id)
                    _uiState.update {
                        it.copy(
                            isSeparatingStems = false,
                            separationProgress = 1f,
                            separationStage = "Готово (${quality.title})",
                            isStemModeActive = true, stemsReady = true,
                            stems = defaultStems(), activePreset = StemPresetUi.ORIGINAL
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
            s.copy(activePreset = null, stems = s.stems.map { if (it.index == index) it.copy(gain = gain) else it })
        }
    }

    fun toggleStemMute(index: Int) {
        val current = _uiState.value.stems.firstOrNull { it.index == index } ?: return
        val next = !current.muted
        native.setStemMuted(index, next)
        _uiState.update { s ->
            s.copy(activePreset = null, stems = s.stems.map { if (it.index == index) it.copy(muted = next) else it })
        }
    }

    fun toggleStemSolo(index: Int) {
        val current = _uiState.value.stems.firstOrNull { it.index == index } ?: return
        val next = !current.solo
        native.setStemSolo(index, next)
        _uiState.update { s ->
            s.copy(activePreset = null, stems = s.stems.map { if (it.index == index) it.copy(solo = next) else it })
        }
    }

    fun startDemoStemMixer() = playTrack(LocalTrack(-99, "Четыре канала",
        "Overdose • Тест микшера", "Синтетический сигнал", "STEMS", 8000, Uri.EMPTY), emptyList())

    fun fetchLyricsForCurrentTrack(online: Boolean = true) {
        val track = uiState.value.currentTrack ?: return
        lyricsJob?.cancel()
        lyricsJob = scope.launch {
            _uiState.update { it.copy(lyrics = LyricsState(isLoading = true)) }
            val result = withContext(Dispatchers.IO) {
                val local = runCatching { LyricsRepository.loadLocalOrCachedLyrics(app, track) }.getOrNull()
                val found = local ?: if (online) LyricsRepository.fetchFromLrclib(app, track).getOrNull() else null
                if (found != null) LyricsState(sourceLabel = found.first, lines = found.second)
                else LyricsState(error = if (online) "Текст не найден. Проверьте подключение" else null)
            }
            _uiState.update { it.copy(lyrics = result) }
        }
    }
}
