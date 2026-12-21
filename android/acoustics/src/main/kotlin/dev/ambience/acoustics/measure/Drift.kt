package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.Signal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.ln
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

/** Result of a clock-drift estimate (Python `DriftEstimate`, ADR_012). */
data class DriftEstimate(
    /** Applied stretch: received = sweep stretched by (1 + drift); 0 when not applied. */
    val drift: Double,
    /** The fitted value, applied or not. */
    val measured: Double,
    val residualS: Double,
    /** Bands (or sweeps, for "sequence") used. */
    val bands: Int,
    val applied: Boolean,
    val method: String = "bands",
) {
    val ppm get() = measured * 1e6
}

/**
 * Recorder clock-drift estimation (port of Python `measurement.drift`, ADR_012). Band arrivals
 * (500 Hz–8 kHz analytic envelopes) regressed on when the sweep plays each band; or, with repeated
 * sweeps, how far each sweep's arrival moves from its nominal slot.
 */
object Drift {
    val BANDS_HZ = doubleArrayOf(500.0, 1000.0, 2000.0, 4000.0, 8000.0)
    const val MIN_BANDS = 3
    const val SEARCH_S = 0.03
    const val MAX_DRIFT = 0.01
    const val MIN_DRIFT = 5e-5
    const val MAX_RESIDUAL_S = 0.5e-3
    const val PASSES = 2
    const val SEQUENCE_AGREEMENT = 5e-4
    const val SEQUENCE_MAX_RESIDUAL = 2.0

    fun usableBands(sweep: LogSweep) = BANDS_HZ.filter { it / 2 >= sweep.fStart && it * 2 <= sweep.fEnd }

    /** Arrival of each band's energy relative to the IR peak (s). */
    fun bandArrivals(ir: ImpulseResponse, bands: List<Double>): DoubleArray {
        val h = ir.samples
        val n = Fft.nextFastLen(h.size)
        val re = DoubleArray(n); val im = DoubleArray(n)
        System.arraycopy(h, 0, re, 0, h.size)
        Fft.transform(re, im)
        val pk = ir.peakIndex
        val lo = maxOf(pk - (SEARCH_S * ir.fs).toInt(), 0)
        val hi = minOf(pk + (SEARCH_S * ir.fs).toInt(), h.size - 1)
        return DoubleArray(bands.size) { b ->
            val fc = bands[b]
            val zr = DoubleArray(n); val zi = DoubleArray(n)
            // Positive frequencies only (analytic signal), cos² weight over ±1 octave.
            for (k in 1..(n - 1) / 2) {
                val x = log2(k.toDouble() * ir.fs / n / fc)
                if (abs(x) < 1) {
                    val w = cos(PI / 2 * x).pow(2)
                    zr[k] = re[k] * w; zi[k] = im[k] * w
                }
            }
            Fft.transform(zr, zi, inverse = true)
            var i = lo; var best = -1.0
            for (j in lo..hi) { val e = hypot(zr[j], zi[j]); if (e > best) { best = e; i = j } }
            var pos = i.toDouble()
            if (i in 1 until n - 1) {
                val a = hypot(zr[i - 1], zi[i - 1]); val bb = hypot(zr[i], zi[i]); val c = hypot(zr[i + 1], zi[i + 1])
                val den = a - 2 * bb + c
                if (den < 0) pos = i + 0.5 * (a - c) / den
            }
            (pos - pk) / ir.fs
        }
    }

    const val BAND_TIME_POINTS = 400

