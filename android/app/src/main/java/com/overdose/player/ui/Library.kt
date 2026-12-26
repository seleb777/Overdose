package com.overdose.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.grid.*
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.withContext

private enum class Section(val title: String) {
    Songs("Треки"), Albums("Альбомы"), Artists("Артисты"), Favorites("Избранное"), Lists("Плейлисты")
}

private data class Results(
    val rows: List<LocalTrack> = emptyList(),
    val groups: Map<String, List<LocalTrack>> = emptyMap()
)

private fun browse(state: PlayerUiState, section: Section, search: Boolean): Results {
    val tracks = state.tracks
    if (search) return Results(tracks.matching(state.searchQuery, state.selectedFormatFilter))
    return when (section) {
        Section.Songs -> Results(tracks)
        Section.Favorites -> Results(tracks.filter { it.key in state.favorites })
        Section.Artists -> Results(groups = tracks.groupBy { it.artist }.toSortedMap())
        Section.Albums -> Results(groups = tracks.groupBy {
            it.album.ifBlank { "Без альбома" } + "\n" + it.artist
        }.toSortedMap())
        Section.Lists -> {
            val byKey = tracks.associateBy { it.key }
            Results(groups = state.playlists.mapValues { (_, keys) -> keys.mapNotNull(byKey::get) })
        }
    }
}

