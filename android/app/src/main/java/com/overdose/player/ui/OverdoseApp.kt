package com.overdose.player.ui

import android.net.Uri
import androidx.compose.ui.platform.LocalFocusManager
import androidx.compose.ui.semantics.clearAndSetSemantics
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.Spring
import androidx.compose.animation.core.animate
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.util.VelocityTracker
import kotlinx.coroutines.Job
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.launch
import kotlin.math.abs
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.spring
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import androidx.compose.foundation.gestures.detectTapGestures
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.aspectRatio
import androidx.compose.foundation.layout.fillMaxHeight
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.Shuffle
import androidx.compose.material.icons.rounded.Person
import androidx.compose.material.icons.rounded.ChevronRight
import androidx.compose.material.icons.rounded.AutoAwesome
import androidx.compose.material.icons.rounded.CheckCircle
import androidx.compose.material.icons.rounded.DeleteOutline
import androidx.compose.material.icons.rounded.Download
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.Lyrics
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Speed
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.TextButton
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.FilterChipDefaults
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.LinearProgressIndicator
import androidx.compose.material3.ModalBottomSheet
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Slider
import androidx.compose.material3.SliderDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Switch
import androidx.compose.material3.SwitchDefaults
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.derivedStateOf
import androidx.compose.runtime.key
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.alpha
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.scale
import androidx.compose.ui.geometry.CornerRadius
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextAlign
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.AlbumArtLoader
import com.overdose.player.audio.artistNames
import com.overdose.player.audio.AiWindowPlan
import com.overdose.player.audio.aiThreadLimit
import com.overdose.player.audio.ArtworkData
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.PlayerUiState
import com.overdose.player.audio.StemPresetUi
import com.overdose.player.audio.StemQualityUi
import com.overdose.player.audio.formatTimeMs
import com.overdose.player.ui.theme.AccentCyan
import com.overdose.player.ui.theme.AccentMint
import com.overdose.player.ui.theme.AccentViolet
import com.overdose.player.ui.theme.DangerRed
import com.overdose.player.ui.theme.ObsidianBg
import com.overdose.player.ui.theme.OverdoseTheme
import com.overdose.player.ui.theme.SurfaceCard
import com.overdose.player.ui.theme.SurfaceElevated
import com.overdose.player.ui.theme.TextPrimary
import com.overdose.player.ui.theme.TextSecondary
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale
import kotlin.math.roundToInt

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun OverdoseApp(
    viewModel: PlayerViewModel,
    onRequestAudioPermission: () -> Unit,
    onPickAudioFile: () -> Unit
) {
    val state by viewModel.uiState.collectAsState()
    var showNowPlaying by remember { mutableStateOf(false) }
    val libraryScroll = rememberLazyListState()
    var artist by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var selectedAlbum by androidx.compose.runtime.saveable.rememberSaveable { mutableStateOf<String?>(null) }
    var chooseArtist by remember { mutableStateOf(emptyList<String>()) }
    fun openProfile(name: String) {
        selectedAlbum = null
        artist = name
        chooseArtist = emptyList()
        showNowPlaying = false
    }
    fun openArtist(credit: String) {
        val names = artistNames(credit)
        // Punctuation can also be part of a band's name. Offer the exact tag too.
        if (names.size > 1) chooseArtist = names + credit.trim() else openProfile(names.first())
    }
    val playingTrack = state.currentTrack
    if (playingTrack != null && !state.isLoading) {
        AutoRating(playingTrack.artist,playingTrack.title,true,playingTrack.year)
        val album = playingTrack.album.trim()
        if (album.isNotEmpty() && !album.equals(playingTrack.title.trim(), true)) {
            val primary = remember(playingTrack.artist) { artistNames(playingTrack.artist).first() }
            AutoRating(primary,album,false,playingTrack.year,delayMs = 6500L)
        }
    }
    val expanded = showNowPlaying && state.currentTrack != null
    val reveal = remember { mutableStateOf(false) }
    val focusManager = LocalFocusManager.current
    LaunchedEffect(expanded) {
        if (expanded) focusManager.clearFocus()
    }
    var showStemsSheet by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showLyricsSheet by remember { mutableStateOf(false) }
    var showSignalPathSheet by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        // Keep the library at its scroll position as the player slides away.
        Box(if (expanded) Modifier.clearAndSetSemantics {}.drawWithContent {
            if (reveal.value) drawContent()
        } else Modifier) {
            val activeArtist = artist
            if (activeArtist != null) key(activeArtist) {
                ArtistScreen(
                    activeArtist, state, viewModel.positionMs, selectedAlbum,
                    visibleScreen = !expanded,
                    onAlbum = { selectedAlbum = it },
                    onBack = { artist = null },
                    onPlay = { tracks, track, mix ->
                        if (track == null) viewModel.playCollection(tracks, mix)
                        else viewModel.playTrack(track, tracks)
                        showNowPlaying = true
                    },
                    onExpand = { showNowPlaying = true },
                    onTogglePlayPause = viewModel::togglePlayPause,
                    onNext = viewModel::playNext
                )
            } else LibraryScreen(
                scroll = libraryScroll,
                onArtist = ::openArtist,
                onMix = { viewModel.playCollection(it, true); showNowPlaying = true },
                state = state,
                positionMsFlow = viewModel.positionMs,
                filteredTracks = remember(state.tracks, state.searchQuery, state.selectedFormatFilter) { viewModel.filteredTracks() },
                onSearchChange = { viewModel.setSearchQuery(it) },
                onFormatSelect = { viewModel.setFormatFilter(it) },
                onTrackClick = {
                    viewModel.playTrack(it)
                    showNowPlaying = true
                },
                onPickAudioFile = onPickAudioFile,
                onRequestPermission = onRequestAudioPermission,
                onOpenNowPlaying = { showNowPlaying = true },
                onTogglePlayPause = { viewModel.togglePlayPause() },
                onNext = { viewModel.playNext() },
                onOpenStems = { showStemsSheet = true }
            )
        }

        if (expanded) {
            SwipeDownPlayer(onDismiss = { showNowPlaying = false }, reveal = reveal) { collapse ->
                NowPlayingScreen(
                    state = state,
                    onArtist = ::openArtist,
                    onShuffle = viewModel::toggleShuffle,
                    readSpectrum = viewModel::spectrum,
                    positionMsFlow = viewModel.positionMs,
                    onCollapse = collapse,
                    onTogglePlayPause = { viewModel.togglePlayPause() },
                    onPrevious = { viewModel.playPrevious() },
                    onNext = { viewModel.playNext() },
                    onSeekCommit = { viewModel.seekToFraction(it) },
                    onOpenSignalPath = { showSignalPathSheet = true },
                    onOpenStems = { showStemsSheet = true },
                    onOpenSpeed = { showSpeedSheet = true },
                    onOpenLyrics = {
                        showLyricsSheet = true
                        if (state.lyrics.lines.isEmpty() && !state.lyrics.isLoading) {
                            viewModel.fetchLyricsForCurrentTrack()
                        }
                    }
                )
            }
        }

        if (chooseArtist.isNotEmpty()) {
            ModalBottomSheet(onDismissRequest = { chooseArtist = emptyList() }, containerColor = SurfaceCard) {
                LazyColumn(Modifier.navigationBarsPadding().padding(horizontal = 20.dp)) {
                    item { Text("Исполнители", fontSize = 20.sp, fontWeight = FontWeight.Bold, color = TextPrimary) }
                    itemsIndexed(chooseArtist) { index, name ->
                        if (index == chooseArtist.lastIndex) {
                            Text("Как в тегах", color = TextSecondary, fontSize = 13.sp)
                        }
                        Text(name, Modifier.fillMaxWidth().clickable { openProfile(name) }.padding(vertical = 16.dp),
                            color = AccentMint, fontSize = 17.sp)
                    }
                }
            }
        }
        if (showSignalPathSheet) {
            ModalBottomSheet(
                onDismissRequest = { showSignalPathSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = SurfaceCard,
                contentColor = TextPrimary
            ) {
                SignalPathSheetContent(
                    viewModel = viewModel,
                    state = state,
                    onToggleExclusive = { viewModel.toggleExclusiveMode() }
                )
            }
        }

        if (showStemsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showStemsSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = SurfaceCard,
                contentColor = TextPrimary
            ) {
                LaunchedEffect(Unit) { viewModel.refreshCacheSize() }
                StemsSheetContent(
                    state = state,
                    onSelectQuality = viewModel::selectStemQuality,
                    onCustomAi = viewModel::setCustomAi,
                    onCacheEnabled = viewModel::setStemCache,
                    onClearCache = viewModel::clearStemCache,
                    onDownloadModel = { viewModel.downloadAiModel() },
                    onDeleteModel = { viewModel.deleteAiModel() },
                    onSeparateCurrentTrack = { viewModel.separateCurrentTrack() },
                    onToggleStemMode = { viewModel.toggleStemMode(it) },
                    onApplyPreset = { viewModel.applyStemPreset(it) },
                    onGainChange = { idx, g -> viewModel.setStemGain(idx, g) },
                    onToggleMute = { viewModel.toggleStemMute(it) },
                    onToggleSolo = { viewModel.toggleStemSolo(it) }
                )
            }
        }

        if (showSpeedSheet) {
            ModalBottomSheet(
                onDismissRequest = { showSpeedSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = SurfaceCard,
                contentColor = TextPrimary
            ) {
                SpeedSheetContent(
                    speed = state.playbackSpeed,
                    preservePitch = state.preservePitch,
                    onSpeedChange = { viewModel.setPlaybackSpeed(it) },
                    onTogglePreservePitch = { viewModel.togglePreservePitch() }
                )
            }
        }

        if (showLyricsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showLyricsSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = SurfaceCard,
                contentColor = TextPrimary
            ) {
                LyricsSheetContent(
                    state = state,
                    positionMsFlow = viewModel.positionMs,
                    onRetryFetch = { viewModel.fetchLyricsForCurrentTrack(forceRefresh = true) },
                    onSeekToMs = { viewModel.seekToMs(it) }
                )
            }
        }
    }
}

