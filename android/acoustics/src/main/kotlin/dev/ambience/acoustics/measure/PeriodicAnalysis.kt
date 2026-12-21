package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.Signal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.atan2
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.sin
import kotlin.math.sqrt

/** Multitone only: what arrives between the tones, per bin (full-scale² per rfft bin). */
class GapSpectrum(
    val freqs: DoubleArray,
    /** Repeats every period: distortion, codec error (noise bias removed, >= 0). */
    val coherent: DoubleArray,
    /** Varies between periods: noise, per single period. */
    val random: DoubleArray,
    val toneFreqs: DoubleArray,
    val tonePower: DoubleArray,
)

class PeriodicResult(
    val excitation: PeriodicExcitation,
    val freqs: DoubleArray,
    val hRe: DoubleArray,
    val hIm: DoubleArray,
    val uDb: DoubleArray,
    val drift: DriftEstimate,
    val periods: Int,
    val delayS: Double?,
    val gap: GapSpectrum?,
) {
    fun magnitudeDb(i: Int) = 20 * log10(max(hypot(hRe[i], hIm[i]), 1e-15))

    /** |H| on the excited bins (no time window): for the multitone, whose bins are sparse. */
    fun response() = FrequencyResponse(freqs, DoubleArray(freqs.size) { magnitudeDb(it) }, mapOf("excitation" to excitation.kind))

    /** Pink only: the periodic IR, rotated so the main arrival sits [prePeakS] from the start. */
    fun impulseResponse(irLengthS: Double = 1.0, prePeakS: Double = 0.01): ImpulseResponse {
        require(excitation.kind == "pink") { "a multitone's sparse bins do not define an impulse response" }
        val ex = excitation
        val re = DoubleArray(ex.periodN / 2 + 1)
        val im = DoubleArray(ex.periodN / 2 + 1)
        for (i in freqs.indices) { val k = Math.rint(freqs[i] / ex.df).toInt(); re[k] = hRe[i]; im[k] = hIm[i] }
        val h = Fft.irfft(re, im, ex.periodN)
        var peak = 0
        for (i in h.indices) if (abs(h[i]) > abs(h[peak])) peak = i
        val pre = Math.rint(prePeakS * ex.fs).toInt()
        val n = min(pre + Math.rint(irLengthS * ex.fs).toInt(), ex.periodN)
        val shift = pre - peak
        val out = DoubleArray(n) { h[Math.floorMod(it - shift, ex.periodN)] }
        return ImpulseResponse(out, ex.fs, pre, peak.toDouble() / ex.fs, sourcePeakIndex = peak)
    }
}

/**
 * Synchronous averaging for periodic excitations (port of Python `measurement.periodic_analysis`, P5):
 * drift from the lag of each period behind the first (two passes, resampling in between), then
 * H = mean(Y_i) / X on the excited bins with per-bin uncertainty from the scatter of the Y_i.
 */
object PeriodicAnalysis {
    const val DRIFT_PASSES = 2

    private class Blocks(val re: Array<DoubleArray>, val im: Array<DoubleArray>) { val size get() = re.size }

    private fun blocks(ex: PeriodicExcitation, rec: DoubleArray): Blocks {
        val idx = ex.analysed.toList()
        val end = ex.blockStart(idx.last()) + ex.periodN
        require(rec.size >= end) { "recording too short: need $end samples, got ${rec.size}" }
        val spectra = idx.map { Fft.rfft(rec.copyOfRange(ex.blockStart(it), ex.blockStart(it) + ex.periodN), ex.periodN) }
        return Blocks(Array(spectra.size) { spectra[it].first }, Array(spectra.size) { spectra[it].second })
    }

    /** Delay of block b behind block a (samples): whole samples from the phase-transform peak, the
     * fraction from the magnitude-weighted slope of the cross-spectrum phase. */
    private fun lag(aRe: DoubleArray, aIm: DoubleArray, bRe: DoubleArray, bIm: DoubleArray, bins: IntArray, n: Int): Double {
        val cRe = DoubleArray(bins.size); val cIm = DoubleArray(bins.size)
        val xRe = DoubleArray(n / 2 + 1); val xIm = DoubleArray(n / 2 + 1)
        for ((j, k) in bins.withIndex()) {
            cRe[j] = aRe[k] * bRe[k] + aIm[k] * bIm[k]   // conj(a)·b
            cIm[j] = aRe[k] * bIm[k] - aIm[k] * bRe[k]
            val m = max(hypot(cRe[j], cIm[j]), 1e-300)
            xRe[k] = cRe[j] / m; xIm[k] = cIm[j] / m
        }
        val r = Fft.irfft(xRe, xIm, n)
        var i = 0
        for (t in r.indices) if (r[t] > r[i]) i = t
        val whole = if (i > n / 2.0) i - n else i
        var num = 0.0; var den = 0.0
        for ((j, k) in bins.withIndex()) {
            val w = 2 * PI * k / n
            val c = cos(w * whole); val s = sin(w * whole)
            val phi = atan2(cRe[j] * s + cIm[j] * c, cRe[j] * c - cIm[j] * s)
            val mag = hypot(cRe[j], cIm[j])
            num += mag * w * phi; den += mag * w * w
        }
        return whole - num / den
    }

