package dev.ambience.acoustics.io

import java.io.ByteArrayOutputStream
import java.nio.ByteBuffer
import java.nio.ByteOrder

/** Minimal WAV I/O (PCM 16/24/32-bit and IEEE float), mono mixdown on read. */
object Wav {
    data class Audio(val samples: DoubleArray, val fs: Int)

    fun read(bytes: ByteArray): Audio {
        val b = ByteBuffer.wrap(bytes).order(ByteOrder.LITTLE_ENDIAN)
        require(String(bytes, 0, 4) == "RIFF" && String(bytes, 8, 4) == "WAVE") { "not a WAV file" }
        var pos = 12
        var format = 0; var channels = 0; var fs = 0; var bits = 0
        while (pos + 8 <= bytes.size) {
            val id = String(bytes, pos, 4)
            val size = b.getInt(pos + 4)
            val body = pos + 8
            when (id) {
                "fmt " -> {
                    format = b.getShort(body).toInt() and 0xFFFF
                    channels = b.getShort(body + 2).toInt()
                    fs = b.getInt(body + 4)
                    bits = b.getShort(body + 14).toInt()
                    if (format == 0xFFFE) format = b.getShort(body + 24).toInt() // WAVE_FORMAT_EXTENSIBLE sub-format
                }
                "data" -> {
                    require(channels > 0) { "data before fmt" }
                    val frameBytes = channels * bits / 8
                    val frames = minOf(size, bytes.size - body) / frameBytes
                    val out = DoubleArray(frames) { i ->
                        var s = 0.0
                        for (c in 0 until channels) s += sample(b, body + i * frameBytes + c * bits / 8, format, bits)
                        s / channels
                    }
                    return Audio(out, fs)
                }
            }
            pos = body + size + (size and 1)
        }
        throw IllegalArgumentException("WAV has no data chunk")
    }

    private fun sample(b: ByteBuffer, at: Int, format: Int, bits: Int): Double = when {
        format == 3 && bits == 32 -> b.getFloat(at).toDouble()
        format == 3 && bits == 64 -> b.getDouble(at)
        bits == 16 -> b.getShort(at) / 32768.0
        bits == 24 -> ((b.get(at).toInt() and 0xFF) or ((b.get(at + 1).toInt() and 0xFF) shl 8) or (b.get(at + 2).toInt() shl 16)) / 8388608.0
        bits == 32 -> b.getInt(at) / 2147483648.0
        bits == 8 -> ((b.get(at).toInt() and 0xFF) - 128) / 128.0
        else -> throw IllegalArgumentException("unsupported WAV format $format/$bits-bit")
    }

    /** 32-bit float mono WAV (for saving raw measurement recordings). */
    fun writeFloat(samples: FloatArray, fs: Int): ByteArray {
        val data = samples.size * 4
        val b = ByteBuffer.allocate(44 + data).order(ByteOrder.LITTLE_ENDIAN)
        b.put("RIFF".toByteArray()).putInt(36 + data).put("WAVE".toByteArray())
        b.put("fmt ".toByteArray()).putInt(16).putShort(3).putShort(1).putInt(fs).putInt(fs * 4).putShort(4).putShort(32)
        b.put("data".toByteArray()).putInt(data)
        samples.forEach { b.putFloat(it) }
        return ByteArrayOutputStream().apply { write(b.array()) }.toByteArray()
    }
}
