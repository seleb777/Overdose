package com.overdose.player.ui

internal fun shouldCollapse(fraction: Float, heightDp: Float, velocityDp: Float): Boolean {
    val distance = fraction * heightDp
    if (velocityDp < -850f) return false
    return distance >= minOf(120f, 0.20f * heightDp) ||
        (distance >= 24f && velocityDp >= 850f)
}
