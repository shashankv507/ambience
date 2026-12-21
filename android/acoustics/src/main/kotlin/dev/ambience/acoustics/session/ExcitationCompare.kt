package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.measure.GapSpectrum
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import kotlin.math.abs
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/** Other − sweep in one region, level-aligned. */
data class Difference(val medianDb: Double, val rmsDb: Double, val limitDb: Double, val differs: Boolean)

/** Multitone gap power relative to the tones' power in a region. */
data class GapLevels(val nonlinearDb: Double, val noiseDb: Double, val nonlinearLimited: Boolean)

/** Per-region comparison of excitations (port of Python `session.excitation_compare`, PLAN_002 P5). */
object ExcitationCompare {
    val ALIGN_BAND_HZ = 40.0 to 10000.0
    const val ALIGN_FRACTION = 6.0
    const val MIN_DIFF_DB = 0.5
    const val COVERAGE = 2.0
    const val LIMITED_MARGIN_DB = 3.0

    private fun smoothed(r: FrequencyResponse, fraction: Double) = FractionalOctave(fraction, Mean.POWER).apply(r).db

    fun levelOffsetDb(other: FrequencyResponse, sweep: FrequencyResponse, band: Pair<Double, Double>): Double {
        val f = other.freqs
        val lo = max(ALIGN_BAND_HZ.first, band.first); val hi = minOf(ALIGN_BAND_HZ.second, band.second)
        val a = smoothed(other, ALIGN_FRACTION); val b = smoothed(sweep, ALIGN_FRACTION)
        val d = f.indices.filter { f[it] >= lo && f[it] <= hi }.map { a[it] - b[it] }
        return if (d.isEmpty()) 0.0 else Signal.median(d.toDoubleArray())
    }

    /** [sweep] must be on [other]'s frequencies. */
    fun compare(other: FrequencyResponse, sweep: FrequencyResponse, region: Region, offsetDb: Double,
                uOtherDb: Double, uSweepDb: Double): Difference? {
        val f = other.freqs
        val sel = f.indices.filter { f[it] >= region.fLo && f[it] < region.fHi }
        if (sel.isEmpty()) return null
        val a = smoothed(other, region.fraction); val b = smoothed(sweep, region.fraction)
        val d = DoubleArray(sel.size) { a[sel[it]] - b[sel[it]] - offsetDb }
        val med = Signal.median(d)
        val limit = max(MIN_DIFF_DB, COVERAGE * hypot(uOtherDb, uSweepDb))
        return Difference(med, sqrt(d.sumOf { it * it } / d.size), limit, abs(med) > limit)
    }

    /** A region's typical uncertainty at its resolution from independent per-bin uncertainties. */
    fun smoothedU(freqs: DoubleArray, uDb: DoubleArray, region: Region): Double {
        val half = 2.0.pow(0.5 / region.fraction)
        val sel = freqs.indices.filter { freqs[it] >= region.fLo && freqs[it] < region.fHi }
        if (sel.isEmpty()) return Double.NaN
        val v = DoubleArray(sel.size) { k ->
            val i = sel[k]
            val m = upper(freqs, freqs[i] * half) - lower(freqs, freqs[i] / half)
            uDb[i] / sqrt(max(m, 1).toDouble())
        }
        return Signal.median(v)
    }

    /** numpy searchsorted side="right" / "left". */
    private fun upper(a: DoubleArray, x: Double): Int { var lo = 0; var hi = a.size; while (lo < hi) { val m = (lo + hi) ushr 1; if (a[m] <= x) lo = m + 1 else hi = m }; return lo }
    private fun lower(a: DoubleArray, x: Double): Int { var lo = 0; var hi = a.size; while (lo < hi) { val m = (lo + hi) ushr 1; if (a[m] < x) lo = m + 1 else hi = m }; return lo }

    fun gapLevels(gap: GapSpectrum, region: Region, periods: Int): GapLevels? {
        val g = gap.freqs.indices.filter { gap.freqs[it] >= region.fLo && gap.freqs[it] < region.fHi }
        val t = gap.toneFreqs.indices.filter { gap.toneFreqs[it] >= region.fLo && gap.toneFreqs[it] < region.fHi }
        if (g.isEmpty() || t.isEmpty()) return null
        val tone = t.sumOf { gap.tonePower[it] }
        val nonlinear = 10 * log10(max(g.sumOf { gap.coherent[it] }, 1e-30) / tone)
        val noise = 10 * log10(max(g.sumOf { gap.random[it] }, 1e-30) / tone)
        return GapLevels(nonlinear, noise, nonlinear < noise - 10 * log10(periods.toDouble()) + LIMITED_MARGIN_DB)
    }
}
