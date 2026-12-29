@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.overdose.player.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectHorizontalDragGestures
import kotlinx.coroutines.launch
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import androidx.lifecycle.repeatOnLifecycle
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.layout.onSizeChanged
import androidx.compose.ui.semantics.CustomAccessibilityAction
import androidx.compose.ui.semantics.customActions
import androidx.compose.ui.semantics.stateDescription
import kotlin.math.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
import androidx.compose.ui.platform.LocalDensity
import androidx.compose.ui.semantics.Role
import androidx.compose.ui.semantics.contentDescription
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.*
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.flow.StateFlow
import java.util.Locale

@Composable
internal fun MiniPlayer(s: PlayerUiState, t: LocalTrack, player: PlayerController,
    art: ArtworkData?, motion: PlayerMotion, finish: (Boolean) -> Unit, expand: () -> Unit) {
    val position = player.positionMs.collectAsStateWithLifecycle()
    val accent = Accent
    val duration = s.durationMs
    val seekable = duration > 0 && !s.isLoading
    var preview by remember(t.key, duration, seekable) { mutableStateOf<Long?>(null) }
    val previewSecond by remember(t.key, duration, seekable) {
        derivedStateOf { preview?.div(1000L) }
    }
    var width by remember { mutableIntStateOf(0) }
    // A long track can receive several position ticks before its bar advances one pixel.
    val playedPixels by remember(position, duration) {
        derivedStateOf {
            (width * (position.value.toDouble() / duration.coerceAtLeast(1)).coerceIn(0.0, 1.0)).roundToInt()
        }
    }
    val scrub = if (!seekable) Modifier else Modifier
        .semantics {
            customActions = listOf(
                CustomAccessibilityAction("Назад на 10 секунд") { player.seekToMs(position.value - 10000); true },
                CustomAccessibilityAction("Вперёд на 10 секунд") { player.seekToMs(position.value + 10000); true }
            )
        }
        .pointerInput(t.key, duration) {
            var start = 0L
            var distance = 0f
            detectHorizontalDragGestures(
                onDragStart = {
                    start = position.value
                    distance = 0f
                },
                onDragCancel = { preview = null },
                onDragEnd = {
                    preview?.let(player::seekToMs)
                    preview = null
                }
            ) { change, dx ->
                change.consume()
                distance += dx
                preview = miniSeekPosition(start, distance, size.width, duration)
            }
        }
    Row(Modifier.fillMaxWidth().onSizeChanged { width = it.width }.graphicsLayer().background(Panel)
        .clickable(role = Role.Button, onClickLabel = "Открыть плеер", onClick = expand)
        .playerDrag(motion, true, finish).then(scrub)
        .drawBehind {
            if (duration <= 0) return@drawBehind
            val x = preview?.let { size.width * it / duration } ?: playedPixels.toFloat()
            val y = 2.dp.toPx()
            val stroke = if (preview == null) 2.dp.toPx() else 4.dp.toPx()
            drawLine(Muted.copy(.32f), Offset(0f, y), Offset(size.width, y), stroke)
            drawLine(accent, Offset(0f, y), Offset(x, y), stroke)
            if (preview != null) drawCircle(accent, 4.dp.toPx(), Offset(x, y))
        }.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(art, Modifier.size(48.dp))
        val total = remember(duration) { formatTimeMs(duration) }
        Crossfade(t, Modifier.weight(1f).padding(horizontal = 12.dp),
            animationSpec = tween(160), label = "Трек мини-плеера") { song ->
            TrackText(song, Modifier.fillMaxWidth(), time = previewSecond?.let {
                "${formatTimeMs(it * 1000L)} / $total"
            })
        }
        PlayKey(s.isPlaying, s.isLoading, player::togglePlayPause, small = true)
        Tool(Icons.Rounded.SkipNext, "Следующий", action = player::playNext)
    }
}

