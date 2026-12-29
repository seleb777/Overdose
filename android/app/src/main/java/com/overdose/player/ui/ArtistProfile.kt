package com.overdose.player.ui

import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.horizontalScroll
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*

@Composable
internal fun ArtistHeroHeader(
    artist: String,
    tracks: List<LocalTrack>,
    albumCount: Int,
    onPlayAll: () -> Unit,
    onShuffleAll: () -> Unit
) {
    val totalMinutes = remember(tracks) {
        (tracks.sumOf { it.durationMs.coerceAtLeast(0L) } / 60_000L).coerceAtLeast(0L)
    }
    val heroTrack = tracks.firstOrNull()
    val stats = buildList {
        add("${tracks.size} трек.")
        if (albumCount > 0) add("$albumCount альб.")
        if (totalMinutes > 0) add("$totalMinutes мин")
    }.joinToString(" · ")

    Column(
        Modifier.fillMaxWidth().padding(vertical = 8.dp),
        verticalArrangement = Arrangement.spacedBy(12.dp)
    ) {
        Row(
            Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.spacedBy(14.dp)
        ) {
            Cover(
                artwork(heroTrack, 384),
                Modifier.size(72.dp).clip(CircleShape)
            )
            Column(Modifier.weight(1f)) {
                Text(
                    artist,
                    style = Display.copy(fontSize = 24.sp, lineHeight = 30.sp),
                    color = Ink,
                    maxLines = 2,
                    overflow = TextOverflow.Ellipsis
                )
                if (stats.isNotBlank()) {
                    Text(stats, style = Figures, color = Subtle, fontSize = 13.sp)
                }
            }
        }
        if (tracks.isNotEmpty()) {
            Row(
                Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Button(
                    onClick = onPlayAll,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.PlayArrow, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Играть")
                }
                OutlinedButton(
                    onClick = onShuffleAll,
                    modifier = Modifier.weight(1f)
                ) {
                    Icon(Icons.Rounded.Shuffle, null, Modifier.size(18.dp))
                    Spacer(Modifier.width(6.dp))
                    Text("Вперемешку")
                }
            }
        }
    }
}

