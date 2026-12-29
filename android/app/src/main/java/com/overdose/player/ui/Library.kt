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
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.stateDescription
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.foundation.pager.HorizontalPager
import androidx.compose.foundation.pager.rememberPagerState
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.ui.res.painterResource
import com.overdose.player.R
import androidx.compose.ui.layout.ContentScale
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
        Section.Artists -> Results(groups = groupTracksByArtist(tracks))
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
    var artistAlbumFilter by rememberSaveable(page, group) { mutableStateOf<String?>(null) }
    var deleting by remember { mutableStateOf(false) }
    val results by produceState<Results?>(null, state.tracks, state.playlists, state.favorites,
        section, state.searchQuery, state.selectedFormatFilter) {
        if (!search && section == Section.Songs) return@produceState
        if (search) delay(100)
        value = withContext(Dispatchers.Default) { browse(state, section, search) }
    }
    val data = if (!search && section == Section.Songs) Results(state.tracks) else results ?: Results()
    val groupRows = group?.let { data.groups[it].orEmpty() } ?: data.rows
    val rows = remember(groupRows, section, group, artistAlbumFilter) {
        val filter = artistAlbumFilter
        if (section == Section.Artists && group != null && filter != null) {
            groupRows.filter { it.album == filter }
        } else groupRows
    }
    val artistLocalAlbums = remember(groupRows, section, group) {
        if (section == Section.Artists && group != null) artistAlbums(groupRows) else emptyList()
    }
    val grid = key(section, group, state.searchQuery, state.selectedFormatFilter) { rememberLazyGridState() }
    val entries = remember(data.groups) { data.groups.entries.toList() }
    BackHandler(group != null) {
        if (artistAlbumFilter != null) artistAlbumFilter = null else group = null
    }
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
            Tabs(listOf("Все", "FLAC", "OPUS", "MP3", "WAV", "OGG", "M4A"), state.selectedFormatFilter, player::setFormatFilter)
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
                    Highlights(rows, state, player::togglePlayPause, play)
                    Row(Modifier.padding(top = 12.dp), verticalAlignment = Alignment.CenterVertically) {
                        Text("Все треки", style = Heading, color = Ink)
                        Text(rows.size.toString(), Modifier.weight(1f).padding(start = 8.dp), color = Subtle, style = Figures)
                        Tool(Icons.Rounded.LibraryMusic, "К фонотеке", Accent) { navigate(Page.Library) }
                    }
                }
            }
            if (section == Section.Lists && group == null) item(span = { GridItemSpan(maxLineSpan) }) {
                TextButton(onClick = { open(Sheet.Playlist) }) {
                    Icon(Icons.Rounded.Add, null)
                    Text("Создать плейлист")
                }
            }
            if (group != null && section == Section.Albums && rows.firstOrNull()?.hasAlbum == true) {
                val album = rows.first()
                item(span = { GridItemSpan(maxLineSpan) }) {
                    AutoRating(album.albumArtist, album.album, false, album.year)
                    RztCard(album.albumArtist, album.album)
                }
            }
            if (group != null && section == Section.Artists) {
                val activeArtist = group!!
                item(span = { GridItemSpan(maxLineSpan) }) {
                    Column(Modifier.fillMaxWidth().padding(bottom = 8.dp)) {
                        AutoArtistRzt(activeArtist)
                        ArtistHeroHeader(
                            artist = activeArtist,
                            tracks = groupRows,
                            albumCount = artistLocalAlbums.size,
                            onPlayAll = { rows.firstOrNull()?.let { play(it, rows) } },
                            onShuffleAll = {
                                val shuffled = rows.shuffled()
                                shuffled.firstOrNull()?.let { play(it, shuffled) }
                            }
                        )
                        RztArtistCard(
                            artist = activeArtist,
                            tracks = groupRows,
                            onOpenBestRelease = { title, isTrack ->
                                if (!isTrack) {
                                    artistAlbumFilter = title
                                } else {
                                    groupRows.firstOrNull { it.title == title }?.let { play(it, groupRows) }
                                }
                            }
                        )
                        if (artistLocalAlbums.isNotEmpty()) {
                            Spacer(Modifier.height(8.dp))
                            ArtistAlbumsShelf(
                                albums = artistLocalAlbums,
                                selectedAlbum = artistAlbumFilter,
                                onSelectAlbum = { artistAlbumFilter = it }
                            )
                        }
                        if (artistAlbumFilter != null) {
                            rows.firstOrNull()?.takeIf { it.hasAlbum }?.let { albumTrack ->
                                RztCard(albumTrack.albumArtist, albumTrack.album)
                            }
                        }
                    }
                }
            }
            if (group == null && data.groups.isNotEmpty()) {
                items(entries, key = { it.key }) { (name, tracks) ->
                    Column(Modifier.clickable { group = name }.padding(vertical = 8.dp)) {
                        val shape = if (section == Section.Artists) CircleShape else androidx.compose.ui.graphics.RectangleShape
                        val first = tracks.firstOrNull()
                        Box(contentAlignment = Alignment.TopEnd) {
                            Cover(artwork(first, 384), Modifier.fillMaxWidth().aspectRatio(1f).clip(shape))
                            if (section == Section.Albums && first != null && first.hasAlbum) {
                                AutoRating(first.albumArtist, first.album, false, first.year)
                                RatingPill(first.albumArtist, first.album, null, track = false)
                            }
                        }
                        Text(name.substringBefore('\n'), Modifier.padding(top = 8.dp), color = Ink,
                            maxLines = 1, overflow = TextOverflow.Ellipsis)
                        Text(if (section == Section.Albums) name.substringAfter('\n') else "Треков  ·  ${tracks.size}",
                            color = Subtle, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                }
            } else if (rows.isEmpty()) item(span = { GridItemSpan(maxLineSpan) }) {
                Column(Modifier.padding(vertical = 24.dp, horizontal = 4.dp)) {
                    if (state.tracks.isEmpty() && !state.scanning && home) {
                        Image(painterResource(R.drawable.sleeve_tide), null,
                            Modifier.fillMaxWidth().height(196.dp).padding(bottom = 16.dp), contentScale = ContentScale.Crop)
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
                    if (section == Section.Artists && group != null)
                        AutoRating(track.artist, track.title, true, track.year)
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
        Box(contentAlignment = Alignment.BottomEnd) {
            Cover(artwork(t, 144), Modifier.size(48.dp))
            RatingPill(t.artist, t.title, null, compact = true)
        }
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

@Composable
private fun Highlights(
    rows: List<LocalTrack>, state: PlayerUiState, toggle: () -> Unit,
    play: (LocalTrack, List<LocalTrack>) -> Unit
) {
    val count = minOf(rows.size, 8)
    val pager = rememberPagerState { count }
    val density = LocalDensity.current
    BoxWithConstraints(Modifier.fillMaxWidth().clip(RoundedCornerShape(8.dp))) {
        val compact = maxWidth < 300.dp || density.fontScale > 1.15f
        val titleSize = if (compact) 20.sp else 24.sp
        val titleLine = if (compact) 26.sp else 30.sp
        // Reserve room for two title lines even on narrow screens with large text.
        val minHeight = with(density) { 48.dp + 20.sp.toDp() + titleLine.toDp() * 2 + 24.sp.toDp() }
        val height = (maxWidth / 1.55f).coerceAtMost(288.dp).coerceAtLeast(minHeight)
        HorizontalPager(pager, Modifier.fillMaxWidth().height(height),
            pageSpacing = 12.dp, key = { rows[it].key }) { index ->
            val track = rows[index]
            val active = track.key == state.currentTrack?.key
            val loading = active && state.isLoading
            val playing = active && state.isPlaying
            Box(Modifier.fillMaxSize().clip(RoundedCornerShape(8.dp))
                .semantics { stateDescription = "${index + 1} из $count" }
                .clickable(role = Role.Button) { if (active) toggle() else play(track, rows) }) {
                Cover(artwork(track, 640), Modifier.fillMaxSize())
                Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                    0f to Color.Black.copy(.74f), .38f to Color.Black.copy(if (compact || track.title.length > 16) .46f else .12f),
                    .72f to Color.Black.copy(.64f), 1f to Color.Black.copy(.92f))))
                Row(Modifier.align(Alignment.BottomStart).padding(16.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Column(Modifier.weight(1f).padding(end = 12.dp)) {
                        Text(track.title, style = Display.copy(fontSize = titleSize, lineHeight = titleLine),
                            color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                        Text(track.artist, color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Box(Modifier.size(40.dp).background(if (active) Accent else Ink, CircleShape),
                        contentAlignment = Alignment.Center) {
                        PlaySymbol(playing, small = true, loading = loading)
                    }
                }
            }
        }
        Row(Modifier.fillMaxWidth().padding(16.dp), verticalAlignment = Alignment.CenterVertically) {
            Text(if (compact) "Недавние" else "Недавно добавлены", color = Ink, fontSize = 14.sp, lineHeight = 20.sp,
                modifier = Modifier.weight(1f), maxLines = 1, overflow = TextOverflow.Ellipsis)
            if (count > 1) Canvas(Modifier.padding(start = 8.dp).size((count * 12).dp, 16.dp)) {
                val step = 12.dp.toPx()
                val current = (pager.currentPage + pager.currentPageOffsetFraction).coerceIn(0f, count - 1f)
                repeat(count) { i ->
                    drawCircle(Ink.copy(.52f), 2.dp.toPx(), Offset((i + .5f) * step, center.y))
                }
                val x = (current + .5f) * step
                drawLine(Ink, Offset(x - 4.dp.toPx(), center.y), Offset(x + 4.dp.toPx(), center.y),
                    4.dp.toPx(), StrokeCap.Round)
            }
        }
    }
}
