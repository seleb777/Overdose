package com.overdose.player.ui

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
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.navigationBarsPadding
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.statusBarsPadding
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.LazyRow
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.Album
import androidx.compose.material.icons.rounded.FolderOpen
import androidx.compose.material.icons.rounded.GraphicEq
import androidx.compose.material.icons.rounded.KeyboardArrowDown
import androidx.compose.material.icons.rounded.LibraryMusic
import androidx.compose.material.icons.rounded.MusicNote
import androidx.compose.material.icons.rounded.Pause
import androidx.compose.material.icons.rounded.PlayArrow
import androidx.compose.material.icons.rounded.Search
import androidx.compose.material.icons.rounded.SkipNext
import androidx.compose.material.icons.rounded.SkipPrevious
import androidx.compose.material.icons.rounded.Tune
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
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
import androidx.compose.material3.Text
import androidx.compose.material3.rememberModalBottomSheetState
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.PlayerUiState
import com.overdose.player.audio.StemPresetUi
import com.overdose.player.audio.formatTimeMs
import com.overdose.player.ui.theme.AccentCyan
import com.overdose.player.ui.theme.AccentMint
import com.overdose.player.ui.theme.AccentViolet
import com.overdose.player.ui.theme.DangerRed
import com.overdose.player.ui.theme.ObsidianBg
import com.overdose.player.ui.theme.SurfaceCard
import com.overdose.player.ui.theme.SurfaceElevated
import com.overdose.player.ui.theme.TextPrimary
import com.overdose.player.ui.theme.TextSecondary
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
                onSeek = { viewModel.seekToFraction(it) },
                onToggleExclusive = { viewModel.toggleExclusiveMode() },
                onOpenStems = { showStemsSheet = true }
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
        // Header (Spotify + LANE clean dark bar)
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

        // Search box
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

        // Format filter pills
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

        // Track list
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
                        text = "Поддерживаются FLAC, MP3, WAV и OGG с ресэмплером SoX VHQ и выводом Oboe AAudio.",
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

        // Floating Mini-Player Bar (Spotify / LANE style)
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
                .clip(RoundedCornerShape(10.dp))
                .background(
                    Brush.linearGradient(
                        if (isActive) listOf(AccentMint.copy(alpha = 0.35f), AccentCyan.copy(alpha = 0.25f))
                        else listOf(SurfaceCard, SurfaceElevated)
                    )
                ),
            contentAlignment = Alignment.Center
        ) {
            Icon(
                imageVector = if (isActive) Icons.Rounded.GraphicEq else Icons.Rounded.MusicNote,
                contentDescription = null,
                tint = if (isActive) AccentMint else TextSecondary,
                modifier = Modifier.size(22.dp)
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
            Text(
                text = formatTimeMs(track.durationMs),
                color = TextSecondary,
                fontSize = 12.sp
            )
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
                    .clip(RoundedCornerShape(10.dp))
                    .background(Brush.linearGradient(listOf(AccentMint.copy(alpha = 0.3f), AccentCyan.copy(alpha = 0.3f)))),
                contentAlignment = Alignment.Center
            ) {
                Icon(Icons.Rounded.Album, contentDescription = null, tint = TextPrimary, modifier = Modifier.size(22.dp))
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
    onSeek: (Float) -> Unit,
    onToggleExclusive: () -> Unit,
    onOpenStems: () -> Unit
) {
    val track = state.currentTrack ?: return
    val progress = if (state.durationMs > 0L) {
        (state.positionMs.toFloat() / state.durationMs.toFloat()).coerceIn(0f, 1f)
    } else 0f

    Box(
        modifier = Modifier
            .fillMaxSize()
            .background(
                Brush.verticalGradient(
                    colors = listOf(Color(0xFF13222B), ObsidianBg, Color(0xFF07090D))
                )
            )
            .statusBarsPadding()
            .navigationBarsPadding()
    ) {
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(horizontal = 24.dp, vertical = 12.dp),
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
                    Text("СЕЙЧАС ИГРАЕТ", color = TextSecondary, fontSize = 10.sp, letterSpacing = 1.5.sp)
                    Text(
                        text = if (state.isStemModeActive) "4-STEM MIXER" else "OVERDOSE ENGINE",
                        color = if (state.isStemModeActive) AccentViolet else AccentMint,
                        fontSize = 11.sp,
                        fontWeight = FontWeight.Bold
                    )
                }
                IconButton(onClick = onOpenStems) {
                    Icon(Icons.Rounded.Tune, contentDescription = "Stems", tint = AccentViolet)
                }
            }

            Spacer(modifier = Modifier.height(20.dp))

            // Large LANE / Spotify rounded artwork card
            Box(
                modifier = Modifier
                    .fillMaxWidth(0.88f)
                    .aspectRatio(1f)
                    .clip(RoundedCornerShape(24.dp))
                    .background(
                        Brush.linearGradient(
                            colors = listOf(Color(0xFF1A2935), Color(0xFF121822), Color(0xFF1B152B))
                        )
                    )
                    .border(1.dp, Color.White.copy(alpha = 0.08f), RoundedCornerShape(24.dp)),
                contentAlignment = Alignment.Center
            ) {
                Icon(
                    imageVector = Icons.Rounded.Album,
                    contentDescription = null,
                    tint = AccentCyan.copy(alpha = 0.55f),
                    modifier = Modifier.size(110.dp)
                )
            }

            Spacer(modifier = Modifier.height(26.dp))

            // Title & artist
            Column(modifier = Modifier.fillMaxWidth()) {
                Text(
                    text = track.title,
                    color = TextPrimary,
                    fontSize = 23.sp,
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

            Spacer(modifier = Modifier.height(14.dp))

            // Live Signal Path Pill (LANE/Audiophile HUD)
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

            Spacer(modifier = Modifier.height(18.dp))

            // Seekbar
            Slider(
                value = progress,
                onValueChange = onSeek,
                colors = SliderDefaults.colors(
                    thumbColor = TextPrimary,
                    activeTrackColor = AccentMint,
                    inactiveTrackColor = Color.White.copy(alpha = 0.14f)
                ),
                modifier = Modifier.fillMaxWidth()
            )
            Row(modifier = Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
                Text(formatTimeMs(state.positionMs), color = TextSecondary, fontSize = 12.sp)
                Text(formatTimeMs(state.durationMs), color = TextSecondary, fontSize = 12.sp)
            }

            Spacer(modifier = Modifier.height(14.dp))

            // Transport controls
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
                IconButton(onClick = onNext, modifier = Modifier.size(52.dp)) {
                    Icon(Icons.Rounded.SkipNext, contentDescription = "Следующий", tint = TextPrimary, modifier = Modifier.size(34.dp))
                }
            }

            Spacer(modifier = Modifier.weight(1f))

            // Bottom action pills: Exclusive AAudio + Stems Mixer
            Row(
                modifier = Modifier.fillMaxWidth(),
                horizontalArrangement = Arrangement.spacedBy(10.dp)
            ) {
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = if (state.exclusiveMode) AccentCyan.copy(alpha = 0.16f) else SurfaceCard,
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onToggleExclusive() }
                ) {
                    Text(
                        text = if (state.exclusiveMode) "AAudio Exclusive" else "AAudio Shared",
                        color = if (state.exclusiveMode) AccentCyan else TextSecondary,
                        fontSize = 12.sp,
                        fontWeight = FontWeight.SemiBold,
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 12.dp)
                    )
                }
                Surface(
                    shape = RoundedCornerShape(14.dp),
                    color = AccentViolet.copy(alpha = 0.22f),
                    modifier = Modifier
                        .weight(1f)
                        .clickable { onOpenStems() }
                ) {
                    Row(
                        modifier = Modifier.padding(vertical = 12.dp, horizontal = 12.dp),
                        horizontalArrangement = Arrangement.Center,
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        Icon(Icons.Rounded.Tune, contentDescription = null, tint = AccentViolet, modifier = Modifier.size(16.dp))
                        Spacer(modifier = Modifier.width(6.dp))
                        Text("Стемы · Минус", color = TextPrimary, fontSize = 12.sp, fontWeight = FontWeight.SemiBold)
                    }
                }
            }
        }
    }
}

