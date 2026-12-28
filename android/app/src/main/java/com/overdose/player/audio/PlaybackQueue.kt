package com.overdose.player.audio

import kotlin.random.Random

/** Snapshot the selected collection. Search changes must not reorder a playing queue. */
internal class PlaybackQueue<T : Any>(private val random: Random = Random.Default) {
    private var original = emptyList<T>()
    var order: List<T> = emptyList()
        private set
    private var cursor = 0

    fun start(items: List<T>, first: T?, mix: Boolean): T {
        require(items.isNotEmpty())
        original = items
        val selected = first ?: if (mix) items.random(random) else items.first()
        val index = items.indexOf(selected)
        require(index >= 0)
        order = if (mix) {
            val rest = items.toMutableList()
            rest.removeAt(index)
            rest.shuffle(random)
            listOf(selected) + rest
        } else items
        cursor = if (mix) 0 else index
        return selected
    }

    fun changeMode(mix: Boolean) {
        val current = order.getOrNull(cursor) ?: return
        start(original, current, mix)
    }

    // Advance on request, before decoding. Rapid taps count even while a file opens.
    fun move(delta: Int, automatic: Boolean = false): T? {
        if (order.isEmpty()) return null
        if (automatic && cursor == order.lastIndex) return null
        cursor = (cursor + delta + order.size) % order.size
        return order[cursor]
    }
}
