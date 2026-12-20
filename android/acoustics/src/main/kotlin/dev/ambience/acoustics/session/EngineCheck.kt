package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.dsp.BandEqConfig
import dev.ambience.dsp.LimiterConfig
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.sqrt

/** Result of [EngineCheck.analyze]; "step" | "linear" | "inconclusive" | "mismatch". */
data class EngineCheckResult(
    val freqs: DoubleArray,
    val measuredDb: DoubleArray,
    val modelDb: Map<String, DoubleArray>,
    /** Where the two models differ: decides the verdict. */
    val rmsDb: Map<String, Double>,
    /** Whole check band: large for both means the engine does something else. */
    val fitRmsDb: Map<String, Double>,
    val offsetDb: Map<String, Double>,
    val verdict: String,
)

/**
 * On-device check of how DynamicsProcessing applies band gains (mirror of Python
 * `session/engine_check.py`, ADR_008). Two sweeps at one mic position, EQ bypassed and with
 * [testConfig]; their difference cancels room, speaker and mic.
 */
object EngineCheck {
    val COMB_BAND = 400.0 to 2500.0
    const val COMB_DEPTH_DB = -6.0
    val BASS_BLOCK = 45.0 to 90.0
    const val BASS_DEPTH_DB = -9.0
    val CHECK_BAND = 40.0 to 12000.0
    const val SMOOTHING = 24.0
    const val MAX_RMS_DB = 1.5
    const val MIN_MARGIN_DB = 0.3
    const val DISCRIMINATE_DB = 0.5
    val MODELS = listOf("step", "linear")

    /** The engine's own 128-band layout (passes through unchanged) with the test pattern. */
    fun testConfig(limiter: LimiterConfig, nBands: Int = 128): BandEqConfig {
        val lo = ln(20.0); val hi = ln(20000.0)
        val cut = List(nBands) { if (it == nBands - 1) 24000.0 else exp(lo + (hi - lo) * (it + 1) / nBands) }
        val centres = DoubleArray(nBands) { exp(lo + (hi - lo) * (it + 0.5) / nBands) }
        val comb = centres.indices.filter { centres[it] >= COMB_BAND.first && centres[it] <= COMB_BAND.second }
        val gains = centres.indices.map { i ->
            val f = centres[i]
            when {
                f >= BASS_BLOCK.first && f <= BASS_BLOCK.second -> BASS_DEPTH_DB
                comb.isNotEmpty() && i >= comb.first() && i <= comb.last() ->
                    if (((i - comb.first()) / 2) % 2 == 1) COMB_DEPTH_DB else 0.0
                else -> 0.0
            }
        }
        return BandEqConfig(0.0, cut, gains, limiter)
    }

    fun analyze(
        bypass: FrequencyResponse,
        processed: FrequencyResponse,
        config: BandEqConfig,
        band: Pair<Double, Double> = CHECK_BAND,
        smoothing: Double = SMOOTHING,
    ): EngineCheckResult {
        val sm = FractionalOctave(smoothing, Mean.POWER)
        val f = bypass.freqs
        val a = sm.apply(processed.interpolate(f)).db
        val b = sm.apply(bypass).db
        val diff = DoubleArray(f.size) { a[it] - b[it] }
        val sel = f.indices.filter { f[it] >= band.first && f[it] <= band.second }
        val raw = MODELS.associateWith { sm.apply(FrequencyResponse(f, config.reconstructDb(f, it))).db }
        val offsets = raw.mapValues { (_, m) -> Signal.median(DoubleArray(sel.size) { diff[sel[it]] - m[sel[it]] }) }
        val models = raw.mapValues { (k, m) -> DoubleArray(m.size) { m[it] + offsets.getValue(k) } }
        val step = raw.getValue("step"); val lin = raw.getValue("linear")
        val disc = sel.filter { abs(step[it] - lin[it]) > DISCRIMINATE_DB }.ifEmpty { sel }
        fun rms(idx: List<Int>, m: DoubleArray) = sqrt(idx.sumOf { (diff[it] - m[it]).let { d -> d * d } } / idx.size)
        val rmsDb = models.mapValues { (_, m) -> rms(disc, m) }
        val fitDb = models.mapValues { (_, m) -> rms(sel, m) }
        val best = rmsDb.minBy { it.value }.key
        val other = if (best == "step") "linear" else "step"
        val verdict = when {
            fitDb.getValue(best) > MAX_RMS_DB -> "mismatch"
            rmsDb.getValue(other) - rmsDb.getValue(best) < MIN_MARGIN_DB -> "inconclusive"
            else -> best
        }
        fun pick(x: DoubleArray) = DoubleArray(sel.size) { x[sel[it]] }
        return EngineCheckResult(pick(f), pick(diff), models.mapValues { pick(it.value) }, rmsDb, fitDb, offsets, verdict)
    }
}
