package dev.ambience.audio

import android.Manifest
import android.annotation.SuppressLint
import android.content.Context
import android.content.pm.PackageManager
import android.media.AudioAttributes
import android.media.AudioDeviceInfo
import android.media.AudioFormat
import android.media.AudioManager
import android.media.AudioRecord
import android.media.AudioTrack
import android.media.MediaRecorder
import kotlin.math.log10
import kotlin.math.max
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.async
import kotlinx.coroutines.coroutineScope
import kotlinx.coroutines.ensureActive
import kotlinx.coroutines.withContext

/**
 * AudioTrack (media usage, so it follows the user's output — e.g. Bluetooth) plus
 * AudioRecord at the same rate. The mic uses the UNPROCESSED source when the phone
 * supports it (no AGC/noise suppression, which would distort the measurement),
 * otherwise VOICE_RECOGNITION (the least-processed fallback).
 */
class AndroidMeasurementIo(context: Context) : MeasurementIo {
    private val app = context.applicationContext
    private val audio = app.getSystemService(AudioManager::class.java)

    private val unprocessedSupported: Boolean =
        audio.getProperty(AudioManager.PROPERTY_SUPPORT_AUDIO_SOURCE_UNPROCESSED) == "true"

    @Volatile private var source: MicSource = MicSource.AUTO

    override fun setSource(source: MicSource) { this.source = source }

    private fun resolve(s: MicSource): Pair<Int, String> = when (s) {
        MicSource.AUTO -> if (unprocessedSupported) MediaRecorder.AudioSource.UNPROCESSED to "unprocessed"
            else MediaRecorder.AudioSource.VOICE_RECOGNITION to "voice_recognition"
        MicSource.VOICE_RECOGNITION -> MediaRecorder.AudioSource.VOICE_RECOGNITION to s.key
        MicSource.MIC -> MediaRecorder.AudioSource.MIC to s.key
        MicSource.CAMCORDER -> MediaRecorder.AudioSource.CAMCORDER to s.key
        MicSource.VOICE_PERFORMANCE -> MediaRecorder.AudioSource.VOICE_PERFORMANCE to s.key
    }

    override fun microphones(): List<MicInfo> = audio.getDevices(AudioManager.GET_DEVICES_INPUTS)
        .filter { it.type in MIC_TYPES }
        .map { d ->
            val kind = if (d.type == AudioDeviceInfo.TYPE_BUILTIN_MIC) "builtin" else "usb"
            val name = if (kind == "builtin") "Phone microphone" else d.productName?.toString()?.ifBlank { null } ?: "USB microphone"
            MicInfo(d.id, name, kind, unprocessedSupported)
        }
        .sortedBy { if (it.kind == "usb") 0 else 1 } // an external measurement mic is preferred when present

