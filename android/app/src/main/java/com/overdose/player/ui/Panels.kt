@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.overdose.player.ui

import androidx.compose.foundation.*
import androidx.compose.foundation.selection.selectable
import androidx.compose.foundation.selection.selectableGroup
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.graphics.Color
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
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*
import java.util.Locale
import kotlin.math.roundToInt

@Composable
internal fun Settings(s: PlayerUiState, player: PlayerController, open: (Sheet) -> Unit,
    permission: () -> Unit, pick: () -> Unit) {
    Column(Modifier.fillMaxSize().verticalScroll(rememberScrollState()).padding(20.dp)) {
        Text("Настройки", style = Display, color = Ink)
        SectionTitle("Звук")
        Action(Icons.Rounded.Equalizer, "Эквалайзер", if (s.eqEnabled) "Включён" else "Обход") { open(Sheet.Eq) }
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
internal fun Panels(panel: Sheet, s: PlayerUiState, player: PlayerController, selected: LocalTrack?,
    play: (LocalTrack, List<LocalTrack>) -> Unit, show: (Sheet?) -> Unit) {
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
            Sheet.Info -> TrackInfo(selected ?: s.currentTrack, s, player, show)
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
private fun TrackInfo(t: LocalTrack?, s: PlayerUiState, player: PlayerController, show: (Sheet?) -> Unit) {
    if (t == null) return
    Text(t.title, style = Heading, color = Ink)
    Text(listOf(t.artist, t.album).filter { it.isNotBlank() }.joinToString(" • "), color = Subtle)
    val current = t.key == s.currentTrack?.key
    val time = if (current) s.durationMs else t.durationMs
    Text(listOfNotNull(t.formatTag, formatTimeMs(time).takeIf { time > 0 },
        rate(s.sourceSampleRate).takeIf { current && s.sourceSampleRate > 0 }).joinToString("  /  "),
        Modifier.padding(vertical = 12.dp), style = Figures, color = Accent)
    if (t.contentUri == android.net.Uri.EMPTY) {
        Action(Icons.Rounded.GraphicEq, "Микшер") { show(Sheet.Mixer) }
        return
    }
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
    val path = listOf(
        "Файл" to if (source > 0) "${s.currentTrack?.formatTag} • ${rate(source)}" else "Нет сигнала",
        "PCM движка" to "Float32 • стерео",
        "Преобразование" to when {
            source == 0 -> "—"
            s.isStemModeActive -> "Микшер • ${rate(output)}"
            source == output -> "Без смены частоты"
            s.hasSoxBackend -> "libsoxr VHQ → ${rate(output)}"
            else -> "Интерполяция → ${rate(output)}"
        },
        "Эквалайзер" to if (s.eqEnabled) "5 полос • ${s.preamp} дБ" else "Обход",
        "Поток Oboe" to if (s.isPlaying) "${s.outputDeviceName} • ${rate(output)}" else s.outputDeviceName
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
    Toggle("Запрашивать эксклюзивный выход", s.exclusiveMode) { player.toggleExclusiveMode() }
    Text("При отказе используется общий поток. Частота потока не подтверждает частоту ЦАП или кодек Bluetooth.",
        color = Subtle, fontSize = 14.sp)
}

@Composable
private fun Equalizer(s: PlayerUiState, player: PlayerController) {
    Text("Эквалайзер", style = Heading, color = Ink)
    Toggle("Обработка сигнала", s.eqEnabled) { player.equalizer(it, s.preamp, s.bands) }
    EqualizerCurve(s.bands, s.eqEnabled) { index, gain ->
        player.equalizer(true, s.preamp, s.bands.toMutableList().apply { set(index, gain) })
    }
    Text("При усилении полос уменьшите предусиление, чтобы сохранить запас по уровню.",
        color = Subtle, fontSize = 14.sp)
    Fader("Вход", s.preamp, -18f..0f, "${s.preamp.toInt()} дБ") {
        player.equalizer(true, it.roundToInt().toFloat(), s.bands)
    }
    listOf("60 Гц", "250 Гц", "1 кГц", "4 кГц", "12 кГц").forEachIndexed { i, label ->
        Fader(label, s.bands[i], -12f..12f, "${s.bands[i].toInt()} дБ") { gain ->
            player.equalizer(true, s.preamp, s.bands.toMutableList().apply { set(i, gain.roundToInt().toFloat()) })
        }
    }
    TextButton(onClick = { player.equalizer(false, 0f, List(5) { 0f }) }) { Text("Сбросить и отключить") }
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
                    val unity = if (range.start < 0) 0f else 1f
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
    val ms = player.positionMs.collectAsState()
    val list = rememberLazyListState()
    val active by remember(lyrics.lines) {
        derivedStateOf {
            if ((lyrics.lines.firstOrNull()?.timeMs ?: -1) < 0) -1
            else lyrics.lines.binarySearchBy(ms.value) { it.timeMs }.let { if (it < 0) -it - 2 else it }
        }
    }
    LaunchedEffect(active) { if (active >= 0 && !list.isScrollInProgress) list.animateScrollToItem((active - 2).coerceAtLeast(0)) }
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
                Text(lyrics.sourceLabel, color = Accent)
                LazyColumn(state = list, modifier = Modifier.fillMaxWidth()) {
                    itemsIndexed(lyrics.lines) { i, line ->
                        Text(line.text, Modifier.fillMaxWidth().clickable(enabled = line.timeMs >= 0) {
                            player.seekToMs(line.timeMs)
                        }.padding(vertical = 12.dp), style = Heading,
                            color = if (active == i) Accent else if (active < 0) Ink else Subtle)
                    }
                }
            }
        }
    }
}
