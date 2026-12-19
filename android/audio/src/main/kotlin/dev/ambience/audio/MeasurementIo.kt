package dev.ambience.audio

/** A microphone the app can measure with. */
data class MicInfo(val id: Int, val name: String, val kind: String, val unprocessed: Boolean)

/** One synchronised play-and-record pass. */
data class Recording(
    val samples: DoubleArray,
    val fs: Int,
    val mic: MicInfo,
    /** Audio source actually used ("unprocessed", "voice_recognition", ...): matters for trusting the bass. */
    val source: String,
)

/** Live input level while recording, for the UI meter. */
data class InputLevel(val peakDbfs: Double, val rmsDbfs: Double, val progress: Float)

/**
 * Plays an excitation through the current media output while recording a microphone
 * (extension point). v1: [AndroidMeasurementIo] (AudioTrack + AudioRecord). Timing
 * offsets between the two (Bluetooth latency, buffering) are removed by sweep
 * deconvolution, so no low-latency path is needed; an Oboe/USB implementation can
 * slot in here if it ever is.
 */
interface MeasurementIo {
    fun microphones(): List<MicInfo>

    /**
     * Plays [signal] (mono, at [fs]) and records [mic] for the signal length plus
     * [tailS] seconds (covers output latency, e.g. ~0.2–0.3 s over Bluetooth).
     */
    suspend fun playAndRecord(
        signal: DoubleArray,
        fs: Int,
        mic: MicInfo? = null,
        tailS: Double = 1.0,
        onLevel: (InputLevel) -> Unit = {},
    ): Recording
}