@Composable
internal fun PlayerScreen(s: PlayerUiState, t: LocalTrack, player: PlayerController,
    art: ArtworkData?, motion: PlayerMotion, foreground: Boolean, fit: Boolean, toggleFit: () -> Unit,
    collapse: () -> Unit, open: (Sheet) -> Unit, openArtist: (String) -> Unit) {
    var preview by remember(t.key) { mutableStateOf<Float?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight && maxWidth >= 560.dp
        val narrow = maxWidth < 340.dp
        val compact = maxHeight < 640.dp
        val title: @Composable () -> Unit = {
            Row(Modifier.fillMaxWidth().padding(start = 22.dp, end = 14.dp),
                verticalAlignment = Alignment.CenterVertically) {
                AnimatedContent(t, Modifier.weight(1f), transitionSpec = {
                    (fadeIn(tween(190)) + slideInVertically(tween(235)) { it / 4 })
                        .togetherWith(fadeOut(tween(120)) + slideOutVertically(tween(140)) { -it / 5 })
                        .using(SizeTransform(clip = false, sizeAnimationSpec = { _, _ -> tween(200) }))
                }, label = "Композиция") { song ->
                    val size = when {
                        song.title.length > 16 || narrow -> 24
                        song.title.length > 9 || wide -> 30
                        else -> 38
                    }
                    Column {
                        Text(
                            song.title,
                            Modifier.clickable(role = Role.Button, onClickLabel = "О треке") { open(Sheet.Info) },
                            style = Display.copy(fontSize = size.sp, lineHeight = (size + 6).sp),
                            color = Ink,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis
                        )
                        Text(
                            song.artist,
                            Modifier
                                .padding(top = 4.dp)
                                .clickable(
                                    enabled = song.contentUri != android.net.Uri.EMPTY,
                                    role = Role.Button,
                                    onClickLabel = "Профиль артиста"
                                ) { openArtist(song.albumArtist) },
                            color = Subtle,
                            fontSize = 17.sp,
                            maxLines = 1,
                            overflow = TextOverflow.Ellipsis
                        )
                    }
                }
                if (t.contentUri != android.net.Uri.EMPTY)
                    RatingPill(t.artist, t.title, { open(Sheet.Ratings) })
            }
        }
        val hero: @Composable (Modifier) -> Unit = { bounds ->
            Box(bounds) {
                Sleeve(t, art, Modifier.coverMotion(motion), player, wide, fit, toggleFit, s, preview)
                Row(Modifier.fillMaxWidth().graphicsLayer {
                    alpha = ((motion.progress - .45f) / .3f).coerceIn(0f, 1f)
                }.windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Rounded.KeyboardArrowDown, "Свернуть", action = collapse)
                    TextButton(onClick = { open(Sheet.Signal) }, modifier = Modifier.weight(1f)
                        .semantics { contentDescription = "Аудиотракт" }) {
                        val hiRes = isHiResAudio(t.formatTag, s.sourceSampleRate, s.sourceBitsPerSample)
                        val spec = if (s.sourceSampleRate > 0) {
                            formatAudioSpec(t.formatTag, s.sourceSampleRate, s.sourceBitsPerSample, 0)
                        } else t.formatTag
                        Column(horizontalAlignment = Alignment.CenterHorizontally) {
                            Text(
                                t.album.takeIf { it.isNotBlank() && it != "<unknown>" } ?: spec,
                                color = Ink,
                                maxLines = 1,
                                overflow = TextOverflow.Ellipsis
                            )
                            if (s.sourceSampleRate > 0 && t.album.isNotBlank() && t.album != "<unknown>") {
                                Text(
                                    if (hiRes) "Hi-Res · $spec" else spec,
                                    style = Figures,
                                    color = if (hiRes) Accent else Subtle,
                                    fontSize = 11.sp,
                                    maxLines = 1,
                                    overflow = TextOverflow.Ellipsis
                                )
                            } else if (hiRes) {
                                Text("Hi-Res", style = Figures, color = Accent, fontSize = 11.sp)
                            }
                        }
                    }
                    Tool(Icons.Rounded.GraphicEq, if (s.reactive) "Показать обложку" else "Круговая волна",
                        if (s.reactive) Accent else Ink) { player.setAppearance(s.amoled, !s.reactive, s.dynamicColor) }
                    Tool(Icons.Rounded.MoreVert, "О треке", action = { open(Sheet.Info) })
                }
                if (!wide) Box(Modifier.align(Alignment.BottomStart)) { title() }
            }
        }
        val controls: @Composable () -> Unit = {
            Transport(s, t, player, open, compact, foreground, preview) { preview = it }
        }
        if (wide) {
            Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically) {
                hero(Modifier.weight(1f).fillMaxHeight())
                Column(Modifier.weight(1f).windowInsetsPadding(WindowInsets.statusBars)
                    .verticalScroll(rememberScrollState())) {
                    title()
                    controls()
                }
            }
        } else {
            val fontScale = LocalDensity.current.fontScale.coerceAtLeast(1f)
            val height = maxHeight.coerceAtLeast(492.dp + 128.dp * (fontScale - 1f))
            val scroll = rememberScrollState()
            // Don't let a zero-range Scrollable consume vertical slop before the player.
            val overflow = if (height > maxHeight) Modifier.verticalScroll(scroll) else Modifier
            Column(Modifier.fillMaxWidth().then(overflow).height(height)) {
                hero(Modifier.fillMaxWidth().weight(1f))
                controls()
            }
        }
    }
}