@Composable
internal fun Library(
    page: Page, state: PlayerUiState, player: PlayerController,
    play: (LocalTrack, List<LocalTrack>) -> Unit, menu: (LocalTrack) -> Unit, open: (Sheet) -> Unit,
    permission: () -> Unit, pick: () -> Unit, navigate: (Page) -> Unit
) {
    val home = page == Page.Home
    val search = page == Page.Search
    var section by rememberSaveable(page) { mutableStateOf(Section.Songs) }
    var group by rememberSaveable(page) { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val results by produceState<Results?>(null, state.tracks, state.playlists, state.favorites,
        section, state.searchQuery, state.selectedFormatFilter) {
        if (!search && section == Section.Songs) return@produceState
        if (search) delay(100)
        value = withContext(Dispatchers.Default) { browse(state, section, search) }
    }
    val data = if (!search && section == Section.Songs) Results(state.tracks) else results ?: Results()
    val rows = group?.let { data.groups[it].orEmpty() } ?: data.rows
    val grid = key(section, group, state.searchQuery, state.selectedFormatFilter) { rememberLazyGridState() }
    val entries = remember(data.groups) { data.groups.entries.toList() }
    BackHandler(group != null) { group = null }
    if (deleting) {
        AlertDialog(onDismissRequest = { deleting = false },
            title = { Text("Удалить плейлист?") }, text = { Text("Аудиофайлы останутся на устройстве.") },
            confirmButton = { TextButton(onClick = {
                group?.let { player.playlist(it, delete = true) }
                deleting = false
                group = null
            }) { Text("Удалить", color = Danger) } },
            dismissButton = { TextButton(onClick = { deleting = false }) { Text("Отмена") } })
    }
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(start = if (group == null) 20.dp else 4.dp, end = 8.dp)
            .padding(vertical = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            if (group != null) Tool(Icons.AutoMirrored.Rounded.ArrowBack, "Назад") { group = null }
            if (home) {
                val accent = Accent
                Canvas(Modifier.padding(end = 8.dp).size(28.dp)) {
                    // The cut in the record reappears on the transport key and playhead.
                    val r = size.width * .4f
                    drawCircle(accent, r, style = androidx.compose.ui.graphics.drawscope.Stroke(size.width * .15f))
                    drawLine(accent, androidx.compose.ui.geometry.Offset(size.width * .63f, 0f),
                        androidx.compose.ui.geometry.Offset(size.width * .37f, size.height), size.width * .1f)
                }
            }
            Text(group?.substringBefore('\n') ?: if (home) "Overdose" else page.title,
                Modifier.weight(1f), style = if (group == null) Display else Heading,
                color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (section == Section.Lists && group != null)
                Tool(Icons.Rounded.DeleteOutline, "Удалить плейлист") { deleting = true }
            Tool(Icons.Rounded.FolderOpen, "Открыть файл", Subtle, pick)
            Tool(Icons.AutoMirrored.Rounded.QueueMusic, "Очередь") { open(Sheet.Queue) }
        }
        if (search) {
            OutlinedTextField(state.searchQuery, player::setSearchQuery,
                Modifier.fillMaxWidth().padding(horizontal = 16.dp), singleLine = true,
                placeholder = { Text("Трек, артист или альбом") },
                trailingIcon = { if (state.searchQuery.isNotEmpty())
                    Tool(Icons.Rounded.Close, "Очистить") { player.setSearchQuery("") } })
            Tabs(listOf("Все", "FLAC", "MP3", "WAV", "OGG"), state.selectedFormatFilter, player::setFormatFilter)
        } else if (!home && group == null) {
            Tabs(Section.entries.map { it.title }, section.title) { label ->
                section = Section.entries.first { it.title == label }
            }
        }
        LazyVerticalGrid(GridCells.Adaptive(144.dp), state = grid,
            contentPadding = PaddingValues(start = 16.dp, end = 16.dp, bottom = 16.dp),
            horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            if (home && rows.isNotEmpty() && !state.permissionGranted) item(span = { GridItemSpan(maxLineSpan) }) {
                TextButton(onClick = permission) { Text("Добавить музыку с устройства") }
            }
            if (home && rows.isNotEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column {
                    Row(verticalAlignment = Alignment.CenterVertically) {
                        Text("Недавно добавлены", Modifier.weight(1f), style = Heading, color = Ink)
                        Tool(Icons.Rounded.LibraryMusic, "К медиатеке", Accent) { navigate(Page.Library) }
                    }
                    LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
                        items(rows.take(8), key = { it.key }) { track ->
                            Column(Modifier.width(160.dp).clickable { play(track, rows) }) {
                                Cover(artwork(track, 384), Modifier.fillMaxWidth().aspectRatio(1f), track.title)
                                TrackText(track, Modifier.padding(top = 8.dp))
                            }
                        }
                    }
                    Text("Все треки  ·  ${rows.size}", Modifier.padding(top = 24.dp, bottom = 8.dp), color = Ink, style = Heading)
                }
            }
            if (section == Section.Lists && group == null) item(span = { GridItemSpan(maxLineSpan) }) {
                TextButton(onClick = { open(Sheet.Playlist) }) {
                    Icon(Icons.Rounded.Add, null)
                    Text("Создать плейлист")
                }
            }
            if (group == null && data.groups.isNotEmpty()) {
                items(entries, key = { it.key }) { (name, tracks) ->
                    Column(Modifier.clickable { group = name }.padding(vertical = 8.dp)) {
                        val shape = if (section == Section.Artists) CircleShape else androidx.compose.ui.graphics.RectangleShape
                        Cover(artwork(tracks.firstOrNull(), 384), Modifier.fillMaxWidth().aspectRatio(1f).clip(shape), name)
                        Text(name.substringBefore('\n'), Modifier.padding(top = 8.dp), color = Ink,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (section == Section.Albums) name.substringAfter('\n') else "Треков  ·  ${tracks.size}",
                            color = Subtle, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else if (rows.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(vertical = 24.dp, horizontal = 4.dp)) {
                    if (state.tracks.isEmpty() && !state.scanning && home) {
                        Cover(null, Modifier.fillMaxWidth().height(172.dp).padding(bottom = 16.dp), "Overdose")
                    }
                    Text(when {
                        (results == null && (search || section != Section.Songs)) || state.scanning -> "Читаем медиатеку…"
                        state.tracks.isEmpty() -> "Добавьте музыку"
                        search -> "Совпадений нет"
                        section == Section.Favorites -> "Нажмите на сердце в плеере"
                        section == Section.Lists -> "Добавляйте треки из меню композиции"
                        else -> "Треков нет"
                    }, style = Heading, color = Ink)
                    if (state.tracks.isEmpty() && !state.scanning) {
                        Text("Откройте отдельный файл или разрешите доступ к аудио на устройстве.",
                            Modifier.padding(vertical = 12.dp), color = Subtle)
                        Button(onClick = if (state.permissionGranted) player::refreshLibrary else permission) {
                            Text(if (state.permissionGranted) "Сканировать снова" else "Разрешить доступ")
                        }
                        TextButton(onClick = pick) { Text("Выбрать файл") }
                    }
                }
            } else {
                items(rows, key = { it.key }, span = { GridItemSpan(maxLineSpan) }) { track ->
                    Song(track, track.key == state.currentTrack?.key, { play(track, rows) }) {
                        Tool(Icons.Rounded.MoreVert, "Меню трека", Subtle) { menu(track) }
                    }
                }
            }
        }
    }
}

@Composable
internal fun Song(t: LocalTrack, active: Boolean, play: () -> Unit, action: @Composable () -> Unit) {
    Row(Modifier.fillMaxWidth().clickable(onClick = play).padding(vertical = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(artwork(t, 144), Modifier.size(48.dp), t.title)
        TrackText(t, Modifier.weight(1f).padding(horizontal = 12.dp), if (active) Accent else Ink)
        Column(horizontalAlignment = Alignment.End) {
            Text(t.formatTag, style = Figures, color = Subtle)
            if (t.durationMs > 0) Text(formatTimeMs(t.durationMs), style = Figures, color = Muted)
        }
        action()
    }
}

@Composable
private fun Tabs(labels: List<String>, current: String, onSelect: (String) -> Unit) {
    LazyRow(contentPadding = PaddingValues(horizontal = 12.dp)) {
        items(labels) { label ->
            val active = label == current
            Column(Modifier.semantics { selected = active }.clickable(role = Role.Tab) { onSelect(label) }
                .padding(horizontal = 8.dp).heightIn(min = 48.dp), verticalArrangement = Arrangement.Center) {
                Text(label, color = if (active) Accent else Subtle)
                Box(Modifier.padding(top = 4.dp).width(20.dp).height(2.dp)
                    .background(if (active) Accent else androidx.compose.ui.graphics.Color.Transparent))
            }
        }
    }
}
