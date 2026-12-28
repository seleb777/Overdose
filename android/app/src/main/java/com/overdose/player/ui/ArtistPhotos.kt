package com.overdose.player.ui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.net.Uri
import android.util.AtomicFile
import androidx.activity.compose.rememberLauncherForActivityResult
import androidx.activity.result.contract.ActivityResultContracts
import androidx.compose.foundation.Image
import androidx.compose.foundation.layout.*
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.rounded.PhotoCamera
import androidx.compose.material3.*
import androidx.compose.runtime.*
import androidx.compose.ui.Modifier
import androidx.compose.ui.graphics.asImageBitmap
import androidx.compose.ui.layout.ContentScale
import androidx.compose.ui.platform.LocalContext
import androidx.compose.ui.platform.LocalUriHandler
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.overdose.player.ui.theme.*
import kotlinx.coroutines.*
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.io.DataInputStream
import java.io.DataOutputStream
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.UUID

internal data class Portrait(val title: String, val filename: String, val bitmap: Bitmap)

internal object ArtistPhotos {
    private fun file(context: Context, artist: String): AtomicFile {
        val key = UUID.nameUUIDFromBytes(artist.trim().lowercase().toByteArray())
        return AtomicFile(File(context.filesDir, "portraits/$key"))
    }

    suspend fun cached(context: Context, artist: String) = withContext(Dispatchers.IO) {
        runCatching {
            DataInputStream(file(context, artist).openRead()).use { input ->
                Portrait(input.readUTF(), input.readUTF(), checkNotNull(BitmapFactory.decodeStream(input)))
            }
        }.getOrNull()
    }

    suspend fun save(context: Context, artist: String, photo: Portrait?) = withContext(Dispatchers.IO) {
        val destination = file(context, artist)
        if (photo == null) return@withContext destination.delete()
        val out = destination.startWrite()
        try {
            val stream = DataOutputStream(out)
            stream.writeUTF(photo.title)
            stream.writeUTF(photo.filename)
            check(photo.bitmap.compress(Bitmap.CompressFormat.PNG, 100, stream))
            destination.finishWrite(out)
        } catch (e: Exception) {
            destination.failWrite(out)
            throw e
        }
    }

    private fun fetch(url: URL, max: Int): ByteArray {
        require(url.protocol == "https" && url.host in setOf("api.deezer.com", "cdn-images.dzcdn.net", "e-cdns-images.dzcdn.net") && url.port == -1)
        val connection = url.openConnection() as HttpURLConnection
        try {
            connection.connectTimeout = 6000
            connection.readTimeout = 8000
            connection.instanceFollowRedirects = false
            connection.setRequestProperty("User-Agent", "OverdosePlayer/0.6 (https://github.com/seleb777/Overdose)")
            val code = connection.responseCode
            if (code != 200) throw java.io.IOException("HTTP $code")
            return connection.inputStream.use { input ->
                val result = ByteArrayOutputStream()
                val block = ByteArray(16384)
                while (true) {
                    val n = input.read(block)
                    if (n < 0) break
                    check(result.size() + n <= max)
                    result.write(block, 0, n)
                }
                result.toByteArray()
            }
        } finally {
            connection.disconnect()
        }
    }

    private fun sampleOptions(bounds: BitmapFactory.Options): BitmapFactory.Options {
        require(bounds.outWidth > 0 && bounds.outHeight > 0)
        var sample = 1
        while (maxOf(bounds.outHeight, bounds.outWidth) / sample > 1200) sample *= 2
        return BitmapFactory.Options().apply { inSampleSize = sample }
    }

    suspend fun fromDevice(context: Context, uri: Uri): Portrait = withContext(Dispatchers.IO) {
        val resolver = context.contentResolver
        val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, bounds) }
        val options = sampleOptions(bounds)
        val bitmap = resolver.openInputStream(uri)?.use { BitmapFactory.decodeStream(it, null, options) }
        Portrait("Фото с устройства", "", checkNotNull(bitmap))
    }

    // Only the explicit search action contacts Deezer. Never forward a library or file URI.
    suspend fun search(query: String): Portrait? = withContext(Dispatchers.IO) {
        val name = query.trim().replace("\"", "").take(120)
        val url = URL("https://api.deezer.com/search/artist?limit=8&q=" + Uri.encode(name))
        val response = JSONObject(String(fetch(url, 256 * 1024), Charsets.UTF_8))
        check(!response.has("error"))
        val pages = response.getJSONArray("data")
        val candidates = (0 until pages.length()).map { pages.getJSONObject(it) }
            .sortedByDescending { it.optString("name").equals(name, true) }
        for (page in candidates) {
            ensureActive()
            val photo = page.optString("picture_big")
            if (!photo.startsWith("https://") || "/artist//" in photo) continue
            val image = URL(photo)
            val bytes = fetch(image, 4 * 1024 * 1024)
            val bounds = BitmapFactory.Options().apply { inJustDecodeBounds = true }
            BitmapFactory.decodeByteArray(bytes, 0, bytes.size, bounds)
            if (bounds.outHeight !in 1..4096 || bounds.outWidth !in 1..4096) continue
            val options = sampleOptions(bounds)
            val bitmap = BitmapFactory.decodeByteArray(bytes, 0, bytes.size, options) ?: continue
            return@withContext Portrait(page.getString("name"), "deezer:" + page.getLong("id"), bitmap)
        }
        null
    }
}

