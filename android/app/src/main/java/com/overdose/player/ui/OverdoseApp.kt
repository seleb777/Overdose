package com.overdose.player.ui

import android.net.Uri
import androidx.compose.animation.animateColorAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Image
import androidx.compose.foundation.background
import androidx.compose.foundation.border
import androidx.compose.foundation.clickable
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
import androidx.compose.material.icons.rounded.AutoAwesome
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
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.produceState
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.tooling.preview.Preview
import androidx.compose.ui.unit.Dp
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.AlbumArtLoader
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
    var showStemsSheet by remember { mutableStateOf(false) }
    var showSpeedSheet by remember { mutableStateOf(false) }
    var showLyricsSheet by remember { mutableStateOf(false) }

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(ObsidianBg)
    ) {
        if (showNowPlaying && state.currentTrack != null) {
            NowPlayingScreen(
                state = state,
                onCollapse = { showNowPlaying = false },
                onTogglePlayPause = { viewModel.togglePlayPause() },
                onPrevious = { viewModel.playPrevious() },
                onNext = { viewModel.playNext() },
                onSeekCommit = { viewModel.seekToFraction(it) },
                onToggleExclusive = { viewModel.toggleExclusiveMode() },
                onOpenStems = { showStemsSheet = true },
                onOpenSpeed = { showSpeedSheet = true },
                onOpenLyrics = {
                    showLyricsSheet = true
                    if (state.lyrics.lines.isEmpty() && !state.lyrics.isLoading) {
                        viewModel.fetchLyricsForCurrentTrack()
                    }
                }
            )
        } else {
            LibraryScreen(
                state = state,
                filteredTracks = viewModel.filteredTracks(),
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
                onOpenStems = { showStemsSheet = true }
            )
        }

        if (showStemsSheet) {
            ModalBottomSheet(
                onDismissRequest = { showStemsSheet = false },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                containerColor = SurfaceCard,
                contentColor = TextPrimary
            ) {
                StemsSheetContent(
                    state = state,
                    onSelectQuality = { viewModel.selectStemQuality(it) },
                    onSeparateCurrentTrack = { viewModel.separateCurrentTrack() },
                    onToggleStemMode = { viewModel.toggleStemMode(it) },
                    onApplyPreset = { viewModel.applyStemPreset(it) },
                    onGainChange = { idx, g -> viewModel.setStemGain(idx, g) },
                    onToggleMute = { viewModel.toggleStemMute(it) },
                    onToggleSolo = { viewModel.toggleStemSolo(it) },
                    onRunDemoStems = {
                        viewModel.startDemoStemMixer()
                        showNowPlaying = true
                    }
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
                    onRetryFetch = { viewModel.fetchLyricsForCurrentTrack() },
                    onSeekToMs = { viewModel.seekToMs(it) }
                )
            }
        }
    }
}