@Composable
private fun LibraryScreen(
    scroll: androidx.compose.foundation.lazy.LazyListState,
    onArtist: (String) -> Unit,
    onMix: (List<LocalTrack>) -> Unit,
    state: PlayerUiState,
    positionMsFlow: StateFlow<Long>,
    filteredTracks: List<LocalTrack>,
    onSearchChange: (String) -> Unit,
    onFormatSelect: (String) -> Unit,
    onTrackClick: (LocalTrack) -> Unit,
    onPickAudioFile: () -> Unit,
    onRequestPermission: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit,
    onOpenStems: () -> Unit
) {
    val formats = listOf("Все", "FLAC", "MP3", "WAV", "OGG")
    val recentTracks = remember(filteredTracks, state.searchQuery) {
        if (state.searchQuery.isBlank() && filteredTracks.size >= 3) filteredTracks.take(6) else emptyList()
    }

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        // Header (Apple Music / LANE clean minimalist typography + engine pill)
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 14.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "Overdose",
                    color = TextPrimary,
                    fontSize = 28.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.7).sp
                )
                Row(
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(6.dp)
                ) {
                    Box(
                        modifier = Modifier
                            .size(6.dp)
                            .clip(CircleShape)
                            .background(AccentMint)
                    )
                    Text(
                        text = buildEngineBadge(state),
                        color = AccentCyan,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium
                    )
                }
            }
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                Surface(
                    shape = CircleShape,
                    color = SurfaceElevated,
                    modifier = Modifier.clickable { onOpenStems() }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "Stems",
                        tint = AccentViolet,
                        modifier = Modifier.padding(11.dp).size(20.dp)
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = AccentMint,
                    modifier = Modifier.clickable { onPickAudioFile() }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.FolderOpen,
                        contentDescription = "Выбрать файл",
                        tint = Color(0xFF04120A),
                        modifier = Modifier.padding(11.dp).size(20.dp)
                    )
                }
            }
        }

        // Frosted search pill
        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("Треки, артисты, альбомы", color = TextSecondary, fontSize = 14.sp) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = TextSecondary) },
            singleLine = true,
            shape = RoundedCornerShape(16.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = SurfaceCard,
                unfocusedContainerColor = SurfaceCard,
                focusedBorderColor = AccentMint.copy(alpha = 0.55f),
                unfocusedBorderColor = Color.White.copy(alpha = 0.05f),
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
        )

        Spacer(modifier = Modifier.height(10.dp))

        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(formats) { fmt ->
                val selected = state.selectedFormatFilter == fmt
                FilterChip(
                    selected = selected,
                    onClick = { onFormatSelect(fmt) },
                    label = { Text(fmt, fontSize = 13.sp, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) },
                    shape = RoundedCornerShape(50),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = SurfaceCard,
                        labelColor = TextSecondary,
                        selectedContainerColor = AccentMint,
                        selectedLabelColor = Color(0xFF04120A)
                    ),
                    border = null
                )
            }
        }

        if (!state.statusMessage.isNullOrBlank()) {
            Text(
                text = state.statusMessage,
                color = AccentCyan,
                fontSize = 12.sp,
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 4.dp)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (filteredTracks.isEmpty()) {
                Column(
                    modifier = Modifier.fillMaxSize().padding(32.dp),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Icon(
                        imageVector = Icons.Rounded.LibraryMusic,
                        contentDescription = null,
                        tint = TextSecondary.copy(alpha = 0.5f),
                        modifier = Modifier.size(56.dp)
                    )
                    Spacer(modifier = Modifier.height(14.dp))
                    Text(
                        text = if (state.permissionGranted) "Локальные треки не найдены" else "Открой доступ к аудиофайлам",
                        color = TextPrimary,
                        fontSize = 16.sp,
                        fontWeight = FontWeight.SemiBold
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "FLAC, MP3, WAV, OGG · SoX HQ · Oboe AAudio · NEON · HTDemucs AI",
                        color = TextSecondary,
                        fontSize = 12.sp,
                        textAlign = TextAlign.Center
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!state.permissionGranted) {
                            Button(
                                onClick = onRequestPermission,
                                colors = ButtonDefaults.buttonColors(containerColor = AccentMint, contentColor = Color(0xFF04120A)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Text("Сканировать", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        OutlinedButton(onClick = onPickAudioFile, shape = RoundedCornerShape(50)) {
                            Text("Выбрать файл", color = TextPrimary)
                        }
                    }
                }
            } else {
                LazyColumn(
                    state = scroll,
                    contentPadding = PaddingValues(bottom = 12.dp)
                ) {
                    if (recentTracks.isNotEmpty()) {
                        item(key = "recent_header") {
                            Text(
                                text = "Недавние",
                                color = TextPrimary,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.padding(start = 20.dp, end = 20.dp, top = 8.dp, bottom = 10.dp)
                            )
                        }
                        item(key = "recent_carousel") {
                            LazyRow(
                                contentPadding = PaddingValues(horizontal = 20.dp),
                                horizontalArrangement = Arrangement.spacedBy(12.dp)
                            ) {
                                items(recentTracks, key = { "rec_${it.id}" }) { track ->
                                    RecentAlbumCard(
                                        track = track,
                                        onArtist = onArtist,
                                        isActive = state.currentTrack?.id == track.id,
                                        onClick = { onTrackClick(track) }
                                    )
                                }
                            }
                        }
                    }
                    item(key = "all_tracks_header") {
                        Row(Modifier.fillMaxWidth().padding(start = 20.dp, end = 16.dp, top = 6.dp),
                            verticalAlignment = Alignment.CenterVertically) {
                            Text(
                                text = "Треки (${filteredTracks.size})",
                                color = TextPrimary,
                                fontSize = 17.sp,
                                fontWeight = FontWeight.Bold,
                                modifier = Modifier.weight(1f)
                            )
                            MixButton { onMix(filteredTracks) }
                        }
                    }

                    items(filteredTracks, key = { it.id }) { track ->
                        TrackRow(
                            track = track,
                            onArtist = onArtist,
                            isActive = state.currentTrack?.id == track.id,
                            onClick = { onTrackClick(track) },
                            modifier = Modifier.padding(horizontal = 14.dp, vertical = 2.dp)
                        )
                    }
                }
            }
        }

        if (state.currentTrack != null) {
            MiniPlayerBar(
                state = state,
                positionMsFlow = positionMsFlow,
                onClick = onOpenNowPlaying,
                onTogglePlayPause = onTogglePlayPause,
                onNext = onNext
            )
        }
    }
}

@Composable
private fun RecentAlbumCard(track: LocalTrack, isActive: Boolean, onArtist: (String) -> Unit, onClick: () -> Unit) {
    Column(
        modifier = Modifier
            .width(132.dp)
            .clip(RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Box(
            modifier = Modifier
                .size(132.dp)
                .clip(RoundedCornerShape(16.dp))
                .border(
                    width = if (isActive) 1.5.dp else 1.dp,
                    color = if (isActive) AccentMint else Color.White.copy(alpha = 0.08f),
                    shape = RoundedCornerShape(16.dp)
                )
        ) {
            TrackArtwork(
                track = track,
                modifier = Modifier.fillMaxSize(),
                targetPx = 320,
                iconSize = 36.dp
            )
            if (isActive) {
                Box(
                    modifier = Modifier
                        .align(Alignment.BottomEnd)
                        .padding(8.dp)
                        .size(28.dp)
                        .clip(CircleShape)
                        .background(AccentMint),
                    contentAlignment = Alignment.Center
                ) {
                    Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = Color(0xFF04120A), modifier = Modifier.size(16.dp))
                }
            }
        }
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = track.title,
            color = if (isActive) AccentMint else TextPrimary,
            fontSize = 13.sp,
            fontWeight = FontWeight.SemiBold,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
        Text(
            text = track.artist,
            modifier = Modifier.clickable { onArtist(track.artist) },
            color = TextSecondary,
            fontSize = 11.sp,
            maxLines = 1,
            overflow = TextOverflow.Ellipsis
        )
    }
}

@Composable
internal fun TrackRow(
    track: LocalTrack,
    isActive: Boolean,
    onClick: () -> Unit,
    modifier: Modifier = Modifier,
    onArtist: ((String) -> Unit)? = null
) {
    Row(
        modifier = modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(14.dp))
            .background(if (isActive) SurfaceElevated.copy(alpha = 0.9f) else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 9.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(50.dp)
                .clip(RoundedCornerShape(11.dp))
        ) {
            TrackArtwork(
                track = track,
                modifier = Modifier.fillMaxSize(),
                targetPx = 192,
                fallbackIcon = if (isActive) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote,
                fallbackTint = if (isActive) AccentMint else TextSecondary,
                iconSize = 22.dp
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                color = if (isActive) AccentMint else TextPrimary,
                fontSize = 15.sp,
                fontWeight = if (isActive) FontWeight.SemiBold else FontWeight.Medium,
                maxLines = 1,
                overflow = TextOverflow.Ellipsis
            )
            Spacer(modifier = Modifier.height(2.dp))
            Row(verticalAlignment = Alignment.CenterVertically, horizontalArrangement = Arrangement.spacedBy(6.dp)) {
                Surface(
                    shape = RoundedCornerShape(4.dp),
                    color = if (track.formatTag == "FLAC") AccentCyan.copy(alpha = 0.16f) else SurfaceCard
                ) {
                    Text(
                        text = track.formatTag,
                        color = if (track.formatTag == "FLAC") AccentCyan else TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 5.dp, vertical = 1.dp)
                    )
                }
                Text(
                    text = track.artist,
                    modifier = if (onArtist == null) Modifier else Modifier.clickable { onArtist(track.artist) },
                    color = TextSecondary,
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        }
        if (track.durationMs > 0L) {
            Text(text = formatTimeMs(track.durationMs), color = TextSecondary, fontSize = 12.sp)
        }
    }
}

@Composable
internal fun MiniPlayerBar(
    state: PlayerUiState,
    positionMsFlow: StateFlow<Long>,
    onClick: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onNext: () -> Unit
) {
    val track = state.currentTrack ?: return
    val context = LocalContext.current
    val artworkData = rememberArtwork(context, track, 160)
    val tintColor by animateColorAsState(
        targetValue = artworkData?.ambientColor ?: SurfaceElevated,
        animationSpec = tween(400),
        label = "miniTint"
    )

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(18.dp))
            .drawBehind {
                drawRect(Brush.horizontalGradient(
                    colors = listOf(tintColor.copy(alpha = 0.95f), SurfaceElevated.copy(alpha = 0.96f))
                ))
            }
            .border(1.dp, Color.White.copy(alpha = 0.10f), RoundedCornerShape(18.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 9.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(42.dp)
                    .clip(RoundedCornerShape(10.dp))
            ) {
                TrackArtwork(track = track, modifier = Modifier.fillMaxSize(), targetPx = 160)
            }
            Spacer(modifier = Modifier.width(12.dp))
            Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = TextPrimary,
                    fontSize = 14.sp,
                    fontWeight = FontWeight.SemiBold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Text(
                    text = "${track.artist} · ${track.formatTag}",
                    color = TextPrimary.copy(alpha = 0.68f),
                    fontSize = 12.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
            IconButton(onClick = onTogglePlayPause) {
                Icon(
                    imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                    contentDescription = "Play/Pause",
                    tint = TextPrimary,
                    modifier = Modifier.size(28.dp)
                )
            }
            IconButton(onClick = onNext) {
                Icon(
                    imageVector = Icons.Rounded.SkipNext,
                    contentDescription = "Next",
                    tint = TextPrimary.copy(alpha = 0.85f),
                    modifier = Modifier.size(24.dp)
                )
            }
        }
        // Isolated composable reading positionMsFlow so ONLY this 2.5dp hairline recomposes!
        MiniProgressHairline(positionMsFlow = positionMsFlow, durationMs = state.durationMs)
    }
}

