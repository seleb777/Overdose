package com.overdose.player.audio
import com.overdose.player.BuildConfig

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.ensureActive
import java.io.File
import java.io.FileOutputStream
import java.net.HttpURLConnection
import java.net.URL
import java.nio.FloatBuffer
import kotlin.math.max

/**
 * On-device neural stem separation powered by Meta HTDemucs v4 ONNX (FP16 weights, ~166 MB)
 * via Microsoft ONNX Runtime Android. Mirrors StemSplitio/htdemucs-onnx reference inference:
 * - Input:  "mix"   float32 [1, 2, 343980] (7.8s @ 44.1 kHz stereo planar)
 * - Output: "stems" float32 [1, 4, 2, 343980] (0=drums, 1=bass, 2=other, 3=vocals)
 */
object AiStemEngine {
    const val MODEL_FILENAME = "htdemucs_fp16weights.onnx"
    const val MODEL_URL = "https://huggingface.co/StemSplitio/htdemucs-onnx/resolve/d54ed9eb60e258ea82131c6ee14578628816456a/htdemucs_fp16weights.onnx"
    const val N_SAMPLES = 343_980
    private const val MODEL_BYTES = 165_612_636L
    private const val MODEL_SHA256 = "d05c269d0178d2a72ad484b10b11dd370193fc923201c3b27a99f848745db70a"

    private fun verify(file: File) {
        val digest = java.security.MessageDigest.getInstance("SHA-256")
        file.inputStream().buffered().use { input ->
            val bytes = ByteArray(65536)
            while (true) {
                val n = input.read(bytes)
                if (n < 0) break
                digest.update(bytes, 0, n)
            }
        }
        check(digest.digest().joinToString("") { "%02x".format(it) } == MODEL_SHA256) {
            "Контрольная сумма модели не совпадает. Удалите модель и скачайте заново"
        }
    }

    fun modelFile(context: Context): File =
        File(File(context.filesDir, "models"), MODEL_FILENAME)

    fun isModelDownloaded(context: Context): Boolean {
        val f = modelFile(context)
        return f.exists() && f.length() == MODEL_BYTES
    }

    fun deleteModel(context: Context) {
        val f = modelFile(context)
        if (f.exists()) f.delete()
        val tmp = File(f.parentFile, "$MODEL_FILENAME.tmp")
        if (tmp.exists()) tmp.delete()
    }

    suspend fun downloadModel(
        context: Context,
        onProgress: (downloadedMb: Float, totalMb: Float, fraction: Float) -> Unit
    ): Result<File> = runCatching {
        val dest = modelFile(context)
        dest.parentFile?.mkdirs()
        val tmp = File(dest.parentFile, "$MODEL_FILENAME.tmp")

        var urlStr = MODEL_URL
        var conn: HttpURLConnection? = null
        // Follow Hugging Face CDN redirects manually across protocols safely
        for (attempt in 0 until 6) {
            require(URL(urlStr).protocol == "https")
            conn = (URL(urlStr).openConnection() as HttpURLConnection).apply {
                instanceFollowRedirects = false
                connectTimeout = 15_000
                readTimeout = 30_000
                setRequestProperty("User-Agent", "OverdosePlayer/${BuildConfig.VERSION_NAME} (Android)")
            }
            val request = conn
            var accepted = false
            try {
                when (val code = request.responseCode) {
                    in 200..299 -> {
                        accepted = true
                        break
                    }
                    301, 302, 303, 307, 308 -> {
                        val loc = request.getHeaderField("Location") ?: error("Нет адреса перенаправления")
                        urlStr = URL(URL(urlStr), loc).toString()
                        if (attempt == 5) error("Слишком много перенаправлений")
                    }
                    else -> error("HTTP $code при скачивании HTDemucs")
                }
            } finally {
                if (!accepted) request.disconnect()
            }
        }

        val activeConn = conn ?: error("Не удалось подключиться к Hugging Face")
        try {
            val totalBytes = activeConn.contentLengthLong.takeIf { it > 0L } ?: MODEL_BYTES
            val totalMb = totalBytes / (1024f * 1024f)
            var downloaded = 0L
            val buf = ByteArray(64 * 1024)
            var lastEmitMs = 0L

            activeConn.inputStream.use { input ->
                FileOutputStream(tmp).use { output ->
                    while (true) {
                        currentCoroutineContext().ensureActive()
                        val read = input.read(buf)
                        if (read <= 0) break
                        output.write(buf, 0, read)
                        downloaded += read
                        check(downloaded <= MODEL_BYTES) { "Неожиданный размер модели" }
                        val now = System.currentTimeMillis()
                        if (now - lastEmitMs >= 120L) {
                            lastEmitMs = now
                            onProgress(
                                downloaded / (1024f * 1024f),
                                totalMb,
                                (downloaded.toFloat() / totalBytes.toFloat()).coerceIn(0f, 1f)
                            )
                        }
                    }
                }
            }

            if (tmp.length() != MODEL_BYTES || (activeConn.contentLengthLong > 0 && downloaded != totalBytes)) {
                tmp.delete()
                error("Файл модели скачался не полностью")
            }
            verify(tmp)
            check(tmp.renameTo(dest)) { "Не удалось сохранить модель" }
            onProgress(dest.length() / (1024f * 1024f), dest.length() / (1024f * 1024f), 1f)
            dest
        } finally {
            activeConn.disconnect()
            tmp.delete()
        }
    }