    @SuppressLint("MissingPermission")
    override suspend fun playAndRecord(
        signal: DoubleArray, fs: Int, mic: MicInfo?, tailS: Double, onLevel: (InputLevel) -> Unit,
    ): Recording = withContext(Dispatchers.IO) {
        check(app.checkSelfPermission(Manifest.permission.RECORD_AUDIO) == PackageManager.PERMISSION_GRANTED) {
            "Microphone permission not granted"
        }
        val chosen = mic ?: microphones().firstOrNull() ?: error("No microphone available")
        val (source, sourceName) = resolve(this@AndroidMeasurementIo.source)
        val total = signal.size + (tailS * fs).toInt()
        val recordFormat = AudioFormat.Builder().setSampleRate(fs).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setChannelMask(AudioFormat.CHANNEL_IN_MONO).build()
        val minRec = AudioRecord.getMinBufferSize(fs, AudioFormat.CHANNEL_IN_MONO, AudioFormat.ENCODING_PCM_FLOAT)
        val record = AudioRecord.Builder().setAudioSource(source).setAudioFormat(recordFormat)
            .setBufferSizeInBytes(max(minRec * 4, fs / 5 * 4)).build()
        audio.getDevices(AudioManager.GET_DEVICES_INPUTS).firstOrNull { it.id == chosen.id }?.let { record.setPreferredDevice(it) }

        val trackFormat = AudioFormat.Builder().setSampleRate(fs).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
            .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build()
        val minPlay = AudioTrack.getMinBufferSize(fs, AudioFormat.CHANNEL_OUT_STEREO, AudioFormat.ENCODING_PCM_FLOAT)
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(trackFormat).setTransferMode(AudioTrack.MODE_STREAM)
            .setBufferSizeInBytes(max(minPlay * 2, fs / 5 * 8)).build()
        try {
            check(record.state == AudioRecord.STATE_INITIALIZED) { "Microphone could not be opened" }
            check(track.state == AudioTrack.STATE_INITIALIZED) { "Audio output could not be opened" }
            val out = FloatArray(total)
            record.startRecording()
            coroutineScope {
                val reader = async {
                    val chunk = FloatArray(fs / 20)
                    var pos = 0
                    while (pos < total) {
                        ensureActive()
                        val n = record.read(chunk, 0, minOf(chunk.size, total - pos), AudioRecord.READ_BLOCKING)
                        if (n < 0) error("Recording failed (code $n)")
                        chunk.copyInto(out, pos, 0, n)
                        pos += n
                        onLevel(level(chunk, n, pos.toFloat() / total))
                    }
                }
                track.play()
                val frames = fs / 20
                val buf = FloatArray(frames * 2)
                var i = 0
                while (i < signal.size) {
                    ensureActive()
                    val n = minOf(frames, signal.size - i)
                    for (k in 0 until n) { val v = signal[i + k].toFloat(); buf[2 * k] = v; buf[2 * k + 1] = v }
                    var written = 0
                    while (written < n * 2) {
                        val w = track.write(buf, written, n * 2 - written, AudioTrack.WRITE_BLOCKING)
                        if (w < 0) error("Playback failed (code $w)")
                        written += w
                    }
                    i += n
                }
                reader.await()
            }
            Recording(DoubleArray(total) { out[it].toDouble() }, fs, chosen, sourceName)
        } finally {
            runCatching { track.stop() }; track.release()
            runCatching { record.stop() }; record.release()
        }
    }

    override suspend fun <T> holdingOutput(block: suspend () -> T): T {
        val fs = 48000
        val silence = FloatArray(fs / 10 * 2) // 100 ms stereo, looped
        val track = AudioTrack.Builder()
            .setAudioAttributes(AudioAttributes.Builder().setUsage(AudioAttributes.USAGE_MEDIA)
                .setContentType(AudioAttributes.CONTENT_TYPE_MUSIC).build())
            .setAudioFormat(AudioFormat.Builder().setSampleRate(fs).setEncoding(AudioFormat.ENCODING_PCM_FLOAT)
                .setChannelMask(AudioFormat.CHANNEL_OUT_STEREO).build())
            .setTransferMode(AudioTrack.MODE_STATIC).setBufferSizeInBytes(silence.size * 4).build()
        return try {
            track.write(silence, 0, silence.size, AudioTrack.WRITE_BLOCKING)
            track.setLoopPoints(0, silence.size / 2, -1)
            track.play()
            block()
        } finally {
            runCatching { track.stop() }; track.release()
        }
    }

    private fun level(x: FloatArray, n: Int, progress: Float): InputLevel {
        var peak = 0f; var sum = 0.0
        for (k in 0 until n) { val v = x[k]; if (kotlin.math.abs(v) > peak) peak = kotlin.math.abs(v); sum += v * v }
        return InputLevel(20 * log10(max(peak.toDouble(), 1e-9)), 10 * log10(max(sum / max(n, 1), 1e-18)), progress)
    }

    private companion object {
        val MIC_TYPES = setOf(AudioDeviceInfo.TYPE_BUILTIN_MIC, AudioDeviceInfo.TYPE_USB_DEVICE, AudioDeviceInfo.TYPE_USB_HEADSET)
    }
}

