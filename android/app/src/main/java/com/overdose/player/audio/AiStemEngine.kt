package com.overdose.player.audio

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
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.security.MessageDigest
import java.nio.file.Files
import java.nio.file.StandardCopyOption
import kotlinx.coroutines.CancellationException
import kotlin.math.max

/**
 * On-device neural stem separation powered by Meta HTDemucs v4 ONNX (FP16 weights, ~166 MB)
 * via Microsoft ONNX Runtime Android. Mirrors StemSplitio/htdemucs-onnx reference inference:
 * - Input:  "mix"   float32 [1, 2, 343980] (7.8s @ 44.1 kHz stereo planar)
 * - Output: "stems" float32 [1, 4, 2, 343980] (0=drums, 1=bass, 2=other, 3=vocals)
 */
object AiStemEngine {
    const val MODEL_FILENAME = "htdemucs_fp16weights.onnx"
    const val MODEL_URL = "https://huggingface.co/StemSplitio/htdemucs-onnx/resolve/main/htdemucs_fp16weights.onnx"
    const val N_SAMPLES = 343_980
    // SHA-256 from the published StemSplitio FP16 weights file.
    private const val MODEL_SHA256 = "d05c269d0178d2a72ad484b10b11dd370193fc923201c3b27a99f848745db70a"
    private const val MIN_VALID_BYTES = 100L * 1024L * 1024L // 100 MB sanity threshold

    fun modelFile(context: Context): File =
        File(File(context.filesDir, "models"), MODEL_FILENAME)

    fun isModelDownloaded(context: Context): Boolean {
        val f = modelFile(context)
        return f.exists() && f.length() >= MIN_VALID_BYTES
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
        val tmp = File.createTempFile("htdemucs", ".tmp", dest.parentFile)
        val digest = MessageDigest.getInstance("SHA-256")
        val activeConn = URL(MODEL_URL).openConnection() as HttpURLConnection
        try {
            activeConn.instanceFollowRedirects = true
            activeConn.connectTimeout = 15_000
            activeConn.readTimeout = 30_000
            activeConn.setRequestProperty("User-Agent", "OverdosePlayer/0.5 (Android)")
            val code = activeConn.responseCode
            if (code != HttpURLConnection.HTTP_OK) error("HTTP $code при скачивании HTDemucs")
            val totalBytes = activeConn.contentLengthLong.takeIf { it > 0L } ?: (166L * 1024L * 1024L)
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
                        check(downloaded + read <= 200L * 1024 * 1024) { "Неожиданный размер модели" }
                    digest.update(buf, 0, read)
                    output.write(buf, 0, read)
                        downloaded += read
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

            currentCoroutineContext().ensureActive()
            check(digest.digest().joinToString("") { "%02x".format(it) } == MODEL_SHA256) {
                "Контрольная сумма HTDemucs не совпала"
            }
            Files.move(tmp.toPath(), dest.toPath(), StandardCopyOption.ATOMIC_MOVE, StandardCopyOption.REPLACE_EXISTING)
            onProgress(dest.length() / (1024f * 1024f), dest.length() / (1024f * 1024f), 1f)
            dest
        } finally {
            activeConn.disconnect()
            tmp.delete()
        }
    }.onFailure { if (it is CancellationException) throw it }

    private fun planarBuffer(channels: Int): FloatBuffer =
        ByteBuffer.allocateDirect(channels * N_SAMPLES * Float.SIZE_BYTES)
            .order(ByteOrder.nativeOrder()).asFloatBuffer()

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
        // 1. Instant hit if already separated by HTDemucs previously
        if (native.loadCachedAiStems(cacheDir, trackKey)) {
            onProgress(1f, "Загружено из AI-кэша")
            return@runCatching
        }

        val model = modelFile(context)
        if (!isModelDownloaded(context)) {
            error("AI-модель HTDemucs ещё не скачана")
        }

        onProgress(0.03f, "Подготовка 44.1 кГц (SoX VHQ)...")
        val totalFrames = native.prepareAiMix(trackPath)
        if (totalFrames <= 0L) {
            error("Не удалось декодировать трек для AI-разбивки")
        }

        try {
            // Also verify pre-existing downloads before handing them to the native runtime.
            val digest = MessageDigest.getInstance("SHA-256")
            model.inputStream().use { input ->
                val buffer = ByteArray(64 * 1024)
                while (true) {
                    currentCoroutineContext().ensureActive()
                    val n = input.read(buffer)
                    if (n < 0) break
                    digest.update(buffer, 0, n)
                }
            }
            check(digest.digest().joinToString("") { "%02x".format(it) } == MODEL_SHA256) {
                "Файл HTDemucs повреждён. Удали модель и скачай заново."
            }
            val env = OrtEnvironment.getEnvironment()
            onProgress(0.06f, "Загрузка нейросети HTDemucs...")
            val session = OrtSession.SessionOptions().use { opts ->
                opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                val cores = Runtime.getRuntime().availableProcessors()
                opts.setIntraOpNumThreads(threads.coerceIn(1, max(1, cores - 1)))
                opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                env.createSession(model.absolutePath, opts)
            }

            session.use {
                val inputName = session.inputNames.single { it == "mix" }
                val outputName = session.outputNames.single { it == "stems" }
                val overlap = (N_SAMPLES * overlapRatio.coerceIn(0.05f, 0.4f)).toInt()
                val stride = N_SAMPLES - overlap
                // The first window already covers N_SAMPLES, including its tail.
                val remaining = (totalFrames - N_SAMPLES).coerceAtLeast(0L)
                val totalChunks = 1 + ((remaining + stride - 1L) / stride).toInt()

                // JNI and ORT share two native-order buffers for the whole track.
                val input = planarBuffer(2)
                val output = planarBuffer(8)
                val n = N_SAMPLES.toLong()
                OnnxTensor.createTensor(env, input, longArrayOf(1, 2, n)).use { mix ->
                    OnnxTensor.createTensor(env, output, longArrayOf(1, 4, 2, n)).use { stems ->
                        val inputs = mapOf(inputName to mix)
                        val outputs = mapOf(outputName to stems)
                        for (index in 0 until totalChunks) {
                            currentCoroutineContext().ensureActive()
                            val start = index.toLong() * stride
                            onProgress(0.08f + 0.84f * index / totalChunks, "HTDemucs AI · фрагмент ${index + 1} / $totalChunks")
                            check(native.readAiChunkPlanar(start, N_SAMPLES, input)) {
                                "Не удалось прочитать фрагмент HTDemucs"
                            }
                            session.run(inputs, outputs).close()
                            currentCoroutineContext().ensureActive()
                            check(native.accumulateAiChunkPlanar(start, N_SAMPLES, overlap, output)) {
                                "Ошибка сборки AI-фрагмента ${index + 1}"
                            }
                        }
                    }
                }
            }

            onProgress(0.95f, "Сохранение 4 стемов...")
            currentCoroutineContext().ensureActive()
            if (!native.finalizeAiStems(cacheDir, trackKey)) {
                error("Не удалось финализировать AI-стемы")
            }
            onProgress(1f, "Готово (Meta HTDemucs v4)")
        } finally {
            native.releaseAiStaging()
        }
    }.onFailure { if (it is CancellationException) throw it }
}
