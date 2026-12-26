package com.overdose.player.audio

private val whitespace = Regex("\\s+")
private val separators = Regex("""\s+[–—−-]\s+""")
private val extra = Regex("""(?i)\s*(?:\((?:single|сингл|ep|альбом)\)|\s+-\s+single)$""")

private fun normalize(text: String) = text.lowercase().replace('ё','е')
    .replace('’','\'').replace('–','-').replace('—','-')
    .replace(whitespace, " ").trim().replace(extra, "").trim()

private val guestSuffix = Regex("""(?i)\s*\((?:ft\.?|feat\.?|featuring)\s+([^()]+)\)\s*$""")

private fun identity(artist: String, title: String): Pair<String, List<String>> {
    val guests = guestSuffix.find(title)
    val credits = artistNames(artist) + guests?.let { artistNames(it.groupValues[1]) }.orEmpty()
    return normalize(title.replace(guestSuffix, "")) to credits.map(::normalize).distinct().sorted()
}

// RZT names release pages "Artist – Title | ..." or "Artist — Title: рецензии ...".
internal fun matchesRelease(artist: String, title: String, pageTitle: String): Boolean {
    val name = pageTitle.substringBefore(" | ").substringBefore(": рецензии").substringBefore(": оценки")
    val expected = identity(artist, title)
    if (expected.first.isEmpty() || artist.isBlank()) return false
    return separators.findAll(name).any { split ->
        val credit = name.substring(0, split.range.first)
        val song = name.substring(split.range.last + 1)
        credit.isNotBlank() && identity(credit, song) == expected
    }
}

internal fun releaseSlug(title: String): String {
    val ru = "абвгдеёжзийклмнопрстуфхцчшщъыьэюя"
    val latin = listOf("a","b","v","g","d","e","e","zh","z","i","y","k","l","m","n","o","p",
        "r","s","t","u","f","h","ts","ch","sh","sch","","y","","e","yu","ya")
    return buildString {
        for (c in normalize(title)) {
            val i = ru.indexOf(c)
            when {
                i >= 0 -> append(latin[i])
                c in 'a'..'z' || c in '0'..'9' -> append(c)
                else -> append('-')
            }
        }
    }.replace(Regex("-+"),"-").trim('-')
}

internal fun releaseTag(raw: String?): String? {
    val result = Regex("""^([12]\d{3})(?:[-./]?(\d\d)[-./]?(\d\d))?""").find(raw.orEmpty().trim()) ?: return null
    val (y, m, d) = result.destructured
    return runCatching { java.time.LocalDate.of(y.toInt(), m.toInt(), d.toInt()).toString() }.getOrDefault(y)
}

internal fun validType(kind: String, track: Boolean) =
    if (track) kind == "track" || kind == "single" else kind == "album" || kind == "ep"