@Composable
private fun MiniProgressHairline(positionMsFlow: StateFlow<Long>, durationMs: Long) {
    val posMs by positionMsFlow.collectAsState()
    LinearProgressIndicator(
        progress = { if (durationMs > 0L) (posMs.toFloat() / durationMs).coerceIn(0f, 1f) else 0f },
        color = AccentMint,
        trackColor = Color.White.copy(alpha = 0.10f),
        modifier = Modifier.fillMaxWidth().height(2.5.dp)
    )
}

@Composable
private fun NowPlayingScreen(
    state: PlayerUiState,
    onArtist: (String) -> Unit,
    onShuffle: () -> Unit,
    readSpectrum: (FloatArray) -> Unit,
    positionMsFlow: StateFlow<Long>,
    onCollapse: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeekCommit: (Float) -> Unit,
    onOpenSignalPath: () -> Unit,
    onOpenStems: () -> Unit,
    onOpenSpeed: () -> Unit,
    onOpenLyrics: () -> Unit
) {
    val track = state.currentTrack ?: return
    val context = LocalContext.current
    val artworkData = rememberArtwork(context, track, 768, keepUntilLoaded = true)
    val topAmbient by animateColorAsState(
        targetValue = artworkData?.ambientColor ?: Color(0xFF13222B),
        animationSpec = tween(durationMillis = 450),
        label = "ambientGlow"
    )
    // Tactile Apple Music artwork spring scaling (smaller when paused, full when playing)
    val artScale by animateFloatAsState(
        targetValue = if (state.isPlaying || state.isLoading) 1.0f else 0.90f,
        animationSpec = spring(dampingRatio = 0.72f, stiffness = Spring.StiffnessMediumLow),
        label = "artScale"
    )
    val showSpectrum = watchRatings("spectrum") { it.getBoolean("spectrum",true) }
    var largeSpectrum by remember { mutableStateOf(false) }
    var swipeOffset by remember { mutableFloatStateOf(0f) }
    var awaitingArtwork by remember { mutableStateOf(false) }
    LaunchedEffect(state.isLoading) {
        if (state.isLoading) {
            kotlinx.coroutines.delay(240L)
            awaitingArtwork = true
        } else awaitingArtwork = false
    }

    Box(modifier = Modifier.fillMaxSize().enterPanel(Unit).background(ObsidianBg)) {
        val bmp = artworkData?.bitmap
        artworkData?.backdrop?.let { backdrop ->
            Image(
                bitmap = backdrop.asImageBitmap(),
                contentDescription = null,
                contentScale = ContentScale.Crop,
                alpha = 0.46f,
                modifier = Modifier.fillMaxSize()
            )
        }
        Box(
            modifier = Modifier
                .fillMaxSize()
                .drawBehind {
                    drawRect(Brush.verticalGradient(
                        colors = listOf(
                            topAmbient.copy(alpha = 0.65f),
                            ObsidianBg.copy(alpha = 0.72f),
                            Color(0xFF06080B).copy(alpha = 0.94f)
                        )
                    ))
                }
        )

        Column(
            modifier = Modifier
                .fillMaxSize()
                .statusBarsPadding()
                .navigationBarsPadding()
                .padding(horizontal = 24.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            // Top bar
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = onCollapse) {
                    Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Назад", tint = TextPrimary, modifier = Modifier.size(30.dp))
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("СЕЙЧАС ИГРАЕТ", color = TextPrimary.copy(alpha = 0.65f), fontSize = 10.sp, letterSpacing = 1.6.sp)
                    Text(
                        text = if (state.isStemModeActive) "4-STEMS · ${state.loadedStemLabel.uppercase()}" else "OVERDOSE ENGINE",
                        color = if (state.isStemModeActive) AccentViolet else AccentMint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Surface(
                    shape = CircleShape,
                    color = Color.White.copy(alpha = 0.10f),
                    modifier = Modifier.clickable { onOpenSignalPath() }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.GraphicEq,
                        contentDescription = "Тракт сигнала",
                        tint = if (state.exclusiveMode) AccentCyan else AccentMint,
                        modifier = Modifier.padding(9.dp).size(18.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Large rounded artwork card with swipe-to-skip gesture
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.86f)
                    .aspectRatio(1f)
                    .pointerInput(Unit) {
                        coroutineScope {
                            val velocity = VelocityTracker()
                            var settle: Job? = null
                            var distance = 0f
                            fun recenter() {
                                settle = launch {
                                    animate(swipeOffset, 0f, animationSpec = spring(
                                        dampingRatio = 0.82f, stiffness = Spring.StiffnessMediumLow
                                    )) { value, _ -> swipeOffset = value }
                                }
                            }
                            detectHorizontalDragGestures(
                                onDragStart = {
                                    settle?.cancel()
                                    velocity.resetTracking()
                                    distance = 0f
                                },
                                onDragCancel = { recenter() },
                                onDragEnd = {
                                    val speed = velocity.calculateVelocity().x
                                    val flick = abs(speed) >= 800.dp.toPx() &&
                                        abs(distance) >= 16.dp.toPx() && speed * distance > 0f
                                    if (abs(distance) >= size.width * 0.22f || flick) {
                                        if (distance < 0f) onNext() else onPrevious()
                                    }
                                    recenter()
                                },
                                onHorizontalDrag = { change, dx ->
                                    velocity.addPosition(change.uptimeMillis, change.position)
                                    distance += dx
                                    val limit = size.width * 0.5f
                                    swipeOffset = (swipeOffset + dx).coerceIn(-limit, limit)
                                }
                            )
                        }
                    }
                    .graphicsLayer {
                        translationX = swipeOffset
                        scaleX = artScale
                        scaleY = artScale
                    }
                    .clip(RoundedCornerShape(26.dp))
                    .clickable(enabled = showSpectrum, onClickLabel = "Изменить размер спектра") { largeSpectrum = !largeSpectrum }
                    .border(1.dp, Color.White.copy(alpha = 0.14f), RoundedCornerShape(26.dp)),
                contentAlignment = Alignment.Center
            ) {
                androidx.compose.animation.Crossfade(
                    targetState = bmp, animationSpec = tween(230), label = "cover",
                    modifier = Modifier.fillMaxSize()
                ) { cover ->
                    if (cover != null) Image(
                        bitmap = cover.asImageBitmap(), contentDescription = track.title,
                        contentScale = ContentScale.Crop, modifier = Modifier.fillMaxSize()
                    ) else Box(Modifier.fillMaxSize().background(SurfaceCard), contentAlignment = Alignment.Center) {
                        Icon(Icons.Rounded.Album, null, tint = AccentCyan.copy(alpha = 0.55f), modifier = Modifier.size(110.dp))
                    }
                }
                if (showSpectrum) LiveSpectrum(state.isPlaying, largeSpectrum, readSpectrum)
                if (awaitingArtwork && state.isLoading) {
                    Box(modifier = Modifier.fillMaxSize().background(Color.Black.copy(alpha = 0.4f)), contentAlignment = Alignment.Center) {
                        CircularProgressIndicator(color = AccentMint)
                    }
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            // Title & artist
            Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
                Column(modifier = Modifier.weight(1f)) {
                Text(
                    text = track.title,
                    color = TextPrimary,
                    fontSize = 23.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(3.dp))
                Row(Modifier.clickable { onArtist(track.artist) }, verticalAlignment = Alignment.CenterVertically) {
                    Text(track.artist, Modifier.weight(1f, fill = false), color = TextPrimary.copy(alpha = 0.8f),
                        fontSize = 15.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    Icon(Icons.Rounded.ChevronRight, null, Modifier.size(18.dp), tint = TextSecondary)
                }
            }

                RatingPill(track.artist, track.title, onOpenSignalPath)
            }

            Spacer(modifier = Modifier.height(12.dp))

            // Clickable Signal Path Glass Pill (opens Signal Path Inspector)
            Surface(
                shape = RoundedCornerShape(50),
                color = Color.White.copy(alpha = 0.09f),
                modifier = Modifier
                    .fillMaxWidth()
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(50))
                    .clip(RoundedCornerShape(50))
                    .clickable { onOpenSignalPath() }
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = AccentMint, modifier = Modifier.size(14.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = buildSignalPathText(state, track),
                        color = TextPrimary.copy(alpha = 0.92f),
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            key(track.contentUri, state.isLoading) {
                WaveformSeekSection(
                    peaks = state.waveformPeaks,
                    positionMsFlow = positionMsFlow,
                    durationMs = state.durationMs,
                    onSeekCommit = onSeekCommit,
                    enabled = !state.isLoading && state.durationMs > 0
                )
            }

            Spacer(modifier = Modifier.height(10.dp))

            // Transport controls
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                androidx.compose.material3.IconToggleButton(checked = state.shuffle, onCheckedChange = { onShuffle() }) {
                    Icon(Icons.Rounded.Shuffle, "Случайный порядок", tint = if (state.shuffle) AccentMint else TextSecondary)
                }
                IconButton(onClick = onPrevious, modifier = Modifier.size(54.dp)) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Предыдущий", tint = TextPrimary, modifier = Modifier.size(36.dp))
                }
                Box(
                    modifier = Modifier
                        .size(72.dp)
                        .clip(CircleShape)
                        .background(TextPrimary)
                        .clickable { onTogglePlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = ObsidianBg,
                        modifier = Modifier.size(38.dp)
                    )
                }
                IconButton(onClick = onNext, modifier = Modifier.size(54.dp)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Следующий", tint = TextPrimary, modifier = Modifier.size(36.dp))
                }
                IconButton(onClick = { onArtist(track.artist) }) {
                    Icon(Icons.Rounded.Person, "Профиль исполнителя", tint = TextSecondary)
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Bottom frosted pills: Speed | Lyrics | Stems
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (state.playbackSpeed != 1.0f) AccentCyan.copy(alpha = 0.24f) else Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable { onOpenSpeed() }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Speed, contentDescription = null, tint = AccentCyan, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text(
                            text = String.format(Locale.US, "%.2fx", state.playbackSpeed).replace(".00", ".0"),
                            color = TextPrimary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.SemiBold
                        )
                    }
                }

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (state.lyrics.lines.isNotEmpty()) AccentMint.copy(alpha = 0.22f) else Color.White.copy(alpha = 0.08f),
                    modifier = Modifier.weight(1f).clip(RoundedCornerShape(16.dp)).clickable { onOpenLyrics() }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Lyrics, contentDescription = null, tint = AccentMint, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Текст", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }

                Surface(
                    shape = RoundedCornerShape(16.dp),
                    color = if (state.isStemModeActive) AccentViolet.copy(alpha = 0.36f) else AccentViolet.copy(alpha = 0.20f),
                    modifier = Modifier.weight(1.15f).clip(RoundedCornerShape(16.dp)).clickable { onOpenStems() }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 8.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Tune, contentDescription = null, tint = AccentViolet, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(5.dp))
                        Text("Стемы", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun WaveformSeekSection(
    peaks: List<Float>,
    positionMsFlow: StateFlow<Long>,
    durationMs: Long,
    onSeekCommit: (Float) -> Unit,
    enabled: Boolean
) {
    val livePosMs by positionMsFlow.collectAsState()
    var isDragging by remember(durationMs) { mutableStateOf(false) }
    var dragFraction by remember(durationMs) { mutableFloatStateOf(0f) }
    val displaySeconds by remember(durationMs, positionMsFlow) {
        derivedStateOf {
            val ms = if (isDragging) (dragFraction * durationMs).toLong() else livePosMs
            ms / 1000L
        }
    }

    val fallbackBars = remember {
        List(72) { idx ->
            val phase = idx / 72f
            0.22f + 0.45f * kotlin.math.abs(kotlin.math.sin(phase * 18.0).toFloat()) *
                (0.55f + 0.45f * kotlin.math.sin(phase * 3.14).toFloat())
        }
    }
    val bars = if (peaks.size >= 16) peaks else fallbackBars

    Column(modifier = Modifier.fillMaxWidth()) {
        Canvas(
            modifier = Modifier
                .fillMaxWidth()
                .height(48.dp)
                .pointerInput(durationMs, enabled) {
                    if (!enabled) return@pointerInput
                    detectTapGestures { offset ->
                        val frac = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        onSeekCommit(frac)
                    }
                }
                .pointerInput(durationMs, enabled) {
                    if (!enabled) return@pointerInput
                    detectHorizontalDragGestures(
                        onDragStart = { offset ->
                            isDragging = true
                            dragFraction = (offset.x / size.width.toFloat()).coerceIn(0f, 1f)
                        },
                        onDragEnd = {
                            onSeekCommit(dragFraction)
                            isDragging = false
                        },
                        onDragCancel = { isDragging = false },
                        onHorizontalDrag = { change, _ ->
                            dragFraction = (change.position.x / size.width.toFloat()).coerceIn(0f, 1f)
                        }
                    )
                }
        ) {
            val displayFraction = when {
                isDragging -> dragFraction
                durationMs > 0L -> (livePosMs.toFloat() / durationMs).coerceIn(0f, 1f)
                else -> 0f
            }
            val count = bars.size
            val slotW = size.width / count.toFloat()
            val barW = (slotW * 0.56f).coerceAtLeast(2.dp.toPx())
            val centerY = size.height * 0.5f

            for (i in 0 until count) {
                val barFrac = (i + 0.5f) / count.toFloat()
                val amp = bars[i].coerceIn(0.08f, 1f)
                val barH = (size.height * 0.90f * amp).coerceAtLeast(4.dp.toPx())
                val x = i * slotW + (slotW - barW) * 0.5f
                val y = centerY - barH * 0.5f
                val played = barFrac <= displayFraction

                drawRoundRect(
                    color = if (played) AccentMint else Color.White.copy(alpha = 0.24f),
                    topLeft = Offset(x, y),
                    size = Size(barW, barH),
                    cornerRadius = CornerRadius(barW * 0.5f, barW * 0.5f)
                )
            }
            if (isDragging) {
                val x = displayFraction * size.width
                drawLine(Color.White, Offset(x, 0f), Offset(x, size.height), 2.dp.toPx())
            }
        }
        Spacer(modifier = Modifier.height(2.dp))
        Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
            Text(formatTimeMs(displaySeconds * 1000L), color = TextPrimary.copy(alpha = 0.72f), fontSize = 12.sp)
            Text(formatTimeMs(durationMs), color = TextPrimary.copy(alpha = 0.72f), fontSize = 12.sp)
        }
    }
}

@Composable
private fun SignalPathSheetContent(
    viewModel: PlayerViewModel,
    state: PlayerUiState,
    onToggleExclusive: () -> Unit
) {
    var metrics by remember { mutableStateOf<Pair<IntArray, String>?>(null) }
    LaunchedEffect(viewModel, state.exclusiveMode) {
        while (true) {
            metrics = viewModel.outputMetrics()
            kotlinx.coroutines.delay(1000)
        }
    }
    val srcKhz = if (state.sourceSampleRate > 0) "${formatKhzCompact(state.sourceSampleRate)} кГц" else "—"
    val outKhz = "${formatKhzCompact(state.outputSampleRate)} кГц"
    val fmt = state.currentTrack?.formatTag ?: "PCM"

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .verticalScroll(rememberScrollState())
            .padding(bottom = 28.dp),
        verticalArrangement = Arrangement.spacedBy(10.dp)
    ) {
        Text("Путь сигнала", color = TextPrimary, fontSize = 20.sp, fontWeight = FontWeight.Bold)
        Text("Сквозной нативный C++20-тракт Overdose", color = TextSecondary, fontSize = 12.sp)

        Spacer(modifier = Modifier.height(2.dp))

        SignalStepRow("1. Декодер", "$fmt · $srcKhz (miniaudio · stereo float32)")
        SignalStepRow("2. Ресэмплер", resamplerLabel(state) + " → " + outKhz)
        if (state.hasSoxBackend) {
            Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                for (vhq in listOf(false, true)) {
                    FilterChip(
                        selected = state.preferVhq == vhq,
                        onClick = { viewModel.setResamplerVhq(vhq) },
                        label = { Text(if (vhq) "SoX VHQ" else "SoX HQ", fontWeight = FontWeight.SemiBold) },
                        shape = RoundedCornerShape(50),
                        colors = FilterChipDefaults.filterChipColors(
                            containerColor = SurfaceElevated, labelColor = TextSecondary,
                            selectedContainerColor = AccentMint, selectedLabelColor = Color(0xFF04120A)
                        ),
                        border = null
                    )
                }
            }
            val quality = if (state.preferVhq) "VHQ · расчёты Float64, выше нагрузка на процессор."
                          else "HQ · стандартное качество, меньше нагрузка на процессор."
            val usage = when {
                state.preferVhq != state.loadedWithVhq -> "Применится при следующем открытии трека."
                state.isStemModeActive -> "Выбор относится к исходному треку, без стемов."
                state.sourceSampleRate == state.outputSampleRate -> "Частоты совпадают, пересчёт не нужен."
                else -> "Используется для текущего трека."
            }
            Text("$quality $usage", color = TextSecondary, fontSize = 12.sp)
        }
        SignalStepRow("3. SIMD-ускорение", if (state.hasNeonSimd) "Сборка ARM64 · NEON" else "Scalar fallback")
        val monitor = metrics
        if (monitor != null) {
            val (m, route) = monitor
            val mode = if (m[5] == 1) "Exclusive" else "Shared"
            val latency = if (m[6] == 1) " · LowLatency" else ""
            SignalStepRow("4. AAudio", "$mode$latency · ${m[0]} Гц")
            SignalStepRow("Маршрут", route)
            val ms = String.format(Locale.US, "%.1f", 1000.0 * m[1] / m[0])
            SignalStepRow("Буфер", "${m[1]} кадров · $ms мс")
            SignalStepRow("Порция аудио", "${m[2]} кадров")
            SignalStepRow("Срывы потока", m[3].takeIf { it >= 0 }?.toString() ?: "Нет данных")
            Text("Время буфера не включает задержку Bluetooth. Счётчик срывов относится к текущему потоку.",
                color = TextSecondary, fontSize = 11.sp)
        } else SignalStepRow("4. AAudio", "Нет данных")

        Spacer(modifier = Modifier.height(4.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceElevated)
                .clickable { onToggleExclusive() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("AAudio Exclusive", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
                Text("Фактический режим указан в строке вывода", color = TextSecondary, fontSize = 11.sp)
            }
            Switch(
                checked = state.exclusiveMode,
                onCheckedChange = { onToggleExclusive() },
                colors = SwitchDefaults.colors(checkedTrackColor = AccentCyan)
            )
        }
        val prefs = LocalContext.current.getSharedPreferences("rzt",0)
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Живой спектр", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Text("Коснись обложки, чтобы развернуть визуализацию", color = TextSecondary, fontSize = 12.sp)
            }
            Switch(checked = watchRatings("spectrum") { it.getBoolean("spectrum",true) },
                onCheckedChange = { prefs.edit().putBoolean("spectrum", it).apply() })
        }
        Row(Modifier.fillMaxWidth(), verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Автопоиск оценок РЗТ", color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Text("Поиск по названию на сайте РЗТ для текущей песни, её альбома и видимых релизов артиста. Оценки сохраняются на устройстве.",
                    color = TextSecondary, fontSize = 12.sp)
            }
            Switch(checked = automaticRatings(), onCheckedChange = { prefs.edit().putBoolean("automatic", it).apply() })
        }
        state.currentTrack?.let { track ->
            RztCard(track.artist, track.title, trackMode = true)
            ReleaseDate(track, false)
        }
    }
}

@Composable
private fun SignalStepRow(title: String, detail: String) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(SurfaceElevated.copy(alpha = 0.7f))
            .padding(horizontal = 14.dp, vertical = 10.dp),
        horizontalArrangement = Arrangement.SpaceBetween,
        verticalAlignment = Alignment.CenterVertically
    ) {
        Text(title, color = AccentCyan, fontSize = 13.sp, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.width(12.dp))
        Text(detail, color = TextPrimary, fontSize = 12.sp, textAlign = TextAlign.End, modifier = Modifier.weight(1f))
    }
}