@Composable
private fun Sleeve(t: LocalTrack, art: ArtworkData?, modifier: Modifier, player: PlayerController, wide: Boolean,
    fit: Boolean, toggleFit: () -> Unit, s: PlayerUiState, preview: Float?) {
    val haptic = LocalHapticFeedback.current
    var dx by remember(t.key) { mutableFloatStateOf(0f) }
    var touching by remember(t.key) { mutableStateOf(false) }
    val recoil = remember(t.key) { Animatable(0f) }
    val scope = rememberCoroutineScope()
    val base = MaterialTheme.colorScheme.background
    val focused by animateFloatAsState(if (preview != null) .68f else 0f, tween(160), label = "Перемотка")
    val tapCover by rememberUpdatedState(toggleFit)
    fun release() {
        val offset = dx
        scope.launch {
            recoil.snapTo(offset)
            touching = false
            recoil.animateTo(0f, spring(dampingRatio = .92f, stiffness = 520f))
        }
    }
    Box(Modifier.fillMaxSize()
        .then(if (s.reactive) Modifier else Modifier.clickable(role = Role.Button,
            onClickLabel = if (fit) "Развернуть обложку" else "Обложка целиком") { tapCover() })
        .pointerInput(t.key) {
            val velocity = VelocityTracker()
            detectHorizontalDragGestures(
                onDragStart = {
                    velocity.resetTracking()
                    dx = recoil.value
                    touching = true
                },
                onDragCancel = { release() },
                onDragEnd = {
                    val speed = velocity.calculateVelocity().x
                    val direction = trackSwipe(dx / density, speed / density)
                    release()
                    if (direction != 0) {
                        if (direction > 0) player.playNext() else player.playPrevious()
                        haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
                    }
                }
            ) { change, amount ->
                velocity.addPosition(change.uptimeMillis, change.position)
                change.consume()
                dx += amount
            }
        }) {
        Box(modifier.fillMaxSize().graphicsLayer {
            clip = true
            val offset = if (touching) dx else recoil.value
            translationX = offset * .42f
            alpha = 1f - (abs(offset) / size.width.coerceAtLeast(1f)).coerceAtMost(.35f)
        }) {
            Crossfade(if (s.reactive) SleeveMode.Orbit else if (fit) SleeveMode.Fit else SleeveMode.Panorama,
                animationSpec = tween(240), label = "Режим обложки") { mode ->
                if (mode != SleeveMode.Panorama) {
                    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = 48.dp, bottom = if (!wide) 96.dp else 8.dp),
                        contentAlignment = Alignment.Center) {
                        val side = minOf(maxWidth, maxHeight).coerceAtLeast(0.dp)
                        Box(Modifier.size(side), contentAlignment = Alignment.Center) {
                            if (mode == SleeveMode.Orbit) {
                                Artwork(art, Modifier.fillMaxSize(.69f).clip(CircleShape))
                                Orbit(s, player)
                            } else Artwork(art, Modifier.fillMaxSize().padding(12.dp), ContentScale.Fit)
                        }
                    }
                } else {
                    Artwork(art, Modifier.fillMaxSize().padding(bottom = 2.dp))
                    Box(Modifier.fillMaxSize().background(Brush.verticalGradient(
                        0f to Color.Black.copy(.82f), .14f to Color.Black.copy(.42f),
                        .32f to Color.Transparent, .56f to Color.Transparent,
                        .78f to base.copy(if (s.amoled) .88f else .74f), .98f to base, 1f to base)))
                }
            }
        }
        Box(Modifier.fillMaxSize().drawBehind {
            if (focused > 0f) drawRect(base.copy(alpha = focused))
        },
            contentAlignment = Alignment.Center) {
            if (preview != null) Text(formatTimeMs((preview * s.durationMs).toLong()), style = Display,
                color = Ink, fontSize = 44.sp, lineHeight = 52.sp)
        }
    }
}

