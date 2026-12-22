package com.overdose.player.audio

import android.content.ContentUris
import android.content.Context
import android.net.Uri
import android.provider.MediaStore
import android.provider.OpenableColumns
import java.io.File
import java.io.FileOutputStream
import java.util.Locale

object MediaLibraryScanner {
    private val supportedExtensions = setOf("flac", "mp3", "wav", "ogg")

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
            MediaStore.Audio.Media.DATA
        )
        val selection = "${MediaStore.Audio.Media.IS_MUSIC} != 0"
        val sortOrder = "${MediaStore.Audio.Media.DATE_ADDED} DESC"

        runCatching {
            context.contentResolver.query(collection, projection, selection, null, sortOrder)?.use { cursor ->
                val idCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media._ID)
                val titleCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.TITLE)
                val artistCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ARTIST)
                val albumCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.ALBUM)
                val durCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DURATION)
                val nameCol = cursor.getColumnIndexOrThrow(MediaStore.Audio.Media.DISPLAY_NAME)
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
                            directPath = directPath
                        )
                    )
                }
            }
        }
        return result
    }

    fun buildTrackFromPickedUri(context: Context, uri: Uri): LocalTrack {
        var displayName = "Выбранный трек.flac"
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
        val ext = displayName.substringAfterLast('.', "wav").uppercase(Locale.US)
        val title = displayName.substringBeforeLast('.')
        return LocalTrack(
            id = uri.hashCode().toLong(),
            title = title,
            artist = "Локальный файл",
            album = "",
            formatTag = ext,
            durationMs = 0L,
            contentUri = uri,
            directPath = null
        )
    }

    /**
     * Resolves a track to a readable local filesystem path for native C++ miniaudio decoding.
     * Falls back to copying from ContentResolver into app cache for Android 13-17 scoped storage.
     */
    fun resolveNativeReadablePath(context: Context, track: LocalTrack): String? {
        val direct = track.directPath
        if (!direct.isNullOrBlank()) {
            val file = File(direct)
            if (file.exists() && file.canRead()) {
                return file.absolutePath
            }
        }

        val ext = track.formatTag.lowercase(Locale.US).ifBlank { "wav" }
        val cacheDir = File(context.cacheDir, "playback_stage").apply { mkdirs() }
        // Keep only recent staged files without colliding with currently decoding track
        cacheDir.listFiles()?.sortedByDescending { it.lastModified() }?.drop(3)?.forEach { it.delete() }
        val safeId = track.id.toString().replace('-', 'n')
        val outFile = File(cacheDir, "track_${safeId}.$ext")
        if (outFile.exists() && outFile.length() > 0L) {
            return outFile.absolutePath
        }

        return runCatching {
            context.contentResolver.openInputStream(track.contentUri)?.use { input ->
                FileOutputStream(outFile).use { output ->
                    input.copyTo(output, bufferSize = 65536)
                }
            } ?: return null
            outFile.absolutePath
        }.getOrNull()
    }
}
