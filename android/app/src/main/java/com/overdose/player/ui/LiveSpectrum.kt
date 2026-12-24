package com.overdose.player.ui

import androidx.compose.animation.core.Animatable
import androidx.compose.animation.core.FastOutSlowInEasing
import androidx.compose.animation.core.animateFloatAsState
import androidx.compose.animation.core.tween
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.Brush
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.graphics.StrokeCap
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.unit.dp
import androidx.lifecycle.Lifecycle
import androidx.lifecycle.compose.LocalLifecycleOwner
import androidx.lifecycle.repeatOnLifecycle
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.*
import kotlin.math.exp
import kotlin.math.max

@Composable
internal fun Modifier.enterPanel(identity: Any): Modifier {
    val progress = remember(identity) { Animatable(0f) }
    LaunchedEffect(progress) { progress.animateTo(1f, tween(245,easing = FastOutSlowInEasing)) }
    return graphicsLayer {
        val remaining = 1f - progress.value
        alpha = 1f - remaining * 0.65f
        translationY = 32.dp.toPx() * remaining
        scaleX = 1f - remaining * 0.025f
        scaleY = scaleX
    }
}

@Composable
internal fun LiveSpectrum(playing: Boolean, expanded: Boolean, read: (FloatArray) -> Unit) {
    val lifecycle = LocalLifecycleOwner.current.lifecycle
    val currentRead by rememberUpdatedState(read)
    val levels = remember { FloatArray(32) }
    val target = remember { FloatArray(32) }
    var tick by remember { mutableIntStateOf(0) }
    val expansion by animateFloatAsState(if (expanded) 1f else 0f, tween(305),label = "spectrum")
    val gradient = remember { Brush.horizontalGradient(listOf(AccentMint, AccentCyan, Color(0xff9d82ff))) }
    val shade = remember {
        Brush.verticalGradient(0.7f to Color.Transparent, 1f to Color.Black.copy(alpha = 0.82f))
    }
    LaunchedEffect(lifecycle,playing) {
        lifecycle.repeatOnLifecycle(Lifecycle.State.RESUMED) {
            var last = 0L
            var sampled = 0L
            while (isActive) {
                val time = withFrameNanos { it }
                if (time - last < 14_000_000L) continue
                val dt = ((time - last) * 1e-9f).coerceIn(0f,0.06f)
                last = time
                if (!playing) target.fill(0f)
                else if (time - sampled >= 31_000_000L) {
                    sampled = time
                    val sample = currentRead
                    withContext(Dispatchers.Default) { sample(target) }
                }
                val attack = 1f - exp(-dt * 31f)
                val decay = 1f - exp(-dt * 9f)
                var peak = 0f
                for (i in levels.indices) {
                    val delta = target[i] - levels[i]
                    levels[i] += delta * if (delta > 0) attack else decay
                    peak = max(peak, levels[i])
                }
                tick++
                if (!playing && peak < 0.005f) break
            }
        }
    }
    Canvas(Modifier.fillMaxSize().graphicsLayer()) {
        @Suppress("UNUSED_EXPRESSION")
        tick
        val t = expansion
        val h = size.height
        val w = size.width
        drawRect(shade)
        if (t > 0) drawRect(Color.Black.copy(alpha = t * 0.64f))
        val base = h * (0.926f - t * 0.38f)
        val pitch = w * 0.83f / levels.size
        val width = pitch * 0.52f
        for (i in levels.indices) {
            val x = w * 0.085f + (i + 0.5f) * pitch
            val v = levels[i].coerceIn(0f,1f)
            val height = h * (0.118f + 0.245f*t) * v
            val from = Offset(x,base-height)
            val to = Offset(x,base+height*(0.14f+0.48f*t))
            drawLine(gradient,from,to,width,StrokeCap.Round,alpha = 0.64f + v*0.36f)
            if (t > 0f) drawCircle(Color.White.copy(alpha = t*0.65f),width*0.24f,Offset(x,from.y-width*1.35f))
        }
    }
}
