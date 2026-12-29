package com.overdose.player.audio

import android.net.Uri
import org.json.JSONArray
import org.json.JSONObject
import java.util.Locale
import kotlin.math.roundToInt

data class ArtistRztSummary(
    val ratedCount: Int,
    val totalReleases: Int,
    val avgReviewed: Int?,
    val avgUnreviewed: Int?,
    val avgFounder: Int?,
    val bestTitle: String?,
    val bestScore: Int?,
    val bestIsTrack: Boolean
)

data class RztTopRelease(
    val title: String,
    val score: String,
    val url: String
)

data class LinkedArtistRzt(
    val url: String,
    val name: String,
    val avgScore: String = "",
    val releaseCount: String = "",
    val bio: String = "",
    val awards: List<String> = emptyList(),
    val topReleases: List<RztTopRelease> = emptyList()
)

fun artistRztKey(artist: String): String =
    "artist:${artist.trim().lowercase(Locale.ROOT)}"

fun rztReleaseKey(artist: String, title: String, trackMode: Boolean): String =
    JSONArray(
        listOf(
            trackMode,
            artist.trim().lowercase(Locale.ROOT),
            title.trim().lowercase(Locale.ROOT)
        )
    ).toString()

internal fun rztReleaseLookupKey(artist: String, title: String, trackMode: Boolean): String =
    "${if (trackMode) "t" else "a"}|${artist.trim().lowercase(Locale.ROOT)}|${title.trim().lowercase(Locale.ROOT)}"

/**
 * Pure generic grouping of items under every credited artist (splitting feat./ft./&/x
 * while preserving names like "Tyler, The Creator") and merging case variants canonically.
 */
fun <T> groupItemsByArtist(
    items: List<T>,
    artistOf: (T) -> String,
    keyOf: (T) -> String
): Map<String, List<T>> {
    val buckets = linkedMapOf<String, MutableList<T>>()
    val seenKeys = linkedMapOf<String, MutableSet<String>>()
    val displayVotes = linkedMapOf<String, MutableMap<String, Int>>()

    for (item in items) {
        val itemKey = keyOf(item)
        val names = artistNames(artistOf(item))
        for (rawName in names) {
            val lower = rawName.lowercase(Locale.ROOT)
            val seen = seenKeys.getOrPut(lower) { mutableSetOf() }
            if (seen.add(itemKey)) {
                buckets.getOrPut(lower) { mutableListOf() }.add(item)
            }
            val votes = displayVotes.getOrPut(lower) { linkedMapOf() }
            votes[rawName] = (votes[rawName] ?: 0) + 1
        }
    }

    return buckets.entries
        .map { (lower, list) ->
            val bestDisplay = displayVotes[lower]
                ?.maxByOrNull { it.value }
                ?.key
                ?: lower
            bestDisplay to list.toList()
        }
        .sortedBy { it.first.lowercase(Locale.ROOT) }
        .toMap(LinkedHashMap())
}

/**
 * Groups library tracks under every credited artist using [artistNames].
 */
fun groupTracksByArtist(tracks: List<LocalTrack>): Map<String, List<LocalTrack>> =
    groupItemsByArtist(tracks, { it.artist }, { it.key })

/**
 * Pure generic album grouping ordered newest year first then alphabetically.
 */
fun <T> groupItemsByAlbum(
    items: List<T>,
    albumOf: (T) -> String,
    yearOf: (T) -> Int
): List<Pair<String, List<T>>> =
    items
        .filter {
            val a = albumOf(it)
            a.isNotBlank() && a != "<unknown>" && a != "Без альбома"
        }
        .groupBy(albumOf)
        .entries
        .sortedWith(
            compareByDescending<Map.Entry<String, List<T>>> { entry ->
                entry.value.maxOfOrNull(yearOf) ?: 0
            }.thenBy { it.key.lowercase(Locale.ROOT) }
        )
        .map { it.key to it.value }

/**
 * Extracts distinct non-empty albums for an artist, ordered newest year first then alphabetically.
 */
fun artistAlbums(tracks: List<LocalTrack>): List<Pair<String, List<LocalTrack>>> =
    groupItemsByAlbum(tracks, { it.album }, { it.year })

