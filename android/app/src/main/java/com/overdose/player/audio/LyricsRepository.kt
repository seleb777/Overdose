package com.overdose.player.audio

import android.content.Context
import org.json.JSONObject
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder
import java.nio.charset.StandardCharsets

object LyricsRepository {
    private val lrcRegex = Regex("""\[(\d{1,2}):(\d{2})(?:\.(\d{1,3}))?]\s*(.*)""")

    fun parseLrc(rawText: String): List<LyricLine> {
        val synced = mutableListOf<LyricLine>()
        val plain = mutableListOf<LyricLine>()

        rawText.lines().forEach { line ->
            val trimmed = line.trim()
            if (trimmed.isEmpty()) return@forEach
            val match = lrcRegex.matchEntire(trimmed)
            if (match != null) {
                val min = match.groupValues[1].toLongOrNull() ?: 0L
                val sec = match.groupValues[2].toLongOrNull() ?: 0L
                val fracStr = match.groupValues[3]
                val ms = when (fracStr.length) {
                    1 -> (fracStr.toLongOrNull() ?: 0L) * 100L
                    2 -> (fracStr.toLongOrNull() ?: 0L) * 10L
                    3 -> fracStr.toLongOrNull() ?: 0L
                    else -> 0L
                }
                val text = match.groupValues[4].trim()
                if (text.isNotEmpty()) {
                    synced.add(LyricLine(min * 60_000L + sec * 1_000L + ms, text))
                }
            } else if (!trimmed.startsWith("[")) {
                plain.add(LyricLine(-1L, trimmed))
            }
        }

        return if (synced.isNotEmpty()) synced.sortedBy { it.timeMs } else plain
    }

    fun loadLocalOrCachedLyrics(context: Context, track: LocalTrack): Pair<String, List<LyricLine>>? {
        // 1. Check sidecar .lrc next to the audio file
        val direct = track.directPath
        if (!direct.isNullOrBlank()) {
            val audioFile = File(direct)
            val lrcFile = File(audioFile.parentFile, "${audioFile.nameWithoutExtension}.lrc")
            if (lrcFile.exists() && lrcFile.canRead()) {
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
                setRequestProperty("User-Agent", "OverdosePlayer/0.5 (Android)")
            }

            val body = try {
                val code = conn.responseCode
                if (code !in 200..299) error("Текст не найден в LRCLIB (HTTP $code)")
                conn.inputStream.bufferedReader(StandardCharsets.UTF_8).use { reader ->
                    val buffer = CharArray(4096)
                    buildString {
                        while (true) {
                            val n = reader.read(buffer)
                            if (n < 0) break
                            check(length + n <= 2_000_000) { "Слишком большой ответ LRCLIB" }
                            append(buffer, 0, n)
                        }
                    }
                }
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
