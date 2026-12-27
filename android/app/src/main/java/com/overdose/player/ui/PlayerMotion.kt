package com.overdose.player.ui

import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.TransformOrigin
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

/** One normalized position drives the library, the player and its cover.
 * Pointer deltas are applied directly. Only the release is animated.
 */
@Stable
internal class PlayerMotion(private val scope: CoroutineScope, expanded: Boolean) {
    var progress by mutableFloatStateOf(if (expanded) 1f else 0f)
        private set
    var travel by mutableFloatStateOf(1f)
    private var animation: Job? = null

    fun start() {
        animation?.cancel()
    }

    fun move(dy: Float) {
        progress = (progress - dy / travel).coerceIn(0f, 1f)
    }

    fun settle(expanded: Boolean, speed: Float = 0f) {
        animation?.cancel()
        val target = if (expanded) 1f else 0f
        if (progress == target) return
        animation = scope.launch {
            animate(progress, target, (-speed / travel).coerceIn(-4f, 4f),
                spring(dampingRatio = 1f, stiffness = 520f, visibilityThreshold = .001f)) { value, _ ->
                progress = value.coerceIn(0f, 1f)
            }
        }
    }
}

@Composable
internal fun Modifier.playerDrag(motion: PlayerMotion, fromMini: Boolean, finish: (Boolean) -> Unit): Modifier {
    val finished by rememberUpdatedState(finish)
    return pointerInput(motion, fromMini) {
        val tracker = VelocityTracker()
        detectVerticalDragGestures(
            onDragStart = {
                tracker.resetTracking()
                motion.start()
            },
            onVerticalDrag = { change, distance ->
                change.consume()
                tracker.addPosition(change.uptimeMillis, change.position)
                motion.move(distance)
            },
            onDragEnd = {
                val speed = tracker.calculateVelocity().y
                val distance = if (fromMini) motion.progress else 1f - motion.progress
                val crossed = shouldCollapse(distance, motion.travel / density,
                    (if (fromMini) -speed else speed) / density)
                val expanded = if (fromMini) crossed else !crossed
                finished(expanded)
                motion.settle(expanded, speed)
            },
            onDragCancel = { motion.settle(!fromMini) }
        )
    }
}

internal fun Modifier.coverMotion(motion: PlayerMotion) = graphicsLayer {
    val amount = (1f - motion.progress).coerceIn(0f, 1f)
    transformOrigin = TransformOrigin(0f, 0f)
    val ratio = 48.dp.toPx() / size.width.coerceAtLeast(1f)
    // Keep the art edge to edge for the first half of a pull, then tuck it into the mini player.
    val fold = ((amount - .5f) * 2f).coerceAtLeast(0f)
    val shrink = fold * fold * (3f - 2f * fold)
    scaleX = 1f - shrink * (1f - ratio)
    scaleY = scaleX
    translationX = 16.dp.toPx() * shrink
    translationY = 8.dp.toPx() * shrink
    clip = fold > 0f
    if (clip) shape = RoundedCornerShape((8 * fold).dp)
}

// Use total displacement so reversing a drag at either endpoint restores the original time.
internal fun miniSeekPosition(startMs: Long, dx: Float, width: Int, durationMs: Long): Long {
    if (width <= 0 || durationMs <= 0) return startMs
    return (startMs + (dx.toDouble() / width * durationMs).toLong()).coerceIn(0L, durationMs)
}