    /**
     * What each band's arrival shift is proportional to: on a recording stretched by (1 + d), frequency f
     * arrives d·(t(f) + L(f)) late. Plain sweep: t(fc) (the rest is a constant the intercept absorbs).
     * Shaped sweep: the band's cos²-weighted mean over linear frequency, as [bandArrivals] weights it (ADR_013).
     */
    fun bandTimes(sweep: LogSweep, bands: List<Double>): DoubleArray {
        if (!sweep.shaped) return DoubleArray(bands.size) { sweep.timeAt(bands[it]) }
        val seg = sweep.segments()
        return DoubleArray(bands.size) { b ->
            val fc = bands[b]
            var sw = 0.0; var swt = 0.0
            for (i in 0 until BAND_TIME_POINTS) {
                val f = fc / 2 + (fc * 2 - fc / 2) * i / (BAND_TIME_POINTS - 1)
                val w = cos(PI / 2 * log2(f / fc)).pow(2)
                sw += w; swt += w * (seg.timeAt(f) + seg.rateAt(f))
            }
            swt / sw
        }
    }

    private fun fit(sweep: LogSweep, bands: List<Double>, arrivals: DoubleArray): Pair<Double, Double> {
        val t = bandTimes(sweep, bands)
        val (slope, icept) = Signal.polyfit1(t, arrivals)
        val resid = sqrt(t.indices.sumOf { (arrivals[it] - (slope * t[it] + icept)).pow(2) } / t.size)
        return slope to resid
    }

    fun estimate(sweep: LogSweep, recording: DoubleArray, irLengthS: Double = 1.0): DriftEstimate {
        val bands = usableBands(sweep)
        if (bands.size < MIN_BANDS) return DriftEstimate(0.0, 0.0, 0.0, bands.size, false)
        var d = 0.0; var resid = 0.0
        for (p in 0 until PASSES) {
            val ir = sweep.stretched(d).extractIr(recording, irLengthS)
            val (slope, r) = fit(sweep, bands, bandArrivals(ir, bands))
            resid = r
            d = (1 + d) * (1 + slope) - 1
            if (abs(d) > MAX_DRIFT) break
        }
        val ok = abs(d) <= MAX_DRIFT && resid <= MAX_RESIDUAL_S && abs(d) >= MIN_DRIFT
        return DriftEstimate(if (ok) d else 0.0, d, resid, bands.size, ok)
    }

    /** Recording-sample position of the IR peak, refined parabolically on |h|. */
    internal fun refinedPeak(ir: ImpulseResponse): Double {
        val h = ir.samples; val i = ir.peakIndex
        var pos = (ir.sourcePeakIndex ?: i).toDouble()
        if (i in 1 until h.size - 1) {
            val a = abs(h[i - 1]); val b = abs(h[i]); val c = abs(h[i + 1])
            val den = a - 2 * b + c
            if (den < 0) pos += 0.5 * (a - c) / den
        }
        return pos
    }

    /** Whether a band estimate passed its own tests, whatever its size: only then may it veto [sequence]. */
    fun cleanFit(bands: DriftEstimate) =
        bands.bands >= MIN_BANDS && bands.residualS <= MAX_RESIDUAL_S && abs(bands.measured) <= MAX_DRIFT

    /**
     * Drift from sweep-to-sweep arrival shifts (measures the clock directly); falls back to [bands] when
     * there is one sweep, arrivals are off a line, or a [cleanFit] band estimate disagrees. A band fit that
     * failed its own tests cannot veto (on the TD-17 link it overruled a correct 1961 ppm with −11 549).
     */
    fun sequence(slotSamples: Int, irs: List<ImpulseResponse>, bands: DriftEstimate): DriftEstimate {
        if (irs.size < 2) return bands
        val k = DoubleArray(irs.size) { it * slotSamples.toDouble() }
        val pk = DoubleArray(irs.size) { refinedPeak(irs[it]) }
        val (slope, icept) = Signal.polyfit1(k, pk)
        val resid = sqrt(k.indices.sumOf { (pk[it] - (slope * k[it] + icept)).pow(2) } / k.size)
        if (abs(slope) > MAX_DRIFT || resid > SEQUENCE_MAX_RESIDUAL ||
            (cleanFit(bands) && abs(slope - bands.measured) > SEQUENCE_AGREEMENT)) return bands
        val applied = abs(slope) >= MIN_DRIFT
        return DriftEstimate(if (applied) slope else 0.0, slope, resid / irs[0].fs, irs.size, applied, "sequence")
    }
}