    private fun driftPass(ex: PeriodicExcitation, rec: DoubleArray): Triple<Double, Double, Int> {
        val y = blocks(ex, rec)
        val bins = ex.bins()
        val steps = DoubleArray(y.size) { it.toDouble() * ex.periodN }
        val lags = DoubleArray(y.size) { if (it == 0) 0.0 else lag(y.re[0], y.im[0], y.re[it], y.im[it], bins, ex.periodN) }
        val (slope, icept) = Signal.polyfit1(steps, lags)
        val resid = sqrt(lags.indices.sumOf { val e = lags[it] - (slope * steps[it] + icept); e * e } / lags.size) / ex.fs
        return Triple(slope, resid, y.size)
    }

    fun drift(ex: PeriodicExcitation, recording: DoubleArray): DriftEstimate {
        var d = 0.0; var resid = 0.0; var k = 0
        for (pass in 0 until DRIFT_PASSES) {
            val (step, r, n) = driftPass(ex, if (d != 0.0) Resample.stretch(recording, d) else recording)
            resid = r; k = n
            d = (1 + d) * (1 + step) - 1
            if (abs(d) > Drift.MAX_DRIFT || abs(d) < Drift.MIN_DRIFT) break
        }
        val ok = abs(d) >= Drift.MIN_DRIFT && abs(d) <= Drift.MAX_DRIFT && resid <= Drift.MAX_RESIDUAL_S
        return DriftEstimate(if (ok) d else 0.0, d, resid, k, ok, "periodic")
    }

    fun analyse(ex: PeriodicExcitation, recording: DoubleArray, compensateDrift: Boolean = true): PeriodicResult {
        val dr = if (compensateDrift) drift(ex, recording) else DriftEstimate(0.0, 0.0, 0.0, 0, false, "periodic")
        val rec = if (dr.applied) Resample.stretch(recording, dr.drift) else recording
        val y = blocks(ex, rec)
        val k = y.size
        val m = ex.periodN / 2 + 1
        val meanRe = DoubleArray(m) { j -> (0 until k).sumOf { y.re[it][j] } / k }
        val meanIm = DoubleArray(m) { j -> (0 until k).sumOf { y.im[it][j] } / k }
        val variance = DoubleArray(m) { j ->
            (0 until k).sumOf { val a = y.re[it][j] - meanRe[j]; val b = y.im[it][j] - meanIm[j]; a * a + b * b } / (k - 1)
        }
        val (xRe, xIm) = ex.spectrum()
        val b = ex.bins()
        val f = DoubleArray(b.size) { b[it] * ex.df }
        val hRe = DoubleArray(b.size); val hIm = DoubleArray(b.size); val u = DoubleArray(b.size)
        for ((i, j) in b.withIndex()) {
            val den = xRe[j] * xRe[j] + xIm[j] * xIm[j]
            val w = ex.edgeWeight(f[i])
            hRe[i] = (meanRe[j] * xRe[j] + meanIm[j] * xIm[j]) / den * w
            hIm[i] = (meanIm[j] * xRe[j] - meanRe[j] * xIm[j]) / den * w
            val r = sqrt(variance[j] / k) / max(hypot(meanRe[j], meanIm[j]), 1e-300)
            u[i] = min(Uncertainty.SIGMA_PER_R * r, Uncertainty.SIGMA_CAP_DB)
        }
        val gap = if (ex.kind == "multitone") gap(ex, b, meanRe, meanIm, variance, k) else null
        val res = PeriodicResult(ex, f, hRe, hIm, u, dr, k, null, gap)
        if (ex.kind != "pink") return res
        return PeriodicResult(ex, f, hRe, hIm, u, dr, k, res.impulseResponse().delayS, gap)
    }

    private fun gap(ex: PeriodicExcitation, tones: IntArray, re: DoubleArray, im: DoubleArray, variance: DoubleArray, k: Int): GapSpectrum {
        val toneSet = tones.toHashSet()
        val g = (tones.first()..tones.last()).filter { it !in toneSet }
        return GapSpectrum(
            DoubleArray(g.size) { g[it] * ex.df },
            DoubleArray(g.size) { val j = g[it]; max(re[j] * re[j] + im[j] * im[j] - variance[j] / k, 0.0) },
            DoubleArray(g.size) { variance[g[it]] },
            DoubleArray(tones.size) { tones[it] * ex.df },
            DoubleArray(tones.size) { val j = tones[it]; re[j] * re[j] + im[j] * im[j] },
        )
    }
}
