package io.github.greyxp1.veil

import ai.onnxruntime.OnnxTensor
import ai.onnxruntime.OrtEnvironment
import ai.onnxruntime.OrtSession
import android.content.Context
import android.graphics.Bitmap
import java.io.File
import java.io.FileOutputStream
import java.io.IOException
import java.net.HttpURLConnection
import java.net.URL
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.FloatBuffer
import java.nio.LongBuffer
import java.security.MessageDigest
import kotlin.math.min
import kotlin.math.sqrt

private const val IMAGE_SIZE = 224
private const val TEXT_LENGTH = 64
private const val END = 1L

/** Google's SigLIP 2, which puts pictures and the words describing them close together as lists of numbers. */
class Model(context: Context) {
    private class Part(val name: String, val source: String, val size: Long, val sha256: String)

    private val dir = File(context.noBackupFilesDir, "model")
    private val environment = OrtEnvironment.getEnvironment().apply { setTelemetry(false) }

    val ready get() = parts.all { File(dir, it.name).length() == it.size }

    /** Downloads what's missing, picking up where an earlier try stopped, until [stopped]. */
    fun download(stopped: () -> Boolean) {
        dir.mkdirs()
        for (part in parts) {
            val file = File(dir, part.name)
            if (file.length() == part.size) continue
            val partial = File(dir, "${part.name}.part")
            val connection = URL("$SOURCE/${part.source}").openConnection() as HttpURLConnection
            try {
                connection.connectTimeout = 15_000
                connection.readTimeout = 30_000
                if (partial.length() > 0) connection.setRequestProperty("Range", "bytes=${partial.length()}-")
                val resumed = connection.responseCode == HttpURLConnection.HTTP_PARTIAL
                if (!resumed && connection.responseCode != HttpURLConnection.HTTP_OK) throw IOException("${part.source}: ${connection.responseCode}")
                FileOutputStream(partial, resumed).use { out ->
                    connection.inputStream.use { input ->
                        val buffer = ByteArray(1 shl 16)
                        while (true) {
                            if (stopped()) return
                            val n = input.read(buffer)
                            if (n < 0) break
                            out.write(buffer, 0, n)
                        }
                    }
                }
            } finally {
                connection.disconnect()
            }
            if (hash(partial) != part.sha256 || !partial.renameTo(file)) {
                partial.delete()
                throw IOException("${part.source} arrived damaged")
            }
        }
    }

    private fun hash(file: File): String {
        val digest = MessageDigest.getInstance("SHA-256")
        file.inputStream().use { input ->
            val buffer = ByteArray(1 shl 16)
            while (true) digest.update(buffer, 0, input.read(buffer).takeIf { it >= 0 } ?: break)
        }
        return digest.digest().joinToString("") { "%02x".format(it) }
    }

    private fun session(name: String): OrtSession = OrtSession.SessionOptions().use {
        // More threads don't make a Pixel 9 any faster.
        it.setIntraOpNumThreads(2)
        environment.createSession(File(dir, name).path, it)
    }

    /** Describes pictures. Loading it takes a moment, so one is kept for many pictures. */
    inner class Pictures : AutoCloseable {
        private val session = session(PICTURES)
        private val input = ByteBuffer.allocateDirect(3 * IMAGE_SIZE * IMAGE_SIZE * 4).order(ByteOrder.nativeOrder()).asFloatBuffer()
        private val pixels = IntArray(IMAGE_SIZE * IMAGE_SIZE)

        fun describe(picture: Bitmap): FloatArray {
            // Halving first keeps details that a single large step would skip over.
            var scaled = picture
            while (min(scaled.width, scaled.height) >= 2 * IMAGE_SIZE) {
                scaled = Bitmap.createScaledBitmap(scaled, scaled.width / 2, scaled.height / 2, true)
            }
            Bitmap.createScaledBitmap(scaled, IMAGE_SIZE, IMAGE_SIZE, true).getPixels(pixels, 0, IMAGE_SIZE, 0, 0, IMAGE_SIZE, IMAGE_SIZE)
            for (channel in 0..2) {
                val shift = 16 - 8 * channel
                for (i in pixels.indices) input.put(channel * pixels.size + i, (pixels[i] shr shift and 0xFF) / 127.5f - 1)
            }
            return OnnxTensor.createTensor(environment, input, longArrayOf(1, 3, IMAGE_SIZE.toLong(), IMAGE_SIZE.toLong())).use {
                session.describe("pixel_values", it)
            }
        }

        override fun close() = session.close()
    }