@Composable
private fun StemsSheetContent(
    state: PlayerUiState,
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
            .padding(bottom = 28.dp)
    ) {
        Text(
            text = "Микшер стемов (C++ Real-Time)",
            color = TextPrimary,
            fontSize = 19.sp,
            fontWeight = FontWeight.Bold
        )
        Spacer(modifier = Modifier.height(4.dp))
        Text(
            text = if (state.isStemModeActive) {
                "Активен 4-канальный микшер — переключение без задержки."
            } else {
                "Нейросеть ONNX (HTDemucs / MDX-Net) подключим на шаге 3. Сейчас можно проверить живой 4-стемный микшер на тест-сигнале."
            },
            color = TextSecondary,
            fontSize = 12.sp
        )

        Spacer(modifier = Modifier.height(14.dp))

        // Quick Presets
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
                        selectedContainerColor = AccentViolet,
                        selectedLabelColor = TextPrimary
                    ),
                    border = null
                )
            }
        }

        Spacer(modifier = Modifier.height(14.dp))

        // 4 Stem Channels
        state.stems.forEach { stem ->
            Row(
                modifier = Modifier
                    .fillMaxWidth()
                    .padding(vertical = 4.dp),
                verticalAlignment = Alignment.CenterVertically
            ) {
                Text(
                    text = stem.label,
                    color = TextPrimary,
                    fontSize = 13.sp,
                    fontWeight = FontWeight.Medium,
                    modifier = Modifier.width(92.dp)
                )
                Slider(
                    value = stem.gain,
                    onValueChange = { onGainChange(stem.index, it) },
                    valueRange = 0f..1.5f,
                    colors = SliderDefaults.colors(
                        thumbColor = AccentCyan,
                        activeTrackColor = AccentCyan,
                        inactiveTrackColor = SurfaceElevated
                    ),
                    modifier = Modifier.weight(1f)
                )
                Text(
                    text = "${(stem.gain * 100).roundToInt()}%",
                    color = TextSecondary,
                    fontSize = 11.sp,
                    modifier = Modifier.width(38.dp)
                )
                Surface(
                    shape = RoundedCornerShape(8.dp),
                    color = if (stem.muted) DangerRed else SurfaceElevated,
                    modifier = Modifier
                        .clickable { onToggleMute(stem.index) }
                        .padding(horizontal = 2.dp)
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

        Spacer(modifier = Modifier.height(14.dp))

        Button(
            onClick = onRunDemoStems,
            colors = ButtonDefaults.buttonColors(containerColor = AccentViolet, contentColor = TextPrimary),
            shape = RoundedCornerShape(14.dp),
            modifier = Modifier.fillMaxWidth()
        ) {
            Text("Запустить тест 4-стемного C++-микшера", fontWeight = FontWeight.SemiBold)
        }
    }
}

private fun buildEngineBadge(state: PlayerUiState): String {
    val sox = if (state.hasSoxBackend) "SoX VHQ" else "Cubic"
    return "$sox · ${state.outputDeviceName}"
}

private fun buildSignalPathText(state: PlayerUiState, track: LocalTrack): String {
    val srcKhz = if (state.sourceSampleRate > 0) "${state.sourceSampleRate / 1000.0}k" else ""
    val outKhz = "${state.outputSampleRate / 1000.0}kHz"
    val ratePart = if (srcKhz.isNotEmpty() && state.sourceSampleRate != state.outputSampleRate) {
        "$srcKhz → $outKhz"
    } else {
        outKhz
    }
    val sox = if (state.hasSoxBackend) "SoX VHQ" else "Cubic"
    return "${track.formatTag} · $ratePart · $sox · ${state.outputDeviceName}"
}
