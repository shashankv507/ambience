package dev.ambience.app.measure

import dev.ambience.acoustics.analysis.Finding
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.audio.InputLevel
import dev.ambience.dsp.FilterSet

enum class Step { PREPARE, LEVEL, POSITIONS, RESULT }

enum class LevelVerdict { NO_SIGNAL, TOO_QUIET, GOOD, TOO_LOUD }

data class LevelResult(val verdict: LevelVerdict, val peakDbfs: Double, val bassSnrDb: Double?, val detail: String)

data class Curve(val freqs: DoubleArray, val db: DoubleArray)

data class PositionResult(val label: String, val quality: QualityReport, val curve: Curve) {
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
)

data class VerifyResult(
    val before: Curve,
    val after: Curve,
    val predicted: Curve,
    val peakRmsBeforeDb: Double,
    val peakRmsAfterDb: Double,
    val predictionErrorDb: Double,
    val improved: Boolean,
)

data class MeasureUi(
    val step: Step = Step.PREPARE,
    val busy: String? = null,
    val input: InputLevel? = null,
    val level: LevelResult? = null,
    val positions: List<PositionResult> = emptyList(),
    val result: ProfileResult? = null,
    val savedProfileId: String? = null,
    val verify: VerifyResult? = null,
    val error: String? = null,
    val micDescription: String = "",
    val outputName: String = "",
)

/** Sweep settings for phones over Bluetooth: leading silence lets the link wake and gives a noise estimate. */
object Sweeps {
    val LEVEL_CHECK = LogSweep(durationS = 2.0, preSilenceS = 0.7, postSilenceS = 0.8)
    val MEASUREMENT = LogSweep(durationS = 5.0, preSilenceS = 1.0, postSilenceS = 1.5)
    const val TAIL_S = 1.0
    const val RECOMMENDED_POSITIONS = 4
}

/** Decides whether the playback level suits a measurement. */
fun judgeLevel(q: QualityReport): LevelResult {
    val bass = listOf("63.0", "125.0").mapNotNull { q.bandSnrDb[it] }.minOrNull()
    return when {
        q.irSnrDb < 15 -> LevelResult(LevelVerdict.NO_SIGNAL, q.peakDbfs, bass,
            "The microphone didn't pick up the test sound. Check the phone is connected to the speaker and the volume is up.")
        q.clipFraction > 1e-4 || q.peakDbfs > -1 -> LevelResult(LevelVerdict.TOO_LOUD, q.peakDbfs, bass,
            "Too loud for the microphone. Lower the phone or speaker volume a little and test again.")
        (bass != null && bass < 25) || q.peakDbfs < -40 -> LevelResult(LevelVerdict.TOO_QUIET, q.peakDbfs, bass,
            "Too quiet compared to the room's background noise. Raise the volume (about normal listening level) and test again.")
        else -> LevelResult(LevelVerdict.GOOD, q.peakDbfs, bass, "Level is good. Keep the volume where it is for every position.")
    }
}
