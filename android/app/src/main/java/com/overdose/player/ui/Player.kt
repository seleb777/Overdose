@file:OptIn(androidx.compose.material3.ExperimentalMaterial3Api::class)

package com.overdose.player.ui

import androidx.compose.animation.*
import androidx.compose.animation.core.*
import androidx.compose.foundation.*
import androidx.compose.foundation.gestures.detectDragGestures
import androidx.compose.foundation.interaction.MutableInteractionSource
import androidx.compose.foundation.interaction.collectIsPressedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.shape.CutCornerShape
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
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.hapticfeedback.HapticFeedbackType
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.platform.LocalHapticFeedback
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
    Row(Modifier.fillMaxWidth().background(Panel).clickable(onClick = expand)
        .drawBehind {
            if (s.durationMs > 0) drawRect(accent, size = Size(
                size.width * (position.value.toFloat() / s.durationMs).coerceIn(0f, 1f), 2.dp.toPx()))
        }.padding(start = 16.dp, end = 8.dp, top = 8.dp, bottom = 8.dp),
        verticalAlignment = Alignment.CenterVertically) {
        Cover(art, modifier.size(48.dp), t.title)
        TrackText(t, Modifier.weight(1f).padding(horizontal = 12.dp))
        Tool(if (s.isPlaying || s.isLoading) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
            if (s.isPlaying || s.isLoading) "Пауза" else "Играть", accent, player::togglePlayPause)
        Tool(Icons.Rounded.SkipNext, "Следующий", action = player::playNext)
    }
}

@Composable
internal fun PlayerScreen(s: PlayerUiState, t: LocalTrack, player: PlayerController,
    art: ArtworkData?, modifier: Modifier, collapse: () -> Unit, open: (Sheet) -> Unit) {
    Column(Modifier.fillMaxSize()) {
        Row(Modifier.fillMaxWidth().padding(horizontal = 8.dp), verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.Rounded.KeyboardArrowDown, "Свернуть", action = collapse)
            TextButton(onClick = { open(Sheet.Signal) }, modifier = Modifier.weight(1f)) {
                Text(if (s.sourceSampleRate > 0) "${t.formatTag}  /  ${rate(s.sourceSampleRate)}" else t.formatTag,
                    style = Figures, maxLines = 1)
            }
            Tool(Icons.Rounded.MoreVert, "О треке", action = { open(Sheet.Info) })
        }
        BoxWithConstraints(Modifier.fillMaxSize().padding(horizontal = 20.dp)) {
            val wide = maxWidth > maxHeight && maxWidth >= 560.dp
            val cover: @Composable (Modifier) -> Unit = { coverFrame ->
                Sleeve(t, art, modifier, coverFrame, player, collapse, s.reactive && s.isPlaying)
            }
            if (wide) {
                Row(Modifier.fillMaxSize(), verticalAlignment = Alignment.CenterVertically,
                    horizontalArrangement = Arrangement.spacedBy(24.dp)) {
                    BoxWithConstraints(Modifier.weight(.85f).fillMaxHeight(), contentAlignment = Alignment.Center) {
                        cover(Modifier.size(minOf(maxWidth, maxHeight)))
                    }
                    Column(Modifier.weight(1f).verticalScroll(rememberScrollState())) {
                        Transport(s, t, player, open)
                    }
                }
            } else {
                val height = maxHeight
                val side = minOf(maxWidth, (height - 332.dp).coerceAtLeast(160.dp), 520.dp)
                Column(Modifier.fillMaxWidth().verticalScroll(rememberScrollState()).heightIn(min = height),
                    verticalArrangement = Arrangement.SpaceEvenly) {
                    cover(Modifier.size(side).align(Alignment.CenterHorizontally))
                    Transport(s, t, player, open)
                }
            }
        }
    }
}

