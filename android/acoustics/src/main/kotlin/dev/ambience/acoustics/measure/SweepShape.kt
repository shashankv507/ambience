package dev.ambience.acoustics.measure

import kotlin.math.exp
import kotlin.math.ln

/**
 * Segments of a shaped exponential sweep (port of Python `measurement.shape`, ADR_013): exponential
 * pieces between knot frequencies, segment i lasting in proportion to weight_i · ln(f_{i+1}/f_i).
 * Frequency is continuous at the knots and the phase analytic in each piece, so deconvolution, harmonic
 * rejection and exact drift compensation (knots ÷ (1+d), durations × (1+d)) all carry over.
 */
class SweepSegments(
    val f0: DoubleArray,
    val f1: DoubleArray,
    /** L_i: time for the frequency to grow by a factor e within segment i. */
    val rate: DoubleArray,
    /** Start time of each segment (s, from the start of the sweep body). */
    val t0: DoubleArray,
    /** Phase at each segment's start, in cycles. */
    val cycles0: DoubleArray,
) {
    val size: Int get() = f0.size

    /** Index of the last element of [a] that is ≤ [x], clipped to the segments (numpy searchsorted right − 1). */
    private fun indexIn(a: DoubleArray, x: Double): Int {
        var i = 0
        while (i + 1 < a.size && a[i + 1] <= x) i++
        return i
    }

    fun segmentAtTime(t: Double): Int = indexIn(t0, t)

    /** Instantaneous phase (cycles) at sweep time [t] in segment [i]. */
    fun cycles(t: Double, i: Int = segmentAtTime(t)): Double =
        cycles0[i] + f0[i] * rate[i] * (exp((t - t0[i]) / rate[i]) - 1)

    /** Local rate L at frequency [f]. */
    fun rateAt(f: Double): Double = rate[indexIn(f0, f.coerceIn(f0[0], f1[size - 1]))]

    /** When the sweep plays frequency [f] (clamped to its range). */
    fun timeAt(f: Double): Double {
        val c = f.coerceIn(f0[0], f1[size - 1])
        val i = indexIn(f0, c)
        return t0[i] + rate[i] * ln(c / f0[i])
    }

    companion object {
        fun validate(fStart: Double, fEnd: Double, knots: List<Double>, weights: List<Double>) {
            if (knots.isEmpty() && weights.isEmpty()) return
            require(weights.size == knots.size + 1) { "a shape needs one more weight than knots" }
            val edges = listOf(fStart) + knots + fEnd
            require((1 until edges.size).all { edges[it] > edges[it - 1] }) { "shape knots must increase strictly inside (f_start, f_end)" }
            require(weights.all { it > 0 }) { "shape weights must be positive" }
        }

        fun of(fStart: Double, fEnd: Double, durationS: Double, knots: List<Double>, weights: List<Double>): SweepSegments {
            val edges = (listOf(fStart) + knots + fEnd).toDoubleArray()
            val w = if (weights.isEmpty()) doubleArrayOf(1.0) else weights.toDoubleArray()
            val n = w.size
            val lnr = DoubleArray(n) { ln(edges[it + 1] / edges[it]) }
            var norm = 0.0
            for (i in 0 until n) norm += w[i] * lnr[i]
            val rate = DoubleArray(n) { durationS * w[it] / norm }
            val t0 = DoubleArray(n); val c0 = DoubleArray(n)
            for (i in 1 until n) {
                t0[i] = t0[i - 1] + rate[i - 1] * lnr[i - 1]
                c0[i] = c0[i - 1] + rate[i - 1] * (edges[i] - edges[i - 1])
            }
            return SweepSegments(edges.copyOfRange(0, n), edges.copyOfRange(1, n + 1), rate, t0, c0)
        }
    }
}
