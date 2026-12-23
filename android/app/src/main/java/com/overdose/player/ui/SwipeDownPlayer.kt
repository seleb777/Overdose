package com.overdose.player.ui

import androidx.activity.compose.BackHandler
import androidx.compose.animation.core.animate
import androidx.compose.animation.core.spring
import androidx.compose.foundation.gestures.detectVerticalDragGestures
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableFloatStateOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.rememberUpdatedState
import androidx.compose.runtime.setValue
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.graphicsLayer
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.input.pointer.util.VelocityTracker
import androidx.compose.ui.unit.dp
import kotlinx.coroutines.Job
import kotlinx.coroutines.launch

@Composable
internal fun SwipeDownPlayer(onDismiss: () -> Unit, reveal: androidx.compose.runtime.MutableState<Boolean>, content: @Composable (() -> Unit) -> Unit) {
    val scope = rememberCoroutineScope()
    val dismiss by rememberUpdatedState(onDismiss)
    var fraction by remember { mutableFloatStateOf(0f) }
    var closing by remember { mutableStateOf(false) }
    var motion by remember { mutableStateOf<Job?>(null) }

    fun settle(close: Boolean, speed: Float = 0f) {
        if (closing) return
        closing = close
        reveal.value = true
        motion?.cancel()
        motion = scope.launch {
            animate(
                initialValue = fraction,
                targetValue = if (close) 1f else 0f,
                initialVelocity = speed.coerceIn(-4f, 4f),
                animationSpec = spring(dampingRatio = 1f, stiffness = 420f, visibilityThreshold = 0.001f)
            ) { value, _ -> fraction = value.coerceIn(0f, 1f) }
            reveal.value = false
            if (close) dismiss()
        }
    }

    BackHandler { settle(true) }
    // The stationary parent tracks touch coordinates and blocks taps through to
    // the library. Horizontal drags consumed by the cover or seek bar cancel this drag.
    Box(Modifier.fillMaxSize().pointerInput(Unit) {
        val tracker = VelocityTracker()
        detectVerticalDragGestures(
            onDragStart = {
                if (!closing) motion?.cancel()
                reveal.value = true
                tracker.resetTracking()
            },
            onVerticalDrag = { change, delta ->
                if (!closing) {
                    tracker.addPosition(change.uptimeMillis, change.position)
                    fraction = (fraction + delta / size.height.coerceAtLeast(1)).coerceIn(0f, 1f)
                }
            },
            onDragEnd = {
                val speed = tracker.calculateVelocity().y
                val height = size.height.coerceAtLeast(1)
                val close = shouldCollapse(fraction, height / density, speed / density)
                settle(close, speed / height)
            },
            onDragCancel = { settle(false) }
        )
    }) {
        Box(Modifier.fillMaxSize().graphicsLayer { translationY = size.height * fraction }) {
            content { settle(true) }
        }
    }
}