    suspend fun separateWithHtDemucs(
        context: Context,
        native: OverdoseNative,
        trackPath: String,
        cacheDir: String,
        trackKey: String,
        overlapRatio: Float,
        threads: Int,
        onProgress: (Float, String) -> Unit
    ): Result<Unit> = runCatching {
        val model = modelFile(context)
        if (!isModelDownloaded(context)) {
            error("AI-модель HTDemucs ещё не скачана")
        }

        verify(model)
        currentCoroutineContext().ensureActive()
        onProgress(0.03f, "Подготовка 44.1 кГц (Rubato VHQ f64)…")
        val totalFrames = native.prepareAiMix(trackPath)
        if (totalFrames <= 0L) {
            error("Не удалось декодировать трек для AI-разбивки")
        }

        var session: OrtSession? = null
        try {
            val env = OrtEnvironment.getEnvironment()
            onProgress(0.06f, "Загрузка нейросети HTDemucs…")
            val opts = OrtSession.SessionOptions().apply {
                setOptimizationLevel(OrtSession.SessionOptions.OptLevel.BASIC_OPT)
                setCPUArenaAllocator(false)
                setMemoryPatternOptimization(false)
                setIntraOpNumThreads(threads.coerceIn(1, 8))
            }
            session = opts.use { env.createSession(model.absolutePath, it) }

            val inputName = session.inputNames.firstOrNull() ?: "mix"
            val outputName = session.outputNames.firstOrNull() ?: "stems"

            val overlap = (N_SAMPLES * overlapRatio.coerceIn(0.05f, 0.4f)).toInt()
            val stride = max(1, N_SAMPLES - overlap)
            val totalChunks = 1 + ((totalFrames - N_SAMPLES).coerceAtLeast(0L) + stride - 1L).div(stride).toInt()

            val inputShape = longArrayOf(1L, 2L, N_SAMPLES.toLong())
            val inputPlanar = FloatArray(2 * N_SAMPLES)
            val outputPlanar = FloatArray(4 * 2 * N_SAMPLES)

            for (chunkIdx in 0 until totalChunks) {
                currentCoroutineContext().ensureActive()
                val startFrame = chunkIdx.toLong() * stride.toLong()
                if (startFrame >= totalFrames) break

                val frac = 0.08f + 0.84f * (chunkIdx.toFloat() / totalChunks.toFloat())
                onProgress(frac, "HTDemucs • фрагмент ${chunkIdx + 1} / $totalChunks")

                val readOk = native.readAiChunkPlanar(startFrame, N_SAMPLES, inputPlanar)
                check(readOk) { "Не удалось прочитать фрагмент" }

                val fb = FloatBuffer.wrap(inputPlanar)
                OnnxTensor.createTensor(env, fb, inputShape).use { inputTensor ->
                    session.run(mapOf(inputName to inputTensor)).use { results ->
                        val outTensor = results.get(outputName).orElse(results.get(0)) as OnnxTensor
                        outTensor.floatBuffer.get(outputPlanar)
                    }
                }

                val accOk = native.accumulateAiChunkPlanar(startFrame, N_SAMPLES, overlap, outputPlanar)
                if (!accOk) error("Ошибка сборки фрагмента ${chunkIdx + 1}")
            }

            currentCoroutineContext().ensureActive()
            onProgress(0.95f, "Нормализация и сохранение 4 стемов…")
            if (!native.finalizeAiStems(cacheDir, trackKey)) {
                error("Не удалось финализировать AI-стемы")
            }
            onProgress(1f, "Готово (Meta HTDemucs v4)")
        } finally {
            runCatching { session?.close() }
            native.releaseAiStaging()
        }
    }
}
