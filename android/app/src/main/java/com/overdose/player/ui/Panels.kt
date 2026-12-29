@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.overdose.player.ui

import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalClipboardManager
import androidx.compose.ui.platform.LocalContext
import com.overdose.player.R
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.PlaylistAdd
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.automirrored.rounded.VolumeOff
import androidx.compose.material.icons.automirrored.rounded.VolumeUp
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.AnnotatedString
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*
import java.util.Locale
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

@Composable
internal fun Settings(s: PlayerUiState, player: PlayerController, open: (Sheet) -> Unit,
    permission: () -> Unit, pick: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("Настройки", style = Display, color = Ink)
        SectionTitle("Звук")
        Action(
            Icons.Rounded.Equalizer,
            "Звук и эквалайзер",
            buildList {
                if (s.eqEnabled) {
                    val active = s.peqBands.count { it.enabled && abs(it.gainDb) >= 1e-4f }
                    add(
                        if (s.peqProfileName.isNotBlank()) "PEQ · ${s.peqProfileName}"
                        else "PEQ ($active акт.)"
                    )
                }
                if (s.crossfeedPreset != CrossfeedPresetUi.OFF) {
                    add("BS2B · ${s.crossfeedPreset.label}")
                }
            }.joinToString(" + ").ifEmpty { "Обход" }
        ) { open(Sheet.Eq) }
        Action(Icons.Rounded.GraphicEq, "Микшер и разделение", "DSP и HTDemucs") { open(Sheet.Mixer) }
        Action(Icons.Rounded.Speed, "Скорость", "${s.playbackSpeed}×") { open(Sheet.Speed) }
        Action(Icons.Rounded.Headphones, "Аудиотракт", s.outputDeviceName) { open(Sheet.Signal) }
        SectionTitle("Оформление")
        ThemeChoice(s.amoled) { player.setAppearance(it, s.reactive, s.dynamicColor) }
        Toggle("Цвет обложки", s.dynamicColor) { player.setAppearance(s.amoled, s.reactive, it) }
        Toggle("Круговая волна PCM", s.reactive) { player.setAppearance(s.amoled, it, s.dynamicColor) }
        SectionTitle("Оценки РЗТ")
        RztPreference()
        SectionTitle("Медиатека")
        Action(Icons.Rounded.FolderOpen, "Открыть файл", click = pick)
        Action(Icons.Rounded.Refresh, if (s.permissionGranted) "Обновить медиатеку" else "Разрешить доступ",
            if (s.scanning) "Поиск музыки…" else "Треков на устройстве • ${s.tracks.size}",
            if (s.permissionGranted) player::refreshLibrary else permission)
        Text("Сетевой поиск текста отправляет LRCLIB название и имя артиста только по вашему запросу.",
            Modifier.padding(vertical = 16.dp), color = Subtle, fontSize = 14.sp)
        FontLicenses()
    }
}

@Composable
private fun ThemeChoice(black: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().selectableGroup().padding(top = 12.dp, bottom = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(12.dp)) {
        listOf("Прилив", "OLED").forEachIndexed { index, name ->
            val selected = black == (index == 1)
            val shape = RoundedCornerShape(8.dp)
            Row(Modifier.weight(1f).background(if (index == 1) Color.Black else Graphite, shape)
                .border(1.dp, if (selected) Accent else Muted.copy(.5f), shape)
                .selectable(selected, role = Role.RadioButton) { change(index == 1) }
                .heightIn(min = 52.dp).padding(horizontal = 12.dp),
                verticalAlignment = Alignment.CenterVertically) {
                Text(name, Modifier.weight(1f), color = Ink)
                if (selected) Icon(Icons.Rounded.Check, null, tint = Accent, modifier = Modifier.size(20.dp))
            }
        }
    }
}

@Composable
private fun FontLicenses() {
    var visible by rememberSaveable { mutableStateOf(false) }
    TextButton(onClick = { visible = true }) { Text("Лицензии шрифтов") }
    if (visible) {
        val resources = LocalContext.current.resources
        var license by remember(resources) { mutableStateOf("") }
        LaunchedEffect(resources) {
            license = kotlinx.coroutines.withContext(kotlinx.coroutines.Dispatchers.IO) {
                listOf(R.raw.unbounded_license, R.raw.manrope_license).joinToString("\n\n") {
                    resources.openRawResource(it).bufferedReader().use { reader -> reader.readText() }
                }
            }
        }
        AlertDialog(onDismissRequest = { visible = false },
            title = { Text("Unbounded и Manrope") },
            text = { Text(license, Modifier.verticalScroll(rememberScrollState())) },
            confirmButton = { TextButton(onClick = { visible = false }) { Text("Закрыть") } })
    }
}

@Composable
private fun SectionTitle(label: String) {
    Text(label, Modifier.padding(top = 24.dp, bottom = 8.dp), color = Accent, style = Heading)
    HorizontalDivider(color = Raised)
}

