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

/**
 * Which Android capture path to measure through. Phones without UNPROCESSED apply HAL-side
 * processing that differs per path and may adapt per recording session; the right choice is
 * found by measurement (Diagnostics → engine check repeatability), not assumed.
 */
enum class MicSource(val key: String, val label: String) {
    AUTO("auto", "Auto"),
    VOICE_RECOGNITION("voice_recognition", "Voice recognition"),
    MIC("mic", "Mic"),
    CAMCORDER("camcorder", "Camcorder"),
    VOICE_PERFORMANCE("voice_performance", "Voice performance");

    companion object {
        fun of(key: String) = entries.firstOrNull { it.key == key } ?: AUTO
    }
}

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

    /** Capture path for later recordings (default: [MicSource.AUTO]). */
    fun setSource(source: MicSource) {}

    /**
     * Runs [block] with the output stream held open (silence between sweeps). Bluetooth sinks renegotiate
     * buffering and SBC bit allocation on each new stream, so sweeps meant to be compared should share one.
     */
    suspend fun <T> holdingOutput(block: suspend () -> T): T = block()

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
