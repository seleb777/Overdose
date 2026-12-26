@file:OptIn(kotlinx.coroutines.ExperimentalCoroutinesApi::class)

package com.overdose.player.audio

import android.content.Context
import com.overdose.player.R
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
    val ambientColor: Color
)

object AlbumArtLoader {
    private val cache = object : LruCache<String, ArtworkData>(24 * 1024 * 1024) {
        override fun sizeOf(key: String, value: ArtworkData) = value.bitmap.allocationByteCount
    }
    private val workers = Dispatchers.IO.limitedParallelism(3)
    fun trim() = cache.evictAll()

    private val sleeves = intArrayOf(R.drawable.sleeve_tide, R.drawable.sleeve_dusk,
        R.drawable.sleeve_bloom, R.drawable.sleeve_iris, R.drawable.sleeve_echo, R.drawable.sleeve_pulse)

    // One cached bitmap per illustration and size class, regardless of library size.
    suspend fun illustration(context: Context, title: String, px: Int): ArtworkData? {
        val sample = if (px <= 192) 4 else if (px <= 400) 2 else 1
        val id = sleeves[Math.floorMod(title.hashCode(), sleeves.size)]
        val key = "illustration:$id:$sample"
        cache.get(key)?.let { return it }
        return withContext(workers) {
            cache.get(key)?.let { return@withContext it }
            val options = BitmapFactory.Options().apply { inSampleSize = sample }
            val bitmap = BitmapFactory.decodeResource(context.resources, id, options) ?: return@withContext null
            ArtworkData(bitmap, if (id == R.drawable.sleeve_tide) Color(0xFF76E3FF)
                else extractAmbientColor(bitmap)).also { cache.put(key, it) }
        }
    }

    suspend fun load(context: Context, track: LocalTrack, targetPx: Int = 512): ArtworkData? {
        val key = "${track.key}:${track.modified}:$targetPx"
        cache.get(key)?.let { return it }
        return withContext(workers) {
            cache.get(key)?.let { return@withContext it }
            val bmp = extractBitmap(context, track, targetPx) ?: return@withContext null
            val software = if (bmp.config == Bitmap.Config.HARDWARE)
                bmp.copy(Bitmap.Config.ARGB_8888, false) ?: return@withContext null else bmp
            ArtworkData(software, extractAmbientColor(software)).also { cache.put(key, it) }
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
        if (w <= 0 || h <= 0) return Color(0xFF81DCFF)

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

        if (count == 0L) return Color(0xFF81DCFF)
        val hsv = FloatArray(3)
        android.graphics.Color.RGBToHSV((rSum / count).toInt(), (gSum / count).toInt(),
            (bSum / count).toInt(), hsv)
        if (hsv[1] < .08f) return Color(0xFF81DCFF)
        hsv[1] = hsv[1].coerceIn(.32f, .52f)
        hsv[2] = 1f
        return Color(android.graphics.Color.HSVToColor(hsv))
    }
}
