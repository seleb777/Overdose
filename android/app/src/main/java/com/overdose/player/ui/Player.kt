@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.overdose.player.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CircleShape
import androidx.compose.ui.graphics.*
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.semantics.stateDescription
import kotlin.math.*
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.rounded.QueueMusic
import androidx.compose.material.icons.rounded.*
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.draw.clip
import androidx.compose.ui.draw.drawBehind
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.geometry.Size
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
    art: ArtworkData?, modifier: Modifier, expand: () -> Unit) {
    val position = player.positionMs.collectAsState()
    val accent = Accent
    val showPlayer by rememberUpdatedState(expand)
    Row(Modifier.fillMaxWidth().background(Panel).clickable(onClick = expand)
        .pointerInput(Unit) {
            var dy = 0f
            detectVerticalDragGestures(onDragStart = { dy = 0f },
                onDragEnd = { if (dy < -32.dp.toPx()) showPlayer() }) { change, distance ->
                change.consume()
                dy += distance
            }
        }
        .drawBehind {
            if (s.durationMs > 0) drawRect(accent, size = Size(
                size.width * (position.value.toFloat() / s.durationMs).coerceIn(0f, 1f), 2.dp.toPx()))
        }.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(art, modifier.size(48.dp))
        TrackText(t, Modifier.weight(1f).padding(horizontal = 12.dp))
        PlayKey(s.isPlaying, s.isLoading, player::togglePlayPause, small = true)
        Tool(Icons.Rounded.SkipNext, "Следующий", action = player::playNext)
    }
}