private enum class SleeveMode { Panorama, Fit, Orbit }

@Composable
private fun Artwork(art: ArtworkData?, modifier: Modifier, scale: ContentScale = ContentScale.Crop) {
    Crossfade(art, modifier, animationSpec = tween(250), label = "Смена обложки") { image ->
        if (image != null) Image(image.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(),
            contentScale = scale)
    }
}

@Composable
private fun Orbit(s: PlayerUiState, player: PlayerController) {
    val accent = Accent
    val position = player.positionMs.collectAsStateWithLifecycle()
    val level = remember { Animatable(0f) }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(owner, player, s.isPlaying) {
        if (s.isPlaying) owner.lifecycle.repeatOnLifecycle(Lifecycle.State.STARTED) {
            player.peak.collect { value ->
                level.animateTo(value, tween(45, easing = LinearEasing))
            }
        } else level.snapTo(0f)
    }
    val peaks = s.waveformPeaks
    val directions = remember(peaks.size) {
        List(peaks.size) { i ->
            val theta = 2 * PI * i / peaks.size - PI / 2
            Offset(cos(theta).toFloat(), sin(theta).toFloat())
        }
    }
    Canvas(Modifier.fillMaxSize().graphicsLayer()) {
        val radius = size.minDimension * .37f
        val elapsed = (position.value.toFloat() / s.durationMs.coerceAtLeast(1)).coerceIn(0f, 1f)
        val amplitude = if (s.isPlaying) level.value.coerceIn(0f, 1f) else 0f
        drawCircle(accent.copy(alpha = .24f + amplitude * .62f), radius - 4.dp.toPx(),
            style = Stroke((1 + amplitude * 2).dp.toPx()))
        directions.forEachIndexed { index, unit ->
            val length = (size.minDimension * (.072f + amplitude * .036f) *
                peaks[index].coerceIn(0f, 1f)).coerceAtLeast(1.dp.toPx())
            drawLine(if (index < elapsed * peaks.size) accent else Subtle.copy(alpha = .52f),
                center + unit * radius, center + unit * (radius + length), 2.dp.toPx(), StrokeCap.Round)
        }
    }
}