@Composable
private fun LibraryScreen(
    state: PlayerUiState,
    filteredTracks: List<LocalTrack>,
    onSearchChange: (String) -> Unit,
    onFormatSelect: (String) -> Unit,
    onTrackClick: (LocalTrack) -> Unit,
    onPickAudioFile: () -> Unit,
    onRequestPermission: () -> Unit,
    onOpenNowPlaying: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onOpenStems: () -> Unit
) {
    val formats = listOf("Все", "FLAC", "MP3", "WAV", "OGG")

    Column(
        modifier = Modifier
            .fillMaxSize()
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp, vertical = 16.dp),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Column {
                Text(
                    text = "Overdose",
                    color = TextPrimary,
                    fontSize = 26.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = (-0.5).sp
                )
                Text(
                    text = buildEngineBadge(state),
                    color = AccentCyan,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium
                )
            }
            Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                Surface(
                    shape = CircleShape,
                    color = SurfaceElevated,
                    modifier = Modifier.clickable { onOpenStems() }
                ) {
                    Icon(
                        imageVector = Icons.Rounded.Tune,
                        contentDescription = "Stems",
                        tint = AccentViolet,
                        modifier = Modifier.padding(10.dp).size(20.dp)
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
                        modifier = Modifier.padding(10.dp).size(20.dp)
                    )
                }
            }
        }

        OutlinedTextField(
            value = state.searchQuery,
            onValueChange = onSearchChange,
            placeholder = { Text("Поиск по трекам и артистам", color = TextSecondary, fontSize = 14.sp) },
            leadingIcon = { Icon(Icons.Rounded.Search, contentDescription = null, tint = TextSecondary) },
            singleLine = true,
            shape = RoundedCornerShape(14.dp),
            colors = OutlinedTextFieldDefaults.colors(
                focusedContainerColor = SurfaceCard,
                unfocusedContainerColor = SurfaceCard,
                focusedBorderColor = AccentMint.copy(alpha = 0.6f),
                unfocusedBorderColor = Color.Transparent,
                focusedTextColor = TextPrimary,
                unfocusedTextColor = TextPrimary
            ),
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 20.dp)
        )

        Spacer(modifier = Modifier.height(12.dp))

        LazyRow(
            contentPadding = PaddingValues(horizontal = 20.dp),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            items(formats) { fmt ->
                val selected = state.selectedFormatFilter == fmt
                FilterChip(
                    selected = selected,
                    onClick = { onFormatSelect(fmt) },
                    label = { Text(fmt, fontWeight = if (selected) FontWeight.SemiBold else FontWeight.Normal) },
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
                modifier = Modifier.padding(horizontal = 20.dp, vertical = 6.dp)
            )
        }

        Box(modifier = Modifier.weight(1f).fillMaxWidth()) {
            if (filteredTracks.isEmpty()) {
                Column(
                    modifier = Modifier
                        .fillMaxSize()
                        .padding(32.dp),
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
                        text = "FLAC, MP3, WAV, OGG · SoX VHQ · Oboe AAudio · Разбивка на стемы и тексты песен.",
                        color = TextSecondary,
                        fontSize = 13.sp
                    )
                    Spacer(modifier = Modifier.height(18.dp))
                    Row(horizontalArrangement = Arrangement.spacedBy(10.dp)) {
                        if (!state.permissionGranted) {
                            Button(
                                onClick = onRequestPermission,
                                colors = ButtonDefaults.buttonColors(containerColor = AccentMint, contentColor = Color(0xFF04120A)),
                                shape = RoundedCornerShape(50)
                            ) {
                                Text("Сканировать телефон", fontWeight = FontWeight.SemiBold)
                            }
                        }
                        OutlinedButton(
                            onClick = onPickAudioFile,
                            shape = RoundedCornerShape(50)
                        ) {
                            Text("Выбрать файл", color = TextPrimary)
                        }
                    }
                }
            } else {
                LazyColumn(
                    contentPadding = PaddingValues(horizontal = 16.dp, vertical = 8.dp),
                    verticalArrangement = Arrangement.spacedBy(4.dp)
                ) {
                    items(filteredTracks, key = { it.id }) { track ->
                        val isActive = state.currentTrack?.id == track.id
                        TrackRow(track = track, isActive = isActive, onClick = { onTrackClick(track) })
                    }
                }
            }
        }

        if (state.currentTrack != null) {
            MiniPlayerBar(
                state = state,
                onClick = onOpenNowPlaying,
                onTogglePlayPause = onTogglePlayPause
            )
        }
    }
}