/**
 * Pure RZT aggregation over pre-extracted 3-row scores `(reviewed, unreviewed, founder)`.
 */
fun aggregateArtistScores(
    releases: List<Triple<String, String, Boolean>>,
    readScores: (artist: String, title: String, isTrack: Boolean) -> Triple<Int?, Int?, Int?>?
): ArtistRztSummary {
    val reviewedScores = mutableListOf<Int>()
    val unreviewedScores = mutableListOf<Int>()
    val founderScores = mutableListOf<Int>()

    var ratedCount = 0
    var bestTitle: String? = null
    var bestScore: Int? = null
    var bestIsTrack = false
    val seenIds = mutableSetOf<String>()

    for ((relArtist, title, isTrack) in releases) {
        if (!seenIds.add(rztReleaseLookupKey(relArtist, title, isTrack))) continue
        val scores = readScores(relArtist, title, isTrack) ?: continue
        val s0 = scores.first?.takeIf { it in 0..100 }
        val s1 = scores.second?.takeIf { it in 0..100 }
        val s2 = scores.third?.takeIf { it in 0..100 }
        if (s0 == null && s1 == null && s2 == null) continue

        ratedCount++
        if (s0 != null) reviewedScores.add(s0)
        if (s1 != null) unreviewedScores.add(s1)
        if (s2 != null) founderScores.add(s2)

        val primary = s0 ?: s1 ?: s2 ?: continue
        if (bestScore == null || primary > bestScore!!) {
            bestScore = primary
            bestTitle = title
            bestIsTrack = isTrack
        }
    }

    return ArtistRztSummary(
        ratedCount = ratedCount,
        totalReleases = seenIds.size,
        avgReviewed = reviewedScores.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
        avgUnreviewed = unreviewedScores.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
        avgFounder = founderScores.takeIf { it.isNotEmpty() }?.average()?.roundToInt(),
        bestTitle = bestTitle,
        bestScore = bestScore,
        bestIsTrack = bestIsTrack
    )
}

/**
 * Aggregates cached offline RZT ratings across all of an artist's local albums and tracks.
 */
fun aggregateArtistRzt(
    artist: String,
    tracks: List<LocalTrack>,
    readRecord: (String) -> JSONObject?
): ArtistRztSummary {
    val albums = artistAlbums(tracks)
    val releases = buildList {
        for ((albumName, albumTracks) in albums) {
            val albumArtist = albumTracks.firstOrNull()?.let { artistNames(it.artist).first() } ?: artist
            add(Triple(albumArtist, albumName, false))
        }
        for (track in tracks) {
            add(Triple(track.artist, track.title, true))
        }
    }
    return aggregateArtistScores(releases) { relArtist, title, isTrack ->
        val rec = readRecord(rztReleaseKey(relArtist, title, isTrack))
            ?: if (!isTrack && !relArtist.equals(artist, ignoreCase = true)) {
                readRecord(rztReleaseKey(artist, title, false))
            } else null
        val rows = rec?.optJSONArray("rows")?.takeIf { it.length() == 3 } ?: return@aggregateArtistScores null
        Triple(
            rows.optJSONArray(0)?.optString(0)?.toIntOrNull(),
            rows.optJSONArray(1)?.optString(0)?.toIntOrNull(),
            rows.optJSONArray(2)?.optString(0)?.toIntOrNull()
        )
    }
}

private val VALID_ARTIST_SEGMENTS = setOf("author", "artist", "artists", "musician", "performer")

fun validArtistUrl(url: String): Boolean {
    val clean = url.trim()
    val prefix = when {
        clean.startsWith("https://risazatvorchestvo.com/") -> "https://risazatvorchestvo.com/"
        clean.startsWith("https://www.risazatvorchestvo.com/") -> "https://www.risazatvorchestvo.com/"
        else -> return false
    }
    val path = clean.removePrefix(prefix).substringBefore('?').substringBefore('#')
    val segments = path.split('/').filter { it.isNotBlank() }
    return segments.size >= 2 && segments.first().lowercase(Locale.ROOT) in VALID_ARTIST_SEGMENTS
}

