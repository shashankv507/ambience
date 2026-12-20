package dev.ambience.acoustics.fit

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.dsp.FilterSet
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Tone correction (ADR_006; Python `fitting.tonal`): broad, gentle EQ above the room-mode
 * region. Reuses [PeqFitter] with tonal limits on a 1/3-octave-smoothed response that already
 * includes the room correction, with the target aligned over the tone band itself.
 */
@Serializable
data class TonalSettings(
    @SerialName("smoothing_fraction") val smoothingFraction: Double = 3.0,
    /** Top of the tone band with a calibrated mic. */
    @SerialName("f_max") val fMax: Double = 10000.0,
    /** Without one: phone MEMS mics drift above ~5 kHz, and the mic must not be "corrected" into the speaker. */
    @SerialName("uncalibrated_f_max") val uncalibratedFMax: Double = 5000.0,
    @SerialName("max_filters") val maxFilters: Int = 5,
    @SerialName("max_boost_db") val maxBoostDb: Double = 2.0,
    @SerialName("max_cut_db") val maxCutDb: Double = 6.0,
    @SerialName("q_min") val qMin: Double = 0.4,
    @SerialName("q_max") val qMax: Double = 2.0,
    @SerialName("max_boost_q") val maxBoostQ: Double = 1.0,
    @SerialName("min_abs_gain_db") val minAbsGainDb: Double = 0.5,
    @SerialName("tolerance_db") val toleranceDb: Double = 1.0,
    /** Broad smoothed dips are tonal deficits, not room nulls: lift those deeper than 2 dB. */
    @SerialName("dip_weight") val dipWeight: Double = 0.5,
    @SerialName("min_octaves") val minOctaves: Double = 1.0,
)

class ToneCorrection(
    val filters: FilterSet,
    val constraints: FitConstraints,
    /** Smoothed average with the room correction applied. */
    val measured: FrequencyResponse,
    val targetDb: DoubleArray,
    val predicted: FrequencyResponse,
    val metrics: Map<String, Double>,
)

object Tonal {
    const val SET_NAME = "tone_correction"

    /** The tone band starts where the room correction stops, or at the speaker's cutoff. */
    fun constraints(modal: FitConstraints, s: TonalSettings = TonalSettings(), calibrated: Boolean = false): FitConstraints? {
        val fMax = min(if (calibrated) s.fMax else s.uncalibratedFMax, modal.fs * 0.45)
        val fMin = max(modal.fMax, modal.lowLimitHz ?: 0.0)
        if (fMax < fMin * 2.0.pow(s.minOctaves)) return null
        return FitConstraints(
            fMin = fMin, fMax = fMax, maxFilters = s.maxFilters, maxBoostDb = s.maxBoostDb, maxCutDb = s.maxCutDb,
            qMin = s.qMin, qMax = s.qMax, maxBoostQ = s.maxBoostQ, minAbsGainDb = s.minAbsGainDb,
            toleranceDb = s.toleranceDb, dipWeight = s.dipWeight, lowLimitHz = modal.lowLimitHz,
            protectedBands = modal.protectedBands, fs = modal.fs,
        )
    }

    /** Shifts the target so its mean matches the measurement inside the tone band. */
    fun alignOver(targetDb: DoubleArray, measured: FrequencyResponse, c: FitConstraints): DoubleArray {
        val w = FitMetrics.evaluationWeights(measured.freqs, c)
        val ws = w.sum()
        if (ws == 0.0) return targetDb.copyOf()
        var acc = 0.0
        for (i in w.indices) acc += w[i] * (measured.db[i] - targetDb[i])
        val offset = acc / ws
        return DoubleArray(targetDb.size) { targetDb[it] + offset }
    }

    /** [targetDb]: the unaligned target on [average]'s frequencies. Null when no tone band exists. */
    fun fit(
        average: FrequencyResponse,
        targetDb: DoubleArray,
        modalCorrection: FilterSet,
        modal: FitConstraints,
        s: TonalSettings = TonalSettings(),
        fitter: Fitter = PeqFitter(),
        calibrated: Boolean = false,
        uncertaintyDb: DoubleArray? = null,
    ): ToneCorrection? {
        val c = constraints(modal, s, calibrated) ?: return null
        val smoothed = FractionalOctave(s.smoothingFraction, Mean.POWER).apply(average)
        val modalDb = if (modalCorrection.filters.isNotEmpty()) modalCorrection.responseDb(smoothed.freqs, c.fs.toDouble()) else null
        val measured = smoothed.withDb(DoubleArray(smoothed.freqs.size) { smoothed.db[it] + (modalDb?.get(it) ?: 0.0) }, "stage" to "tone_input")
        val aligned = alignOver(targetDb, measured, c)
        val result = fitter.fit(measured, aligned, c, uncertaintyDb)
        val predicted = measured.withDb(DoubleArray(measured.db.size) { measured.db[it] + result.correctionDb[it] }, "stage" to "tone_predicted")
        return ToneCorrection(result.filters.copy(name = SET_NAME), c, measured, aligned, predicted, result.metrics)
    }
}