@Composable
private fun Sleeve(t: LocalTrack, art: ArtworkData?, modifier: Modifier, coverFrame: Modifier,
    player: PlayerController, collapse: () -> Unit, reactive: Boolean) {
    val haptic = LocalHapticFeedback.current
    var delta by remember(t.key) { mutableStateOf(Offset.Zero) }
    val position by animateOffsetAsState(delta, spring(stiffness = Spring.StiffnessMedium), label = "Жест")
    val accent = Accent
    val level = if (reactive) player.peak.collectAsState() else null
    Box(coverFrame.graphicsLayer {
        translationX = position.x * .45f
        translationY = position.y.coerceAtLeast(0f) * .45f
    }.pointerInput(t.key) {
        detectDragGestures(onDragCancel = { delta = Offset.Zero }, onDragEnd = {
            val movement = delta
            delta = Offset.Zero
            if (movement.getDistance() >= 56.dp.toPx()) {
                when {
                    movement.y > kotlin.math.abs(movement.x) -> collapse()
                    kotlin.math.abs(movement.x) <= kotlin.math.abs(movement.y) -> return@detectDragGestures
                    movement.x < 0 -> player.playNext()
                    else -> player.playPrevious()
                }
                haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            }
        }) { change, amount -> change.consume(); delta += amount }
    }) {
        Canvas(Modifier.fillMaxSize()) {
            val h = size.height
            val w = size.width
            val depth = 12.dp.toPx() + (level?.value ?: 0f).coerceIn(0f, 1f) * 8.dp.toPx()
            drawPath(Path().apply {
                moveTo(w * .52f, h)
                lineTo(w, h - depth * 2)
                lineTo(w, depth)
                lineTo(w * .52f, depth)
                close()
            }, accent)
        }
        Box(modifier.fillMaxSize().padding(end = 12.dp, bottom = 12.dp)) {
            Crossfade(t.key, animationSpec = tween(220), label = "Смена обложки") { key ->
                val previous = remember(key) { mutableStateOf(art) }
                if (key == t.key) SideEffect { previous.value = art }
                Cover(if (key == t.key) art else previous.value, Modifier.fillMaxSize(), t.title)
            }
        }
    }
}

@Composable
private fun Transport(s: PlayerUiState, t: LocalTrack, player: PlayerController, open: (Sheet) -> Unit) {
    val favorite = t.key in s.favorites
    Column(Modifier.fillMaxWidth().padding(vertical = 8.dp)) {
        Row(verticalAlignment = Alignment.CenterVertically) {
            Column(Modifier.weight(1f)) {
                Text(t.title, style = Display.copy(fontSize = 30.sp, lineHeight = 34.sp),
                    color = Ink, maxLines = 2, overflow = TextOverflow.Ellipsis)
                Text(t.artist, color = Subtle, fontSize = 17.sp, maxLines = 1, overflow = TextOverflow.Ellipsis)
            }
            if (t.contentUri != android.net.Uri.EMPTY)
                Tool(if (favorite) Icons.Rounded.Favorite else Icons.Rounded.FavoriteBorder,
                    if (favorite) "Убрать из избранного" else "В избранное", if (favorite) Accent else Ink) {
                    player.favorite(t)
                }
        }
        Spacer(Modifier.height(8.dp))
        Waveform(player.positionMs, s.durationMs, s.waveformPeaks, !s.isLoading, player::seekToFraction)
        Row(Modifier.fillMaxWidth().padding(vertical = 12.dp), horizontalArrangement = Arrangement.SpaceEvenly,
            verticalAlignment = Alignment.CenterVertically) {
            Tool(Icons.AutoMirrored.Rounded.QueueMusic, "Очередь", Subtle) { open(Sheet.Queue) }
            Tool(Icons.Rounded.SkipPrevious, "Предыдущий", action = player::playPrevious)
            PlayKey(s.isPlaying, s.isLoading, player::togglePlayPause)
            Tool(Icons.Rounded.SkipNext, "Следующий", action = player::playNext)
            Tool(Icons.Rounded.Equalizer, "Эквалайзер", if (s.eqEnabled) Accent else Subtle) { open(Sheet.Eq) }
        }
        Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceEvenly) {
            if (t.contentUri != android.net.Uri.EMPTY)
                TextButton(onClick = { open(Sheet.Lyrics) }) { Text("Текст", color = Ink) }
            TextButton(onClick = { open(Sheet.Mixer) }) { Text("Микшер", color = if (s.isStemModeActive) Accent else Ink) }
            TextButton(onClick = { open(Sheet.Speed) }) {
                Text(String.format(Locale.US, "%.2f×", s.playbackSpeed), color = Ink)
            }
        }
    }
}

