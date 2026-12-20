package dev.ambience.acoustics.fit

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.dsp.FilterSet
import kotlin.math.max
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Safety and scope limits for automatic correction (Python `FitConstraints`).
 * [lowLimitHz]: the speaker can't play below this — no boosts, dips ignored.
 * [protectedBands]: excluded ranges (cancellation nulls). [maxBoostQ]: boosts
 * stay broad, since narrow boosts are what "fill" nulls.
 */
@Serializable
data class FitConstraints(
    @SerialName("f_min") val fMin: Double = 20.0,
    @SerialName("f_max") val fMax: Double = 300.0,
    @SerialName("max_filters") val maxFilters: Int = 10,
    @SerialName("max_boost_db") val maxBoostDb: Double = 3.0,
    @SerialName("max_cut_db") val maxCutDb: Double = 15.0,
    @SerialName("q_min") val qMin: Double = 0.5,
    @SerialName("q_max") val qMax: Double = 12.0,
    @SerialName("max_boost_q") val maxBoostQ: Double = 2.0,
    @SerialName("min_abs_gain_db") val minAbsGainDb: Double = 0.5,
    @SerialName("tolerance_db") val toleranceDb: Double = 1.0,
    @SerialName("dip_weight") val dipWeight: Double = 0.25,
    @SerialName("low_limit_hz") val lowLimitHz: Double? = null,
    @SerialName("protected_bands") val protectedBands: List<List<Double>> = emptyList(),
    val fs: Int = 48000,
) {
    init {
        require(fMin > 0 && fMin < fMax && fMax < fs / 2.0) { "need 0 < f_min < f_max < fs/2" }
        require(maxBoostDb >= 0 && maxCutDb >= 0) { "boost/cut limits are magnitudes" }
        require(qMin > 0 && qMin < qMax && qMin <= maxBoostQ) { "invalid Q limits" }
        require(dipWeight in 0.0..1.0) { "dip_weight must be in [0, 1]" }
    }
}

class FitResult(val filters: FilterSet, val correctionDb: DoubleArray, val predicted: FrequencyResponse, val metrics: Map<String, Double>)

/** Computes a correction for [measured] towards [targetDb] (extension point; Python `Fitter`). */
interface Fitter {
    val name: String
    /** [uncertaintyDb]: 1-σ of [measured] per frequency (ADR_011); null fits as if exact. */
    fun fit(measured: FrequencyResponse, targetDb: DoubleArray, c: FitConstraints, uncertaintyDb: DoubleArray? = null): FitResult
}

/** Error metrics (Python `fitting.metrics`). */
object FitMetrics {
    /** 1 inside the correction band; 0 outside, in protected bands and below the speaker limit. */
    fun evaluationWeights(freqs: DoubleArray, c: FitConstraints) = DoubleArray(freqs.size) { i ->
        val f = freqs[i]
        when {
            f < c.fMin || f > c.fMax -> 0.0
            c.protectedBands.any { f >= it[0] && f <= it[1] } -> 0.0
            c.lowLimitHz != null && f < c.lowLimitHz -> 0.0
            else -> 1.0
        }
    }

    fun rmsDb(err: DoubleArray, w: DoubleArray): Double {
        val ws = w.sum()
        if (ws == 0.0) return 0.0
        return sqrt(err.indices.sumOf { w[it] * err[it] * err[it] } / ws)
    }

    fun maxPeakDb(err: DoubleArray, w: DoubleArray) = err.indices.filter { w[it] > 0 }.maxOfOrNull { err[it] } ?: 0.0

    /** RMS of above-target error only: what correction promises to fix. */
    fun peakRmsDb(err: DoubleArray, w: DoubleArray) = rmsDb(DoubleArray(err.size) { max(err[it], 0.0) }, w)

    fun summary(before: DoubleArray, after: DoubleArray, w: DoubleArray): MutableMap<String, Double> {
        val rb = rmsDb(before, w); val ra = rmsDb(after, w)
        return linkedMapOf(
            "rms_before_db" to rb, "rms_after_db" to ra,
            "rms_improvement_pct" to if (rb > 0) 100.0 * (1 - ra / rb) else 0.0,
            "peak_rms_before_db" to peakRmsDb(before, w), "peak_rms_after_db" to peakRmsDb(after, w),
            "max_peak_before_db" to maxPeakDb(before, w), "max_peak_after_db" to maxPeakDb(after, w),
        )
    }
}
