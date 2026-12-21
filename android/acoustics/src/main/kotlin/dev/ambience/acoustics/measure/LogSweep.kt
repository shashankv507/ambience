package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.Signal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sin
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.Transient

/** Plays a signal and turns a recording of the system back into an impulse response. */
interface Excitation {
    val fs: Int
    val preSilenceS: Double
    fun signal(): DoubleArray
    fun extractIr(recording: DoubleArray, irLengthS: Double = 1.0): ImpulseResponse
}

/**
 * Exponential sine sweep (Farina), port of Python `LogSweep`. Regularised spectral
 * division gives unity in-band gain; the main peak position yields the playback
 * latency; harmonic distortion lands before the peak and is windowed out.
 */
@Serializable
data class LogSweep(
    @SerialName("f_start") val fStart: Double = 20.0,
    @SerialName("f_end") val fEnd: Double = 20000.0,
    @SerialName("duration_s") val durationS: Double = 5.0,
    override val fs: Int = 48000,
    @SerialName("level_dbfs") val levelDbfs: Double = -6.0,
    @SerialName("fade_in_s") val fadeInS: Double = 0.05,
    @SerialName("fade_out_s") val fadeOutS: Double = 0.01,
    @SerialName("pre_silence_s") override val preSilenceS: Double = 0.5,
    @SerialName("post_silence_s") val postSilenceS: Double = 2.0,
    val name: String = "log_sweep",
    /** Interior knots of a shaped sweep (ADR_013); empty = plain. */
    @SerialName("shape_hz") val shapeHz: List<Double> = emptyList(),
    /** Relative time per unit log-frequency, one per segment. */
    @SerialName("shape_weights") val shapeWeights: List<Double> = emptyList(),
) : Excitation {
    init {
        require(fStart > 0 && fStart < fEnd && fEnd < fs / 2.0) { "need 0 < f_start < f_end < fs/2" }
        require(durationS > 0 && levelDbfs <= 0) { "duration must be > 0 and level <= 0 dBFS" }
        require(fadeInS + fadeOutS < durationS) { "fades longer than sweep" }
        SweepSegments.validate(fStart, fEnd, shapeHz, shapeWeights)
    }

    val shaped: Boolean get() = shapeWeights.isNotEmpty()

    @Transient private val segs: SweepSegments? =
        if (shapeWeights.isNotEmpty()) SweepSegments.of(fStart, fEnd, durationS, shapeHz, shapeWeights) else null

    fun segments(): SweepSegments = segs ?: SweepSegments.of(fStart, fEnd, durationS, emptyList(), emptyList())

    /** Smallest local rate (the plain rate for a plain sweep). */
    val minRate: Double get() = segs?.rate?.min() ?: rate

    /** When the sweep body plays frequency [f] (s). */
    fun timeAt(f: Double): Double = segs?.timeAt(f) ?: (rate * ln(f / fStart))

    /**
     * This sweep as recorded by a clock running [drift] slow relative to the player's: again an exact
     * exponential sweep with frequencies divided and durations multiplied by (1 + drift) (ADR_012).
     */
    fun stretched(drift: Double): LogSweep {
        if (drift == 0.0) return this
        val k = 1 + drift
        return copy(fStart = fStart / k, fEnd = fEnd / k, durationS = durationS * k, shapeHz = shapeHz.map { it / k }, fadeInS = fadeInS * k,
            fadeOutS = fadeOutS * k, preSilenceS = preSilenceS * k, postSilenceS = postSilenceS * k)
    }

    /** L: time for the sweep frequency to grow by a factor e (the mean over a shaped sweep). */
    val rate: Double get() = durationS / ln(fEnd / fStart)

    fun sweep(): DoubleArray {
        val n = (durationS * fs).roundToInt()
        val l = rate
        val nIn = (fadeInS * fs).toInt(); val nOut = (fadeOutS * fs).toInt()
        val g = 10.0.pow(levelDbfs / 20)
        val s = segs
        var seg = 0
        return DoubleArray(n) { i ->
            val t = i.toDouble() / fs
            var env = 1.0
            if (i < nIn) env = 0.5 - 0.5 * cos(PI * i / nIn)
            if (i >= n - nOut) env = 0.5 + 0.5 * cos(PI * (i - (n - nOut)) / nOut)
            if (s == null) sin(2 * PI * fStart * l * (exp(t / l) - 1)) * env * g
            else {
                while (seg + 1 < s.size && s.t0[seg + 1] <= t) seg++
                sin(2 * PI * s.cycles(t, seg)) * env * g
            }
        }
    }

    override fun signal(): DoubleArray {
        val pre = (preSilenceS * fs).roundToInt(); val post = (postSilenceS * fs).roundToInt()
        val body = sweep()
        return DoubleArray(pre + body.size + post).also { body.copyInto(it, pre) }
    }

    /** How far before the linear peak the k-th harmonic IR appears (at least, for a shaped sweep). */
    fun harmonicOffsetS(k: Int) = minRate * ln(k.toDouble())

    /** Raw circular deconvolution of [recording] by the sweep body. */
    /** |G(f)|² of the deconvolution filter for a recording of this length (noise PSD gain; Python `noise_gain`). */
    fun noiseGain(freqs: DoubleArray, recordingLength: Int): DoubleArray {
        val x = sweep()
        val n = Fft.nextFastLen(recordingLength + x.size)
        val (xr, xi) = Fft.rfft(x, n)
        val power = DoubleArray(xr.size) { xr[it] * xr[it] + xi[it] * xi[it] }
        val pmax = power.max()
        val bins = DoubleArray(xr.size) { it * fs.toDouble() / n }
        val g2 = DoubleArray(xr.size) { val d = power[it] + regularisation(bins[it]) * pmax; power[it] / (d * d) }
        return DoubleArray(freqs.size) { Signal.interp(freqs[it], bins, g2) }
    }

    /** Recording minus sweep ⊛ IR while the sweep plays (Python `residual`): the noise that landed in the measurement. */
    fun residual(recording: DoubleArray, ir: ImpulseResponse, guardS: Double = 0.2): DoubleArray {
        val start = (ir.sourcePeakIndex ?: ir.peakIndex) - ir.peakIndex
        val h = DoubleArray(max(start, 0) + ir.samples.size).also { ir.samples.copyInto(it, max(start, 0)) }
        val x = sweep()
        val n = Fft.nextFastLen(x.size + h.size - 1)
        val (ar, ai) = Fft.rfft(x, n); val (br, bi) = Fft.rfft(h, n)
        val yhat = Fft.irfft(DoubleArray(ar.size) { ar[it] * br[it] - ai[it] * bi[it] }, DoubleArray(ar.size) { ar[it] * bi[it] + ai[it] * br[it] }, n)
        val a = ((preSilenceS + (ir.delayS ?: 0.0)) * fs).roundToInt()
        val lo = min(a + (guardS * fs).toInt(), recording.size)
        val hi = min(a + (durationS * fs).roundToInt(), recording.size)
        val conv = x.size + h.size - 1
        return DoubleArray(max(hi - lo, 0)) { val i = lo + it; recording[i] - (if (i < conv) yhat[i] else 0.0) }
    }

    fun deconvolve(recording: DoubleArray): DoubleArray {
        val x = sweep()
        val n = Fft.nextFastLen(recording.size + x.size)
        val (xr, xi) = Fft.rfft(x, n)
        val (yr, yi) = Fft.rfft(recording, n)
        val power = DoubleArray(xr.size) { xr[it] * xr[it] + xi[it] * xi[it] }
        val pmax = power.max()
        val hr = DoubleArray(xr.size); val hi = DoubleArray(xr.size)
        for (k in xr.indices) {
            val f = k * fs.toDouble() / n
            val d = power[k] + regularisation(f) * pmax
            // Y · conj(X) / d
            hr[k] = (yr[k] * xr[k] + yi[k] * xi[k]) / d
            hi[k] = (yi[k] * xr[k] - yr[k] * xi[k]) / d
        }
        return Fft.irfft(hr, hi, n)
    }

    override fun extractIr(recording: DoubleArray, irLengthS: Double): ImpulseResponse = extractIr(recording, irLengthS, 0.01)

    fun extractIr(recording: DoubleArray, irLengthS: Double, prePeakS: Double): ImpulseResponse {
        val h = deconvolve(recording)
        val yLen = recording.size
        var peak = 0
        for (i in 0 until yLen) if (abs(h[i]) > abs(h[peak])) peak = i
        val pre = minOf((prePeakS * fs).roundToInt(), (harmonicOffsetS(2) * fs * 0.5).toInt(), peak)
        val start = peak - pre
        val stop = min(start + pre + (irLengthS * fs).roundToInt(), yLen)
        return ImpulseResponse(h.copyOfRange(start, stop), fs, pre, peak.toDouble() / fs - preSilenceS, peak)
    }

    /** Relative regulariser: tiny in band, large outside, log-smooth transition. */
    private fun regularisation(f: Double, epsIn: Double = 1e-7, epsOut: Double = 1e-1, transitionOct: Double = 0.5): Double {
        val lf = log2(max(f, 1e-9))
        val below = ((log2(fStart) - lf) / transitionOct).coerceIn(0.0, 1.0)
        val above = ((lf - log2(fEnd)) / transitionOct).coerceIn(0.0, 1.0)
        val w = 0.5 - 0.5 * cos(PI * max(below, above))
        return 10.0.pow(log10(epsIn) * (1 - w) + log10(epsOut) * w)
    }
}