fun validArtistPath(uri: Uri): Boolean {
    if (uri.scheme != "https") return false
    if (uri.host !in setOf("risazatvorchestvo.com", "www.risazatvorchestvo.com")) return false
    if (uri.port != -1 || uri.userInfo != null) return false
    val first = uri.pathSegments.firstOrNull()?.lowercase(Locale.ROOT) ?: return false
    return uri.pathSegments.size >= 2 && first in VALID_ARTIST_SEGMENTS
}

fun parseArtistPagePayload(parsed: JSONObject?, url: String, pageTitle: String): LinkedArtistRzt? {
    if (parsed == null) return null
    val titleClean = pageTitle
        .substringBefore(" | ")
        .substringBefore(" — Риса")
        .substringBefore(" - Риса")
        .trim()
    if (titleClean.contains("captcha", true) || titleClean.contains("not a robot", true)) {
        return null
    }
    val name = parsed.optString("name").trim().ifBlank { titleClean }
    if (name.isBlank() || name.contains("не найдена", true)) return null

    val avgScore = parsed.optString("avgScore").trim()
        .takeIf { it.toIntOrNull() in 1..100 }
        .orEmpty()
    val releaseCount = parsed.optString("releaseCount").trim().take(40)
    val bio = parsed.optString("bio").trim().take(240)

    val awards = mutableListOf<String>()
    val awardsArr = parsed.optJSONArray("awards")
    if (awardsArr != null) {
        for (i in 0 until awardsArr.length().coerceAtMost(6)) {
            val item = awardsArr.optString(i).trim()
            if (item.isNotBlank() && item !in awards) awards.add(item.take(48))
        }
    }

    val topReleases = mutableListOf<RztTopRelease>()
    val relArr = parsed.optJSONArray("topReleases")
    if (relArr != null) {
        for (i in 0 until relArr.length().coerceAtMost(8)) {
            val obj = relArr.optJSONObject(i) ?: continue
            val rTitle = obj.optString("title").trim()
            val rScore = obj.optString("score").trim()
            val rUrl = obj.optString("url").trim()
            if (rTitle.isNotBlank()) {
                topReleases.add(RztTopRelease(rTitle.take(80), rScore.take(4), rUrl))
            }
        }
    }

    return LinkedArtistRzt(
        url = url,
        name = name.take(100),
        avgScore = avgScore,
        releaseCount = releaseCount,
        bio = bio,
        awards = awards,
        topReleases = topReleases
    )
}

fun serializeLinkedArtistJson(data: LinkedArtistRzt): String {
    val root = JSONObject()
        .put("url", data.url)
        .put("name", data.name)
        .put("avgScore", data.avgScore)
        .put("releaseCount", data.releaseCount)
        .put("bio", data.bio)
        .put("awards", JSONArray(data.awards))
    val rels = JSONArray()
    for (r in data.topReleases) {
        rels.put(
            JSONObject()
                .put("title", r.title)
                .put("score", r.score)
                .put("url", r.url)
        )
    }
    root.put("topReleases", rels)
    return root.toString()
}

fun parseLinkedArtistJson(raw: String?): LinkedArtistRzt? {
    if (raw.isNullOrBlank()) return null
    return runCatching {
        val obj = JSONObject(raw)
        val url = obj.optString("url").trim()
        val name = obj.optString("name").trim()
        if (url.isBlank() || name.isBlank()) return null
        val awards = mutableListOf<String>()
        val awardsArr = obj.optJSONArray("awards")
        if (awardsArr != null) {
            for (i in 0 until awardsArr.length()) {
                val item = awardsArr.optString(i).trim()
                if (item.isNotBlank()) awards.add(item)
            }
        }
        val topReleases = mutableListOf<RztTopRelease>()
        val relArr = obj.optJSONArray("topReleases")
        if (relArr != null) {
            for (i in 0 until relArr.length()) {
                val r = relArr.optJSONObject(i) ?: continue
                val t = r.optString("title").trim()
                if (t.isNotBlank()) {
                    topReleases.add(
                        RztTopRelease(t, r.optString("score").trim(), r.optString("url").trim())
                    )
                }
            }
        }
        LinkedArtistRzt(
            url = url,
            name = name,
            avgScore = obj.optString("avgScore").trim(),
            releaseCount = obj.optString("releaseCount").trim(),
            bio = obj.optString("bio").trim(),
            awards = awards,
            topReleases = topReleases
        )
    }.getOrNull()
}
