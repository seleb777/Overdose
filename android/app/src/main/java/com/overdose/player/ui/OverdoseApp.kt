@file:OptIn(ExperimentalMaterial3Api::class)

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
import androidx.compose.ui.draw.clipToBounds
import androidx.compose.ui.draw.drawWithContent
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.clearAndSetSemantics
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

internal enum class Sheet { Ratings, Info, Queue, Mixer, Speed, Lyrics, Signal, Eq, Playlist, Artist }

@Composable
fun OverdoseApp(viewModel: PlayerController, onRequestAudioPermission: () -> Unit, onPickAudioFile: () -> Unit) {
    val state by viewModel.uiState.collectAsStateWithLifecycle()
    val track = state.currentTrack
    var expanded by rememberSaveable { mutableStateOf(false) }
    var fit by rememberSaveable { mutableStateOf(false) }
    val scope = rememberCoroutineScope()
    val motion = remember { PlayerMotion(scope, expanded && track != null) }
    fun displayPlayer(visible: Boolean) {
        expanded = visible
        motion.settle(visible)
    }
    var page by rememberSaveable { mutableStateOf(Page.Home) }
    var sheet by rememberSaveable { mutableStateOf<Sheet?>(null) }
    var selectedKey by rememberSaveable { mutableStateOf<String?>(null) }
    var selectedArtist by rememberSaveable { mutableStateOf<String?>(null) }
    val selected = remember(selectedKey, state.tracks, track) {
        selectedKey?.let { k -> state.tracks.find { it.key == k } ?: track?.takeIf { it.key == k } }
    }
    val pages = rememberSaveableStateHolder()
    val snack = remember { SnackbarHostState() }
    if (track != null && !state.isLoading && track.contentUri != android.net.Uri.EMPTY) {
        AutoRating(track.artist, track.title, true, track.year)
        if (track.hasAlbum) AutoRating(track.albumArtist, track.album, false, track.year, 6500L)
    }
    val loadedArt = artwork(track, 768)
    var previousArt by remember { mutableStateOf<ArtworkData?>(null) }
    SideEffect { if (loadedArt != null || track == null) previousArt = loadedArt }
    val art = loadedArt ?: previousArt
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
    val openArtist: (String) -> Unit = { artistName ->
        selectedArtist = artistName
        sheet = Sheet.Artist
    }
    val play: (LocalTrack, List<LocalTrack>) -> Unit = { item, queue ->
        viewModel.playTrack(item, queue)
        displayPlayer(true)
        sheet = null
    }
    LaunchedEffect(state.statusMessage) {
        state.statusMessage?.let {
            snack.showSnackbar(it, duration = SnackbarDuration.Short)
            viewModel.clearMessage()
        }
    }
    BackHandler(expanded || page != Page.Home) {
        if (expanded) displayPlayer(false) else page = Page.Home
    }
    OverdoseTheme(state.amoled, color) {
        Box(Modifier.fillMaxSize().background(MaterialTheme.colorScheme.background)
            .windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Horizontal + WindowInsetsSides.Bottom)).imePadding(), contentAlignment = Alignment.TopCenter) {
            val playerVisible by remember { derivedStateOf { motion.progress > 0f } }
            var height by remember { mutableIntStateOf(1) }
            var bottomHeight by remember { mutableIntStateOf(0) }
            SideEffect { motion.travel = (height - bottomHeight).coerceAtLeast(1).toFloat() }
            Box(Modifier.widthIn(max = 1100.dp).fillMaxSize().clipToBounds().onSizeChanged { height = it.height }) {
                // Keep the grid and scroll state ready for a downward drag. An opaque player
                // skips drawing this layer. Hide its controls from accessibility while covered.
                Column(Modifier.fillMaxSize()
                    .then(if (expanded) Modifier.clearAndSetSemantics {} else Modifier)
                    .drawWithContent {
                        // A translucent full-screen layer forces an extra offscreen pass. Clip
                        // the cached library first and darken only the portion above the sheet.
                        val progress = if (track == null) 0f else motion.progress
                        if (progress < 1f) {
                            val edge = if (progress < .2f) size.height
                                else (1f - progress) * (motion.travel + 20.dp.toPx())
                            clipRect(bottom = edge) {
                                this@drawWithContent.drawContent()
                                if (progress > 0) drawRect(Color.Black, alpha = progress * .42f)
                            }
                        }
                    }.graphicsLayer {
                        scaleX = 1f - motion.progress * .035f
                        scaleY = scaleX
                    }.windowInsetsPadding(WindowInsets.safeDrawing.only(WindowInsetsSides.Top))) {
                    Box(Modifier.weight(1f)) {
                        AnimatedContent(page, transitionSpec = {
                            fadeIn(tween(160)).togetherWith(fadeOut(tween(100)))
                        }, label = "Раздел") { destination ->
                            pages.SaveableStateProvider(destination.name) {
                                if (destination == Page.Settings) {
                                    Settings(state, viewModel, open, onRequestAudioPermission, onPickAudioFile)
                                } else {
                                    CompositionLocalProvider(LocalRatingsVisible provides !expanded) {
                                        Library(destination, state, viewModel, play, menu, open,
                                            onRequestAudioPermission, onPickAudioFile, { page = it })
                                    }
                                }
                            }
                        }
                    }
                    Column(Modifier.onSizeChanged { bottomHeight = it.height }) {
                        if (track != null) {
                            MiniPlayer(state, track, viewModel, art, motion, { expanded = it }) {
                                displayPlayer(true)
                            }
                        }
                        Navigation(page) { page = it }
                    }
                }
                if ((expanded || playerVisible) && track != null) {
                    val background = MaterialTheme.colorScheme.background
                    Box(Modifier.fillMaxSize().playerDrag(motion, false) { expanded = it }.graphicsLayer {
                        translationY = (1f - motion.progress) * motion.travel
                        alpha = (motion.progress * 5).coerceIn(0f, 1f)
                        clip = motion.progress < 1f
                        if (clip) {
                            val radius = (20 * (1 - motion.progress)).dp
                            shape = RoundedCornerShape(topStart = radius, topEnd = radius)
                        } else shape = androidx.compose.ui.graphics.RectangleShape
                    }.background(background)) {
                        PlayerScreen(state, track, viewModel, art, motion, sheet == null && expanded, fit, { fit = !fit }, { displayPlayer(false) }, open, openArtist)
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
                Panels(active, state, viewModel, selected, selectedArtist, play, menu, openArtist, { sheet = it })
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
internal fun TrackText(track: LocalTrack, modifier: Modifier, color: Color = Ink, time: String? = null) {
    Column(modifier) {
        Text(track.title, color = color, maxLines = 1, overflow = TextOverflow.Ellipsis, fontWeight = androidx.compose.ui.text.font.FontWeight.Medium)
        Text(time ?: track.artist, color = if (time == null) Subtle else Accent,
            style = if (time == null) LocalTextStyle.current else LocalTextStyle.current.copy(fontFeatureSettings = "tnum"),
            fontSize = 14.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
    }
}