@Composable
private fun Action(icon: ImageVector, label: String, note: String = "", click: () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(role = Role.Button, onClick = click)
        .heightIn(min = 52.dp).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(16.dp)) {
        Icon(icon, null, tint = Subtle)
        Column(Modifier.weight(1f)) {
            Text(label, color = Ink)
            if (note.isNotBlank()) Text(note, color = Subtle, fontSize = 14.sp)
        }
    }
}

@Composable
internal fun Toggle(title: String, checked: Boolean, change: (Boolean) -> Unit) {
    Row(Modifier.fillMaxWidth().heightIn(min = 56.dp).clickable(role = Role.Switch) { change(!checked) },
        verticalAlignment = Alignment.CenterVertically) {
        Text(title, Modifier.weight(1f), color = Ink)
        Switch(checked, onCheckedChange = change)
    }
}

@Composable
internal fun Panels(
    panel: Sheet,
    s: PlayerUiState,
    player: PlayerController,
    selected: LocalTrack?,
    selectedArtist: String?,
    play: (LocalTrack, List<LocalTrack>) -> Unit,
    menu: (LocalTrack) -> Unit,
    openArtist: (String) -> Unit,
    show: (Sheet?) -> Unit
) {
    if (panel == Sheet.Queue) {
        val current = s.queue.indexOf(s.currentTrack)
        val list = rememberLazyListState(current.coerceAtLeast(0))
        Text("Очередь  ·  ${s.queue.size}", Modifier.padding(horizontal = 16.dp), style = Heading, color = Ink)
        LazyColumn(Modifier.fillMaxWidth().padding(horizontal = 16.dp), state = list) {
            item {
                if (s.queue.isEmpty()) Text("Выберите трек или добавьте его через меню композиции",
                    Modifier.padding(vertical = 24.dp), color = Subtle)
            }
            items(s.queue, key = { it.key }) { track ->
                val active = track.key == s.currentTrack?.key
                Song(track, active, { play(track, s.queue) }) {
                    if (!active) Tool(Icons.Rounded.Close, "Убрать из очереди") { player.removeFromQueue(track) }
                    else Icon(Icons.Rounded.GraphicEq, "Текущий трек", Modifier.padding(12.dp), tint = Accent)
                }
            }
        }
        return
    }
    if (panel == Sheet.Lyrics) {
        Lyrics(s, player)
        return
    }
    if (panel == Sheet.Artist) {
        val sourceTrack = selected ?: s.currentTrack
        val credited = sourceTrack?.let { artistNames(it.artist) }.orEmpty()
        val initial = selectedArtist ?: credited.firstOrNull() ?: "Неизвестный исполнитель"
        ArtistProfileSheet(
            initialArtist = initial,
            creditedArtists = if (credited.any { it.equals(initial, ignoreCase = true) }) credited else listOf(initial),
            state = s,
            play = play,
            menu = menu
        )
        return
    }
    Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).padding(horizontal = 20.dp)
        .padding(bottom = 24.dp)) {
        when (panel) {
            Sheet.Ratings -> (selected ?: s.currentTrack)?.let {
                if (it.key != s.currentTrack?.key) {
                    AutoRating(it.artist, it.title, true, it.year)
                    if (it.hasAlbum) AutoRating(it.albumArtist, it.album, false, it.year)
                }
                RatingsPanel(it)
            }
            Sheet.Info -> TrackInfo(selected ?: s.currentTrack, s, player, openArtist, show)
            Sheet.Playlist -> Playlist(s, selected, player, show)
            Sheet.Mixer -> Mixer(s, player, show)
            Sheet.Speed -> Speed(s, player)
            Sheet.Signal -> Signal(s, player, show)
            Sheet.Eq -> Equalizer(s, player)
            else -> Unit
        }
    }
}