@Composable
private fun StemCacheControls(state: PlayerUiState, onEnabled: (Boolean) -> Unit, onClear: () -> Unit) {
    var confirm by remember { mutableStateOf(false) }
    val enabled = !state.isSeparatingStems && !state.cacheBusy
    val mib = state.stemCacheBytes.coerceAtLeast(0) / 1048576
    val size = if (state.stemCacheBytes < 0) "…" else "$mib МиБ"
    Column(Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp)).background(SurfaceElevated)
        .padding(horizontal = 12.dp, vertical = 6.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text("Кэш стемов", fontSize = 14.sp, color = TextPrimary, fontWeight = FontWeight.SemiBold)
                Text("$size · лимит 1 ГиБ", fontSize = 11.sp, color = TextSecondary)
            }
            IconButton(onClick = { confirm = true }, enabled = enabled && state.stemCacheBytes > 0) {
                Icon(Icons.Rounded.DeleteOutline, contentDescription = "Очистить кэш стемов")
            }
            Switch(checked = state.useStemCache, onCheckedChange = onEnabled, enabled = enabled,
                colors = SwitchDefaults.colors(checkedTrackColor = AccentMint))
        }
        if (!state.useStemCache || mib >= 1024) {
            Text(if (!state.useStemCache) "Новый расчёт без чтения и записи кэша."
                else "Лимит достигнут. Старые стемы доступны, новые не сохраняются.",
                fontSize = 11.sp, color = TextSecondary)
        }
    }
    if (confirm) {
        AlertDialog(
            onDismissRequest = { confirm = false },
            title = { Text("Очистить кэш стемов?") },
            text = { Text("Будут удалены разделённые дорожки ($size). Исходная музыка и модель останутся.") },
            confirmButton = { TextButton(enabled = enabled, onClick = { confirm = false; onClear() }) {
                Text("Очистить", color = DangerRed)
            } },
            dismissButton = { TextButton(onClick = { confirm = false }) { Text("Отмена") } }
        )
    }
}

