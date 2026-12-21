package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Signal
import kotlin.math.abs
import kotlin.math.ln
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
    /** Half the fitter's 1 dB tolerance: with the 2σ gate (ADR_011) every correction it would make can pass. */
    val maxRegionUncertaintyDb: Double = 0.5,
)

/** Per-region quality (PLAN_002): median single-sweep SNR, uncertainty and repeat spread at the region's resolution. */
@Serializable
data class RegionQuality(
    val name: String,
    @SerialName("f_lo") val fLo: Double,
    @SerialName("f_hi") val fHi: Double,
    val fraction: Double,
    @SerialName("snr_db") val snrDb: Double,
    @SerialName("uncertainty_db") val uncertaintyDb: Double,
    @SerialName("repeat_db") val repeatDb: Double? = null,
    /** Median harmonic distortion (orders 2–5) from the sweep (P5); null when not measured. */
    @SerialName("distortion_pct") val distortionPct: Double? = null,
    /** That figure is at the noise floor: the true distortion is at most this. */
    @SerialName("distortion_limited") val distortionLimited: Boolean = false,
)

@Serializable
data class QualityReport(
    @SerialName("peak_dbfs") val peakDbfs: Double,
    @SerialName("clip_fraction") val clipFraction: Double,
    @SerialName("ir_snr_db") val irSnrDb: Double,
    @SerialName("band_snr_db") val bandSnrDb: Map<String, Double> = emptyMap(),
    @SerialName("delay_s") val delayS: Double? = null,
    val issues: List<String> = emptyList(),
    val sweeps: Int = 1,
    @SerialName("repeat_rms_db") val repeatRmsDb: Double? = null,
    val regions: List<RegionQuality> = emptyList(),
    /** Measured recorder clock drift (ADR_012); null when not estimated. */
    @SerialName("drift_ppm") val driftPpm: Double? = null,
    /** "sequence" or "bands" when compensation was applied, else null. */
    @SerialName("drift_method") val driftMethod: String? = null,
    /** Sweeps left out as outliers (P5), 0-based within the playback. */
    @SerialName("rejected_sweeps") val rejectedSweeps: List<Int> = emptyList(),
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

    const val SWEEP_TAIL_S = 0.1

    /**
     * Per-octave SNR measured only while the sweep is inside each octave (mirror of Python
     * `swept_band_snr_db`). Averaging over the whole sweep dilutes each band by the
     * sweep-time ratio (≈10 dB) and, with a fixed window, can miss the top octaves entirely.
     */
    fun sweptBandSnrDb(
        recording: DoubleArray, arrival: Int, noise: DoubleArray, fs: Int, sweep: LogSweep,
        centers: DoubleArray = OCTAVE_CENTERS, tailS: Double = SWEEP_TAIL_S,
    ): Map<Double, Double> {
        if (noise.size < fs / 10) return emptyMap()
        val out = LinkedHashMap<Double, Double>()
        for (fc in centers) {
            val lo = fc / sqrt(2.0); val hi = fc * sqrt(2.0)
            if (hi >= fs / 2.0 || hi <= sweep.fStart || lo >= sweep.fEnd) continue
            val t0 = sweep.timeAt(max(lo, sweep.fStart))
            val t1 = sweep.timeAt(min(hi, sweep.fEnd)) + tailS
            val a = min(arrival + (t0 * fs).toInt(), recording.size)
            val b = min(arrival + (t1 * fs).toInt(), recording.size)
            if (b - a < fs / 20) continue
            val seg = recording.copyOfRange(a, b)
            val nper = minOf(8192, seg.size, noise.size)
            val (f, pSig) = Signal.welch(seg, fs.toDouble(), nper)
            val (_, pNoise) = Signal.welch(noise, fs.toDouble(), nper)
            var sSum = 0.0; var nSum = 0.0; var any = false
            for (k in f.indices) if (f[k] >= lo && f[k] < hi) { sSum += pSig[k]; nSum += pNoise[k]; any = true }
            if (any) out[fc] = 10 * log10(sSum / max(nSum, 1e-30))
        }
        return out
    }

    /** With [sweep], band SNR uses [sweptBandSnrDb]; without it, a fixed 4 s window (legacy, understated). */
    fun assess(
        recording: DoubleArray, ir: ImpulseResponse, fs: Int, preSilenceS: Double,
        thresholds: QualityThresholds = QualityThresholds(), correctionBand: Pair<Double, Double> = 20.0 to 300.0,
        sweep: LogSweep? = null,
    ): QualityReport {
        val pk = peakDbfs(recording)
        val clip = clipFraction(recording)
        val snr = irSnrDb(ir)
        val arrival = (max(preSilenceS + (ir.delayS ?: 0.0), 0.0) * fs).toInt()
        val guard = (0.05 * fs).toInt()
        val noise = recording.copyOfRange(0, min(max(arrival - guard, 0), recording.size))
        val bands = if (sweep != null) sweptBandSnrDb(recording, arrival, noise, fs, sweep) else
            bandSnrDb(recording.copyOfRange(min(arrival, recording.size), min(arrival + fs * 4, recording.size)), noise, fs)
        return QualityReport(pk, clip, snr, bands.mapKeys { (k, _) -> k.toString() }, ir.delayS,
            issues(pk, clip, snr, bands, thresholds, correctionBand))
    }

    /** User-facing problems with a measurement, in the order they should be fixed. */
    fun issues(
        pk: Double, clip: Double, snr: Double, bands: Map<Double, Double>, thresholds: QualityThresholds,
        correctionBand: Pair<Double, Double> = 20.0 to 300.0, repeatRmsDb: Double? = null,
    ): List<String> {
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
        if (repeatRmsDb != null && repeatRmsDb > thresholds.maxRepeatRmsDb) {
            issues += "Repeated sweeps disagree (${"%.1f".format(repeatRmsDb)} dB). Keep the phone still and the room quiet."
        }
        return issues
    }

    private val REGION_LABELS = mapOf("bass" to "Bass", "low_mid" to "Low mids", "mid" to "Mids", "treble" to "Treble")
    /** Treble is not corrected without a calibrated mic. */
    val CORRECTED_REGIONS = setOf("bass", "low_mid", "mid")
    /** Below this SNR the uncertainty is noise-driven; above it the chain or position changed. */
    const val NOISY_SNR_DB = 30.0
    const val DISTORTION_WARN_PCT = 10.0

    /** Corrected regions whose uncertainty exceeds the threshold, with the likely cause (Python `region_issues`). */
    fun regionIssues(regions: List<RegionQuality>, thresholds: QualityThresholds): List<String> = regions.mapNotNull { r ->
        if (r.name !in CORRECTED_REGIONS || r.uncertaintyDb <= thresholds.maxRegionUncertaintyDb) return@mapNotNull null
        val label = REGION_LABELS[r.name] ?: r.name
        val u = "%.1f".format(r.uncertaintyDb)
        if (r.repeatDb == null || r.snrDb < NOISY_SNR_DB) {
            "$label measurement is uncertain (±$u dB): the test sound is only ${"%.0f".format(r.snrDb)} dB above " +
                "the room noise there. Raise the volume or make the room quieter."
        } else {
            "$label measurement is uncertain (±$u dB): the repeated sweeps disagree. " +
                "Keep the phone still and the room quiet, then measure again."
        }
    }

    /** Corrected regions where the speaker distorted audibly during the sweep (not at the noise floor). */
    fun distortionIssues(regions: List<RegionQuality>): List<String> {
        val loud = regions.filter {
            it.name in CORRECTED_REGIONS && it.distortionPct != null && !it.distortionLimited && it.distortionPct > DISTORTION_WARN_PCT
        }
        if (loud.isEmpty()) return emptyList()
        val worst = loud.maxBy { it.distortionPct!! }
        val names = loud.joinToString(", ") { (REGION_LABELS[it.name] ?: it.name).lowercase() }
        return listOf("The speaker distorts in the $names (${"%.0f".format(worst.distortionPct)} % in the " +
            "${(REGION_LABELS[worst.name] ?: worst.name).lowercase()}). The measurement is still valid, but lower the " +
            "volume a little: the correction is meant for normal listening levels.")
    }

    fun rejectedIssue(rejected: List<Int>, total: Int): List<String> =
        if (rejected.isEmpty()) emptyList()
        else listOf("Left out sweep ${rejected.joinToString(", ") { (it + 1).toString() }} of $total: it disagreed with " +
            "the others (a glitch in the stream or a noise).")

    private fun fmtG(v: Double) = if (v == Math.floor(v)) v.toLong().toString() else v.toString()
}
