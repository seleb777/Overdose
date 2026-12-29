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
import com.overdose.player.audio.PeqBand
import com.overdose.player.audio.PeqResponse
import com.overdose.player.ui.theme.*
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.roundToInt

private const val EQ_MIN_HZ = 20.0
private const val EQ_MAX_HZ = 20_000.0
private val EQ_LOG_MIN = ln(EQ_MIN_HZ)
private val EQ_LOG_SPAN = ln(EQ_MAX_HZ / EQ_MIN_HZ)

internal fun gainAt(y: Float, height: Float): Float =
    (12f - 24f * (y / height.coerceAtLeast(1f)).coerceIn(0f, 1f)).roundToInt().toFloat()

internal fun gainHalfDbAt(y: Float, height: Float): Float {
    val raw = 12f - 24f * (y / height.coerceAtLeast(1f)).coerceIn(0f, 1f)
    return (raw * 2f).roundToInt() / 2f
}

internal fun freqToX(freqHz: Float, width: Float): Float {
    val clamped = freqHz.toDouble().coerceIn(EQ_MIN_HZ, EQ_MAX_HZ)
    return (width * ((ln(clamped) - EQ_LOG_MIN) / EQ_LOG_SPAN)).toFloat()
}

internal fun xToFreq(x: Float, width: Float): Float {
    val frac = (x / width.coerceAtLeast(1f)).coerceIn(0f, 1f)
    val hz = exp(EQ_LOG_MIN + frac * EQ_LOG_SPAN).toFloat()
    return when {
        hz < 100f -> hz.roundToInt().toFloat()
        hz < 1000f -> (hz / 5f).roundToInt() * 5f
        hz < 10_000f -> (hz / 50f).roundToInt() * 50f
        else -> (hz / 100f).roundToInt() * 100f
    }.coerceIn(20f, 20_000f)
}

/**
 * Interactive log-frequency (20 Hz – 20 kHz) canvas plotting the exact combined RBJ biquad
 * magnitude response of all active PEQ bands, with draggable nodes (X = frequency, Y = gain).
 */
@Composable
internal fun EqualizerCurve(
    bands: List<PeqBand>,
    selectedBand: Int,
    enabled: Boolean,
    sampleRate: Int,
    onSelect: (Int) -> Unit,
    onDrag: (Int, Float, Float) -> Unit
) {
    val latestBands by rememberUpdatedState(bands)
    val latestSelect by rememberUpdatedState(onSelect)
    val latestDrag by rememberUpdatedState(onDrag)
    val color = if (enabled) Accent else Muted
    val gridColor = Muted
    val inkColor = Ink
    val panelColor = Panel
    val sr = sampleRate.coerceAtLeast(44_100)
    val curve = remember { Path() }
    val fill = remember { Path() }

    Canvas(
        Modifier
            .fillMaxWidth()
            .height(176.dp)
            .padding(horizontal = 8.dp, vertical = 14.dp)
            .pointerInput(Unit) {
                awaitEachGesture {
                    val down = awaitFirstDown()
                    val w = size.width.toFloat().coerceAtLeast(1f)
                    val h = size.height.toFloat().coerceAtLeast(1f)
                    val hitRadius = 26.dp.toPx()

                    var bestIdx = -1
                    var bestDist = Float.MAX_VALUE
                    latestBands.forEachIndexed { idx, band ->
                        val cx = freqToX(band.freqHz, w)
                        val cy = ((12f - band.gainDb.coerceIn(-12f, 12f)) / 24f) * h
                        val dist = (down.position - Offset(cx, cy)).getDistance()
                        if (dist < bestDist) {
                            bestDist = dist
                            bestIdx = idx
                        }
                    }
                    if (bestIdx < 0 || bestDist > hitRadius) return@awaitEachGesture

                    down.consume()
                    latestSelect(bestIdx)
                    var curFreq = latestBands[bestIdx].freqHz
                    var curGain = latestBands[bestIdx].gainDb
                    drag(down.id) { event ->
                        event.consume()
                        val nextFreq = xToFreq(event.position.x, w)
                        val nextGain = gainHalfDbAt(event.position.y, h)
                        if (nextFreq != curFreq || nextGain != curGain) {
                            curFreq = nextFreq
                            curGain = nextGain
                            latestDrag(bestIdx, nextFreq, nextGain)
                        }
                    }
                }
            }
    ) {
        val w = size.width
        val h = size.height
        val zeroY = h * 0.5f

        // Horizontal dB gridlines (+12, +6, 0, -6, -12 dB)
        repeat(5) { i ->
            val y = h * i / 4f
            drawLine(
                gridColor.copy(alpha = if (i == 2) 0.55f else 0.18f),
                Offset(0f, y),
                Offset(w, y),
                1.dp.toPx()
            )
        }

        // Logarithmic vertical frequency gridlines (50, 100, 250, 1k, 4k, 10k Hz)
        for (gridHz in floatArrayOf(50f, 100f, 250f, 1000f, 4000f, 10_000f)) {
            val gx = freqToX(gridHz, w)
            drawLine(
                gridColor.copy(alpha = 0.14f),
                Offset(gx, 0f),
                Offset(gx, h),
                1.dp.toPx()
            )
        }

        // Exact combined biquad magnitude response curve
        val samples = 120
        curve.reset()
        fill.reset()
        for (i in 0..samples) {
            val frac = i.toFloat() / samples
            val x = w * frac
            val hz = exp(EQ_LOG_MIN + frac * EQ_LOG_SPAN)
            val db = PeqResponse.magnitudeDb(bands, hz, sr).toFloat().coerceIn(-12f, 12f)
            val y = ((12f - db) / 24f) * h
            if (i == 0) {
                curve.moveTo(x, y)
                fill.moveTo(x, zeroY)
                fill.lineTo(x, y)
            } else {
                curve.lineTo(x, y)
                fill.lineTo(x, y)
            }
        }
        fill.lineTo(w, zeroY)
        fill.close()

        drawPath(fill, color.copy(alpha = if (enabled) 0.14f else 0.05f))
        drawPath(curve, color, style = Stroke(2.dp.toPx()))

        // Control nodes for each band
        bands.forEachIndexed { idx, band ->
            val x = freqToX(band.freqHz, w)
            val y = ((12f - band.gainDb.coerceIn(-12f, 12f)) / 24f) * h
            val isSelected = idx == selectedBand
            val nodeColor = when {
                !band.enabled -> gridColor.copy(alpha = 0.55f)
                isSelected -> inkColor
                else -> color
            }
            if (isSelected) {
                drawCircle(color.copy(alpha = 0.35f), 11.dp.toPx(), Offset(x, y))
                drawCircle(color, 7.dp.toPx(), Offset(x, y), style = Stroke(2.dp.toPx()))
            }
            if (band.enabled) {
                drawCircle(nodeColor, if (isSelected) 4.5.dp.toPx() else 4.dp.toPx(), Offset(x, y))
            } else {
                drawCircle(panelColor, 4.dp.toPx(), Offset(x, y))
                drawCircle(nodeColor, 4.dp.toPx(), Offset(x, y), style = Stroke(1.5.dp.toPx()))
            }
        }
    }
}