@Composable
private fun Transport(s: PlayerUiState, t: LocalTrack, player: PlayerController, open: (Sheet) -> Unit,
    compact: Boolean, foreground: Boolean, preview: Float?, onPreview: (Float?) -> Unit) {
    val favorite = t.key in s.favorites
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 4.dp)) {
        key(t.key) {
            Waveform(player.positionMs, s.durationMs, s.waveformPeaks, !s.isLoading, foreground && s.isPlaying,
                preview, onPreview, player::seekToFraction)
        }
        Row(Modifier.fillMaxWidth().padding(vertical = if (compact) 8.dp else 20.dp), horizontalArrangement = Arrangement.SpaceBetween,
            verticalAlignment = Alignment.CenterVertically) {
            TextButton(onClick = { open(Sheet.Speed) }, contentPadding = PaddingValues(0.dp),
                modifier = Modifier.width(48.dp).semantics { contentDescription = "Скорость воспроизведения" }) {
                Text(String.format(Locale.US, "%.2f", s.playbackSpeed).trimEnd('0').trimEnd('.') + "×",
                    color = if (s.playbackSpeed == 1f) Ink else Accent, style = Figures, maxLines = 1)
            }
            Tool(Icons.Rounded.SkipPrevious, "Предыдущий", action = player::playPrevious)
            PlayKey(s.isPlaying, s.isLoading, player::togglePlayPause, compact = compact)
            Tool(Icons.Rounded.SkipNext, "Следующий", action = player::playNext)
            if (t.contentUri != android.net.Uri.EMPTY)
                Tool(if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (favorite) "Убрать из избранного" else "В избранное", if (favorite) Accent else Ink) {
                    player.favorite(t)
                }
            else Spacer(Modifier.size(48.dp))
        }
        HorizontalDivider(color = Ink.copy(alpha = .14f))
        val largeText = LocalDensity.current.fontScale > 1.4f
        Row(Modifier.fillMaxWidth().then(if (largeText) Modifier.horizontalScroll(rememberScrollState()) else Modifier),
            horizontalArrangement = Arrangement.SpaceBetween) {
            val labels = listOf(Sheet.Queue to "Очередь", Sheet.Lyrics to "Текст",
                Sheet.Mixer to "Микшер", Sheet.Eq to "Звук")
            labels.forEach { (sheet, label) ->
                if (sheet != Sheet.Lyrics || t.contentUri != android.net.Uri.EMPTY) {
                    val active = sheet == Sheet.Mixer && s.isStemModeActive ||
                        sheet == Sheet.Eq && (s.eqEnabled || s.crossfeedPreset != CrossfeedPresetUi.OFF)
                    TextButton(onClick = { open(sheet) }, contentPadding = PaddingValues(horizontal = if (largeText) 8.dp else 0.dp)) {
                        Text(label, color = if (active) Accent else Subtle, maxLines = 1, fontSize = if (compact) 12.sp else 14.sp)
                    }
                }
            }
        }
    }
}

// Two halves of the play triangle separate into the pause bars without changing opacity.
@Composable
internal fun PlaySymbol(playing: Boolean, small: Boolean, loading: Boolean) {
    if (loading) {
        CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Отменить загрузку" },
            color = Graphite, strokeWidth = 2.dp)
        return
    }
    val progress by animateFloatAsState(if (playing) 1f else 0f, tween(210), label = "Пуск")
    val path = remember { Path() }
    Canvas(Modifier.size(if (small) 26.dp else 38.dp)
        .semantics { contentDescription = if (playing) "Пауза" else "Играть" }) {
        val unit = size.minDimension / 24f
        val t = progress
        fun half(left: Float, right: Float, topLeft: Float, topRight: Float) {
            path.reset()
            path.moveTo(left * unit, topLeft * unit)
            path.lineTo(right * unit, topRight * unit)
            path.lineTo(right * unit, (24f - topRight) * unit)
            path.lineTo(left * unit, (24f - topLeft) * unit)
            path.close()
            drawPath(path, Graphite)
            drawPath(path, Graphite, style = Stroke(1.7f * unit, join = StrokeJoin.Round))
        }
        half(7f - t, 12f - 3f*t, 5f, 8f - 3f*t)
        half(12f + 3f*t, 19f - t, 8f - 3f*t, 12f - 7f*t)
    }
}

