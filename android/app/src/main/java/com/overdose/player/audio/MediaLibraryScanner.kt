package com.overdose.player.audio

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.media.MediaMetadataRetriever
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.util.Locale
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive

object MediaLibraryScanner {
    private val supportedExtensions = setOf(
        "flac", "mp3", "wav", "ogg", "opus", "m4a", "aac", "aiff", "aif", "mka", "webm"
    )

    fun scanDeviceAudio(context: Context): List<LocalTrack> {
        val result = mutableListOf<LocalTrack>()
        val collection = MediaStore.Audio.Media.EXTERNAL_CONTENT_URI
        val projection = arrayOf(
            MediaStore.Audio.Media._ID,
            MediaStore.Audio.Media.TITLE,
            MediaStore.Audio.Media.ARTIST,
            MediaStore.Audio.Media.ALBUM,
            MediaStore.Audio.Media.DURATION,
            MediaStore.Audio.Media.DISPLAY_NAME,
            MediaStore.Audio.Media.DATE_MODIFIED,
            MediaStore.Audio.Media.YEAR,
            MediaStore.Audio.Media.DATA
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        val source = context.contentResolver.query(collection, projection, selection, null, sortOrder)
        checkNotNull(source).use { cursor ->
            val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
            val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
            val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
            val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
            val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
            val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
            val modifiedCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATE_MODIFIED)
            val yearCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.YEAR)
            val dataCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DATA)

            while (cursor.moveToNext()) {
                val displayName = cursor.getString(nameCol) ?: continue
                val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US)
                if (ext !in supportedExtensions) continue

                val id = cursor.getLong(idCol)
                val title = cursor.getString(titleCol)?.takeIf { it.isNotBlank() }
                    ?: displayName.substringBeforeLast('.')
                val artist = cursor.getString(artistCol)
                    ?.takeIf { it.isNotBlank() && it != "<unknown>" }
                    ?: "Неизвестный исполнитель"
                val album = cursor.getString(albumCol)
                    ?.takeIf { it.isNotBlank() && it != "<unknown>" }
                    ?: ""
                val duration = cursor.getLong(durCol).coerceAtLeast(0L)
                val directPath = cursor.getString(dataCol)
                val uri = ContentUris.withAppendedId(collection, id)

                result.add(
                    LocalTrack(
                        id = id,
                        title = title,
                        artist = artist,
                        album = album,
                        formatTag = ext.uppercase(Locale.US),
                        durationMs = duration,
                        contentUri = uri,
                        directPath = directPath,
                        year = cursor.getInt(yearCol),
                        modified = cursor.getLong(modifiedCol)
                    )
                )
            }
        }
        return result
    }

    fun buildTrackFromPickedUri(context: Context, uri: Uri): LocalTrack {
        var displayName = "Выбранный трек"
        runCatching {
            context.contentResolver.query(uri, arrayOf(OpenableColumns.DISPLAY_NAME), null, null, null)?.use { c ->
                if (c.moveToFirst()) {
                    val idx = c.getColumnIndex(OpenableColumns.DISPLAY_NAME)
                    if (idx >= 0) {
                        displayName = c.getString(idx) ?: displayName
                    }
                }
            }
        }
        val ext = displayName.substringAfterLast('.', "").lowercase(Locale.US).takeIf { it in supportedExtensions }?.uppercase(Locale.US) ?: "Аудио"
        val mediaId = runCatching {
            if (android.os.Build.VERSION.SDK_INT < 29) {
                val document = android.provider.DocumentsContract.getDocumentId(uri)
                return@runCatching if (uri.authority == "com.android.providers.media.documents" &&
                    document.startsWith("audio:")) document.substringAfter(":").toLongOrNull() else null
            }
            val media = MediaStore.getMediaUri(context, uri) ?: return@runCatching null
            ContentUris.parseId(media).takeIf { it >= 0 }
        }.getOrNull()
        val key = mediaId?.let {
            ContentUris.withAppendedId(MediaStore.Audio.Media.EXTERNAL_CONTENT_URI, it)
        } ?: uri
        var title = displayName.substringBeforeLast('.')
        var artist = "Локальный файл"
        var album = ""
        var duration = 0L
        var year = 0
        runCatching {
            val reader = MediaMetadataRetriever()
            try {
                reader.setDataSource(context, uri)
                fun tag(id: Int) = reader.extractMetadata(id)?.takeIf(String::isNotBlank)
                title = tag(MediaMetadataRetriever.METADATA_KEY_TITLE) ?: title
                artist = tag(MediaMetadataRetriever.METADATA_KEY_ARTIST) ?: artist
                album = tag(MediaMetadataRetriever.METADATA_KEY_ALBUM).orEmpty()
                duration = tag(MediaMetadataRetriever.METADATA_KEY_DURATION)?.toLongOrNull() ?: 0L
                year = tag(MediaMetadataRetriever.METADATA_KEY_YEAR)?.toIntOrNull() ?: 0
            } finally {
                reader.release()
            }
        }
        return LocalTrack(
            id = mediaId ?: (java.util.UUID.nameUUIDFromBytes(uri.toString().toByteArray()).mostSignificantBits or Long.MIN_VALUE),
            title = title, artist = artist, album = album, formatTag = ext,
            durationMs = duration.coerceAtLeast(0L), contentUri = uri, year = year, key = key.toString()
        )
    }

    /**
     * Resolves a track to a readable local filesystem path for native Rust Symphonia decoding.
     * Falls back to copying from ContentResolver into app cache for Android 13-17 scoped storage.
     */
    suspend fun resolveNativeReadablePath(context: Context, track: LocalTrack): String? {
        val direct = track.directPath
        if (!direct.isNullOrBlank()) {
            val file = File(direct)
            if (file.exists() && file.canRead()) {
                return file.absolutePath
            }
        }

        val dir = File(context.cacheDir, "playback_stage").apply { mkdirs() }
        dir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }
        val tmp = File.createTempFile("audio", ".part", dir)
        val dest = File(dir, "track_${track.id}.pcm-source")
        return try {
            context.contentResolver.openInputStream(track.contentUri)?.use { input ->
                FileOutputStream(tmp).use { output ->
                    val buffer = ByteArray(65536)
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val size = input.read(buffer)
                        if (size < 0) break
                        output.write(buffer, 0, size)
                    }
                }
            } ?: return null
            if (tmp.length() > 0 && tmp.renameTo(dest)) dest.absolutePath else null
        } finally {
            tmp.delete()
        }
    }
}
