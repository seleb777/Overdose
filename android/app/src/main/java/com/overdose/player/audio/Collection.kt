package com.overdose.player.audio

import android.content.Context
import org.json.JSONArray
import org.json.JSONObject

/** Persist ordered URI lists. A temporarily unmounted volume must not erase membership. */
class CollectionStore(context: Context) {
    private val prefs = context.getSharedPreferences("library", Context.MODE_PRIVATE)

    fun favorites() = prefs.getStringSet("favorites", emptySet()).orEmpty().toSet()
    fun saveFavorites(keys: Set<String>) = prefs.edit().putStringSet("favorites", keys).apply()
    fun playlists(): Map<String, List<String>> = runCatching {
        val root = JSONObject(prefs.getString("playlists", "{}") ?: "{}")
        root.keys().asSequence().associateWith { key ->
            val list = root.getJSONArray(key)
            List(list.length()) { list.getString(it) }
        }
    }.getOrDefault(emptyMap())

    fun savePlaylists(lists: Map<String, List<String>>) {
        val root = JSONObject()
        lists.forEach { (name, keys) -> root.put(name, JSONArray(keys)) }
        prefs.edit().putString("playlists", root.toString()).apply()
    }
}

fun List<LocalTrack>.matching(query: String, format: String): List<LocalTrack> {
    val term = query.trim()
    if (term.isEmpty() && format == "Все") return this
    return filter {
        (format == "Все" || it.formatTag.equals(format, true)) &&
            (term.isEmpty() || it.title.contains(term, true) ||
                it.artist.contains(term, true) || it.album.contains(term, true))
    }
}

fun <T> List<T>.toggle(item: T) = if (item in this) this - item else this + item

fun <T> List<T>.adjacent(current: T, delta: Int, wrap: Boolean): T? {
    val index = indexOf(current)
    if (index < 0) return null
    return getOrNull(if (wrap) Math.floorMod(index + delta, size) else index + delta)
}

// Four stereo float stems, decoding/resampling buffers and overlap weights.
// ONNX additionally allocates model weights and large intermediate tensors.
internal fun separationBudget(durationMs: Long, rate: Int, neural: Boolean): Long {
    val seconds = durationMs.coerceIn(0, 86_400_000) / 1000 + 1
    val pcm = seconds * (48_000L * 48 + rate.coerceIn(8_000, 768_000) * 8L)
    val workspace = if (neural) 4096L else 128L
    return pcm + (workspace shl 20)
}
