package com.overdose.player.audio

import java.io.File
import java.io.RandomAccessFile
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.security.DigestOutputStream
import java.security.MessageDigest

/**
 * Only for the SHA-256 pinned StemSplitio export. Its 340-frame ISTFT denominator
 * is independent of audio. The unrolled graph builds it with 680 ScatterNDs.
 * Replace just those nodes (3783..24883) with one float Constant. Both the
 * source and the resulting protobuf must match before ONNX Runtime sees it.
 */
internal object CompactModel {
    const val SOURCE_HASH = "d05c269d0178d2a72ad484b10b11dd370193fc923201c3b27a99f848745db70a"
    private const val RESULT_HASH = "cd56abd9c74cff62b51d87de493be8611b19cc964aa20095633a5e9f7a106395"
    private const val START = 67_745_684L
    private const val WINDOW = 67_747_410L
    private const val END = 81_361_519L

    private fun hex(value: String) = value.chunked(2).map { it.toInt(16).toByte() }.toByteArray()

    fun write(source: File, target: File, checkActive: () -> Unit) {
        val digest = MessageDigest.getInstance("SHA-256")
        RandomAccessFile(source, "r").use { input ->
            val bytes = ByteArray(256 * 1024)
            val original = MessageDigest.getInstance("SHA-256")
            DigestOutputStream(target.outputStream().buffered(), digest).use { output ->
                fun transfer(end: Long, keep: Boolean) {
                    while (input.filePointer < end) {
                        checkActive()
                        val size = minOf(bytes.size.toLong(), end - input.filePointer).toInt()
                        input.readFully(bytes, 0, size)
                        original.update(bytes, 0, size)
                        if (keep) output.write(bytes, 0, size)
                    }
                }
                // GraphProto length (varint) and Constant node up to TensorProto.raw_data.
                transfer(19, true)
                transfer(23, false)
                output.write(hex("adf39149"))
                transfer(START, true)
                output.write(hex("0ac3e054121b2f7265616c5f69737466742f436173745f315f6f75747075745f30" +
                    "2208436f6e7374616e742a98e0540a0576616c75652a8ae0540880981510014a80e054"))
                val window = DoubleArray(4096)
                input.seek(WINDOW)
                input.readFully(bytes, 0, 4096 * 8)
                ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN).asDoubleBuffer().get(window)
                val sum = DoubleArray(351232)
                repeat(340) { frame ->
                    for (i in window.indices) sum[frame * 1024 + i] += window[i]
                }
                val data = ByteBuffer.allocate((sum.size - 4096) * 4).order(ByteOrder.LITTLE_ENDIAN)
                for (i in 2048 until sum.size - 2048) data.putFloat(sum[i].toFloat())
                output.write(data.array())
                output.write(hex("a00104"))
                input.seek(START)
                transfer(END, false)
                transfer(input.length(), true)
                check(original.digest().contentEquals(hex(SOURCE_HASH))) {
                    "Файл HTDemucs повреждён. Удали модель и скачай заново."
                }
            }
            check(digest.digest().contentEquals(hex(RESULT_HASH))) { "Ошибка подготовки HTDemucs" }
        }
    }
}
