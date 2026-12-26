package com.overdose.player.ui

import androidx.compose.runtime.*
import androidx.compose.ui.MotionDurationScale
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.drawscope.DrawScope
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.graphics.drawscope.clipRect
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.flow.collectLatest
import kotlinx.coroutines.isActive

@Stable
internal class WaveState {
    var running by mutableStateOf(false)
    var phase by mutableFloatStateOf(0f)
}

@Composable
internal fun rememberWave(enabled: Boolean): WaveState {
    val wave = remember { WaveState() }
    val owner = LocalLifecycleOwner.current
    LaunchedEffect(enabled, owner) {
        if (!enabled) return@LaunchedEffect
        val scale = currentCoroutineContext()[MotionDurationScale]
        owner.lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            snapshotFlow { scale?.scaleFactor ?: 1f }.collectLatest { factor ->
                if (factor <= 0f) return@collectLatest
                val initial = wave.phase
                val start = withFrameNanos { it }
                wave.running = true
                try {
                    while (currentCoroutineContext().isActive) {
                        val elapsed = withFrameNanos { it } - start
                        wave.phase = ((initial + elapsed / (1_500_000_000.0 * factor)) % 1.0).toFloat()
                    }
                } finally {
                    wave.running = false
                }
            }
        }
    }
    return wave
}

// Translate whole cubic half-waves under a clip. The actual playhead always stays on the baseline.
internal fun DrawScope.drawPlayedWave(path: Path, end: Float, phase: Float, level: Float, color: Color) {
    if (end <= 0f) return
    val half = 17.dp.toPx()
    val amplitude = 5.dp.toPx() * level
    val y = center.y
    var x = (phase - 1f) * 2f * half
    var rise = amplitude * 4f / 3f
    path.rewind()
    path.moveTo(x, y)
    while (x < end) {
        path.cubicTo(x + half * .34f, y - rise, x + half * .66f, y - rise, x + half, y)
        x += half
        rise = -rise
    }
    clipRect(right = end) {
        drawPath(path, color, style = Stroke(3.dp.toPx(), cap = StrokeCap.Round))
    }
}