@Composable
private fun PlayKey(playing: Boolean, loading: Boolean, toggle: () -> Unit) {
    val haptic = LocalHapticFeedback.current
    val source = remember { MutableInteractionSource() }
    val pressed by source.collectIsPressedAsState()
    val scale by animateFloatAsState(if (pressed) .94f else 1f, tween(90), label = "Нажатие")
    Box(Modifier.size(80.dp, 64.dp).graphicsLayer { scaleX = scale; scaleY = scale }
        .clip(CutCornerShape(topStart = 16.dp, bottomEnd = 16.dp)).background(Accent)
        .clickable(interactionSource = source, indication = LocalIndication.current, role = Role.Button) {
            haptic.performHapticFeedback(HapticFeedbackType.TextHandleMove)
            toggle()
        }, contentAlignment = Alignment.Center) {
        if (loading) CircularProgressIndicator(Modifier.size(24.dp).semantics { contentDescription = "Отменить загрузку" },
            color = Graphite, strokeWidth = 2.dp)
        else Crossfade(playing, animationSpec = tween(120), label = "Пуск") {
            Icon(if (it) Icons.Rounded.Pause else Icons.Rounded.PlayArrow,
                if (it) "Пауза" else "Играть", Modifier.size(36.dp), tint = Graphite)
        }
    }
}

@Composable
private fun Waveform(position: StateFlow<Long>, duration: Long, peaks: List<Float>,
    ready: Boolean, seek: (Float) -> Unit) {
    val ms = position.collectAsState()
    var drag by remember(peaks, duration) { mutableStateOf<Float?>(null) }
    val second by remember(ms) { derivedStateOf { ms.value / 1000 } }
    val fraction = drag ?: if (duration > 0) (second * 1000f / duration).coerceIn(0f, 1f) else 0f
    val color = Accent
    Slider(value = fraction, onValueChange = { drag = it }, enabled = ready && duration > 0,
        onValueChangeFinished = { drag?.let(seek); drag = null },
        modifier = Modifier.fillMaxWidth().semantics { contentDescription = "Позиция воспроизведения" },
        thumb = {}, track = {
            Canvas(Modifier.fillMaxWidth().height(40.dp).graphicsLayer()) {
                val live = drag ?: if (duration > 0) (ms.value.toFloat() / duration).coerceIn(0f, 1f) else 0f
                val x = size.width * live
                if (peaks.isEmpty()) {
                    drawLine(Muted, Offset(0f, center.y), Offset(size.width, center.y), 2.dp.toPx())
                    drawLine(color, Offset(0f, center.y), Offset(x, center.y), 2.dp.toPx())
                } else {
                    val step = size.width / peaks.size
                    peaks.forEachIndexed { index, amplitude ->
                        val h = size.height * .8f * amplitude.coerceIn(.05f, 1f)
                        drawRect(if (index * step <= x) color else Muted,
                            Offset(index * step, center.y - h / 2), Size(step * .6f, h))
                    }
                }
                drawLine(Ink, Offset(x + 2.dp.toPx(), 0f), Offset(x - 2.dp.toPx(), size.height), 2.dp.toPx())
            }
        })
    Row(Modifier.fillMaxWidth(), horizontalArrangement = Arrangement.SpaceBetween) {
        Text(formatTimeMs(drag?.let { (duration * it).toLong() } ?: second * 1000), color = color, style = Figures)
        Text(if (duration > 0) formatTimeMs(duration) else "—", color = Subtle, style = Figures)
    }
}

internal fun rate(hz: Int) = if (hz > 0) "${hz / 1000.0} кГц" else "—"
