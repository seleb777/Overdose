package com.overdose.player.audio

// Keep "Tyler, The Creator" and "Fear, and Loathing in Las Vegas" intact.
private val delimiter = Regex("""(?i)\s*(?:;|,\s+(?!(?:and|the)\b)|\s+(?:feat\.?|ft\.?|featuring|x|&)\s+)\s*""")

internal fun artistNames(credit: String): List<String> =
    credit.trim().split(delimiter).map { it.trim() }.filter { it.isNotBlank() }
        .distinctBy { it.lowercase() }.ifEmpty { listOf("Неизвестный исполнитель") }

internal fun creditedTo(credit: String, artist: String): Boolean =
    credit.trim().equals(artist, ignoreCase = true) || artistNames(credit).any { it.equals(artist, ignoreCase = true) }
