package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.measure.DriftEstimate
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.PeriodicAnalysis
import dev.ambience.acoustics.measure.PeriodicExcitation
import dev.ambience.acoustics.measure.PeriodicResult
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.response.Spectrum
import kotlinx.serialization.Serializable

/**
 * Cross-excitation check (port of Python `session.excitation_check`, PLAN_002 P5): warm-up and sweeps,
 * periodic pink noise, then a log multitone in one playback; pink and multitone compared with the sweep
 * per region. Agreement means sweeps are a fair stand-in for music on this chain.
 */
@Serializable
data class ExcitationCheckPlan(val sequence: SweepSequence, val pink: PeriodicExcitation, val multitone: PeriodicExcitation) {
    val fs: Int get() = sequence.fs

    fun parts(): List<DoubleArray> = listOf(sequence.signal(), pink.signal(), multitone.signal())

    fun signal(): DoubleArray {
        val p = parts()
        val out = DoubleArray(p.sumOf { it.size })
        var at = 0
        for (x in p) { x.copyInto(out, at); at += x.size }
        return out
    }

    /** Each part's slice of the recording, running [TAIL_S] past its nominal end (latency). */
    fun slices(recording: DoubleArray): List<DoubleArray> {
        var start = 0
        val tail = (TAIL_S * fs).toInt()
        return parts().map { p ->
            recording.copyOfRange(minOf(start, recording.size), minOf(start + p.size + tail, recording.size)).also { start += p.size }
        }
    }

    companion object {
        const val TAIL_S = 1.0

        /** Periodic parts over the sweep's band at its peak level. */
        fun forSweep(sweep: LogSweep, repeats: Int = 2): ExcitationCheckPlan {
            fun periodic(kind: String) = PeriodicExcitation(kind, fStart = sweep.fStart, fEnd = sweep.fEnd, fs = sweep.fs, levelDbfs = sweep.levelDbfs)
            return ExcitationCheckPlan(SweepSequence(sweep, repeats), periodic("pink"), periodic("multitone"))
        }
    }
}

data class ExcitationRegion(
    val name: String,
    val fLo: Double,
    val fHi: Double,
    val pink: Difference?,
    val multitone: Difference?,
    val gap: GapLevels?,
    val sweepDistortionPct: Double?,
    val sweepDistortionLimited: Boolean,
) {
    val differs: Boolean get() = pink?.differs == true || multitone?.differs == true
}

class ExcitationCheckResult(
    val sweep: Measurement,
    val pink: PeriodicResult,
    val multitone: PeriodicResult,
    val pinkResponse: FrequencyResponse,
    val regions: List<ExcitationRegion>,
    /** Overall level, other − sweep (dB). */
    val offsetDb: Map<String, Double>,
    /** Each part's own drift estimate (they share one stream). */
    val driftPpm: Map<String, Double>,
) {
    val verdict: String get() = if (regions.any { it.differs }) "differ" else "agree"
}

object ExcitationCheck {
    /** The playback's drift from the periodic parts (~0.1 ppm), for the sweeps sharing their stream; null if none applied. */
    fun streamDrift(vararg parts: PeriodicResult): DriftEstimate? {
        val applied = parts.map { it.drift }.filter { it.applied }
        if (applied.isEmpty()) return null
        val d = applied.map { it.drift }.average()
        return DriftEstimate(d, d, applied.maxOf { it.residualS }, applied.sumOf { it.bands }, true, "periodic")
    }

    fun run(plan: ExcitationCheckPlan, recording: DoubleArray, fs: Int, config: SessionConfig = SessionConfig()): ExcitationCheckResult {
        require(fs == plan.fs) { "recording rate $fs Hz differs from the check's ${plan.fs} Hz" }
        val cfg = config.copy(excitation = plan.sequence.sweep)
        val mean = recording.average()
        val rec = DoubleArray(recording.size) { recording[it] - mean }
        val (sRec, pRec, mRec) = plan.slices(rec)
        val pink = PeriodicAnalysis.analyse(plan.pink, pRec, cfg.compensateDrift)
        val mt = PeriodicAnalysis.analyse(plan.multitone, mRec, cfg.compensateDrift)
        val m = MeasurementSession(cfg).processSequence(sRec, plan.fs, plan.sequence, known = streamDrift(pink, mt))

        val grid = m.response.freqs
        val pinkResp = Spectrum.irToResponse(pink.impulseResponse(cfg.irLengthS), grid, cfg.window)
        val mtResp = mt.response()
        val sweepAtTones = sweepAt(m, mtResp.freqs, cfg)
        val band = plan.sequence.sweep.fStart to plan.sequence.sweep.fEnd
        val offsets = mapOf("pink" to ExcitationCompare.levelOffsetDb(pinkResp, m.response, band),
                            "multitone" to ExcitationCompare.levelOffsetDb(mtResp, sweepAtTones, band))
        val sweepQ = m.quality.regions.associateBy { it.name }
        val regions = sweptRegions(plan.sequence.sweep, Regions.DEFAULT).map { r ->
            val q = sweepQ[r.name]
            val uSweep = q?.uncertaintyDb ?: 0.0
            ExcitationRegion(r.name, r.fLo, r.fHi,
                ExcitationCompare.compare(pinkResp, m.response, r, offsets.getValue("pink"), ExcitationCompare.smoothedU(pink.freqs, pink.uDb, r), uSweep),
                ExcitationCompare.compare(mtResp, sweepAtTones, r, offsets.getValue("multitone"), ExcitationCompare.smoothedU(mt.freqs, mt.uDb, r), uSweep),
                mt.gap?.let { ExcitationCompare.gapLevels(it, r, mt.periods) },
                q?.distortionPct, q?.distortionLimited == true)
        }
        val drift = mapOf("sweeps" to (m.quality.driftPpm ?: 0.0), "pink" to pink.drift.ppm, "multitone" to mt.drift.ppm)
        return ExcitationCheckResult(m, pink, mt, pinkResp, regions, offsets, drift)
    }

    /** The sweep measurement's response at arbitrary frequencies (drift relabel as the session does). */
    private fun sweepAt(m: Measurement, freqs: DoubleArray, config: SessionConfig): FrequencyResponse {
        val d = if (m.quality.driftMethod != null) (m.quality.driftPpm ?: 0.0) * 1e-6 else 0.0
        val r = Spectrum.irToResponse(m.ir, DoubleArray(freqs.size) { freqs[it] / (1 + d) }, config.window)
        return FrequencyResponse(freqs, r.db)
    }
}
