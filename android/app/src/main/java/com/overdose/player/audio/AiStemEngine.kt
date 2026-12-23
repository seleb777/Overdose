package com.overdose.player.audio

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import kotlinx.coroutines.currentCoroutineContext
import kotlinx.coroutines.suspendCancellableCoroutine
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

/**
 * On-device neural stem separation powered by Meta HTDemucs v4 ONNX (FP16 weights, ~166 MB)
 * via Microsoft ONNX Runtime Android. Mirrors StemSplitio/htdemucs-onnx reference inference:
 * - Input:  "mix"   float32 [1, 2, 343980] (7.8s @ 44.1 kHz stereo planar)
 * - Output: "stems" float32 [1, 4, 2, 343980] (0=drums, 1=bass, 2=other, 3=vocals)
 */
object AiStemEngine {
    const val MODEL_FILENAME = "htdemucs_fp16weights.onnx"
    const val MODEL_URL = "https://huggingface.co/StemSplitio/htdemucs-onnx/resolve/main/htdemucs_fp16weights.onnx"
    // SHA-256 from the published StemSplitio FP16 weights file.
    private const val MODEL_SHA256 = CompactModel.SOURCE_HASH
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

    // ORT runs synchronously on the separation dispatcher. A track change
    // terminates the current run between operators instead of waiting for a full
    // 7.8-second window. Serialize termination with destruction of RunOptions.
    private suspend fun runWindow(
        session: OrtSession,
        inputs: Map<String, OnnxTensor>,
        outputs: Map<String, OnnxTensor>
    ): Unit = suspendCancellableCoroutine { continuation ->
        val options = OrtSession.RunOptions()
        val lock = Any()
        var active = true
        continuation.invokeOnCancellation {
            synchronized(lock) {
                if (active) runCatching { options.setTerminate(true) }
            }
        }
        val result = runCatching {
            if (continuation.isActive) session.run(inputs, emptySet(), outputs, options).close()
            Unit
        }
        synchronized(lock) {
            active = false
            options.close()
        }
        continuation.resumeWith(result)
    }

    suspend fun separateWithHtDemucs(
        context: Context,
        native: OverdoseNative,
        trackPath: String,
        cacheDir: String,
        trackKey: String,
        overlapPercent: Int,
        threads: Int,
        onProgress: (Float, String) -> Unit
    ): Result<Unit> = runCatching {
        // 1. Instant hit if already separated by HTDemucs previously
        if (cacheDir.isNotEmpty() && native.loadCachedAiStems(cacheDir, trackKey)) {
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
            val job = currentCoroutineContext()
            val env = OrtEnvironment.getEnvironment()
            onProgress(0.06f, "Подготовка HTDemucs…")
            // Single separation at a time under sourceLock. A killed process leaves
            // at most one scratch file, overwritten on the next attempt.
            val scratch = File(context.cacheDir, "htdemucs-compact.tmp")
            val session = try {
                CompactModel.write(model, scratch) { job.ensureActive() }
                job.ensureActive()
                OrtSession.SessionOptions().use { opts ->
                    opts.setOptimizationLevel(OrtSession.SessionOptions.OptLevel.ALL_OPT)
                    opts.setIntraOpNumThreads(threads.coerceIn(1, aiThreadLimit))
                    opts.addConfigEntry("session.intra_op.allow_spinning", "0")
                    // Reuse the CPU arena without retaining a second full chunk plan.
                    opts.setMemoryPatternOptimization(false)
                    env.createSession(scratch.absolutePath, opts)
                }
            } finally {
                scratch.delete()
            }

            session.use {
                val inputName = session.inputNames.single { it == "mix" }
                val outputName = session.outputNames.single { it == "stems" }
                val plan = AiWindowPlan(totalFrames, overlapPercent)
                val totalChunks = plan.count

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
                            val start = plan.start(index)
                            onProgress(0.08f + 0.84f * index / totalChunks, "HTDemucs AI · фрагмент ${index + 1} / $totalChunks")
                            check(native.readAiChunkPlanar(start, N_SAMPLES, input)) {
                                "Не удалось прочитать фрагмент HTDemucs"
                            }
                            runWindow(session, inputs, outputs)
                            currentCoroutineContext().ensureActive()
                            check(native.accumulateAiChunkPlanar(start, N_SAMPLES, plan.overlap(index), output)) {
                                "Ошибка сборки AI-фрагмента ${index + 1}"
                            }
                        }
                    }
                }
            }

            onProgress(0.95f, "Подготовка 4 дорожек…")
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
