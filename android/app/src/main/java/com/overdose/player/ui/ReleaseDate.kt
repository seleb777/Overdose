package com.overdose.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Paint
import android.graphics.Rect
import android.media.MediaMetadataRetriever
import android.net.Uri
import androidx.compose.foundation.Canvas
import androidx.compose.foundation.layout.*
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.*
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.geometry.Offset
import androidx.compose.ui.graphics.Color
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.audio.LocalTrack
import com.overdose.player.audio.artistNames
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.time.LocalDate
import java.time.format.DateTimeFormatter
import java.util.Locale

internal fun releaseTag(raw: String?): String? {
    val match = Regex("""^([12]\d{3})(?:[-./]?(\d\d)[-./]?(\d\d))?""").find(raw.orEmpty().trim()) ?: return null
    val (y,m,d) = match.destructured
    return runCatching { LocalDate.of(y.toInt(),m.toInt(),d.toInt()).toString() }.getOrDefault(y)
}

private fun localDate(context: Context, track: LocalTrack): String? {
    val reader = MediaMetadataRetriever()
    return try {
        reader.setDataSource(context, track.contentUri)
        releaseTag(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_DATE))
            ?: releaseTag(reader.extractMetadata(MediaMetadataRetriever.METADATA_KEY_YEAR))
    } catch (_: Exception) { null } finally { runCatching { reader.release() } }
}

private fun catalogDate(track: LocalTrack, album: Boolean): String? {
    val artist = track.artist.trim()
    val title = (if (album) track.album else track.title).trim()
    val kind = if (album) "album" else "song"
    val url = URL("https://itunes.apple.com/search?entity=$kind&limit=25&term=" + Uri.encode("$artist $title"))
    val c = url.openConnection() as HttpURLConnection
    try {
        c.connectTimeout = 6000
        c.readTimeout = 8000
        val rows = JSONObject(c.inputStream.bufferedReader().use { it.readText() }).getJSONArray("results")
        for (i in 0 until rows.length()) {
            val row = rows.getJSONObject(i)
            if (!row.optString("artistName").equals(artist,true)) continue
            if (!row.optString(if (album) "collectionName" else "trackName").equals(title,true)) continue
            val date = releaseTag(row.optString("releaseDate")) ?: continue
            if (date.length == 10 && (track.year <= 0 || date.startsWith(track.year.toString()))) return date
        }
        return null
    } finally { c.disconnect() }
}

private fun dots(year: String): List<Offset> {
    val bitmap = Bitmap.createBitmap(176, 44, Bitmap.Config.ALPHA_8)
    val paint = Paint().apply { textSize = 64f; isFakeBoldText = true; color = android.graphics.Color.WHITE }
    val bounds = Rect()
    paint.getTextBounds(year, 0, year.length, bounds)
    android.graphics.Canvas(bitmap).apply {
        scale(174f / bounds.width(), 42f / bounds.height())
        drawText(year, 0.5f - bounds.left, 1f - bounds.top, paint)
    }
    return buildList {
        for (y in 0 until 44) for (x in 0 until 176)
            if (bitmap.getPixel(x,y) ushr 24 != 0) add(Offset(x + 0.5f,y + 0.5f))
    }
}

@Composable
internal fun ReleaseDate(track: LocalTrack, album: Boolean, artist: String = track.artist) = key(track.contentUri, album) {
    val context = LocalContext.current
    val ratings = remember { context.getSharedPreferences("rzt", Context.MODE_PRIVATE) }
    val ratingKey = ratingId(artist,if (album) track.album else track.title,!album)
    fun rztDate() = ratings.getString(ratingKey,null)?.let { JSONObject(it).optString("date") }?.takeIf { it.length == 10 }
    val albumDate = remember(ratingKey,track.album) {
        if (album || track.album.isBlank()) null else (listOf(artist) + artistNames(artist)).firstNotNullOfOrNull { name ->
            ratings.getString(ratingId(name,track.album,false),null)?.let { JSONObject(it).optString("date") }
                ?.takeIf { it.length == 10 }
        }
    }
    var imported by remember(ratingKey) { mutableStateOf(rztDate()) }
    DisposableEffect(ratingKey) {
        val listener = android.content.SharedPreferences.OnSharedPreferenceChangeListener { _, changed ->
            if (changed == ratingKey) imported = rztDate()
        }
        ratings.registerOnSharedPreferenceChangeListener(listener)
        onDispose { ratings.unregisterOnSharedPreferenceChangeListener(listener) }
    }
    val prefs = remember { context.getSharedPreferences("release_dates", Context.MODE_PRIVATE) }
    val id = if (album) "album|"+track.artist+"|"+track.album else "song|"+track.contentUri+"|"+track.title
    var date by remember { mutableStateOf(releaseTag(track.year.toString())) }
    var online by remember { mutableStateOf(false) }
    var busy by remember { mutableStateOf(true) }
    var message by remember { mutableStateOf("") }
    val scope = rememberCoroutineScope()
    LaunchedEffect(id) {
        val tag = withContext(Dispatchers.IO) { localDate(context,track) }
        val saved = prefs.getString(id,null)
        online = tag?.length != 10 && saved != null
        date = if (online) saved else tag ?: date
        busy = false
    }
    Column(Modifier.fillMaxWidth().padding(vertical = 18.dp)) {
        val albumFallback = date == null && imported == null && albumDate != null
        Text(if (albumFallback) "Дата выхода альбома" else "Дата релиза", color = TextPrimary, fontSize = 17.sp)
        val fromRzt = date?.length != 10 && imported != null
        val value = if (fromRzt) imported else date ?: albumDate
        if (value != null) {
            val pixels = remember(value) { dots(value.take(4)) }
            Spacer(Modifier.height(16.dp))
            Canvas(Modifier.fillMaxWidth().aspectRatio(4f)) {
                val step = size.width / 176f
                for (p in pixels) drawCircle(Color.White, step * 0.44f, p * step)
            }
            if (value.length == 10) {
                val day = LocalDate.parse(value).format(DateTimeFormatter.ofPattern("d MMMM", Locale("ru")))
                Text(day, Modifier.align(Alignment.End).padding(top = 6.dp), color = TextPrimary,
                    fontWeight = FontWeight.Bold, fontSize = 18.sp)
            }
        }
        if (fromRzt || albumFallback) Text("По данным РЗТ", color = TextSecondary, fontSize = 12.sp)
        if (online) Text("По данным iTunes", color = TextSecondary, fontSize = 12.sp)
        if (value?.length != 10 || albumFallback) {
            if (message.isNotBlank()) Text(message, color = TextSecondary)
            TextButton(enabled = !busy, onClick = {
                busy = true
                scope.launch {
                    try {
                        val found = withContext(Dispatchers.IO) { catalogDate(track,album) }
                        if (found != null) {
                            prefs.edit().putString(id,found).apply()
                            date = found
                            online = true
                        } else message = "Точного совпадения нет"
                    } catch (e: CancellationException) { throw e }
                    catch (_: Exception) { message = "Каталог недоступен" }
                    finally { busy = false }
                }
            }) { Text(if (busy) "Загрузка…" else "Уточнить по имени и названию в iTunes", color = AccentMint) }
        }
    }
}
