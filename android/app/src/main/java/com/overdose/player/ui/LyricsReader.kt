package com.overdose.player.ui

import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.clickable
import androidx.compose.foundation.gestures.animateScrollBy
import androidx.compose.foundation.interaction.collectIsDraggedAsState
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.itemsIndexed
import androidx.compose.foundation.lazy.rememberLazyListState
import androidx.compose.foundation.text.BasicText
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.graphics.lerp
import androidx.compose.ui.semantics.selected
import androidx.compose.ui.semantics.semantics
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import androidx.lifecycle.compose.collectAsStateWithLifecycle
import com.overdose.player.audio.LyricLine
import com.overdose.player.audio.LyricsState
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.first

internal fun activeLine(lines: List<LyricLine>, position: Long): Int {
    if (lines.isEmpty() || lines.first().timeMs < 0) return -1
    val found = lines.binarySearchBy(position) { it.timeMs }
    return if (found >= 0) found else -found - 2
}

internal fun lineTransitionMs(lines: List<LyricLine>, index: Int, speed: Float): Int {
    val next = lines.getOrNull(index + 1) ?: return 310
    return ((next.timeMs - lines[index].timeMs) * .55f / speed.coerceAtLeast(.5f))
        .toInt().coerceIn(65, 310)
}

@Composable
internal fun LyricsReader(lyrics: LyricsState, player: PlayerController, currentSpeed: Float) {
    val lines = lyrics.lines
    val timed = lines.first().timeMs >= 0
    val ms = player.positionMs.collectAsStateWithLifecycle()
    val active by remember(lines) { derivedStateOf { activeLine(lines, ms.value) } }
    val list = rememberLazyListState(initialFirstVisibleItemIndex = active.coerceAtLeast(0))
    val dragging by list.interactionSource.collectIsDraggedAsState()
    var browsing by remember { mutableStateOf(false) }
    val duration = if (active >= 0) lineTransitionMs(lines, active, currentSpeed) else 220

    DisposableEffect(timed, player) {
        player.followingLyrics = timed
        onDispose { player.followingLyrics = false }
    }
    LaunchedEffect(dragging, browsing) {
        if (!timed) return@LaunchedEffect
        if (dragging) browsing = true
        else if (browsing) {
            snapshotFlow { list.isScrollInProgress }.first { !it }
            delay(3500)
            browsing = false
        }
    }
    LaunchedEffect(active, browsing, dragging) {
        if (!timed || browsing || dragging) return@LaunchedEffect
        val target = active.coerceAtLeast(0)
        // The list's before-content padding is the reading position. Item offsets already
        // include the measured heights of previous lines, including wrapped translations.
        val item = list.layoutInfo.visibleItemsInfo.firstOrNull { it.index == target }
        if (item == null) list.scrollToItem(target)
        else if (item.offset != 0) list.animateScrollBy(item.offset.toFloat(), tween(duration))
    }

    Row(Modifier.fillMaxWidth().heightIn(min = 48.dp), verticalAlignment = Alignment.CenterVertically) {
        Text(lyrics.sourceLabel, Modifier.weight(1f), color = Accent, style = Figures,
            maxLines = 1, overflow = TextOverflow.Ellipsis)
        if (browsing) TextButton(onClick = { browsing = false }) {
            Text("К текущей строке", color = Ink)
        }
    }
    BoxWithConstraints(Modifier.fillMaxWidth().fillMaxHeight(.82f)) {
        LazyColumn(state = list, modifier = Modifier.fillMaxSize(), contentPadding = if (timed)
            PaddingValues(top = maxHeight * .28f, bottom = maxHeight * .72f) else PaddingValues(0.dp)) {
            itemsIndexed(lines) { index, line ->
                val selected = index == active
                val accent = Accent
                val focus by animateFloatAsState(if (selected) 1f else 0f,
                    tween(duration.coerceAtMost(220)), label = "Активная строка")
                BasicText(line.text, modifier = Modifier.fillMaxWidth()
                    .semantics { this.selected = selected }
                    .clickable(enabled = timed, onClickLabel = "Перейти к строке") {
                        browsing = false
                        player.seekToMs(line.timeMs)
                    }.padding(vertical = 12.dp).graphicsLayer {
                        transformOrigin = TransformOrigin(0f, .5f)
                        scaleX = if (timed) .94f + .06f * focus else 1f
                        scaleY = scaleX
                    }, style = Heading.copy(fontSize = 20.sp, lineHeight = 29.sp),
                    color = { if (!timed) Ink else lerp(Subtle, accent, focus) })
            }
        }
    }
}