@Composable
private fun CustomAiControls(state: PlayerUiState, onChange: (Int, Int) -> Unit) {
    val enabled = !state.isSeparatingStems
    val percent = state.customOverlap
    val workers = state.customThreads
    Column(
        Modifier.fillMaxWidth().clip(RoundedCornerShape(14.dp))
            .background(SurfaceElevated).padding(14.dp)
    ) {
        Text("Перекрытие от $percent%", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Slider(
            value = percent.toFloat(), enabled = enabled, valueRange = 5f..40f, steps = 6,
            onValueChange = { onChange(it.roundToInt(), workers) },
            colors = SliderDefaults.colors(thumbColor = AccentViolet, activeTrackColor = AccentViolet)
        )
        Text("Меньше — быстрее. Больше — плавнее переходы между фрагментами.",
            color = TextSecondary, fontSize = 12.sp)
        Spacer(Modifier.height(12.dp))
        Text("Потоки процессора · $workers", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        if (aiThreadLimit > 1) {
            Slider(
                value = workers.toFloat(), enabled = enabled, valueRange = 1f..aiThreadLimit.toFloat(),
                steps = aiThreadLimit - 2, onValueChange = { onChange(percent, it.roundToInt()) },
                colors = SliderDefaults.colors(thumbColor = AccentViolet, activeTrackColor = AccentViolet)
            )
            Text("Если телефон греется или звук прерывается, уменьшите число потоков.",
                color = TextSecondary, fontSize = 12.sp)
        }
        if (state.durationMs > 0) {
            val plan = AiWindowPlan(state.durationMs * 44100L / 1000L, percent)
            Spacer(Modifier.height(8.dp))
            Text("Фрагментов без кэша ≈ ${plan.count}", color = AccentCyan, fontSize = 12.sp)
        }
    }
}

@Composable
private fun StemsSheetContent(
    state: PlayerUiState,
    onSelectQuality: (StemQualityUi) -> Unit,
    onCustomAi: (Int, Int) -> Unit,
    onCacheEnabled: (Boolean) -> Unit,
    onClearCache: () -> Unit,
    onDownloadModel: () -> Unit,
    onDeleteModel: () -> Unit,
    onSeparateCurrentTrack: () -> Unit,
    onToggleStemMode: (Boolean) -> Unit,
    onApplyPreset: (StemPresetUi) -> Unit,
    onGainChange: (Int, Float) -> Unit,
    onToggleMute: (Int) -> Unit,
    onToggleSolo: (Int) -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .verticalScroll(rememberScrollState())
            .padding(horizontal = 18.dp)
            .padding(bottom = 26.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text("Разбивка на инструменты", color = TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
            if (state.stemsReady && !state.isLoading) {
                Switch(
                    checked = state.isStemModeActive,
                    onCheckedChange = onToggleStemMode,
                    colors = SwitchDefaults.colors(checkedTrackColor = AccentViolet)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // HTDemucs v4 AI Model Card
        Surface(
            shape = RoundedCornerShape(14.dp),
            color = if (state.isAiModelDownloaded) AccentMint.copy(alpha = 0.12f) else SurfaceElevated,
            modifier = Modifier
                .fillMaxWidth()
                .border(
                    1.dp,
                    if (state.isAiModelDownloaded) AccentMint.copy(alpha = 0.35f) else AccentViolet.copy(alpha = 0.35f),
                    RoundedCornerShape(14.dp)
                )
        ) {
            Column(modifier = Modifier.padding(12.dp)) {
                Row(
                    modifier = Modifier.fillMaxWidth(),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.SpaceBetween
                ) {
                    Row(verticalAlignment = Alignment.CenterVertically, modifier = Modifier.weight(1f)) {
                        Icon(
                            imageVector = if (state.isAiModelDownloaded) Icons.Rounded.CheckCircle else Icons.Rounded.AutoAwesome,
                            contentDescription = null,
                            tint = if (state.isAiModelDownloaded) AccentMint else AccentViolet,
                            modifier = Modifier.size(20.dp)
                        )
                        Spacer(modifier = Modifier.width(8.dp))
                        Column {
                            Text(
                                text = "Meta HTDemucs v4 (AI)",
                                color = TextPrimary,
                                fontSize = 13.sp,
                                fontWeight = FontWeight.Bold
                            )
                            Text(
                                text = when {
                                    state.isDownloadingModel -> "Загрузка: ${state.modelDownloadLabel}"
                                    state.isAiModelDownloaded -> "Скачана · студийное разделение локально"
                                    else -> "Нужна 1 раз для AI-режима (166 МБ)"
                                },
                                color = TextSecondary,
                                fontSize = 11.sp
                            )
                        }
                    }
                    if (state.isAiModelDownloaded && !state.isDownloadingModel) {
                        IconButton(onClick = onDeleteModel, enabled = !state.isSeparatingStems, modifier = Modifier.size(32.dp)) {
                            Icon(Icons.Rounded.DeleteOutline, contentDescription = "Удалить модель", tint = TextSecondary, modifier = Modifier.size(18.dp))
                        }
                    } else if (!state.isDownloadingModel) {
                        Button(
                            onClick = onDownloadModel,
                            colors = ButtonDefaults.buttonColors(containerColor = AccentViolet, contentColor = TextPrimary),
                            shape = RoundedCornerShape(50),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 6.dp)
                        ) {
                            Icon(Icons.Rounded.Download, contentDescription = null, modifier = Modifier.size(15.dp))
                            Spacer(modifier = Modifier.width(4.dp))
                            Text("Скачать", fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                        }
                    }
                }
                if (state.isDownloadingModel) {
                    Spacer(modifier = Modifier.height(8.dp))
                    LinearProgressIndicator(
                        progress = { state.modelDownloadProgress.coerceIn(0f, 1f) },
                        color = AccentViolet,
                        trackColor = Color.White.copy(alpha = 0.1f),
                        modifier = Modifier.fillMaxWidth().height(5.dp).clip(RoundedCornerShape(4.dp))
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        StemQualityUi.entries.chunked(2).forEach { pair ->
            Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                pair.forEach { tier ->
                    val selected = state.selectedStemQuality == tier
                    val shape = RoundedCornerShape(12.dp)
                    Surface(
                        shape = shape,
                        color = if (selected) AccentViolet.copy(alpha = 0.25f) else SurfaceElevated,
                        modifier = Modifier.weight(1f)
                            .border(1.dp, if (selected) AccentViolet else Color.Transparent, shape)
                            .clickable(enabled = !state.isSeparatingStems) { onSelectQuality(tier) }
                    ) {
                        Column(Modifier.padding(horizontal = 10.dp, vertical = 8.dp)) {
                            Text(tier.title, color = TextPrimary, fontSize = 13.sp, fontWeight = FontWeight.Bold)
                            Text(tier.subtitle, color = TextSecondary, fontSize = 11.sp)
                        }
                    }
                }
            }
            Spacer(Modifier.height(8.dp))
        }

        if (state.selectedStemQuality == StemQualityUi.AI_CUSTOM) {
            CustomAiControls(state, onCustomAi)
            Spacer(Modifier.height(8.dp))
        }

        if (state.isSeparatingStems) {
            LinearProgressIndicator(
                progress = { state.separationProgress.coerceIn(0f, 1f) },
                color = AccentViolet,
                trackColor = SurfaceElevated,
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "${state.separationStage} · ${(state.separationProgress * 100).roundToInt()}%",
                color = AccentCyan,
                fontSize = 12.sp
            )
        } else {
            Button(
                onClick = onSeparateCurrentTrack,
                enabled = state.currentTrack != null && !state.cacheBusy && !state.isLoading && !state.isDownloadingModel,
                colors = ButtonDefaults.buttonColors(containerColor = AccentViolet, contentColor = TextPrimary),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = "Разбить трек · ${state.selectedStemQuality.title}",
                    fontWeight = FontWeight.SemiBold
                )
            }
            if (state.separationStage.isNotBlank()) {
                Text(
                    text = state.separationStage,
                    color = AccentCyan,
                    fontSize = 11.sp,
                    modifier = Modifier.padding(top = 4.dp)
                )
            }
        }

        Spacer(modifier = Modifier.height(12.dp))

        StemCacheControls(state, onCacheEnabled, onClearCache)
        Spacer(Modifier.height(12.dp))

        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(6.dp)
        ) {
            StemPresetUi.entries.forEach { preset ->
                val selected = state.activePreset == preset
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (selected) AccentMint else SurfaceElevated,
                    modifier = Modifier
                        .weight(1f)
                        .clip(RoundedCornerShape(50))
                        .clickable { onApplyPreset(preset) }
                ) {
                    Text(
                        text = preset.label,
                        color = if (selected) Color(0xFF04120A) else TextSecondary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.SemiBold,
                        textAlign = TextAlign.Center,
                        maxLines = 1,
                        modifier = Modifier.padding(vertical = 9.dp, horizontal = 4.dp)
                    )
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        state.stems.forEach { stem ->
            Row(
                modifier = Modifier.fillMaxWidth().padding(vertical = 2.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stem.label,
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.width(92.dp)
                )
                SlimSpotifySlider(
                    value = stem.gain,
                    onValueChange = { onGainChange(stem.index, it) },
                    valueRange = 0f..1.5f,
                    activeColor = AccentCyan,
                    thumbColor = TextPrimary,
                    inactiveColor = SurfaceElevated,
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${(stem.gain * 100).roundToInt()}%",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    modifier = Modifier.width(36.dp)
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (stem.muted) DangerRed else SurfaceElevated,
                    modifier = Modifier.clickable { onToggleMute(stem.index) }
                ) {
                    Text("M", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
                }
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (stem.solo) AccentMint else SurfaceElevated,
                    modifier = Modifier.clickable { onToggleSolo(stem.index) }
                ) {
                    Text("S", color = if (stem.solo) Color(0xFF04120A) else TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.Bold, modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp))
                }
            }
        }
    }
}

@Composable
private fun SpeedSheetContent(
    speed: Float,
    preservePitch: Boolean,
    onSpeedChange: (Float) -> Unit,
    onTogglePreservePitch: () -> Unit
) {
    val presets = listOf(0.5f, 0.75f, 0.85f, 1.0f, 1.25f, 1.5f, 2.0f)

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 28.dp)
    ) {
        Text("Скорость воспроизведения", color = TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
        Spacer(modifier = Modifier.height(6.dp))
        Text(String.format(Locale.US, "Текущая: %.2fx", speed), color = AccentCyan, fontSize = 14.sp, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(10.dp))

        SlimSpotifySlider(
            value = speed,
            onValueChange = { onSpeedChange((it * 20f).roundToInt() / 20f) },
            valueRange = 0.5f..2.0f,
            activeColor = AccentMint,
            thumbColor = TextPrimary,
            inactiveColor = SurfaceElevated,
            modifier = Modifier.fillMaxWidth()
        )

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(presets) { p ->
                val selected = kotlin.math.abs(speed - p) < 0.02f
                FilterChip(
                    selected = selected,
                    onClick = { onSpeedChange(p) },
                    label = { Text("${p}x", fontWeight = FontWeight.SemiBold) },
                    shape = RoundedCornerShape(50),
                    colors = FilterChipDefaults.filterChipColors(
                        containerColor = SurfaceElevated,
                        labelColor = TextSecondary,
                        selectedContainerColor = AccentMint,
                        selectedLabelColor = Color(0xFF04120A)
                    ),
                    border = null
                )
            }
        }

        Spacer(modifier = Modifier.height(16.dp))

        Row(
            modifier = Modifier
                .fillMaxWidth()
                .clip(RoundedCornerShape(14.dp))
                .background(SurfaceElevated)
                .clickable { onTogglePreservePitch() }
                .padding(horizontal = 14.dp, vertical = 12.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Сохранять тональность (Pitch Lock)", color = TextPrimary, fontSize = 14.sp, fontWeight = FontWeight.Medium)
                Text(
                    text = if (preservePitch) "Голос не искажается при смене темпа" else "Режим Slowed / Nightcore (меняет питч)",
                    color = TextSecondary,
                    fontSize = 11.sp
                )
            }
            Switch(
                checked = preservePitch,
                onCheckedChange = { onTogglePreservePitch() },
                colors = SwitchDefaults.colors(checkedTrackColor = AccentMint)
            )
        }
    }
}

@Composable
private fun LyricsSheetContent(
    state: PlayerUiState,
    positionMsFlow: StateFlow<Long>,
    onRetryFetch: () -> Unit,
    onSeekToMs: (Long) -> Unit
) {
    val lyrics = state.lyrics
    val posMs by positionMsFlow.collectAsState()
    val listState = rememberLazyListState()

    val activeIndex by remember(lyrics.lines, positionMsFlow) {
        derivedStateOf {
            val lines = lyrics.lines
            if (lines.isEmpty() || lines.first().timeMs < 0L) return@derivedStateOf -1
            val now = posMs
            // Upper bound also handles multiple lines with the same timestamp.
            var low = 0
            var high = lines.size
            while (low < high) {
                val mid = (low + high) ushr 1
                if (lines[mid].timeMs <= now) low = mid + 1 else high = mid
            }
            low - 1
        }
    }

    LaunchedEffect(activeIndex) {
        if (activeIndex >= 0) {
            listState.animateScrollToItem((activeIndex - 2).coerceAtLeast(0))
        }
    }

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .heightIn(min = 320.dp, max = 560.dp)
            .padding(horizontal = 20.dp)
            .padding(bottom = 24.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column(modifier = Modifier.weight(1f)) {
                Text("Текст песни", color = TextPrimary, fontSize = 19.sp, fontWeight = FontWeight.Bold)
                if (lyrics.sourceLabel.isNotEmpty()) {
                    Text(lyrics.sourceLabel, color = AccentMint, fontSize = 11.sp)
                }
            }
            OutlinedButton(onClick = onRetryFetch, shape = RoundedCornerShape(50)) {
                Text("Обновить", color = TextPrimary, fontSize = 12.sp)
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        when {
            lyrics.isLoading -> {
                Box(modifier = Modifier.fillMaxWidth().weight(1f), contentAlignment = Alignment.Center) {
                    CircularProgressIndicator(color = AccentMint)
                }
            }
            lyrics.lines.isEmpty() -> {
                Column(
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.Center,
                    horizontalAlignment = Alignment.CenterHorizontally
                ) {
                    Text(lyrics.error ?: "Текст пока не загружен", color = TextSecondary, fontSize = 14.sp)
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Поддерживаются локальные .lrc и автопоиск LRCLIB.",
                        color = TextSecondary.copy(alpha = 0.7f),
                        fontSize = 12.sp
                    )
                }
            }
            else -> {
                LazyColumn(
                    state = listState,
                    modifier = Modifier.fillMaxWidth().weight(1f),
                    verticalArrangement = Arrangement.spacedBy(12.dp)
                ) {
                    itemsIndexed(lyrics.lines) { idx, line ->
                        val isCurrent = idx == activeIndex
                        Text(
                            text = line.text,
                            color = when {
                                isCurrent -> TextPrimary
                                activeIndex >= 0 && idx < activeIndex -> TextSecondary.copy(alpha = 0.45f)
                                else -> TextSecondary.copy(alpha = 0.72f)
                            },
                            fontSize = if (isCurrent) 22.sp else 17.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            lineHeight = 28.sp,
                            modifier = Modifier
                                .fillMaxWidth()
                                .clip(RoundedCornerShape(8.dp))
                                .clickable(enabled = line.timeMs >= 0L) { onSeekToMs(line.timeMs) }
                                .padding(vertical = 2.dp)
                        )
                    }
                }
            }
        }
    }
}

@Composable
internal fun rememberArtwork(context: android.content.Context, track: LocalTrack, size: Int,
                             keepUntilLoaded: Boolean = false): ArtworkData? {
    var artwork by remember(if (keepUntilLoaded) null else track.contentUri, size) {
        mutableStateOf(AlbumArtLoader.getCached(track, size))
    }
    LaunchedEffect(track.contentUri, size) {
        artwork = AlbumArtLoader.load(context, track, size)
    }
    return artwork
}

@Composable
internal fun TrackArtwork(
    track: LocalTrack,
    modifier: Modifier = Modifier,
    targetPx: Int = 256,
    fallbackIcon: ImageVector = Icons.Rounded.MusicNote,
    fallbackTint: Color = TextSecondary,
    iconSize: Dp = 22.dp,
    fallbackBrush: Brush = Brush.linearGradient(listOf(SurfaceCard, SurfaceElevated))
) {
    val context = LocalContext.current
    val artworkData = rememberArtwork(context, track, targetPx)
    val bmp = artworkData?.bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = track.title,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else {
        Box(modifier = modifier.background(fallbackBrush), contentAlignment = Alignment.Center) {
            Icon(imageVector = fallbackIcon, contentDescription = null, tint = fallbackTint, modifier = Modifier.size(iconSize))
        }
    }
}

@OptIn(ExperimentalMaterial3Api::class)
@Composable
private fun SlimSpotifySlider(
    value: Float,
    onValueChange: (Float) -> Unit,
    modifier: Modifier = Modifier,
    valueRange: ClosedFloatingPointRange<Float> = 0f..1f,
    onValueChangeFinished: (() -> Unit)? = null,
    activeColor: Color = AccentMint,
    thumbColor: Color = TextPrimary,
    inactiveColor: Color = Color.White.copy(alpha = 0.14f)
) {
    Slider(
        value = value,
        onValueChange = onValueChange,
        valueRange = valueRange,
        onValueChangeFinished = onValueChangeFinished,
        modifier = modifier,
        colors = SliderDefaults.colors(
            thumbColor = thumbColor,
            activeTrackColor = activeColor,
            inactiveTrackColor = inactiveColor
        ),
        thumb = {
            Box(
                modifier = Modifier
                    .size(14.dp)
                    .clip(CircleShape)
                    .background(thumbColor)
            )
        },
        track = { sliderState ->
            val range = (sliderState.valueRange.endInclusive - sliderState.valueRange.start).coerceAtLeast(1e-6f)
            val fraction = ((sliderState.value - sliderState.valueRange.start) / range).coerceIn(0f, 1f)
            Box(
                modifier = Modifier
                    .fillMaxWidth()
                    .height(4.dp)
                    .clip(RoundedCornerShape(50))
                    .background(inactiveColor)
            ) {
                Box(
                    modifier = Modifier
                        .fillMaxWidth(fraction)
                        .fillMaxHeight()
                        .clip(RoundedCornerShape(50))
                        .background(activeColor)
                )
            }
        }
    )
}

private fun formatKhzCompact(hz: Int): String {
    val khz = hz / 1000.0
    val raw = String.format(Locale.US, "%.1f", khz)
    return if (raw.endsWith(".0")) raw.dropLast(2) else raw
}

private fun resamplerLabel(state: PlayerUiState) = when {
    state.isStemModeActive -> "Стемы"
    state.sourceSampleRate <= 0 -> "PCM"
    state.sourceSampleRate == state.outputSampleRate -> "Без ресэмплинга в ядре"
    state.hasSoxBackend -> if (state.loadedWithVhq) "SoX VHQ" else "SoX HQ"
    else -> "Cubic"
}

private fun buildEngineBadge(state: PlayerUiState): String {
    val sox = resamplerLabel(state)
    val simd = if (state.hasNeonSimd) " · NEON" else ""
    return "$sox · ${state.outputDeviceName}$simd"
}

private fun buildSignalPathText(state: PlayerUiState, track: LocalTrack): String {
    val outKhz = "${formatKhzCompact(state.outputSampleRate)}kHz"
    val ratePart = if (state.sourceSampleRate > 0 && state.sourceSampleRate != state.outputSampleRate) {
        "${formatKhzCompact(state.sourceSampleRate)}→$outKhz"
    } else {
        outKhz
    }
    val sox = resamplerLabel(state)
    return "${track.formatTag} · $ratePart · $sox · ${state.outputDeviceName}"
}

@Preview(showBackground = true, backgroundColor = 0xFF0A0C10, widthDp = 412, heightDp = 915)
@Composable
fun OverdoseNowPlayingPreview() {
    OverdoseTheme {
        val sampleTrack = LocalTrack(
            id = 1L,
            title = "Midnight City (Lossless)",
            artist = "M83",
            album = "Hurry Up, We're Dreaming",
            formatTag = "FLAC",
            durationMs = 243000L,
            contentUri = Uri.EMPTY
        )
        NowPlayingScreen(
            onArtist = {},
            onShuffle = {},
            readSpectrum = {},
            state = PlayerUiState(
                currentTrack = sampleTrack,
                isPlaying = true,
                durationMs = 243000L,
                sourceSampleRate = 44100,
                outputSampleRate = 48000,
                hasSoxBackend = true,
                hasNeonSimd = true,
                outputDeviceName = "Oboe AAudio"
            ),
            positionMsFlow = remember { MutableStateFlow(82000L) },
            onCollapse = {},
            onTogglePlayPause = {},
            onPrevious = {},
            onNext = {},
            onSeekCommit = {},
            onOpenSignalPath = {},
            onOpenStems = {},
            onOpenSpeed = {},
            onOpenLyrics = {}
        )
    }
}