@Composable
private fun TrackInfo(
    t: LocalTrack?,
    s: PlayerUiState,
    player: PlayerController,
    openArtist: (String) -> Unit,
    show: (Sheet?) -> Unit
) {
    if (t == null) return
    Text(t.title, style = Heading, color = Ink)
    Text(listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" • "), color = Subtle)
    val current = t.key == s.currentTrack?.key
    val time = if (current) s.durationMs else t.durationMs
    val spec = if (current && s.sourceSampleRate > 0) {
        formatAudioSpec(t.formatTag, s.sourceSampleRate, s.sourceBitsPerSample, s.sourceBitrateKbps)
    } else t.formatTag
    val hiRes = current && isHiResAudio(t.formatTag, s.sourceSampleRate, s.sourceBitsPerSample)
    Text(
        listOfNotNull(
            if (hiRes) "Hi-Res" else null,
            spec.takeIf { it.isNotBlank() },
            formatTimeMs(time).takeIf { time > 0 }
        ).joinToString("  /  "),
        Modifier.padding(vertical = 12.dp),
        style = Figures,
        color = Accent
    )
    if (t.contentUri == android.net.Uri.EMPTY) {
        Action(Icons.Rounded.GraphicEq, "Микшер") { show(Sheet.Mixer) }
        return
    }
    Action(Icons.Rounded.Person, "Профиль артиста", t.artist) { openArtist(t.albumArtist) }
    Action(Icons.Rounded.StarOutline, "Оценки РЗТ", "Трек и релиз") { show(Sheet.Ratings) }
    val fav = t.key in s.favorites
    Action(if (fav) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
        if (fav) "Убрать из избранного" else "В избранное") { player.favorite(t); show(null) }
    Action(Icons.AutoMirrored.Rounded.PlaylistAdd, "В плейлист") { show(Sheet.Playlist) }
    if (!current) {
        Action(Icons.Rounded.SkipNext, "Играть следующим") { player.enqueue(t, true); show(null) }
        Action(Icons.AutoMirrored.Rounded.QueueMusic, "В конец очереди") { player.enqueue(t, false); show(null) }
    }
    if (current) Action(Icons.Rounded.Headphones, "Аудиотракт") { show(Sheet.Signal) }
}

@Composable
private fun Playlist(s: PlayerUiState, track: LocalTrack?, player: PlayerController, show: (Sheet?) -> Unit) {
    var name by rememberSaveable { mutableStateOf("") }
    Text(if (track == null) "Новый плейлист" else "В плейлист", style = Heading, color = Ink)
    OutlinedTextField(name, { name = it.take(80) }, Modifier.fillMaxWidth().padding(vertical = 12.dp),
        singleLine = true, label = { Text("Название") })
    Button(onClick = { player.playlist(name, track); show(null) },
        enabled = name.isNotBlank() && name.trim() !in s.playlists) { Text("Создать") }
    if (track != null) s.playlists.forEach { (key, keys) ->
        val inList = track.key in keys
        Action(if (inList) Icons.Rounded.Remove else Icons.Rounded.Add, key,
            if (inList) "Убрать трек" else "Добавить трек") { player.playlist(key, track); show(null) }
    }
}

