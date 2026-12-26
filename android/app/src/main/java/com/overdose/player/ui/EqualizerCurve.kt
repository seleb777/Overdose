package com.overdose.player.ui

import androidx.compose.foundation.Canvas
import androidx.compose.foundation.gestures.awaitEachGesture
import androidx.compose.foundation.gestures.awaitFirstDown
import androidx.compose.foundation.gestures.drag
import androidx.compose.foundation.layout.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Path
import androidx.compose.ui.graphics.drawscope.Stroke
import androidx.compose.ui.input.pointer.pointerInput
import androidx.compose.ui.unit.dp
import com.overdose.player.ui.theme.*
import kotlin.math.roundToInt

internal fun gainAt(y: Float, height: Float): Float =
    (12f - 24f * (y / height.coerceAtLeast(1f)).coerceIn(0f, 1f)).roundToInt().toFloat()

// Control points are the five gain settings, not a measured frequency response.
@Composable
internal fun EqualizerCurve(bands: List<Float>, enabled: Boolean, edit: (Int, Float) -> Unit) {
    val latest by rememberUpdatedState(bands)
    val adjust by rememberUpdatedState(edit)
    val color = if (enabled) Accent else Muted
    val curve = remember { Path() }
    Canvas(Modifier.fillMaxWidth().height(152.dp).padding(horizontal = 16.dp, vertical = 20.dp)
        .pointerInput(Unit) {
            awaitEachGesture {
                val down = awaitFirstDown()
                val step = size.width.toFloat() / latest.lastIndex
                val band = (down.position.x / step).roundToInt().coerceIn(latest.indices)
                val center = Offset(band * step, (12f - latest[band]) / 24f * size.height)
                if ((down.position - center).getDistance() > 24.dp.toPx()) return@awaitEachGesture
                down.consume()
                var gain = latest[band]
                drag(down.id) { event ->
                    event.consume()
                    val next = gainAt(event.position.y, size.height.toFloat())
                    if (next != gain) {
                        gain = next
                        adjust(band, gain)
                    }
                }
            }
        }) {
        repeat(5) { i ->
            val y = size.height * i / 4
            drawLine(Muted.copy(alpha = if (i == 2) .55f else .18f),
                Offset(0f, y), Offset(size.width, y), 1.dp.toPx())
        }
        val step = size.width / bands.lastIndex
        curve.reset()
        var lastY = 0f
        bands.forEachIndexed { i, db ->
            val y = (12f - db) / 24f * size.height
            val mid = (i - .5f) * step
            if (i == 0) curve.moveTo(0f, y)
            else curve.cubicTo(mid, lastY, mid, y, i * step, y)
            lastY = y
            drawCircle(color, 5.dp.toPx(), Offset(i * step, y))
        }
        drawPath(curve, color, style = Stroke(2.dp.toPx()))
    }
}
