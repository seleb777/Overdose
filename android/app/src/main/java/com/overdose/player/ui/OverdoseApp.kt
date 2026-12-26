@file:OptIn(ExperimentalSharedTransitionApi::class, ExperimentalMaterial3Api::class)

package com.overdose.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.*
import androidx.compose.animation.core.tween
import androidx.compose.foundation.*
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.runtime.saveable.rememberSaveable
import androidx.compose.runtime.saveable.rememberSaveableStateHolder
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.graphics.vector.ImageVector
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*

internal enum class Page(val title: String, val icon: ImageVector) {
    Home("Главная", Icons.Rounded.Home),
    Library("Фонотека", Icons.Rounded.LibraryMusic),
    Search("Поиск", Icons.Rounded.Search),
    Settings("Настройки", Icons.Rounded.Settings)
}

internal enum class Sheet { Info, Queue, Mixer, Speed, Lyrics, Signal, Eq, Playlist }

@Composable
fun OverdoseApp(viewModel: PlayerController, onRequestAudioPermission: () -> Unit, onPickAudioFile: () -> Unit) {
    val state by viewModel.uiState.collectAsState()
    val track = state.currentTrack
    var expanded by rememberSaveable { mutableStateOf(false) }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = remember(selectedKey, state.tracks, track) {
        selectedKey?.let { k -> state.tracks.find { it.key == k } ?: track?.takeIf { it.key == k } }
    }
    val pages = rememberSaveableStateHolder()
    val snack = remember { SnackbarHostState() }
    val art = artwork(track, 768)
    val color by animateColorAsState(if (state.dynamicColor) art?.ambientColor ?: Ice else Ice,
        animationSpec = tween(320), label = "Палитра")
    val open: (Sheet) -> Unit = {
        selectedKey = if (it == Sheet.Playlist) null else track?.key
        sheet = it
    }
    val menu: (LocalTrack) -> Unit = {
        selectedKey = it.key
        sheet = Sheet.Info
    }
    val play: (LocalTrack, List<LocalTrack>) -> Unit = { item, queue ->
        viewModel.playTrack(item, queue)
        expanded = true
        sheet = null
    }
    LaunchedEffect(state.statusMessage) {
        state.statusMessage?.let {
            snack.showSnackbar(it, duration = SnackbarDuration.Short)
            viewModel.clearMessage()
        }
    }
    BackHandler(expanded || page != Page.Home) {
        if (expanded) expanded = false else page = Page.Home
    }
    OverdoseTheme(state.amoled, color) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).imePadding(), contentAlignment = Alignment.TopCenter) {
            SharedTransitionLayout(Modifier.widthIn(max = 1100.dp).fillMaxSize()) {
                AnimatedContent(expanded && track != null, transitionSpec = {
                    (fadeIn(tween(190)) + slideInVertically(tween(250)) { if (targetState) it / 10 else 0 })
                        .togetherWith(fadeOut(tween(140)))
                }, label = "Плеер") { full ->
                    val cover = Modifier.sharedElement(
                        rememberSharedContentState("playing-art"), animatedVisibilityScope = this)
                    if (full && track != null) {
                        PlayerScreen(state, track, viewModel, art, cover, { expanded = false }, open)
                    } else {
                        Column(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                            Box(Modifier.weight(1f)) {
                                AnimatedContent(page, transitionSpec = {
                                    fadeIn(tween(160)).togetherWith(fadeOut(tween(100)))
                                }, label = "Раздел") { destination ->
                                    pages.SaveableStateProvider(destination.name) {
                                        if (destination == Page.Settings) {
                                            Settings(state, viewModel, open, onRequestAudioPermission, onPickAudioFile)
                                        } else {
                                            Library(destination, state, viewModel, play, menu, open,
                                                onRequestAudioPermission, onPickAudioFile, { page = it })
                                        }
                                    }
                                }
                            }
                            if (track != null) {
                                MiniPlayer(state, track, viewModel, art, cover) { expanded = true }
                            }
                            Navigation(page) { page = it }
                        }
                    }
                }
            }
            SnackbarHost(snack, Modifier.align(Alignment.BottomCenter).padding(bottom = 72.dp))
        }
        sheet?.let { active ->
            ModalBottomSheet(onDismissRequest = { sheet = null },
                sheetState = rememberModalBottomSheetState(skipPartiallyExpanded = true),
                scrimColor = Color.Black.copy(alpha = .74f),
                containerColor = Panel, shape = RoundedCornerShape(topStart = 24.dp, topEnd = 24.dp)) {
                Panels(active, state, viewModel, selected, play, { sheet = it })
            }
        }
    }
}

@Composable
private fun Navigation(page: Page, navigate: (Page) -> Unit) {
    val fontScale = LocalDensity.current.fontScale
    Row(Modifier.fillMaxWidth()) {
        Page.entries.forEach { entry ->
            val active = page == entry
            val color by animateColorAsState(if (active) Accent else Muted, label = "Вкладка")
            Column(Modifier.weight(1f).semantics { selected = active }
                .clickable(role = Role.Tab) { navigate(entry) }.padding(vertical = if (fontScale > 1.4f) 12.dp else 8.dp),
                horizontalAlignment = Alignment.CenterHorizontally) {
                Icon(entry.icon, if (fontScale > 1.4f) entry.title else null, tint = color)
                if (fontScale <= 1.4f) Text(entry.title, color = color,
                    fontSize = if (fontScale > 1.15f) 11.sp else 12.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
    }
}

@Composable
internal fun artwork(track: LocalTrack?, px: Int): ArtworkData? {
    val context = LocalContext.current.applicationContext
    return key(track?.key, track?.modified, track?.title, px) {
        val art by produceState<ArtworkData?>(null) {
            if (track != null) {
                val embedded = if (track.contentUri != android.net.Uri.EMPTY)
                    AlbumArtLoader.load(context, track, px) else null
                value = embedded ?: AlbumArtLoader.illustration(context, track.title, px)
            }
        }
        art
    }
}

@Composable
internal fun Cover(art: ArtworkData?, modifier: Modifier) {
    Box(modifier.clip(RoundedCornerShape(6.dp)).background(Raised)) {
        if (art != null) Image(art.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(), contentScale = ContentScale.Crop)
    }
}

@Composable
internal fun Tool(icon: ImageVector, label: String, color: Color = Ink, action: () -> Unit) {
    IconButton(onClick = action, modifier = Modifier.size(48.dp)) {
        Icon(icon, label, tint = color)
    }
}

@Composable
internal fun TrackText(track: LocalTrack, modifier: Modifier, color: Color = Ink) {
    Column(modifier) {
        Text(track.title, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
        Text(track.artist, color = Subtle, fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