@Composable
private fun Signal(s: PlayerUiState, player: PlayerController, show: (Sheet?) -> Unit) {
    Text("Аудиотракт", style = Heading, color = Ink)
    if (s.currentTrack != null && s.currentTrack.contentUri != android.net.Uri.EMPTY)
        Action(Icons.Rounded.StarOutline, "Оценки РЗТ", "Поиск и привязка") { show(Sheet.Ratings) }
    val source = s.sourceSampleRate
    val output = s.outputSampleRate
    val fileLabel = if (source > 0) {
        val tag = s.currentTrack?.formatTag.orEmpty()
        val spec = formatAudioSpec(tag, source, s.sourceBitsPerSample, s.sourceBitrateKbps)
        if (isHiResAudio(tag, source, s.sourceBitsPerSample)) "Hi-Res · $spec" else spec
    } else "Нет сигнала"
    val dspParts = buildList {
        if (s.eqEnabled) {
            val active = s.peqBands.count { it.enabled && abs(it.gainDb) >= 1e-4f }
            val name = s.peqProfileName.takeIf { it.isNotBlank() }?.let { "$it · " } ?: ""
            add("PEQ f64 ($name$active пол., ${formatDb(s.preamp)})")
        }
        if (s.crossfeedPreset != CrossfeedPresetUi.OFF) {
            add("BS2B ${s.crossfeedPreset.label}")
        }
    }
    val path = listOf(
        "Файл" to fileLabel,
        "PCM движка" to "Symphonia • Float32 стерео",
        "Преобразование" to when {
            source == 0 -> "—"
            s.isStemModeActive -> "Микшер • ${rate(output)}"
            source == output -> "Без смены частоты"
            s.resamplerPhase == ResamplerPhaseUi.MINIMUM -> "Минимально-фазовый FIR (f64) → ${rate(output)}"
            s.hasHqResampler -> "Rubato VHQ (f64, лин. фаза) → ${rate(output)}"
            else -> "Интерполяция → ${rate(output)}"
        },
        "Обработка" to dspParts.joinToString(" + ").ifEmpty { "Обход" },
        "Выход" to if (s.isPlaying) "${s.outputDeviceName} • ${rate(output)}" else s.outputDeviceName
    )
    path.forEachIndexed { index, (title, value) ->
        Row(Modifier.padding(top = 16.dp), horizontalArrangement = Arrangement.spacedBy(16.dp)) {
            Text("0${index + 1}", style = Figures, color = Accent)
            Column {
                Text(title, color = Subtle, fontSize = 14.sp)
                Text(value, color = Ink)
            }
        }
    }
    Spacer(Modifier.height(16.dp))
    Text("Фаза ресэмплера", color = Ink, fontSize = 14.sp)
    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp, bottom = 12.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        ResamplerPhaseUi.entries.forEach { phase ->
            val selected = s.resamplerPhase == phase
            val shape = RoundedCornerShape(8.dp)
            Column(
                Modifier
                    .weight(1f)
                    .background(if (selected) Graphite else Color.Transparent, shape)
                    .border(1.dp, if (selected) Accent else Muted.copy(alpha = 0.4f), shape)
                    .clickable { player.setResamplerPhase(phase) }
                    .padding(horizontal = 10.dp, vertical = 8.dp)
            ) {
                Text(phase.label, color = if (selected) Accent else Ink, fontSize = 12.sp, maxLines = 1)
                Text(phase.note, color = Subtle, fontSize = 11.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
    Toggle("Эксклюзивный USB-ЦАП", s.exclusiveMode) { player.toggleExclusiveMode() }
    if (s.exclusiveMode) {
        Text("Только прямой USB. Системная громкость может не действовать. Перед запуском убавьте звук на ЦАП.",
            color = Subtle, fontSize = 14.sp)
        Fader("USB", s.usbGainDb, -60f..0f,
            if (s.usbGainDb <= -60f) "Тишина" else "${s.usbGainDb.toInt()} дБ") {
            player.setUsbGain(it.roundToInt().toFloat())
        }
    } else {
        Text("Обычный выход через Android. Для прямого USB нужен USB Audio 2.0 ЦАП (асинхронный или синхронный, PCM 16/24/32 бит).",
            color = Subtle, fontSize = 14.sp)
    }
}

@Composable
private fun Equalizer(s: PlayerUiState, player: PlayerController) {
    var selectedBand by rememberSaveable { mutableIntStateOf(0) }
    var showPasteDialog by rememberSaveable { mutableStateOf(false) }
    var showSaveDialog by rememberSaveable { mutableStateOf(false) }
    var showExportDialog by rememberSaveable { mutableStateOf(false) }
    var pasteText by rememberSaveable { mutableStateOf("") }
    var saveName by rememberSaveable { mutableStateOf("") }
    val clipboard = LocalClipboardManager.current

    val pickAutoEqFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.OpenDocument()
    ) { uri ->
        if (uri != null) player.importAutoEqUri(uri)
    }

    val createAutoEqFile = rememberLauncherForActivityResult(
        contract = ActivityResultContracts.CreateDocument("text/plain")
    ) { uri ->
        if (uri != null) player.exportCurrentPeqToUri(uri)
    }

    val bands = s.peqBands
    val safeIndex = selectedBand.coerceIn(bands.indices)
    val band = bands[safeIndex]
    val suggestedPreamp = remember(bands, s.outputSampleRate) {
        PeqResponse.suggestPreampDb(bands, s.outputSampleRate)
    }

    fun updateBand(index: Int, updated: PeqBand) {
        val next = bands.toMutableList().apply { set(index, updated) }
        player.setPeq(true, s.preamp, next, "")
    }

    if (showPasteDialog) {
        AlertDialog(
            onDismissRequest = { showPasteDialog = false },
            title = { Text("Импорт AutoEQ (ParametricEQ.txt)") },
            text = {
                Column(verticalArrangement = Arrangement.spacedBy(8.dp)) {
                    Text(
                        "Вставьте профиль в формате EqualizerAPO / AutoEQ (Preamp + Filter ON PK/LSC/HSC Fc Gain Q).",
                        color = Subtle,
                        fontSize = 13.sp
                    )
                    OutlinedTextField(
                        value = pasteText,
                        onValueChange = { pasteText = it.take(8192) },
                        modifier = Modifier.fillMaxWidth().heightIn(min = 140.dp, max = 260.dp),
                        placeholder = {
                            Text(
                                "Preamp: -5.5 dB\nFilter 1: ON LSC Fc 105 Hz Gain 5.5 dB Q 0.71",
                                fontSize = 12.sp
                            )
                        }
                    )
                    TextButton(
                        onClick = {
                            clipboard.getText()?.text?.let { pasteText = it.take(8192) }
                        }
                    ) { Text("Вставить из буфера") }
                }
            },
            confirmButton = {
                Button(
                    onClick = {
                        if (player.importAutoEqText(pasteText, "AutoEQ")) {
                            showPasteDialog = false
                            pasteText = ""
                        }
                    },
                    enabled = pasteText.isNotBlank()
                ) { Text("Применить") }
            },
            dismissButton = {
                TextButton(onClick = { showPasteDialog = false }) { Text("Отмена") }
            }
        )
    }

    if (showSaveDialog) {
        AlertDialog(
            onDismissRequest = { showSaveDialog = false },
            title = { Text("Сохранить профиль PEQ") },
            text = {
                OutlinedTextField(
                    value = saveName,
                    onValueChange = { saveName = it.take(48) },
                    modifier = Modifier.fillMaxWidth(),
                    singleLine = true,
                    label = { Text("Наушники или название") },
                    placeholder = { Text("Например: HD 650 / OnePlus Buds") }
                )
            },
            confirmButton = {
                Button(
                    onClick = {
                        player.saveCurrentPeqProfile(saveName)
                        showSaveDialog = false
                    },
                    enabled = saveName.isNotBlank()
                ) { Text("Сохранить") }
            },
            dismissButton = {
                TextButton(onClick = { showSaveDialog = false }) { Text("Отмена") }
            }
        )
    }

    if (showExportDialog) {
        val exported = remember(s.peqBands, s.preamp, s.peqProfileName) {
            player.exportCurrentPeqText()
        }
        AlertDialog(
            onDismissRequest = { showExportDialog = false },
            title = { Text("Экспорт ParametricEQ.txt") },
            text = {
                Text(
                    exported,
                    Modifier.heightIn(max = 240.dp).verticalScroll(rememberScrollState()),
                    style = Figures,
                    color = Subtle,
                    fontSize = 12.sp
                )
            },
            confirmButton = {
                Row(horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                    TextButton(onClick = {
                        clipboard.setText(AnnotatedString(exported))
                        showExportDialog = false
                    }) { Text("Копировать") }
                    Button(onClick = {
                        val fileName = (s.peqProfileName.ifBlank { "Overdose_PEQ" })
                            .replace(Regex("[^A-Za-zА-Яа-я0-9_ -]"), "")
                            .trim()
                            .ifBlank { "Overdose_PEQ" } + ".txt"
                        showExportDialog = false
                        createAutoEqFile.launch(fileName)
                    }) { Text("В файл .txt") }
                }
            },
            dismissButton = {
                TextButton(onClick = { showExportDialog = false }) { Text("Закрыть") }
            }
        )
    }

    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Column(Modifier.weight(1f)) {
            Text("Параметрический EQ", style = Heading, color = Ink)
            if (s.peqProfileName.isNotBlank()) {
                Text(s.peqProfileName, color = Accent, fontSize = 13.sp)
            }
        }
        Text("10 полос · f64", style = Figures, color = Subtle, fontSize = 12.sp)
    }

    Toggle("Обработка сигнала", s.eqEnabled) {
        player.setPeq(it, s.preamp, bands, s.peqProfileName)
    }

    EqualizerCurve(
        bands = bands,
        selectedBand = safeIndex,
        enabled = s.eqEnabled,
        sampleRate = s.outputSampleRate,
        onSelect = { selectedBand = it },
        onDrag = { idx, freq, gain ->
            updateBand(idx, bands[idx].copy(freqHz = freq, gainDb = gain, enabled = true))
        }
    )

    // Preamp + static headroom hint (no DRC / loudness compression)
    Fader("Вход", s.preamp, -18f..0f, formatDb(s.preamp)) {
        val stepped = (it * 2f).roundToInt() / 2f
        player.setPeq(true, stepped, bands, s.peqProfileName)
    }
    if (suggestedPreamp < s.preamp - 0.25f) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 4.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                "Запас без клиппинга: ${formatDb(suggestedPreamp)}",
                color = Subtle,
                fontSize = 13.sp
            )
            TextButton(onClick = { player.setPeq(true, suggestedPreamp, bands, s.peqProfileName) }) {
                Text("Авто-запас")
            }
        }
    }

    // AutoEQ import / save / export + built-in presets
    Row(
        Modifier.fillMaxWidth().padding(top = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = { pickAutoEqFile.launch(arrayOf("text/plain", "*/*")) },
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Icon(Icons.Rounded.FileOpen, null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("AutoEQ .txt", fontSize = 12.sp, maxLines = 1)
        }
        OutlinedButton(
            onClick = { showPasteDialog = true },
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Icon(Icons.Rounded.ContentPaste, null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Вставить", fontSize = 12.sp, maxLines = 1)
        }
    }
    Row(
        Modifier.fillMaxWidth().padding(top = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        OutlinedButton(
            onClick = {
                saveName = s.peqProfileName
                showSaveDialog = true
            },
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Icon(Icons.Rounded.BookmarkAdd, null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Сохранить профиль", fontSize = 12.sp, maxLines = 1)
        }
        OutlinedButton(
            onClick = { showExportDialog = true },
            modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(horizontal = 8.dp, vertical = 6.dp)
        ) {
            Icon(Icons.Rounded.IosShare, null, Modifier.size(16.dp))
            Spacer(Modifier.width(5.dp))
            Text("Экспорт .txt", fontSize = 12.sp, maxLines = 1)
        }
    }

    if (s.savedPeqProfiles.isNotEmpty()) {
        Text("Мои наушники", Modifier.padding(top = 10.dp), color = Subtle, fontSize = 12.sp)
        Row(
            Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(top = 4.dp),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            s.savedPeqProfiles.forEach { profile ->
                val active = s.eqEnabled && s.peqProfileName.equals(profile.name, ignoreCase = true)
                InputChip(
                    selected = active,
                    onClick = { player.applyPeqProfile(profile) },
                    label = { Text(profile.name, fontSize = 13.sp, maxLines = 1) },
                    trailingIcon = {
                        Icon(
                            Icons.Rounded.Close,
                            contentDescription = "Удалить ${profile.name}",
                            modifier = Modifier.size(16.dp).clickable {
                                player.deleteSavedPeqProfile(profile.name)
                            }
                        )
                    }
                )
            }
        }
    }

    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 8.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        BUILTIN_PEQ_PRESETS.forEach { preset ->
            val active = s.eqEnabled && s.peqProfileName == preset.name
            FilterChip(
                selected = active,
                onClick = {
                    if (preset.name == "Плоский") {
                        player.setPeq(s.eqEnabled, 0f, defaultPeqBands(), preset.name)
                    } else {
                        player.applyPeqProfile(preset)
                    }
                },
                label = { Text(preset.name, fontSize = 13.sp) }
            )
        }
    }

    HorizontalDivider(color = Raised, modifier = Modifier.padding(vertical = 6.dp))

    // 10-band selector chips
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()).padding(vertical = 4.dp),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        bands.forEachIndexed { idx, b ->
            val isSelected = idx == safeIndex
            val isModified = b.enabled && abs(b.gainDb) >= 0.05f
            val shape = RoundedCornerShape(8.dp)
            Column(
                Modifier
                    .background(if (isSelected) Graphite else Color.Transparent, shape)
                    .border(
                        1.dp,
                        when {
                            isSelected -> Accent
                            isModified -> Accent.copy(alpha = 0.45f)
                            else -> Muted.copy(alpha = 0.35f)
                        },
                        shape
                    )
                    .clickable { selectedBand = idx }
                    .padding(horizontal = 10.dp, vertical = 6.dp),
                horizontalAlignment = Alignment.CenterHorizontally
            ) {
                Text(
                    "${idx + 1} · ${b.kind.code}",
                    style = Figures,
                    fontSize = 11.sp,
                    color = if (isSelected) Accent else Subtle
                )
                Text(
                    formatFreqShort(b.freqHz),
                    style = Figures,
                    fontSize = 13.sp,
                    color = if (!b.enabled) Muted else Ink
                )
                Text(
                    if (abs(b.gainDb) < 0.05f) "0" else String.format(Locale.US, "%+.1f", b.gainDb),
                    style = Figures,
                    fontSize = 11.sp,
                    color = if (isModified) Accent else Subtle
                )
            }
        }
    }

    // Selected band parametric editor
    Spacer(Modifier.height(6.dp))
    Row(
        Modifier.fillMaxWidth(),
        verticalAlignment = Alignment.CenterVertically,
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        Text("Полоса ${safeIndex + 1}", style = Heading, color = Ink, fontSize = 16.sp)
        Row(verticalAlignment = Alignment.CenterVertically) {
            Text(if (band.enabled) "Вкл" else "Выкл", color = Subtle, fontSize = 13.sp)
            Spacer(Modifier.width(8.dp))
            Switch(
                checked = band.enabled,
                onCheckedChange = { updateBand(safeIndex, band.copy(enabled = it)) }
            )
        }
    }

    // Filter type selector: PK / LS / HS
    Row(
        Modifier.fillMaxWidth().padding(vertical = 6.dp),
        horizontalArrangement = Arrangement.spacedBy(8.dp)
    ) {
        PeqFilterKind.entries.forEach { kind ->
            val selected = band.kind == kind
            val shape = RoundedCornerShape(8.dp)
            Box(
                Modifier
                    .weight(1f)
                    .background(if (selected) Graphite else Color.Transparent, shape)
                    .border(1.dp, if (selected) Accent else Muted.copy(alpha = 0.4f), shape)
                    .clickable { updateBand(safeIndex, band.copy(kind = kind)) }
                    .padding(vertical = 8.dp),
                contentAlignment = Alignment.Center
            ) {
                Text(
                    "${kind.label} (${kind.code})",
                    color = if (selected) Accent else Ink,
                    fontSize = 12.sp,
                    maxLines = 1
                )
            }
        }
    }

    // Logarithmic frequency slider (20 Hz .. 20 kHz)
    val freqNorm = (ln(band.freqHz.coerceIn(20f, 20_000f).toDouble() / 20.0) / ln(1000.0))
        .toFloat().coerceIn(0f, 1f)
    Fader("Частота", freqNorm, 0f..1f, formatFreqHz(band.freqHz)) { norm ->
        val rawHz = (20.0 * exp(norm.coerceIn(0f, 1f) * ln(1000.0))).toFloat()
        val snapped = when {
            rawHz < 100f -> rawHz.roundToInt().toFloat()
            rawHz < 1000f -> (rawHz / 5f).roundToInt() * 5f
            rawHz < 10_000f -> (rawHz / 50f).roundToInt() * 50f
            else -> (rawHz / 100f).roundToInt() * 100f
        }.coerceIn(20f, 20_000f)
        updateBand(safeIndex, band.copy(freqHz = snapped))
    }

    // Gain slider (-12.0 .. +12.0 dB, 0.5 dB step)
    Fader("Усиление", band.gainDb.coerceIn(-12f, 12f), -12f..12f, formatDb(band.gainDb)) { g ->
        val stepped = (g * 2f).roundToInt() / 2f
        updateBand(safeIndex, band.copy(gainDb = stepped, enabled = true))
    }

    // Logarithmic Q slider (0.3 .. 10.0)
    val qMin = 0.3
    val qMax = 10.0
    val qNorm = (ln(band.q.coerceIn(0.3f, 10f).toDouble() / qMin) / ln(qMax / qMin))
        .toFloat().coerceIn(0f, 1f)
    Fader("Ширина Q", qNorm, 0f..1f, String.format(Locale.US, "%.2f", band.q)) { norm ->
        val rawQ = (qMin * exp(norm.coerceIn(0f, 1f) * ln(qMax / qMin))).toFloat()
        val snappedQ = (rawQ * 20f).roundToInt() / 20f
        updateBand(safeIndex, band.copy(q = snappedQ.coerceIn(0.3f, 10f)))
    }

    Row(
        Modifier.fillMaxWidth().padding(top = 8.dp),
        horizontalArrangement = Arrangement.SpaceBetween
    ) {
        TextButton(onClick = {
            updateBand(safeIndex, defaultPeqBands()[safeIndex])
        }) { Text("Сбросить полосу") }
        TextButton(onClick = {
            player.setPeq(false, 0f, defaultPeqBands(), "")
        }) { Text("Сбросить всё и отключить") }
    }

    HorizontalDivider(color = Raised, modifier = Modifier.padding(vertical = 10.dp))

    // BS2B Headphone Crossfeed
    Text("Кроссфид наушников (BS2B)", style = Heading, color = Ink, fontSize = 16.sp)
    Text(
        "Смягчает жёсткое панорамирование в наушниках по модели Bauer (f64), не меняя моно-сцену и динамический диапазон.",
        Modifier.padding(top = 2.dp, bottom = 8.dp),
        color = Subtle,
        fontSize = 12.sp
    )
    Row(
        Modifier.fillMaxWidth().horizontalScroll(rememberScrollState()),
        horizontalArrangement = Arrangement.spacedBy(6.dp)
    ) {
        CrossfeedPresetUi.entries.forEach { preset ->
            FilterChip(
                selected = s.crossfeedPreset == preset,
                onClick = { player.setCrossfeed(preset) },
                label = { Text(preset.label, fontSize = 13.sp) }
            )
        }
    }
    Text(s.crossfeedPreset.note, style = Figures, color = Accent, fontSize = 12.sp)
}