@Composable
internal fun ArtistPhotoButton(artist: String, current: Portrait?, onChange: (Portrait?) -> Unit) {
    var show by remember { mutableStateOf(false) }
    TextButton(onClick = { show = true }) {
        Icon(Icons.Rounded.PhotoCamera, null, Modifier.size(18.dp), tint = AccentMint)
        Text("  Фото", color = AccentMint)
    }
    if (!show) return
    val context = LocalContext.current
    val browser = LocalUriHandler.current
    val scope = rememberCoroutineScope()
    var query by remember { mutableStateOf(artist) }
    var preview by remember { mutableStateOf(current) }
    var busy by remember { mutableStateOf(false) }
    var message by remember { mutableStateOf("") }
    val pick = rememberLauncherForActivityResult(ActivityResultContracts.GetContent()) { uri ->
        if (uri != null) {
            busy = true
            message = ""
            scope.launch {
                try {
                    preview = ArtistPhotos.fromDevice(context, uri)
                } catch (e: CancellationException) {
                    throw e
                } catch (_: Exception) {
                    message = "Не удалось открыть изображение"
                } finally { busy = false }
            }
        }
    }
    fun save(photo: Portrait?) {
        busy = true
        scope.launch {
            try {
                ArtistPhotos.save(context, artist, photo)
                onChange(photo)
                show = false
            } catch (e: CancellationException) {
                throw e
            } catch (_: Exception) {
                message = "Не удалось сохранить изменения"
            } finally { busy = false }
        }
    }
    AlertDialog(
        onDismissRequest = { show = false }, containerColor = SurfaceCard,
        title = { Text("Фото исполнителя", color = TextPrimary) },
        text = {
            Column(Modifier.verticalScroll(rememberScrollState())) {
                TextButton(enabled = !busy, onClick = { pick.launch("image/*") }) {
                    Text("Выбрать на устройстве", color = AccentMint)
                }
                Text("Поиск отправит в Deezer только введённое имя. Выбранное фото останется на телефоне.",
                    color = TextSecondary, fontSize = 13.sp)
                OutlinedTextField(query, { query = it.take(120) }, singleLine = true, enabled = !busy,
                    label = { Text("Имя исполнителя") }, modifier = Modifier.fillMaxWidth())
                TextButton(enabled = !busy && query.isNotBlank(), onClick = {
                    busy = true
                    message = ""
                    preview = null
                    scope.launch {
                        try {
                            preview = ArtistPhotos.search(query)
                            if (preview == null) message = "Фото не найдено. Попробуй другое написание имени."
                        } catch (e: CancellationException) {
                            throw e
                        } catch (_: Exception) {
                            message = "Не удалось загрузить фото. Попробуй позже или выбери файл на устройстве."
                        } finally { busy = false }
                    }
                }) { Text("Найти в Deezer", color = AccentMint) }
                if (busy) LinearProgressIndicator(Modifier.fillMaxWidth(), color = AccentMint)
                if (message.isNotBlank()) Text(message, color = TextSecondary)
                preview?.let { photo ->
                    Image(photo.bitmap.asImageBitmap(), photo.title, Modifier.fillMaxWidth().height(160.dp),
                        contentScale = ContentScale.Fit)
                    Text(photo.title, color = TextPrimary)
                    if (photo.filename.isNotEmpty()) TextButton(onClick = {
                        runCatching {
                            if (photo.filename.startsWith("deezer:")) browser.openUri("https://www.deezer.com/artist/" + photo.filename.substringAfter(":"))
                            else browser.openUri("https://commons.wikimedia.org/wiki/File:" + Uri.encode(photo.filename))
                        }.onFailure { message = "Не удалось открыть браузер" }
                    }) { Text(if (photo.filename.startsWith("deezer:")) "Исполнитель в Deezer" else "Автор и лицензия · Commons", color = AccentCyan, fontSize = 12.sp) }
                }
                if (current != null) TextButton(enabled = !busy, onClick = { save(null) }) {
                    Text("Вернуть обложку", color = TextSecondary)
                }
            }
        },
        confirmButton = {
            if (preview != null && preview !== current) TextButton(enabled = !busy, onClick = { save(preview) }) {
                Text("Сохранить", color = AccentMint)
            }
        },
        dismissButton = { TextButton(onClick = { show = false }) { Text("Закрыть", color = TextSecondary) } }
    )
}
