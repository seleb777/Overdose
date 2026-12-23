package com.overdose.player.audio

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.media.MediaMetadataRetriever
import android.os.Build
import android.util.LruCache
import android.util.Size
import androidx.compose.ui.graphics.Color
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.withContext

data class ArtworkData(
    val bitmap: Bitmap,
    val backdrop: Bitmap?,
    val ambientColor: Color
)

object AlbumArtLoader {
    private val cache = object : LruCache<Pair<android.net.Uri, Int>, ArtworkData>(32 * 1024 * 1024) {
        override fun sizeOf(key: Pair<android.net.Uri, Int>, value: ArtworkData) = value.bitmap.allocationByteCount
    }

    fun getCached(track: LocalTrack, targetPx: Int): ArtworkData? = cache.get(track.contentUri to targetPx)

    suspend fun load(context: Context, track: LocalTrack, targetPx: Int = 512): ArtworkData? {
        getCached(track, targetPx)?.let { return it }

        return withContext(Dispatchers.IO) {
            val bmp = extractBitmap(context, track, targetPx) ?: return@withContext null
            val accent = extractAmbientColor(bmp)
            // Smooth, low-frequency backdrop. Avoid a full-screen RenderEffect blur
            // and its intermediate GPU surfaces during track changes.
            val backdrop = if (targetPx >= 768) {
                val small = Bitmap.createScaledBitmap(bmp, 48, 48, true)
                Bitmap.createScaledBitmap(small, 8, 8, true).apply { prepareToDraw() }
            } else null
            bmp.prepareToDraw()
            val data = ArtworkData(bmp, backdrop, accent)
            cache.put(track.contentUri to targetPx, data)
            data
        }
    }

    private fun extractBitmap(context: Context, track: LocalTrack, targetPx: Int): Bitmap? {
        val mmr = MediaMetadataRetriever()
        val embedded = runCatching {
            if (!track.directPath.isNullOrBlank()) {
                mmr.setDataSource(track.directPath)
            } else {
                mmr.setDataSource(context, track.contentUri)
            }
            mmr.embeddedPicture
        }.getOrNull()
        runCatching { mmr.release() }

        if (embedded != null && embedded.isNotEmpty()) {
            decodeSampled(embedded, targetPx)?.let { return it }
        }

        if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.Q) {
            runCatching {
                return context.contentResolver.loadThumbnail(track.contentUri, Size(targetPx, targetPx), null)
            }
        }

        return null
    }

    private fun decodeSampled(bytes: ByteArray, reqSize: Int): Bitmap? {
        val opts = BitmapFactory.Options().apply { inJustDecodeBounds = true }
        BitmapFactory.decodeByteArray(bytes, 0, bytes.size, opts)
        var sample = 1
        while (opts.outWidth / sample > reqSize * 2 || opts.outHeight / sample > reqSize * 2) {
            sample *= 2
        }
        val decodeOpts = BitmapFactory.Options().apply { inSampleSize = sample }
        return BitmapFactory.decodeByteArray(bytes, 0, bytes.size, decodeOpts)
    }

    private fun extractAmbientColor(bitmap: Bitmap): Color {
        val w = bitmap.width
        val h = bitmap.height
        if (w <= 0 || h <= 0) return Color(0xFF13222B)

        var rSum = 0L
        var gSum = 0L
        var bSum = 0L
        var count = 0L
        val stepX = (w / 12).coerceAtLeast(1)
        val stepY = (h / 12).coerceAtLeast(1)

        var y = 0
        while (y < h) {
            var x = 0
            while (x < w) {
                val px = bitmap.getPixel(x, y)
                val r = (px shr 16) and 0xFF
                val g = (px shr 8) and 0xFF
                val b = px and 0xFF
                val lum = (r + g + b) / 3
                if (lum in 28..230) {
                    rSum += r
                    gSum += g
                    bSum += b
                    count++
                }
                x += stepX
            }
            y += stepY
        }

        if (count == 0L) return Color(0xFF16242E)
        val r = ((rSum / count) * 0.42f).toInt().coerceIn(14, 110)
        val g = ((gSum / count) * 0.42f).toInt().coerceIn(18, 110)
        val b = ((bSum / count) * 0.42f).toInt().coerceIn(22, 125)
        return Color(red = r, green = g, blue = b)
    }
}
