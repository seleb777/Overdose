package com.overdose.player.ui

internal fun shouldCollapse(fraction: Float, heightDp: Float, velocityDp: Float): Boolean {
    val distance = fraction * heightDp
    if (velocityDp < -850f) return false
    return distance >= minOf(120f, 0.20f * heightDp) ||
        (distance >= 24f && velocityDp >= 850f)
}

// Positive is next. A fast reversal cancels an otherwise long swipe.
internal fun trackSwipe(distanceDp: Float, velocityDp: Float): Int {
    val distance = kotlin.math.abs(distanceDp)
    val speed = kotlin.math.abs(velocityDp)
    if (distance < 22f || (distance < 64f && speed < 850f)) return 0
    if (speed >= 850f && velocityDp * distanceDp < 0f) return 0
    return if (distanceDp > 0f) -1 else 1
}