@Composable
internal fun ArtistAlbumsShelf(
    albums: List<Pair<String, List<LocalTrack>>>,
    selectedAlbum: String?,
    onSelectAlbum: (String?) -> Unit
) {
    if (albums.isEmpty()) return
    Column(Modifier.fillMaxWidth().padding(vertical = 6.dp)) {
        Row(
            Modifier.fillMaxWidth().padding(bottom = 8.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Альбомы", style = Heading, color = Ink, fontSize = 16.sp)
            if (selectedAlbum != null) {
                TextButton(onClick = { onSelectAlbum(null) }) {
                    Text("Показать все", color = Accent, fontSize = 13.sp)
                }
            }
        }
        LazyRow(horizontalArrangement = Arrangement.spacedBy(12.dp)) {
            items(albums, key = { it.first }) { (albumName, albumTracks) ->
                val active = albumName == selectedAlbum
                val first = albumTracks.firstOrNull()
                val year = albumTracks.maxOfOrNull { it.year }?.takeIf { it > 0 }
                val shape = RoundedCornerShape(8.dp)
                Column(
                    Modifier
                        .width(126.dp)
                        .clip(shape)
                        .then(
                            if (active) Modifier.border(1.5.dp, Accent, shape)
                            else Modifier
                        )
                        .clickable { onSelectAlbum(if (active) null else albumName) }
                        .padding(if (active) 4.dp else 0.dp)
                ) {
                    Box(contentAlignment = Alignment.TopEnd) {
                        Cover(artwork(first, 288), Modifier.fillMaxWidth().aspectRatio(1f))
                        if (first != null && first.hasAlbum) {
                            AutoRating(first.albumArtist, first.album, false, first.year)
                            RatingPill(first.albumArtist, first.album, null, track = false)
                        }
                    }
                    Text(
                        albumName,
                        Modifier.padding(top = 6.dp),
                        color = if (active) Accent else Ink,
                        fontSize = 13.sp,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                    Text(
                        listOfNotNull(year?.toString(), "${albumTracks.size} трек.").joinToString(" · "),
                        color = Subtle,
                        fontSize = 11.sp,
                        maxLines = 1
                    )
                }
            }
        }
    }
}

/**
 * Full-featured Artist Profile sheet (rendered via early return in Panels.kt so LazyColumn
 * never nests inside verticalScroll).
 */
@Composable
internal fun ArtistProfileSheet(
    initialArtist: String,
    creditedArtists: List<String>,
    state: PlayerUiState,
    play: (LocalTrack, List<LocalTrack>) -> Unit,
    menu: (LocalTrack) -> Unit
) {
    var activeArtist by rememberSaveable(initialArtist) { mutableStateOf(initialArtist) }
    var selectedAlbum by rememberSaveable(activeArtist) { mutableStateOf<String?>(null) }

    val artistTracks = remember(state.tracks, state.currentTrack, activeArtist) {
        val pool = (state.tracks + listOfNotNull(state.currentTrack)).distinctBy { it.key }
        pool.filter { creditedTo(it.artist, activeArtist) }
    }
    val albums = remember(artistTracks) { artistAlbums(artistTracks) }
    val visibleTracks = remember(artistTracks, selectedAlbum) {
        val filter = selectedAlbum
        if (filter == null) artistTracks
        else artistTracks.filter { it.album == filter }
    }

    AutoArtistRzt(activeArtist)

    LazyColumn(
        Modifier.fillMaxWidth(),
        contentPadding = PaddingValues(start = 20.dp, end = 20.dp, bottom = 28.dp)
    ) {
        if (creditedArtists.size > 1) {
            item(key = "artist-switcher") {
                Row(
                    Modifier
                        .fillMaxWidth()
                        .horizontalScroll(rememberScrollState())
                        .padding(bottom = 8.dp),
                    horizontalArrangement = Arrangement.spacedBy(8.dp)
                ) {
                    creditedArtists.forEach { name ->
                        FilterChip(
                            selected = name.equals(activeArtist, ignoreCase = true),
                            onClick = {
                                activeArtist = name
                                selectedAlbum = null
                            },
                            label = { Text(name, maxLines = 1) }
                        )
                    }
                }
            }
        }

        item(key = "hero") {
            ArtistHeroHeader(
                artist = activeArtist,
                tracks = artistTracks,
                albumCount = albums.size,
                onPlayAll = {
                    visibleTracks.firstOrNull()?.let { play(it, visibleTracks) }
                },
                onShuffleAll = {
                    val shuffled = visibleTracks.shuffled()
                    shuffled.firstOrNull()?.let { play(it, shuffled) }
                }
            )
        }

        item(key = "rzt-artist") {
            Spacer(Modifier.height(4.dp))
            RztArtistCard(
                artist = activeArtist,
                tracks = artistTracks,
                onOpenBestRelease = { title, isTrack ->
                    if (!isTrack) {
                        selectedAlbum = title
                    } else {
                        artistTracks.firstOrNull { it.title == title }?.let { play(it, artistTracks) }
                    }
                }
            )
            Spacer(Modifier.height(10.dp))
        }

        if (albums.isNotEmpty()) {
            item(key = "albums") {
                ArtistAlbumsShelf(
                    albums = albums,
                    selectedAlbum = selectedAlbum,
                    onSelectAlbum = { selectedAlbum = it }
                )
            }
        }

        if (selectedAlbum != null) {
            val albumTrack = visibleTracks.firstOrNull()
            if (albumTrack != null && albumTrack.hasAlbum) {
                item(key = "selected-album-rzt") {
                    RztCard(albumTrack.albumArtist, albumTrack.album)
                }
            }
        }

        item(key = "tracks-header") {
            Text(
                selectedAlbum?.let { "Треки · $it" } ?: "Треки (${visibleTracks.size})",
                Modifier.padding(top = 12.dp, bottom = 4.dp),
                style = Heading,
                color = Ink,
                fontSize = 16.sp
            )
        }

        if (visibleTracks.isEmpty()) {
            item(key = "empty") {
                Text(
                    "В медиатеке пока нет локальных треков этого артиста.",
                    Modifier.padding(vertical = 12.dp),
                    color = Subtle
                )
            }
        } else {
            items(visibleTracks, key = { it.key }) { track ->
                AutoRating(track.artist, track.title, true, track.year)
                Song(
                    t = track,
                    active = track.key == state.currentTrack?.key,
                    play = { play(track, visibleTracks) }
                ) {
                    Tool(Icons.Rounded.MoreVert, "Меню трека", Subtle) { menu(track) }
                }
            }
        }
    }
}
