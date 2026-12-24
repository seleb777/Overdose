package com.overdose.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.ArrowBack
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.PlayerUiState
import com.overdose.player.audio.creditedTo
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.flow.StateFlow

private fun LocalTrack.albumTitle() = album.trim().ifEmpty { "Без альбома" }

private fun trackCount(n: Int) = when {
    n % 100 in 11..14 -> "$n треков"
    n % 10 == 1 -> "$n трек"
    n % 10 in 2..4 -> "$n трека"
    else -> "$n треков"
}

@Composable
internal fun MixButton(onClick: () -> Unit) {
    FilledTonalButton(
        onClick = onClick,
        colors = ButtonDefaults.filledTonalButtonColors(containerColor = AccentMint.copy(alpha = 0.13f),
            contentColor = AccentMint),
        contentPadding = PaddingValues(horizontal = 16.dp, vertical = 7.dp)
    ) {
        Icon(Icons.Rounded.Shuffle, null, Modifier.size(19.dp))
        Spacer(Modifier.width(6.dp))
        Text("Микс", fontWeight = FontWeight.SemiBold)
    }
}

@Composable
internal fun ArtistScreen(
    artist: String,
    state: PlayerUiState,
    position: StateFlow<Long>,
    selected: String?,
    visibleScreen: Boolean,
    onAlbum: (String?) -> Unit,
    onBack: () -> Unit,
    onPlay: (List<LocalTrack>, LocalTrack?, Boolean) -> Unit,
    onExpand: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit
) {
    val context = LocalContext.current
    val tracks = remember(artist, state.tracks) {
        state.tracks.filter { t -> creditedTo(t.artist, artist) }
    }
    val albums = remember(tracks) {
        tracks.groupBy { it.albumTitle().lowercase() }.mapValues { (_, songs) ->
            songs.sortedBy { if (it.trackNumber > 0) it.trackNumber else Int.MAX_VALUE }
        }.entries.sortedByDescending { it.value.maxOf { song -> song.year } }
    }
    val album = albums.firstOrNull { it.key == selected }?.value
    val visible = album ?: tracks
    val first = visible.firstOrNull()
    val cover = first?.let { rememberArtwork(context, it, 512) }
    val ambient = cover?.ambientColor ?: SurfaceElevated
    val artistList = rememberLazyListState()
    val albumList = key(selected) { rememberLazyListState() }
    fun back() {
        if (selected == null) onBack() else onAlbum(null)
    }
    BackHandler { back() }
    val title = if (album == null) artist else album.first().albumTitle()
    val single = album?.size == 1 && first != null && first.title.trim().equals(title,true)
    if (visibleScreen && album != null && first != null && first.album.isNotBlank()) {
        AutoRating(if (single) first.artist else artist,title,single,first.year)
    }
    var portrait by remember(artist) { mutableStateOf<Portrait?>(null) }
    LaunchedEffect(artist) { portrait = ArtistPhotos.cached(context, artist) }

    Column(Modifier.fillMaxSize().enterPanel(title).background(Brush.verticalGradient(listOf(
        ambient.copy(alpha = 0.5f), ObsidianBg, ObsidianBg
    ))).statusBarsPadding().navigationBarsPadding()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            IconButton(onClick = ::back) {
                Icon(Icons.AutoMirrored.Rounded.ArrowBack, "Назад", tint = TextPrimary)
            }
            Text(if (album == null) "Исполнитель" else "Альбом", color = TextPrimary, fontWeight = FontWeight.SemiBold,
                modifier = Modifier.weight(1f))
            if (album == null && artist != "Неизвестный исполнитель" && artist != "Локальный файл") {
                ArtistPhotoButton(artist, portrait) { portrait = it }
            }
        }
        LazyColumn(state = if (album == null) artistList else albumList, modifier = Modifier.weight(1f),
            contentPadding = PaddingValues(bottom = 16.dp)) {
            item {
                Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp, vertical = 8.dp),
                    horizontalAlignment = Alignment.CenterHorizontally) {
                    val photo = if (album == null) portrait else null
                    val picture = Modifier.size(if (album == null) 142.dp else 184.dp)
                        .clip(if (album == null) CircleShape else RoundedCornerShape(18.dp))
                    if (photo != null) {
                        Image(photo.bitmap.asImageBitmap(), artist, picture, contentScale = ContentScale.Crop)
                    } else if (first != null) TrackArtwork(first, picture, 512, iconSize = 48.dp)
                    Spacer(Modifier.height(14.dp))
                    Text(title, color = TextPrimary, fontSize = 26.sp, lineHeight = 30.sp,
                        fontWeight = FontWeight.Bold, maxLines = 3, overflow = TextOverflow.Ellipsis,
                        textAlign = androidx.compose.ui.text.style.TextAlign.Center)
                    if (album != null) {
                        Text(artist, Modifier.clickable { onAlbum(null) }.padding(vertical = 3.dp),
                            color = AccentMint, fontSize = 15.sp)
                    }
                    val minutes = visible.sumOf { it.durationMs } / 60000
                    val year = album?.maxOf { it.year }?.takeIf { it > 0 }
                    val label = listOfNotNull(year?.toString(), trackCount(visible.size),
                        if (minutes > 0) "$minutes мин" else null).joinToString("  ·  ")
                    Text(label, color = TextSecondary, fontSize = 13.sp)
                    Spacer(Modifier.height(12.dp))
                    if (first != null) Row(horizontalArrangement = Arrangement.spacedBy(12.dp),
                        verticalAlignment = Alignment.CenterVertically) {
                        Button(onClick = { onPlay(visible, null, false) },
                            colors = ButtonDefaults.buttonColors(containerColor = AccentMint, contentColor = ObsidianBg)) {
                            Icon(Icons.Rounded.PlayArrow, null, Modifier.size(21.dp))
                            Text("Слушать", fontWeight = FontWeight.Bold)
                        }
                        MixButton { onPlay(visible, null, true) }
                    } else Text("Треков нет в библиотеке", color = TextSecondary)
                }
            }
            if (album != null && first != null && first.album.isNotBlank()) {
                item { RztCard(if (single) first.artist else artist, title, single) }
            }
            if (album == null && albums.isNotEmpty()) {
                item {
                    SectionTitle("Альбомы (" + albums.size + ")")
                    val rail = rememberLazyListState()
                    LazyRow(state = rail, contentPadding = PaddingValues(horizontal = 20.dp),
                        horizontalArrangement = Arrangement.spacedBy(14.dp)) {
                        items(albums, key = { it.key }) { entry ->
                            val songs = entry.value
                            val year = songs.maxOf { it.year }
                            val release = songs.first()
                            val name = release.albumTitle()
                            val isSingle = songs.size == 1 && release.title.trim().equals(name,true)
                            val credit = if (isSingle) release.artist else artist
                            val shown by remember(rail,entry.key) {
                                derivedStateOf { rail.layoutInfo.visibleItemsInfo.any { it.key == entry.key } }
                            }
                            if (visibleScreen && shown && release.album.isNotBlank()) {
                                AutoRating(credit,name,isSingle,year,delayMs = 3200L)
                            }
                            Column(Modifier.width(132.dp).clip(RoundedCornerShape(12.dp))
                                .clickable { onAlbum(entry.key) }) {
                                Box(contentAlignment = Alignment.TopEnd) {
                                    TrackArtwork(release, Modifier.size(132.dp).clip(RoundedCornerShape(12.dp)), 384)
                                    if (release.album.isNotBlank()) RatingPill(credit, name, null, isSingle)
                                }
                                Text(songs.first().albumTitle(), Modifier.padding(top = 6.dp),
                                    fontSize = 14.sp, color = TextPrimary, maxLines = 1, overflow = TextOverflow.Ellipsis)
                                Text((if (year > 0) "$year · " else "") + trackCount(songs.size),
                                    color = TextSecondary, fontSize = 12.sp)
                            }
                        }
                    }
                }
            }
            item { SectionTitle("Треки") }
            items(visible, key = { it.contentUri.toString() }) { track ->
                TrackRow(track, state.currentTrack?.contentUri == track.contentUri,
                    onClick = { onPlay(visible, track, state.shuffle) },
                    modifier = Modifier.padding(horizontal = 12.dp, vertical = 1.dp))
            }
            if (album != null && first != null) {
                item { Box(Modifier.padding(horizontal = 22.dp)) { ReleaseDate(first, !single, if (single) first.artist else artist) } }
            }
        }
        if (state.currentTrack != null) MiniPlayerBar(state, position, onExpand, onTogglePlayPause, onNext)
    }
}

@Composable
private fun SectionTitle(text: String) {
    Text(text, Modifier.padding(start = 20.dp, top = 14.dp, bottom = 10.dp), color = TextPrimary,
        fontSize = 18.sp, fontWeight = FontWeight.Bold)
}