@Composable
private fun TrackRow(track: LocalTrack, isActive: Boolean, onClick: () -> Unit) {
    Row(
        modifier = Modifier
            .fillMaxWidth()
            .clip(RoundedCornerShape(12.dp))
            .background(if (isActive) SurfaceElevated else Color.Transparent)
            .clickable(onClick = onClick)
            .padding(horizontal = 10.dp, vertical = 10.dp),
        verticalAlignment = Alignment.CenterVertically
    ) {
        Box(
            modifier = Modifier
                .size(48.dp)
                .clip(RoundedCornerShape(10.dp)),
            contentAlignment = Alignment.Center
        ) {
            TrackArtwork(
                track = track,
                modifier = Modifier.fillMaxSize(),
                targetPx = 192,
                fallbackIcon = if (isActive) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote,
                fallbackTint = if (isActive) AccentMint else TextSecondary,
                iconSize = 22.dp,
                fallbackBrush = Brush.linearGradient(
                    if (isActive) listOf(AccentMint.copy(alpha = 0.35f), AccentCyan.copy(alpha = 0.25f))
                    else listOf(SurfaceCard, SurfaceElevated)
                )
            )
        }
        Spacer(modifier = Modifier.width(12.dp))
        Column(modifier = Modifier.weight(1f)) {
            Text(
                text = track.title,
                color = if (isActive) AccentMint else TextPrimary,
                fontSize = 15.sp,
                fontWeight = FontWeight.Medium,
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
private fun MiniPlayerBar(
    state: PlayerUiState,
    onClick: () -> Unit,
    onTogglePlayPause: () -> Unit
) {
    val track = state.currentTrack ?: return
    val progress = if (state.durationMs > 0L) {
        (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 12.dp, vertical = 10.dp)
            .clip(RoundedCornerShape(16.dp))
            .background(SurfaceElevated)
            .border(1.dp, Color.White.copy(alpha = 0.06f), RoundedCornerShape(16.dp))
            .clickable(onClick = onClick)
    ) {
        Row(
            modifier = Modifier
                .fillMaxWidth()
                .padding(horizontal = 12.dp, vertical = 10.dp),
            verticalAlignment = Alignment.CenterVertically
        ) {
            Box(
                modifier = Modifier
                    .size(40.dp)
                    .clip(RoundedCornerShape(10.dp)),
                contentAlignment = Alignment.Center
            ) {
                TrackArtwork(
                    track = track,
                    modifier = Modifier.fillMaxSize(),
                    targetPx = 160,
                    fallbackIcon = Icons.Rounded.Album,
                    fallbackTint = TextPrimary,
                    iconSize = 22.dp,
                    fallbackBrush = Brush.linearGradient(listOf(AccentMint.copy(alpha = 0.3f), AccentCyan.copy(alpha = 0.3f)))
                )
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
                    color = TextSecondary,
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
        }
        LinearProgressIndicator(
            progress = { progress },
            color = AccentMint,
            trackColor = Color.White.copy(alpha = 0.08f),
            modifier = Modifier.fillMaxWidth().height(2.5.dp)
        )
    }
}

@Composable
private fun NowPlayingScreen(
    state: PlayerUiState,
    onCollapse: () -> Unit,
    onTogglePlayPause: () -> Unit,
    onPrevious: () -> Unit,
    onNext: () -> Unit,
    onSeekCommit: (Float) -> Unit,
    onToggleExclusive: () -> Unit,
    onOpenStems: () -> Unit,
    onOpenSpeed: () -> Unit,
    onOpenLyrics: () -> Unit
) {
    val track = state.currentTrack ?: return
    val liveProgress = if (state.durationMs > 0L) {
        (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    // Smooth seek without spamming C++ seekFrame during drag (zero crackles!)
    var isDragging by remember { mutableStateOf(false) }
    var dragProgress by remember { mutableFloatStateOf(liveProgress) }
    val displayProgress = if (isDragging) dragProgress else liveProgress
    val displayPosMs = if (isDragging) (dragProgress * state.durationMs).toLong() else state.positionMs

    val context = LocalContext.current
    val artworkData by produceState<ArtworkData?>(initialValue = AlbumArtLoader.getCached(track.id), key1 = track.id) {
        value = AlbumArtLoader.load(context, track, targetPx = 768)
    }
    val topAmbient by animateColorAsState(
        targetValue = artworkData?.ambientColor ?: Color(0xFF13222B),
        animationSpec = tween(durationMillis = 450),
        label = "ambientGlow"
    )

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(topAmbient, ObsidianBg, Color(0xFF07090D))
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 10.dp),
            horizontalAlignment = Alignment.CenterHorizontally
        ) {
            Row(
                modifier = Modifier.fillMaxWidth(),
                verticalAlignment = Alignment.CenterVertically,
                horizontalArrangement = Arrangement.SpaceBetween
            ) {
                IconButton(onClick = onCollapse) {
                    Icon(Icons.Rounded.KeyboardArrowDown, contentDescription = "Назад", tint = TextPrimary, modifier = Modifier.size(30.dp))
                }
                Column(horizontalAlignment = Alignment.CenterHorizontally) {
                    Text("СЕЙЧАС ИГРАЕТ", color = TextSecondary, fontSize = 10.sp, letterSpacing = 1.5.sp)
                    Text(
                        text = if (state.isStemModeActive) "4-STEMS · ${state.selectedStemQuality.title.uppercase()}" else "OVERDOSE ENGINE",
                        color = if (state.isStemModeActive) AccentViolet else AccentMint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                Surface(
                    shape = RoundedCornerShape(50),
                    color = if (state.exclusiveMode) AccentCyan.copy(alpha = 0.18f) else SurfaceElevated,
                    modifier = Modifier.clickable { onToggleExclusive() }
                ) {
                    Text(
                        text = if (state.exclusiveMode) "EXCL" else "SHRD",
                        color = if (state.exclusiveMode) AccentCyan else TextSecondary,
                        fontSize = 10.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 10.dp, vertical = 6.dp)
                    )
                }
            }

            Spacer(modifier = Modifier.height(16.dp))

            Box(
                modifier = Modifier
                    .fillMaxWidth(0.84f)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                val bmp = artworkData?.bitmap
                if (bmp != null) {
                    Image(
                        bitmap = bmp.asImageBitmap(),
                        contentDescription = track.title,
                        contentScale = ContentScale.Crop,
                        modifier = Modifier.fillMaxSize()
                    )
                } else {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(
                                Brush.linearGradient(
                                    colors = listOf(Color(0xFF1A2935), Color(0xFF121822), Color(0xFF1B152B))
                                )
                            ),
                        contentAlignment = Alignment.Center
                    ) {
                        Icon(
                            imageVector = Icons.Rounded.Album,
                            contentDescription = null,
                            tint = AccentCyan.copy(alpha = 0.55f),
                            modifier = Modifier.size(106.dp)
                        )
                    }
                }
                if (state.isLoading) {
                    Box(
                        modifier = Modifier
                            .fillMaxSize()
                            .background(Color.Black.copy(alpha = 0.45f)),
                        contentAlignment = Alignment.Center
                    ) {
                        CircularProgressIndicator(color = AccentMint)
                    }
                }
            }

            Spacer(modifier = Modifier.height(22.dp))

            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = track.title,
                    color = TextPrimary,
                    fontSize = 22.sp,
                    fontWeight = FontWeight.Bold,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
                Spacer(modifier = Modifier.height(4.dp))
                Text(
                    text = track.artist,
                    color = TextSecondary,
                    fontSize = 15.sp,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }

            Spacer(modifier = Modifier.height(12.dp))

            Surface(
                shape = RoundedCornerShape(50),
                color = SurfaceElevated,
                modifier = Modifier.fillMaxWidth()
            ) {
                Row(
                    modifier = Modifier.padding(horizontal = 14.dp, vertical = 8.dp),
                    verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.Center
                ) {
                    Icon(Icons.Rounded.GraphicEq, contentDescription = null, tint = AccentMint, modifier = Modifier.size(15.dp))
                    Spacer(modifier = Modifier.width(6.dp))
                    Text(
                        text = buildSignalPathText(state, track),
                        color = TextPrimary,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Medium,
                        maxLines = 1,
                        overflow = TextOverflow.Ellipsis
                    )
                }
            }

            Spacer(modifier = Modifier.height(14.dp))

            SlimSpotifySlider(
                value = displayProgress,
                onValueChange = {
                    isDragging = true
                    dragProgress = it
                },
                onValueChangeFinished = {
                    onSeekCommit(dragProgress)
                    isDragging = false
                },
                activeColor = AccentMint,
                thumbColor = TextPrimary,
                inactiveColor = Color.White.copy(alpha = 0.14f),
                modifier = Modifier.fillMaxWidth()
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatTimeMs(displayPosMs), color = TextSecondary, fontSize = 12.sp)
                Text(formatTimeMs(state.durationMs), color = TextSecondary, fontSize = 12.sp)
            }

            Spacer(modifier = Modifier.height(10.dp))

            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.SpaceEvenly,
                verticalAlignment = Alignment.CenterVertically
            ) {
                IconButton(onClick = onPrevious, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.Rounded.SkipPrevious, contentDescription = "Предыдущий", tint = TextPrimary, modifier = Modifier.size(34.dp))
                }
                Box(
                    modifier = Modifier
                        .size(70.dp)
                        .clip(CircleShape)
                        .background(TextPrimary)
                        .clickable { onTogglePlayPause() },
                    contentAlignment = Alignment.Center
                ) {
                    Icon(
                        imageVector = if (state.isPlaying) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                        contentDescription = "Play/Pause",
                        tint = ObsidianBg,
                        modifier = Modifier.size(36.dp)
                    )
                }
                IconButton(onClick = onNext, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Следующий", tint = TextPrimary, modifier = Modifier.size(34.dp))
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // 3 compact bottom pills: Speed | Lyrics | Stems
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (state.playbackSpeed != 1.0f) AccentCyan.copy(alpha = 0.20f) else SurfaceCard,
                    modifier = Modifier.weight(1f).clickable { onOpenSpeed() }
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
                    shape = RoundedCornerShape(14.dp),
                    color = if (state.lyrics.lines.isNotEmpty()) AccentMint.copy(alpha = 0.18f) else SurfaceCard,
                    modifier = Modifier.weight(1f).clickable { onOpenLyrics() }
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
                    shape = RoundedCornerShape(14.dp),
                    color = if (state.isStemModeActive) AccentViolet.copy(alpha = 0.30f) else AccentViolet.copy(alpha = 0.16f),
                    modifier = Modifier.weight(1.2f).clickable { onOpenStems() }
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
private fun StemsSheetContent(
    state: PlayerUiState,
    onSelectQuality: (StemQualityUi) -> Unit,
    onSeparateCurrentTrack: () -> Unit,
    onToggleStemMode: (Boolean) -> Unit,
    onApplyPreset: (StemPresetUi) -> Unit,
    onGainChange: (Int, Float) -> Unit,
    onToggleMute: (Int) -> Unit,
    onToggleSolo: (Int) -> Unit,
    onRunDemoStems: () -> Unit
) {
    Column(
        modifier = Modifier
            .fillMaxWidth()
            .padding(horizontal = 20.dp)
            .padding(bottom = 26.dp)
    ) {
        Row(
            modifier = Modifier.fillMaxWidth(),
            verticalAlignment = Alignment.CenterVertically,
            horizontalArrangement = Arrangement.SpaceBetween
        ) {
            Text(
                text = "Разбивка на инструменты",
                color = TextPrimary,
                fontSize = 19.sp,
                fontWeight = FontWeight.Bold
            )
            if (state.isStemModeActive) {
                Switch(
                    checked = state.isStemModeActive,
                    onCheckedChange = onToggleStemMode,
                    colors = SwitchDefaults.colors(checkedTrackColor = AccentViolet)
                )
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        // Quality selector (Weak vs Mid vs Flagship OnePlus 15)
        Text("Качество разбивки", color = TextSecondary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
        Spacer(modifier = Modifier.height(6.dp))
        Row(
            modifier = Modifier.fillMaxWidth(),
            horizontalArrangement = Arrangement.spacedBy(8.dp)
        ) {
            StemQualityUi.entries.forEach { tier ->
                val selected = state.selectedStemQuality == tier
                Surface(
                    shape = RoundedCornerShape(12.dp),
                    color = if (selected) AccentViolet.copy(alpha = 0.25f) else SurfaceElevated,
                    modifier = Modifier
                        .weight(1f)
                        .border(
                            width = 1.dp,
                            color = if (selected) AccentViolet else Color.Transparent,
                            shape = RoundedCornerShape(12.dp)
                        )
                        .clickable { onSelectQuality(tier) }
                ) {
                    Column(modifier = Modifier.padding(horizontal = 8.dp, vertical = 8.dp)) {
                        Text(
                            text = tier.title,
                            color = if (selected) TextPrimary else TextSecondary,
                            fontSize = 12.sp,
                            fontWeight = FontWeight.Bold
                        )
                        Text(
                            text = when (tier) {
                                StemQualityUi.ECO -> "Слабые"
                                StemQualityUi.BALANCED -> "Средние"
                                StemQualityUi.STUDIO -> "Мощные"
                            },
                            color = TextSecondary,
                            fontSize = 10.sp
                        )
                    }
                }
            }
        }

        Spacer(modifier = Modifier.height(10.dp))

        if (state.isSeparatingStems) {
            LinearProgressIndicator(
                progress = { state.separationProgress.coerceIn(0f, 1f) },
                color = AccentViolet,
                trackColor = SurfaceElevated,
                modifier = Modifier.fillMaxWidth().height(6.dp).clip(RoundedCornerShape(4.dp))
            )
            Spacer(modifier = Modifier.height(6.dp))
            Text(
                text = "Разбиваем трек (${state.selectedStemQuality.title}): ${(state.separationProgress * 100).roundToInt()}%",
                color = AccentCyan,
                fontSize = 12.sp
            )
        } else {
            Button(
                onClick = onSeparateCurrentTrack,
                enabled = state.currentTrack != null && state.currentTrack.id != -99L,
                colors = ButtonDefaults.buttonColors(containerColor = AccentViolet, contentColor = TextPrimary),
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Icon(Icons.Rounded.AutoAwesome, contentDescription = null, modifier = Modifier.size(18.dp))
                Spacer(modifier = Modifier.width(8.dp))
                Text(
                    text = if (state.isStemModeActive) "Пересчитать стемы (${state.selectedStemQuality.title})" else "Разбить текущий трек (${state.selectedStemQuality.title})",
                    fontWeight = FontWeight.SemiBold
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        LazyRow(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
            items(StemPresetUi.entries) { preset ->
                val selected = state.activePreset == preset
                FilterChip(
                    selected = selected,
                    onClick = { onApplyPreset(preset) },
                    label = { Text(preset.label, fontWeight = FontWeight.SemiBold) },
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

        Spacer(modifier = Modifier.height(10.dp))

        state.stems.forEach { stem ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 2.dp),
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
                    Text(
                        text = "M",
                        color = TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                    )
                }
                Spacer(modifier = Modifier.width(6.dp))
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (stem.solo) AccentMint else SurfaceElevated,
                    modifier = Modifier.clickable { onToggleSolo(stem.index) }
                ) {
                    Text(
                        text = "S",
                        color = if (stem.solo) Color(0xFF04120A) else TextPrimary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.Bold,
                        modifier = Modifier.padding(horizontal = 9.dp, vertical = 6.dp)
                    )
                }
            }
        }

        if (state.currentTrack == null) {
            Spacer(modifier = Modifier.height(8.dp))
            OutlinedButton(
                onClick = onRunDemoStems,
                shape = RoundedCornerShape(14.dp),
                modifier = Modifier.fillMaxWidth()
            ) {
                Text("Тестовый 4-стемный сигнал (без файла)", color = TextSecondary)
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
        Text(
            text = "Скорость воспроизведения",
            color = TextPrimary,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(6.dp))
        Text(
            text = String.format(Locale.US, "Текущая: %.2fx", speed),
            color = AccentCyan,
            fontSize = 14.sp,
            fontWeight = FontWeight.SemiBold
        )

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
    onRetryFetch: () -> Unit,
    onSeekToMs: (Long) -> Unit
) {
    val lyrics = state.lyrics
    val listState = rememberLazyListState()

    val activeIndex = remember(lyrics.lines, state.positionMs) {
        if (lyrics.lines.isEmpty() || lyrics.lines.first().timeMs < 0L) -1
        else lyrics.lines.indexOfLast { it.timeMs <= state.positionMs }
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
                    Text(
                        text = lyrics.error ?: "Текст пока не загружен",
                        color = TextSecondary,
                        fontSize = 14.sp
                    )
                    Spacer(modifier = Modifier.height(6.dp))
                    Text(
                        text = "Поддерживаются локальные .lrc рядом с треком и автоматический поиск в открытой базе LRCLIB.",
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
                                activeIndex >= 0 && idx < activeIndex -> TextSecondary.copy(alpha = 0.55f)
                                else -> TextSecondary
                            },
                            fontSize = if (isCurrent) 20.sp else 17.sp,
                            fontWeight = if (isCurrent) FontWeight.Bold else FontWeight.Medium,
                            lineHeight = 26.sp,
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
private fun TrackArtwork(
    track: LocalTrack,
    modifier: Modifier = Modifier,
    targetPx: Int = 256,
    fallbackIcon: ImageVector = Icons.Rounded.MusicNote,
    fallbackTint: Color = TextSecondary,
    iconSize: Dp = 22.dp,
    fallbackBrush: Brush = Brush.linearGradient(listOf(SurfaceCard, SurfaceElevated))
) {
    val context = LocalContext.current
    val artworkData by produceState<ArtworkData?>(initialValue = AlbumArtLoader.getCached(track.id), key1 = track.id) {
        value = AlbumArtLoader.load(context, track, targetPx)
    }
    val bmp = artworkData?.bitmap
    if (bmp != null) {
        Image(
            bitmap = bmp.asImageBitmap(),
            contentDescription = track.title,
            contentScale = ContentScale.Crop,
            modifier = modifier
        )
    } else {
        Box(
            modifier = modifier.background(fallbackBrush),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = fallbackIcon,
                contentDescription = null,
                tint = fallbackTint,
                modifier = Modifier.size(iconSize)
            )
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

private fun buildEngineBadge(state: PlayerUiState): String {
    val sox = if (state.hasSoxBackend) "SoX VHQ" else "Cubic"
    return "$sox · ${state.outputDeviceName}"
}

private fun buildSignalPathText(state: PlayerUiState, track: LocalTrack): String {
    val outKhz = "${formatKhzCompact(state.outputSampleRate)}kHz"
    val ratePart = if (state.sourceSampleRate > 0 && state.sourceSampleRate != state.outputSampleRate) {
        "${formatKhzCompact(state.sourceSampleRate)}→$outKhz"
    } else {
        outKhz
    }
    val sox = if (state.hasSoxBackend) "SoX VHQ" else "Cubic"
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
            state = PlayerUiState(
                currentTrack = sampleTrack,
                isPlaying = true,
                positionMs = 82000L,
                durationMs = 243000L,
                sourceSampleRate = 44100,
                outputSampleRate = 48000,
                hasSoxBackend = true,
                outputDeviceName = "Oboe AAudio (Shared)"
            ),
            onCollapse = {},
            onTogglePlayPause = {},
            onPrevious = {},
            onNext = {},
            onSeekCommit = {},
            onToggleExclusive = {},
            onOpenStems = {},
            onOpenSpeed = {},
            onOpenLyrics = {}
        )
    }
}