@Composable
private fun Fader(name: String, value: Float, range: ClosedFloatingPointRange<Float>, number: String,
    update: (Float) -> Unit) {
    Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
        Text(name, Modifier.widthIn(min = 64.dp), color = Ink, fontSize = 14.sp)
        val accent = Accent
        Slider(value, update, Modifier.weight(1f).padding(horizontal = 8.dp).semantics { contentDescription = name },
            valueRange = range, thumb = {}, track = {
                Canvas(Modifier.fillMaxWidth().height(32.dp)) {
                    val span = range.endInclusive - range.start
                    val unity = when {
                        range.start < 0f -> 0f
                        range.endInclusive > 1f -> 1f
                        else -> range.start
                    }
                    val start = size.width * (unity - range.start) / span
                    val x = size.width * (value - range.start) / span
                    drawLine(Muted, Offset(0f, center.y), Offset(size.width, center.y), 1.dp.toPx())
                    drawLine(accent, Offset(start, center.y), Offset(x, center.y), 4.dp.toPx())
                    drawLine(Subtle, Offset(start, center.y - 5.dp.toPx()), Offset(start, center.y + 5.dp.toPx()), 1.dp.toPx())
                    drawCircle(accent, 6.dp.toPx(), Offset(x, center.y))
                }
            })
        Text(number, Modifier.widthIn(min = 56.dp), style = Figures, color = Accent,
            textAlign = androidx.compose.ui.text.style.TextAlign.End)
    }
}

