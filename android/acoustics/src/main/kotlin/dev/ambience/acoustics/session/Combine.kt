package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.response.FractionalOctave
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sqrt

/**
 * Uncertainty-weighted room average (port of Python `session.combine`, ADR_011).
 *
 * Random-effects weights 1/(u_i² + τ²): u_i is a position's measurement uncertainty, τ² the genuine
 * position-to-position variance (DerSimonian–Laird per frequency, smoothed over 1/3 octave). With
 * measurement error small against spatial variation the weights are equal (plain power average).
 */
class WeightedAverage(
    val db: DoubleArray,
    /** 1-σ of the room average (measurement + spatial sampling): used for fitting. */
    val uncertaintyDb: DoubleArray,
    /** Measurement part only: for before/after comparisons at the same positions. */
    val noiseUncertaintyDb: DoubleArray,
    val tauDb: DoubleArray,
    /** Normalised weights, [position][frequency]. */
    val weights: List<DoubleArray>,
)

object Combine {
    const val U_FLOOR_DB = 1e-3
    const val TAU_SMOOTHING = 3.0

    /** [smoothedDb]: the responses smoothed at the resolution [uDb] refers to; τ² is estimated there. */
    fun weightedAverage(freqs: DoubleArray, magsDb: List<DoubleArray>, uDb: List<DoubleArray>,
                        smoothedDb: List<DoubleArray>? = null, tauFraction: Double = TAU_SMOOTHING): WeightedAverage {
        val p = magsDb.size; val n = freqs.size
        val sm = smoothedDb ?: magsDb
        val u2 = uDb.map { u -> DoubleArray(n) { max(u[it], U_FLOOR_DB).pow(2) } }
        var tau2 = DoubleArray(n)
        if (p > 1) {
            for (j in 0 until n) {
                var sw = 0.0; var sw2 = 0.0; var swx = 0.0
                for (i in 0 until p) { val w = 1 / u2[i][j]; sw += w; sw2 += w * w; swx += w * sm[i][j] }
                val mean = swx / sw
                var q = 0.0
                for (i in 0 until p) { val d = sm[i][j] - mean; q += d * d / u2[i][j] }
                val c = sw - sw2 / sw
                tau2[j] = max((q - (p - 1)) / c, 0.0)
            }
            val logT = FrequencyResponse(freqs, DoubleArray(n) { 10 * log10(max(tau2[it], 1e-12)) })
            val smoothed = FractionalOctave(tauFraction).apply(logT).db
            tau2 = DoubleArray(n) { 10.0.pow(smoothed[it] / 10) }
        }
        val ws = List(p) { i -> DoubleArray(n) { 1 / (u2[i][it] + tau2[it]) } }
        val sum = DoubleArray(n) { j -> ws.sumOf { it[j] } }
        val norm = ws.map { w -> DoubleArray(n) { w[it] / sum[it] } }
        val avg = DoubleArray(n) { j -> 10 * log10((0 until p).sumOf { norm[it][j] * 10.0.pow(magsDb[it][j] / 10) }) }
        val total = DoubleArray(n) { sqrt(1 / sum[it]) }
        val noise = DoubleArray(n) { j -> sqrt((0 until p).sumOf { norm[it][j].pow(2) * u2[it][j] }) }
        return WeightedAverage(avg, total, noise, DoubleArray(n) { sqrt(tau2[it]) }, norm)
    }
}
