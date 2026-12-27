package com.overdose.player.audio
import com.overdose.player.BuildConfig

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object LyricsRepository {
    private val stamp = Regex("""\[(\d{1,3}):([0-5]\d)(?:[.:](\d{1,3}))?]""")
    private val offset = Regex("""(?i)\[offset:\s*([+-]?\d+)\s*]""")

    fun parseLrc(rawText: String): List<LyricLine> {
        val synced = mutableListOf<LyricLine>()
        val plain = mutableListOf<LyricLine>()
        var advance = 0L
        for (raw in rawText.removePrefix("\uFEFF").lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            val shift = offset.matchEntire(line)
            if (shift != null) {
                advance = shift.groupValues[1].toIntOrNull()?.toLong() ?: 0L
                continue
            }
            if (!line.startsWith('[')) {
                plain.add(LyricLine(-1L, line))
                continue
            }
            var index = 0
            val times = mutableListOf<Long>()
            while (true) {
                val match = stamp.matchAt(line, index) ?: break
                val (minutes, seconds, fraction) = match.destructured
                times.add(minutes.toLong() * 60_000L + seconds.toLong() * 1_000L +
                    fraction.padEnd(3, '0').toLong())
                index = match.range.last + 1
                while (index < line.length && line[index].isWhitespace()) index++
            }
            if (times.isEmpty() || index == line.length) continue
            val text = line.substring(index)
            for (time in times) synced.add(LyricLine(time, text))
        }
        if (synced.isEmpty()) return plain
        // Bilingual lines with the same timestamp are highlighted and scrolled as one block.
        return synced.groupBy { (it.timeMs - advance).coerceAtLeast(0L) }.toSortedMap().map { (ms, group) ->
            LyricLine(ms, group.distinctBy { it.text }.joinToString("\n") { it.text })
        }
    }

    fun loadLocalOrCachedLyrics(context: Context, track: LocalTrack): Pair<String, List<LyricLine>>? {
        // 1. Check sidecar .lrc next to the audio file
        val direct = track.directPath
        if (!direct.isNullOrBlank()) {
            val audioFile = File(direct)
            val lrcFile = File(audioFile.parentFile, "${audioFile.nameWithoutExtension}.lrc")
            if (lrcFile.canRead() && lrcFile.length() in 1..2_000_000L) {
                val parsed = parseLrc(lrcFile.readText(StandardCharsets.UTF_8))
                if (parsed.isNotEmpty()) {
                    return "Локальный .lrc" to parsed
                }
            }
        }

        // 2. Check local cache
        val cacheFile = cacheFileFor(context, track)
        if (cacheFile.exists()) {
            val parsed = parseLrc(cacheFile.readText(StandardCharsets.UTF_8))
            if (parsed.isNotEmpty()) {
                return "Кэш (LRCLIB)" to parsed
            }
        }
        return null
    }

    fun fetchFromLrclib(context: Context, track: LocalTrack): Result<Pair<String, List<LyricLine>>> {
        return runCatching {
            val cleanTitle = track.title
                .replace(Regex("""\s*\([^)]*\)"""), "")
                .replace(Regex("""\s*\[[^]]*]"""), "")
                .trim()
            val cleanArtist = if (track.artist == "Неизвестный исполнитель" || track.artist == "Локальный файл") {
                ""
            } else {
                track.artist.trim()
            }

            val qTitle = URLEncoder.encode(cleanTitle, "UTF-8")
            val qArtist = URLEncoder.encode(cleanArtist, "UTF-8")
            val endpoint = if (cleanArtist.isNotEmpty()) {
                "https://lrclib.net/api/get?artist_name=$qArtist&track_name=$qTitle"
            } else {
                "https://lrclib.net/api/search?q=$qTitle"
            }

            val conn = (URL(endpoint).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "OverdosePlayer/${BuildConfig.VERSION_NAME} (Android)")
            }

            val body = try {
                val code = conn.responseCode
                if (code !in 200..299) error("Текст не найден в LRCLIB (HTTP $code)")

                conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { it.readText() }
            } finally {
                conn.disconnect()
            }

            val jsonObj = if (body.trimStart().startsWith("[")) {
                val arr = org.json.JSONArray(body)
                if (arr.length() == 0) error("Текст для этого трека не найден")
                arr.getJSONObject(0)
            } else {
                JSONObject(body)
            }

            val synced = jsonObj.optString("syncedLyrics", "").takeIf { it.isNotBlank() && it != "null" }
            val plain = jsonObj.optString("plainLyrics", "").takeIf { it.isNotBlank() && it != "null" }
            val chosen = synced ?: plain ?: error("В базе нет текста для этого трека")

            cacheFileFor(context, track).apply {
                parentFile?.mkdirs()
                writeText(chosen, StandardCharsets.UTF_8)
            }

            val label = if (synced != null) "LRCLIB · синхронизирован" else "LRCLIB · текст"
            label to parseLrc(chosen)
        }
    }

    private fun cacheFileFor(context: Context, track: LocalTrack): File {
        val safeKey = "${track.artist}_${track.title}".hashCode().toUInt().toString(16)
        return File(File(context.cacheDir, "lyrics"), "$safeKey.lrc")
    }
}
