package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Signal
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

val OCTAVE_CENTERS = doubleArrayOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)

data class QualityThresholds(
    val minPeakSnrDb: Double = 40.0,
    val minBandSnrDb: Double = 20.0,
    val maxClipFraction: Double = 1e-4,
    val minLevelDbfs: Double = -50.0,
    val maxRepeatRmsDb: Double = 1.5,
)

@Serializable
data class QualityReport(
    @SerialName("peak_dbfs") val peakDbfs: Double,
    @SerialName("clip_fraction") val clipFraction: Double,
    @SerialName("ir_snr_db") val irSnrDb: Double,
    @SerialName("band_snr_db") val bandSnrDb: Map<String, Double> = emptyMap(),
    @SerialName("delay_s") val delayS: Double? = null,
    val issues: List<String> = emptyList(),
) {
    val ok: Boolean get() = issues.isEmpty()
}

/** Measurement quality metrics with plain-language issues (port of Python `quality`). */
object Quality {
    fun peakDbfs(x: DoubleArray) = 20 * log10(max(x.maxOf { abs(it) }, 1e-12))

    fun clipFraction(x: DoubleArray, threshold: Double = 0.999) = x.count { abs(it) >= threshold }.toDouble() / x.size

    /** Main peak vs RMS of the last [tailFraction] of the IR. */
    fun irSnrDb(ir: ImpulseResponse, tailFraction: Double = 0.15): Double {
        val s = ir.samples
        val start = (s.size * (1 - tailFraction)).toInt()
        val noise = if (start < s.size) sqrt((start until s.size).sumOf { s[it] * s[it] } / (s.size - start)) else 1e-12
        return 20 * log10(abs(s[ir.peakIndex]) / max(noise, 1e-15))
    }

    /** Per-octave SNR: PSD during the sweep vs background noise before it. */
    fun bandSnrDb(active: DoubleArray, noise: DoubleArray, fs: Int, centers: DoubleArray = OCTAVE_CENTERS): Map<Double, Double> {
        if (noise.size < fs / 10 || active.size < fs / 10) return emptyMap()
        val nper = minOf(8192, noise.size, active.size)
        val (f, pSig) = Signal.welch(active, fs.toDouble(), nper)
        val (_, pNoise) = Signal.welch(noise, fs.toDouble(), nper)
        val out = LinkedHashMap<Double, Double>()
        for (fc in centers) {
            if (fc * sqrt(2.0) >= fs / 2.0) continue
            var s = 0.0; var nz = 0.0; var any = false
            for (k in f.indices) if (f[k] >= fc / sqrt(2.0) && f[k] < fc * sqrt(2.0)) { s += pSig[k]; nz += pNoise[k]; any = true }
            if (any) out[fc] = 10 * log10(s / max(nz, 1e-30))
        }
        return out
    }

    fun assess(
        recording: DoubleArray, ir: ImpulseResponse, fs: Int, preSilenceS: Double,
        thresholds: QualityThresholds = QualityThresholds(), correctionBand: Pair<Double, Double> = 20.0 to 300.0,
    ): QualityReport {
        val pk = peakDbfs(recording)
        val clip = clipFraction(recording)
        val snr = irSnrDb(ir)
        val arrival = (max(preSilenceS + (ir.delayS ?: 0.0), 0.0) * fs).toInt()
        val guard = (0.05 * fs).toInt()
        val noise = recording.copyOfRange(0, min(max(arrival - guard, 0), recording.size))
        val active = recording.copyOfRange(min(arrival, recording.size), min(arrival + fs * 4, recording.size))
        val bands = bandSnrDb(active, noise, fs)
        val issues = mutableListOf<String>()
        if (clip > thresholds.maxClipFraction) {
            issues += "Recording clipped (${"%.2f".format(clip * 100)}% of samples). Lower the playback or input level."
        }
        if (pk < thresholds.minLevelDbfs) issues += "Recording is very quiet (${"%.0f".format(pk)} dBFS). Raise the speaker volume."
        if (snr < thresholds.minPeakSnrDb) {
            issues += "Low signal-to-noise ratio (${"%.0f".format(snr)} dB). Reduce background noise or raise the volume."
        }
        val weak = bands.filter { (fc, v) -> fc >= correctionBand.first && fc <= correctionBand.second && v < thresholds.minBandSnrDb }.keys
        if (weak.isNotEmpty()) issues += "Bass measurement is noisy at " + weak.joinToString { "${fmtG(it)} Hz" } + "."
        return QualityReport(pk, clip, snr, bands.mapKeys { (k, _) -> k.toString() }, ir.delayS, issues)
    }

    private fun fmtG(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else v.toString()
}