@Composable
private fun Speed(s: PlayerUiState, player: PlayerController) {
    Text("Скорость", style = Heading, color = Ink)
    Fader("Темп", s.playbackSpeed, .5f..2f, String.format(Locale.US, "%.2f×", s.playbackSpeed)) {
        player.setPlaybackSpeed((it * 20).roundToInt() / 20f)
    }
    Row(Modifier.horizontalScroll(rememberScrollState())) {
        listOf(.5f, .75f, .85f, 1f, 1.25f, 1.5f, 2f).forEach {
            TextButton(onClick = { player.setPlaybackSpeed(it) }) { Text("$it×") }
        }
    }
    Toggle("Сохранять высоту тона", s.preservePitch) { player.togglePreservePitch() }
}

@Composable
private fun Mixer(s: PlayerUiState, player: PlayerController, show: (Sheet?) -> Unit) {
    Text("Микшер", style = Heading, color = Ink)
    val demo = s.currentTrack?.contentUri == android.net.Uri.EMPTY
    if (!demo) {
        StemQualityUi.entries.forEach { tier ->
            Row(Modifier.fillMaxWidth().clickable(enabled = !s.isSeparatingStems) { player.selectStemQuality(tier) },
                verticalAlignment = Alignment.CenterVertically) {
                RadioButton(tier == s.selectedStemQuality, onClick = { player.selectStemQuality(tier) },
                    enabled = !s.isSeparatingStems)
                Column {
                    Text(tier.title, color = Ink)
                    Text(tier.subtitle, color = Subtle, fontSize = 14.sp)
                }
            }
        }
        val modelRequired = s.selectedStemQuality != StemQualityUi.ECO
        if (s.isDownloadingModel) {
            LinearProgressIndicator(progress = { s.modelDownloadProgress }, Modifier.fillMaxWidth())
        } else if (modelRequired && !s.isAiModelDownloaded) {
            TextButton(onClick = player::downloadAiModel) { Text("Скачать HTDemucs • около 166 МБ") }
        } else if (s.isAiModelDownloaded) {
            TextButton(onClick = player::deleteAiModel, enabled = !s.isSeparatingStems) { Text("Удалить модель") }
        }
        if (s.modelDownloadLabel.isNotEmpty()) Text(s.modelDownloadLabel, color = Subtle)
        if (s.currentTrack != null) {
            Button(onClick = player::separateCurrentTrack,
                enabled = !s.isSeparatingStems && !s.isLoading && (!modelRequired || s.isAiModelDownloaded)) {
                Text("Разделить трек")
            }
        } else Text("Для разделения откройте трек", color = Subtle)
        if (s.isSeparatingStems)
            LinearProgressIndicator(progress = { s.separationProgress }, Modifier.fillMaxWidth())
        if (s.separationStage.isNotEmpty()) Text(s.separationStage, color = Subtle)
        if (s.stemsReady) Toggle("Воспроизводить стемы", s.isStemModeActive, player::toggleStemMode)
    }
    if (s.isStemModeActive) {
        Row(Modifier.horizontalScroll(rememberScrollState())) {
            StemPresetUi.entries.forEach {
                TextButton(onClick = { player.applyStemPreset(it) }) {
                    Text(it.label, color = if (s.activePreset == it) Accent else Ink)
                }
            }
        }
        s.stems.forEach { ch ->
            Row(verticalAlignment = Alignment.CenterVertically) {
                Text(ch.label, Modifier.weight(1f), color = Ink)
                Tool(if (ch.muted) Icons.AutoMirrored.Rounded.VolumeOff else Icons.AutoMirrored.Rounded.VolumeUp,
                    "Заглушить ${ch.label}", if (ch.muted) Danger else Subtle) { player.toggleStemMute(ch.index) }
                Tool(Icons.Rounded.Headphones, "Соло ${ch.label}", if (ch.solo) Accent else Subtle) {
                    player.toggleStemSolo(ch.index)
                }
            }
            Fader("Уровень", ch.gain, 0f..2f, "${(ch.gain * 100).roundToInt()}%") { player.setStemGain(ch.index, it) }
        }
    }
    if (!demo) TextButton(onClick = { player.startDemoStemMixer(); show(null) }) { Text("Тест четырёх каналов") }
}

@Composable
private fun Lyrics(s: PlayerUiState, player: PlayerController) {
    val lyrics = s.lyrics
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(bottom = 16.dp)) {
        Text("Текст песни", style = Heading, color = Ink)
        Text(s.currentTrack?.title.orEmpty(), color = Subtle, maxLines = 1, overflow = TextOverflow.Ellipsis)
        when {
            lyrics.isLoading -> LinearProgressIndicator(Modifier.fillMaxWidth().padding(vertical = 20.dp))
            lyrics.lines.isEmpty() -> {
                Text(lyrics.error ?: "Локальный текст не найден", Modifier.padding(vertical = 16.dp), color = Subtle)
                TextButton(onClick = { player.fetchLyricsForCurrentTrack() }) { Text("Найти в LRCLIB") }
            }
            else -> {
                key(s.currentTrack?.key, lyrics.lines) {
                    LyricsReader(lyrics, player, s.playbackSpeed)
                }
            }
        }
    }
}
