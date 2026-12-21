package dev.ambience.app.measure

import dev.ambience.acoustics.analysis.Finding
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.acoustics.session.Planner
import dev.ambience.audio.InputLevel
import dev.ambience.dsp.FilterSet

enum class Step { PREPARE, LEVEL, POSITIONS, RESULT }

/** [LIMITED]: the mic is near its maximum but bass is still not clear of the noise; louder can't help. */
enum class LevelVerdict { NO_SIGNAL, TOO_QUIET, LIMITED, GOOD, TOO_LOUD }

/**
 * Outcome of the level check. [lowestBandHz] is the lowest octave band the speaker
 * clearly reproduces; [lowSnrDb] is how far the sweep stood above the noise there.
 */
data class LevelResult(
    val verdict: LevelVerdict,
    val peakDbfs: Double,
    val lowestBandHz: Double?,
    val lowSnrDb: Double?,
    val detail: String,
    val rangeNote: String? = null,
)

data class Curve(val freqs: DoubleArray, val db: DoubleArray)

/** Room noise before measuring (PLAN_002 P1): level per region and 1/3-octave bands that came and went. */
data class NoiseSummary(val regionLevelDbfs: List<Pair<String, Double>>, val burstyBandsHz: List<Double>, val durationS: Double)

/** A targeted follow-up playback offered for a position (PLAN_002 P4, ADR_013). */
data class TopUpOffer(val regions: List<String>, val cause: String, val durationS: Double, val predictedDb: Map<String, Double>)

data class PositionResult(val label: String, val quality: QualityReport, val curve: Curve, val topUp: TopUpOffer? = null,
                          val playbacks: Int = 1) {
    val ok get() = quality.ok
}

data class ProfileResult(
    val name: String,
    val measured: Curve,
    val target: Curve,
    val predicted: Curve,
    val findings: List<Finding>,
    val metrics: Map<String, Double>,
    val filters: FilterSet,
    val lowLimitHz: Double?,
    /** Top of the room-mode (boom) region the room correction covers. */
    val upperHz: Double,
    val tone: ToneResult?,
    /** Median 1-σ of the room average per region (positions' agreement + noise), ADR_011; empty without noise models. */
    val averageUncertainty: List<Pair<String, Double>> = emptyList(),
)

/** The broad tone layer above the boom region (ADR_006), on 1/3-octave smoothing. */
data class ToneResult(
    val measured: Curve,
    val target: Curve,
    val predicted: Curve,
    val filters: FilterSet,
    val metrics: Map<String, Double>,
    val fMinHz: Double,
    val fMaxHz: Double,
)

data class ToneCheck(
    val before: Curve,
    val after: Curve,
    val predicted: Curve,
    val rmsBeforeDb: Double,
    val rmsAfterDb: Double,
    val predictionErrorDb: Double,
    val improved: Boolean,
)

/** One region's before/after deviation from target, with its uncertainty and verdict (ADR_011). */
data class RegionCheck(val name: String, val beforeDb: Double, val afterDb: Double, val uncertaintyDb: Double,
                       val peaksOnly: Boolean, val verdict: String)

data class VerifyResult(
    val before: Curve,
    val after: Curve,
    val predicted: Curve,
    val peakRmsBeforeDb: Double,
    val peakRmsAfterDb: Double,
    val predictionErrorDb: Double,
    val improved: Boolean,
    val tone: ToneCheck?,
    val regions: List<RegionCheck> = emptyList(),
)

data class MeasureUi(
    val step: Step = Step.PREPARE,
    val busy: String? = null,
    val input: InputLevel? = null,
    val level: LevelResult? = null,
    val noise: NoiseSummary? = null,
    val positions: List<PositionResult> = emptyList(),
    val result: ProfileResult? = null,
    val savedProfileId: String? = null,
    val verify: VerifyResult? = null,
    val error: String? = null,
    val micDescription: String = "",
    val outputName: String = "",
    /** What the level check planned for the measurement sweep (ADR_013). */
    val sweepPlan: String? = null,
)

/** Sweep settings for phones over Bluetooth: leading silence lets the link wake and gives a noise estimate. */
object Sweeps {
    val LEVEL_CHECK = LogSweep(durationS = 2.0, preSilenceS = 0.7, postSilenceS = 0.8)
    /** Full-range sweep: the engine and stability checks, which test the whole chain. */
    val MEASUREMENT = LogSweep(durationS = 5.0, preSilenceS = 1.0, postSilenceS = 1.5)
    /** Room measurements stop where a phone mic's data stops being used (~8 kHz), sparing the shrill top (ADR_013). */
    val MEASUREMENT_BASE = Planner.bandLimited(MEASUREMENT, calibrated = false)
    /** Warm-up + 2 sweeps in one playback: Bluetooth start-up hits only the warm-up, and the pair is averaged. */
    val MEASUREMENT_SEQUENCE = SweepSequence(MEASUREMENT_BASE, repeats = 2)
    /** Follow-up playbacks merged into one position at most. */
    const val MAX_TOP_UPS = 2
    const val TAIL_S = 1.0
    /** Room-noise capture before the level check. */
    const val NOISE_S = 4.0
    const val RECOMMENDED_POSITIONS = 4
}
