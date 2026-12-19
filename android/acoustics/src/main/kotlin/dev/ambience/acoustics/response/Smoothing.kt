package dev.ambience.acoustics.response

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.math.Signal
import kotlin.math.ceil
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt

/** Fractional-octave smoothing (extension point; Python `Smoother`). */
interface Smoother {
    val name: String
    fun apply(r: FrequencyResponse): FrequencyResponse
}

enum class Mean { POWER, DB, CUBIC }

/** Shared engine: log-uniform resampling at [PPO] points/octave + per-point box average via cumsum. */
internal fun smooth(r: FrequencyResponse, mean: Mean, widthOct: (Double) -> Double): DoubleArray {
    val f = r.freqs
    val n = max(ceil(log2(f.last() / f.first()) * PPO).toInt() + 1, 2)
    val fine = Signal.geomspace(f.first(), f.last(), n)
    val lf = DoubleArray(f.size) { ln(f[it]) }
    val lfine = DoubleArray(n) { ln(fine[it]) }
    val vals = DoubleArray(n) { forward(Signal.interp(lfine[it], lf, r.db), mean) }
    val csum = DoubleArray(n + 1)
    for (i in 0 until n) csum[i + 1] = csum[i] + vals[i]
    val smoothed = DoubleArray(n) { i ->
        val half = max((widthOct(fine[i]) * PPO / 2).roundHalfEven(), 0)
        val lo = max(i - half, 0); val hi = min(i + half + 1, n)
        inverse((csum[hi] - csum[lo]) / (hi - lo), mean)
    }
    return DoubleArray(f.size) { Signal.interp(lf[it], lfine, smoothed) }
}

private const val PPO = 96

private fun forward(db: Double, m: Mean) = when (m) {
    Mean.POWER -> 10.0.pow(db / 10); Mean.DB -> db; Mean.CUBIC -> 10.0.pow(3 * db / 20)
}

private fun inverse(v: Double, m: Mean) = when (m) {
    Mean.POWER -> 10 * log10(max(v, 1e-30)); Mean.DB -> v; Mean.CUBIC -> 20.0 / 3 * log10(max(v, 1e-30))
}

/** numpy `round` (half to even), which the Python reference uses for window widths. */
private fun Double.roundHalfEven(): Int = Math.rint(this).toInt()

data class FractionalOctave(val fraction: Double = 6.0, val mean: Mean = Mean.POWER) : Smoother {
    override val name = "fractional_octave"
    override fun apply(r: FrequencyResponse) = r.withDb(smooth(r, mean) { 1.0 / fraction }, "smoothing" to "1/$fraction oct")
}

/** Width blends from 1/[lowFraction] below [lowHz] to 1/[highFraction] above [highHz]. */
private fun blendedWidth(f: Double, lowFraction: Double, highFraction: Double, lowHz: Double, highHz: Double): Double {
    val t = (ln(f / lowHz) / ln(highHz / lowHz)).coerceIn(0.0, 1.0)
    return (1 / lowFraction) * (1 - t) + (1 / highFraction) * t
}

/** REW-style psychoacoustic smoothing with a cubic amplitude mean. */
data class Psychoacoustic(val lowFraction: Double = 3.0, val highFraction: Double = 6.0, val lowHz: Double = 100.0, val highHz: Double = 1000.0) : Smoother {
    override val name = "psychoacoustic"
    override fun apply(r: FrequencyResponse) =
        r.withDb(smooth(r, Mean.CUBIC) { blendedWidth(it, lowFraction, highFraction, lowHz, highHz) }, "smoothing" to name)
}

/** For fitting: 1/12 oct in the modal region (narrow modes stay visible), 1/6 above 1 kHz. */
data class RoomEqSmoothing(val lowFraction: Double = 12.0, val highFraction: Double = 6.0, val lowHz: Double = 200.0, val highHz: Double = 1000.0) : Smoother {
    override val name = "room_eq"
    override fun apply(r: FrequencyResponse) =
        r.withDb(smooth(r, Mean.POWER) { blendedWidth(it, lowFraction, highFraction, lowHz, highHz) }, "smoothing" to name)
}