    /** Describes search text. */
    inner class Words : AutoCloseable {
        private val session = session(WORDS)
        private val tokenizer = Tokenizer(File(dir, TOKENS))

        fun describe(text: String): FloatArray {
            val tokens = LongArray(TEXT_LENGTH)
            (tokenizer.encode(text.lowercase()).take(TEXT_LENGTH - 1) + END).forEachIndexed { i, token -> tokens[i] = token }
            return OnnxTensor.createTensor(environment, LongBuffer.wrap(tokens), longArrayOf(1, TEXT_LENGTH.toLong())).use {
                session.describe("input_ids", it)
            }
        }

        override fun close() = session.close()
    }

    private fun OrtSession.describe(name: String, input: OnnxTensor): FloatArray =
        run(mapOf(name to input), setOf("pooler_output")).use { result ->
            val buffer: FloatBuffer = (result[0] as OnnxTensor).floatBuffer
            val values = FloatArray(buffer.remaining()).also(buffer::get)
            var sum = 0f
            for (v in values) sum += v * v
            val length = sqrt(sum)
            FloatArray(values.size) { values[it] / length }
        }

    private companion object {
        const val SOURCE = "https://huggingface.co/onnx-community/siglip2-base-patch16-224-ONNX/resolve/dedd1e35000301332db9d8d769b3c0f9d5af72ad"
        const val PICTURES = "pictures.onnx"
        const val WORDS = "words.onnx"
        const val TOKENS = "tokens"
        val parts = listOf(
            Part(PICTURES, "onnx/vision_model.onnx", 371_807_752, "c0573e3f4140c3a7c4e9cc5912bd6b26a033b46a6a8e8af26cbea262b163bcad"),
            Part(WORDS, "onnx/text_model_q4f16.onnx", 442_779_433, "596e67924c3d4b15d30f7532d892da13cfe26fbc229b4442a911bfce16498154"),
            Part(TOKENS, "tokenizer.model", 4_241_003, "61a7b147390c64585d6c3543dd6fc636906c9af3865a5548f27f31aee1d4c8e2"),
        )
    }
}

/** Splits text into the pieces listed in a SentencePiece model, joining the likeliest neighbours first. */
private class Tokenizer(file: File) {
    private val ids = HashMap<String, Int>()
    private val scores: FloatArray

    init {
        val data = ByteBuffer.wrap(file.readBytes()).order(ByteOrder.LITTLE_ENDIAN)
        fun number(): Int {
            var value = 0
            var shift = 0
            while (true) {
                val byte = data.get().toInt()
                value = value or (byte and 0x7F shl shift)
                if (byte >= 0) return value
                shift += 7
            }
        }
        fun skip(tag: Int) {
            when (tag and 7) {
                0 -> number()
                2 -> number().let { data.position(data.position() + it) }
                5 -> data.position(data.position() + 4)
                else -> throw IOException("Unknown field $tag in $file")
            }
        }
        val found = ArrayList<Float>()
        while (data.hasRemaining()) {
            val tag = number()
            // Field 1 holds a piece, with its text in field 1 and its score in field 2.
            if (tag != 10) {
                skip(tag)
                continue
            }
            val end = number() + data.position()
            var text = ""
            var score = 0f
            while (data.position() < end) {
                when (val field = number()) {
                    10 -> text = String(ByteArray(number()).also(data::get))
                    21 -> score = data.getFloat()
                    else -> skip(field)
                }
            }
            ids.putIfAbsent(text, found.size)
            found += score
        }
        scores = found.toFloatArray()
    }

    fun encode(text: String): List<Long> {
        val pieces = text.replace(' ', '\u2581').codePoints().toArray().mapTo(ArrayList()) { String(Character.toChars(it)) }
        while (true) {
            val best = (0 until pieces.size - 1).filter { pieces[it] + pieces[it + 1] in ids }
                .maxByOrNull { scores[ids.getValue(pieces[it] + pieces[it + 1])] } ?: break
            pieces[best] += pieces.removeAt(best + 1)
        }
        return pieces.flatMap { piece ->
            ids[piece]?.let { listOf(it.toLong()) }
                ?: piece.toByteArray().map { ids.getValue("<0x%02X>".format(it)).toLong() }
        }
    }
}