@Composable
private fun PlayKey(playing: Boolean, loading: Boolean, toggle: () -> Unit, small: Boolean = false, compact: Boolean = false) {
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .92f else 1f,
        if (pressed) tween(75) else spring(dampingRatio = .65f, stiffness = 680f), label = "Нажатие")
    Box(Modifier.size(if (small) 48.dp else if (compact) 64.dp else 76.dp).graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(CircleShape).background(Accent)
        .clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            toggle()
        }, contentAlignment = Alignment.Center) {
        PlaySymbol(playing, small, loading)
    }
}

@Composable
private fun Waveform(position: StateFlow<Long>, duration: Long, peaks: List<Float>,
    ready: Boolean, moving: Boolean, preview: Float?, onPreview: (Float?) -> Unit, seek: (Float) -> Unit) {
    val ms = position.collectAsStateWithLifecycle()
    val second by remember(ms) { derivedStateOf { ms.value / 1000 } }
    val fraction = preview ?: if (duration > 0) (second * 1000f / duration).coerceIn(0f, 1f) else 0f
    val color = Accent
    val expansion by animateFloatAsState(if (preview == null) 0f else 1f, tween(140), label = "Детали волны")
    val path = remember { Path() }
    val wave = rememberWave(moving && ready && preview == null && duration > 0)
    val waveHeight by animateFloatAsState(if (wave.running) 1f else 0f, tween(190), label = "Волна")
    // Slider may finish a quick tap before recomposition has delivered the new preview.
    var pending by remember { mutableStateOf<Float?>(null) }
    Slider(value = fraction, onValueChange = { pending = it; onPreview(it) }, enabled = ready && duration > 0,
        onValueChangeFinished = { pending?.let(seek); pending = null; onPreview(null) },
        modifier = Modifier.fillMaxWidth().semantics {
            contentDescription = "Позиция воспроизведения"
            stateDescription = formatTimeMs((duration * fraction).toLong())
        }, thumb = {}, track = {
            Canvas(Modifier.fillMaxWidth().height(48.dp).graphicsLayer()) {
                val live = preview ?: (ms.value.toFloat() / duration.coerceAtLeast(1)).coerceIn(0f, 1f)
                val x = size.width * live
                val y = center.y
                val gap = 7.dp.toPx()
                if (x + gap < size.width) drawLine(Muted.copy(alpha = .64f),
                    Offset(x + gap, y), Offset(size.width, y), 3.dp.toPx(), StrokeCap.Round)
                drawPlayedWave(path, x - gap, wave.phase, waveHeight * (1f - expansion), color)
                if (expansion > 0 && peaks.isNotEmpty()) {
                    val step = size.width / peaks.size
                    peaks.forEachIndexed { i, amplitude ->
                        val half = size.height * .45f * amplitude.coerceIn(.04f, 1f) * expansion
                        val left = (i + .5f) * step
                        drawLine(if (left <= x) color else Muted, Offset(left, y - half), Offset(left, y + half),
                            step * .58f, StrokeCap.Round)
                    }
                }
                val half = (9 + 5 * expansion).dp.toPx()
                drawLine(Ink, Offset(x, y - half), Offset(x, y + half), 4.dp.toPx(), StrokeCap.Round)
            }
        })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(formatTimeMs(preview?.let { (duration * it).toLong() } ?: second * 1000), color = Ink, style = Figures)
        Text(if (duration > 0) formatTimeMs(duration) else "—", color = Subtle, style = Figures)
    }
}

internal fun rate(hz: Int) = if (hz > 0) "${hz / 1000.0} кГц" else "—"