@Composable
internal fun PlayerScreen(s: PlayerUiState, t: LocalTrack, player: PlayerController,
    art: ArtworkData?, modifier: Modifier, collapse: () -> Unit, open: (Sheet) -> Unit) {
    var preview by remember(t.key) { mutableStateOf<Float?>(null) }
    BoxWithConstraints(Modifier.fillMaxSize()) {
        val wide = maxWidth > maxHeight && maxWidth >= 560.dp
        val narrow = maxWidth < 340.dp
        val compact = maxHeight < 640.dp
        val title: @Composable () -> Unit = {
            Column(Modifier.padding(horizontal = 24.dp)) {
                val size = when {
                    t.title.length > 16 || narrow -> 26
                    t.title.length > 9 || wide -> 32
                    else -> 40
                }
                Text(t.title, style = Display.copy(fontSize = size.sp, lineHeight = (size + 6).sp),
                    color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(t.artist, Modifier.padding(top = 4.dp), color = Subtle, fontSize = 17.sp,
                    maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
        }
        val hero: @Composable (Modifier) -> Unit = { bounds ->
            Box(bounds) {
                Sleeve(t, art, modifier, player, wide, collapse, s, preview)
                Row(Modifier.fillMaxWidth().windowInsetsPadding(WindowInsets.statusBars).padding(horizontal = 6.dp),
                    verticalAlignment = Alignment.CenterVertically) {
                    Tool(Icons.Rounded.KeyboardArrowDown, "Свернуть", action = collapse)
                    TextButton(onClick = { open(Sheet.Signal) }, modifier = Modifier.weight(1f)
                        .semantics { contentDescription = "Аудиотракт" }) {
                        Text(t.album.takeIf { it.isNotBlank() && it != "<unknown>" }
                            ?: if (s.sourceSampleRate > 0) "${t.formatTag}  ·  ${rate(s.sourceSampleRate)}" else t.formatTag,
                            color = Ink, maxLines = 1, overflow = TextOverflow.Ellipsis)
                    }
                    Tool(Icons.Rounded.GraphicEq, if (s.reactive) "Показать обложку" else "Круговая волна",
                        if (s.reactive) Accent else Ink) { player.setAppearance(s.amoled, !s.reactive, s.dynamicColor) }
                    Tool(Icons.Rounded.MoreVert, "О треке", action = { open(Sheet.Info) })
                }
                if (!wide) Box(Modifier.align(Alignment.BottomStart)) { title() }
            }
        }
        val controls: @Composable () -> Unit = {
            Transport(s, t, player, open, compact, preview) { preview = it }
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
            Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).height(height)) {
                hero(Modifier.fillMaxWidth().weight(1f))
                controls()
            }
        }
    }
}

@Composable
private fun Sleeve(t: LocalTrack, art: ArtworkData?, modifier: Modifier, player: PlayerController, wide: Boolean,
    collapse: () -> Unit, s: PlayerUiState, preview: Float?) {
    val haptic = LocalHapticFeedback.current
    var delta by remember(t.key) { mutableStateOf(Offset.Zero) }
    val resting by animateOffsetAsState(delta, spring(stiffness = Spring.StiffnessMedium), label = "Жест")
    val base = MaterialTheme.colorScheme.background
    val focused by animateFloatAsState(if (preview != null) .68f else 0f, tween(160), label = "Перемотка")
    Box(Modifier.fillMaxSize().pointerInput(t.key) {
        detectDragGestures(onDragCancel = { delta = Offset.Zero }, onDragEnd = {
            val movement = delta
            delta = Offset.Zero
            if (movement.getDistance() >= 56.dp.toPx()) {
                when {
                    movement.y > abs(movement.x) -> collapse()
                    abs(movement.x) <= abs(movement.y) -> return@detectDragGestures
                    movement.x < 0 -> player.playNext()
                    else -> player.playPrevious()
                }
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }) { change, amount -> change.consume(); delta += amount }
    }) {
        Box(modifier.fillMaxSize().graphicsLayer {
            clip = true
            translationX = resting.x * .35f
            translationY = resting.y.coerceAtLeast(0f) * .35f
        }) {
            Crossfade(s.reactive, animationSpec = tween(260), label = "Режим обложки") { circular ->
                if (circular) {
                    BoxWithConstraints(Modifier.fillMaxSize().windowInsetsPadding(WindowInsets.statusBars)
                        .padding(top = 48.dp, bottom = if (!wide) 96.dp else 8.dp),
                        contentAlignment = Alignment.Center) {
                        val side = minOf(maxWidth, maxHeight).coerceAtLeast(0.dp)
                        Box(Modifier.size(side), contentAlignment = Alignment.Center) {
                            Artwork(art, Modifier.fillMaxSize(.69f).clip(CircleShape))
                            Orbit(s, player)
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

@Composable
private fun Artwork(art: ArtworkData?, modifier: Modifier) {
    Crossfade(art, modifier, animationSpec = tween(250), label = "Смена обложки") { image ->
        if (image != null) Image(image.bitmap.asImageBitmap(), null, Modifier.fillMaxSize(),
            contentScale = ContentScale.Crop)
    }
}

@Composable
private fun Orbit(s: PlayerUiState, player: PlayerController) {
    val accent = Accent
    val position = player.positionMs.collectAsState()
    val level = player.peak.collectAsState()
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
    compact: Boolean, preview: Float?, onPreview: (Float?) -> Unit) {
    val favorite = t.key in s.favorites
    Column(Modifier.fillMaxWidth().padding(horizontal = 20.dp).padding(top = 8.dp, bottom = 4.dp)) {
        key(t.key) {
            Waveform(player.positionMs, s.durationMs, s.waveformPeaks, !s.isLoading,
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
                    val active = sheet == Sheet.Mixer && s.isStemModeActive || sheet == Sheet.Eq && s.eqEnabled
                    TextButton(onClick = { open(sheet) }, contentPadding = PaddingValues(horizontal = if (largeText) 8.dp else 0.dp)) {
                        Text(label, color = if (active) Accent else Subtle, maxLines = 1, fontSize = if (compact) 12.sp else 14.sp)
                    }
                }
            }
        }
    }
}

@Composable
private fun PlayKey(playing: Boolean, loading: Boolean, toggle: () -> Unit, small: Boolean = false, compact: Boolean = false) {
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .94f else 1f, tween(90), label = "Нажатие")
    Box(Modifier.size(if (small) 48.dp else if (compact) 64.dp else 76.dp).graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(CircleShape).background(Accent)
        .clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            toggle()
        }, contentAlignment = Alignment.Center) {
        if (loading) CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Отменить загрузку" },
            color = Graphite, strokeWidth = 2.dp)
        else Crossfade(playing, animationSpec = tween(120), label = "Пуск") {
            Icon(if (it) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                if (it) "Пауза" else "Играть", Modifier.size(if (small) 26.dp else 38.dp), tint = Graphite)
        }
    }
}

@Composable
private fun Waveform(position: StateFlow<Long>, duration: Long, peaks: List<Float>,
    ready: Boolean, preview: Float?, onPreview: (Float?) -> Unit, seek: (Float) -> Unit) {
    val ms = position.collectAsState()
    val second by remember(ms) { derivedStateOf { ms.value / 1000 } }
    val fraction = preview ?: if (duration > 0) (second * 1000f / duration).coerceIn(0f, 1f) else 0f
    val color = Accent
    val expansion by animateFloatAsState(if (preview == null) 0f else 1f, tween(140), label = "Детали волны")
    val path = remember { Path() }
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
                val width = minOf(x, 44.dp.toPx())
                val lift = minOf(width * .32f, 12.dp.toPx()) * (1f - expansion)
                drawLine(Muted.copy(alpha = .6f), Offset(x, y), Offset(size.width, y), 2.dp.toPx())
                path.reset()
                path.moveTo(0f, y)
                path.lineTo(x - width, y)
                path.cubicTo(x - width * .7f, y, x - width * .66f, y - lift, x - width * .43f, y - lift)
                path.cubicTo(x - width * .2f, y - lift, x - width * .19f, y, x, y)
                drawPath(path, color, style = Stroke(2.dp.toPx()))
                if (expansion > 0 && peaks.isNotEmpty()) {
                    val step = size.width / peaks.size
                    peaks.forEachIndexed { i, amplitude ->
                        val half = size.height * .45f * amplitude.coerceIn(.04f, 1f) * expansion
                        val left = (i + .5f) * step
                        drawLine(if (left <= x) color else Muted, Offset(left, y - half), Offset(left, y + half),
                            step * .58f, StrokeCap.Round)
                    }
                }
                drawCircle(Ink, (5 + 2 * expansion).dp.toPx(), Offset(x, y))
            }
        })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(formatTimeMs(preview?.let { (duration * it).toLong() } ?: second * 1000), color = Ink, style = Figures)
        Text(if (duration > 0) formatTimeMs(duration) else "—", color = Subtle, style = Figures)
    }
}

internal fun rate(hz: Int) = if (hz > 0) "${hz / 1000.0} кГц" else "—"
