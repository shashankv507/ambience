package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.fit.TonalSettings
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.Quality
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.measure.Uncertainty
import dev.ambience.acoustics.response.FractionalOctave
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** A planned measurement sweep and the noise-only uncertainty it should reach. */
class SweepPlan(val sweep: LogSweep, val predictedUDb: DoubleArray, val regionUDb: Map<String, Double>, val targetDb: Double) {
    val shaped: Boolean get() = sweep.shaped
    val meetsTarget: Boolean get() = regionUDb.filterKeys { it in Quality.CORRECTED_REGIONS }.values.all { it <= targetDb }
}

/** A follow-up playback for regions that missed their target. */
class TopUp(
    val sequence: SweepSequence,
    val regions: List<String>,
    /** "noise" or "repeatability". */
    val cause: String,
    /** Predicted uncertainty per region after merging. */
    val regionUDb: Map<String, Double>,
    val targetDb: Double,
) {
    val durationS: Double get() = sequence.signal().size.toDouble() / sequence.fs
}

/**
 * Smart sweep planning (port of Python `session.plan`, ADR_013). Does no harm by construction: bands
 * where noise would use more than its budget get more time, the rest keep the plain rate (less what is
 * borrowed, down to [MIN_SHARE]); with no band in need the plain sweep comes back unchanged.
 */
object Planner {
    const val KNOTS_PER_OCTAVE = 3
    const val MAX_BOOST = 8.0
    const val MIN_SHARE = 0.5
    const val MIN_GAIN = 1.25
    const val SUBSONIC_HZ = 40.0
    const val NOISE_BUDGET = 0.5
    const val SPEAKER_RANGE_DB = 15.0
    const val TOP_MARGIN_OCT = 2.0 / 3
    const val MAX_TOP_UP_REPEATS = 6

    /** [sweep] ending [TOP_MARGIN_OCT] above the top of the tone correction (8 kHz with a phone mic). */
    fun bandLimited(sweep: LogSweep, calibrated: Boolean, tone: TonalSettings = TonalSettings()): LogSweep {
        val top = (if (calibrated) tone.fMax else tone.uncalibratedFMax) * 2.0.pow(TOP_MARGIN_OCT)
        return if (top >= sweep.fEnd) sweep else sweep.copy(fEnd = top, shapeHz = emptyList(), shapeWeights = emptyList())
    }

    private fun referenceSweep(m: Measurement): LogSweep =
        requireNotNull(m.primary.sweep) { "planning needs a sweep measurement" }

    /** A single-sweep noise floor measured with [source] as it would be with [target]. */
    fun transferFloor(floorDb: DoubleArray, source: LogSweep, target: LogSweep, freqs: DoubleArray): DoubleArray {
        val n = max(source.signal().size, target.signal().size)
        val gs = source.noiseGain(freqs, n); val gt = target.noiseGain(freqs, n)
        return DoubleArray(freqs.size) { floorDb[it] + 10 * log10(max(gt[it], 1e-300) / max(gs[it], 1e-300)) }
    }

    private fun smooth(freqs: DoubleArray, db: DoubleArray, fraction: Double) = FractionalOctave(fraction).apply(FrequencyResponse(freqs, db)).db

    private fun linearNoiseU(freqs: DoubleArray, respDb: DoubleArray, floorDb: DoubleArray, tEffS: DoubleArray, repeats: Int,
                             regions: List<Region>): DoubleArray = Uncertainty.regional(freqs, regions) { fr ->
        val r = smooth(freqs, respDb, fr); val f = smooth(freqs, floorDb, fr)
        val k = Uncertainty.cells(freqs, tEffS, fr)
        DoubleArray(freqs.size) { Uncertainty.SIGMA_PER_R * 10.0.pow(-(r[it] - f[it]) / 20) / sqrt(k[it] * repeats) }
    }

    private fun predicted(m: Measurement, sweep: LogSweep, repeats: Int, regions: List<Region>): DoubleArray {
        val p = m.primary
        val freqs = p.response.freqs
        val floor = transferFloor(p.noiseFloorDb!!, referenceSweep(m), sweep, freqs)
        return Uncertainty.regional(freqs, regions) { Uncertainty.uncertaintyDb(freqs, p.response.db, floor, p.tEffS!!, it, repeats) }
    }

    private fun regionMedians(freqs: DoubleArray, u: DoubleArray, sweep: LogSweep, regions: List<Region>): Map<String, Double> {
        val out = LinkedHashMap<String, Double>()
        for (r in regions) {
            val idx = freqs.indices.filter { freqs[it] >= max(r.fLo, sweep.fStart) && freqs[it] < min(r.fHi, sweep.fEnd) }
            if (idx.isNotEmpty()) out[r.name] = Uncertainty.median(DoubleArray(idx.size) { u[idx[it]] })
        }
        return out
    }

    /** Segment edges every 1/[KNOTS_PER_OCTAVE] octave; a last sliver under half a step joins its neighbour. */
    fun shapeEdges(fStart: Double, fEnd: Double): DoubleArray {
        val step = 2.0.pow(1.0 / KNOTS_PER_OCTAVE)
        val out = mutableListOf(fStart)
        var f = fStart * step
        while (f < fEnd / sqrt(step)) { out += f; f *= step }
        out += fEnd
        return out.toDoubleArray()
    }

    private fun segmentMean(freqs: DoubleArray, values: DoubleArray, edges: DoubleArray): DoubleArray =
        DoubleArray(edges.size - 1) { i ->
            val idx = freqs.indices.filter { freqs[it] >= edges[i] && freqs[it] < edges[i + 1] }
            if (idx.isNotEmpty()) idx.sumOf { values[it] } / idx.size
            else Signal.interp(sqrt(edges[i] * edges[i + 1]), freqs, values)
        }

    /** Segment weights (1 = plain rate) giving max(need, c) with the plain sweep's total time (Python `fit_weights`). */
    fun fitWeights(need: DoubleArray, edges: DoubleArray): DoubleArray {
        val lnr = DoubleArray(need.size) { ln(edges[it + 1] / edges[it]) }
        val total = lnr.sum()
        val used = { c: Double -> need.indices.sumOf { max(need[it], c) * lnr[it] } }
        if (used(MIN_SHARE) >= total) return DoubleArray(need.size) { max(need[it], MIN_SHARE) }
        var lo = MIN_SHARE; var hi = 1.0
        repeat(60) {
            val mid = 0.5 * (lo + hi)
            if (used(mid) < total) lo = mid else hi = mid
        }
        val c = 0.5 * (lo + hi)
        return DoubleArray(need.size) { max(need[it], c) }
    }

    private fun cap(freqs: DoubleArray, need: DoubleArray, respDb: DoubleArray, fEnd: Double): DoubleArray {
        val sm = smooth(freqs, respDb, 3.0)
        val band = freqs.indices.filter { freqs[it] >= 200 && freqs[it] <= 2000 }
        val ref = Uncertainty.median(DoubleArray(band.size) { sm[band[it]] })
        val top = fEnd / 2.0.pow(1.0 / KNOTS_PER_OCTAVE)
        return DoubleArray(freqs.size) {
            val plainOnly = freqs[it] < SUBSONIC_HZ || sm[it] < ref - SPEAKER_RANGE_DB || freqs[it] > top
            min(need[it], if (plainOnly) 1.0 else MAX_BOOST)
        }
    }

    private fun shaped(base: LogSweep, edges: DoubleArray, weights: DoubleArray) =
        base.copy(shapeHz = edges.copyOfRange(1, edges.size - 1).toList(), shapeWeights = weights.toList())

    /** Shape [base] (plain, already band-limited) so noise stays within budget, from [reference]. */
    fun planSweep(base: LogSweep, reference: Measurement, repeats: Int = 1, targetDb: Double = 0.5,
                  regions: List<Region> = Regions.DEFAULT): SweepPlan {
        val p = reference.primary
        val floor0 = requireNotNull(p.noiseFloorDb) { "planning needs a reference measurement with a noise model" }
        val tEff = requireNotNull(p.tEffS) { "planning needs a reference measurement with a noise model" }
        require(!base.shaped) { "plan from a plain sweep" }
        val freqs = p.response.freqs
        val floor = transferFloor(floor0, referenceSweep(reference), base, freqs)
        val u = linearNoiseU(freqs, p.response.db, floor, tEff, repeats, regions)
        val budget = targetDb * sqrt(NOISE_BUDGET)
        val need = cap(freqs, DoubleArray(freqs.size) { (u[it] / budget).pow(2) }, p.response.db, base.fEnd)
        val edges = shapeEdges(base.fStart, base.fEnd)
        val seg = segmentMean(freqs, need, edges)
        val sweep = if (seg.max() < MIN_GAIN) base else shaped(base, edges, fitWeights(seg, edges))
        val pred = predicted(reference, sweep, repeats, regions)
        return SweepPlan(sweep, pred, regionMedians(freqs, pred, sweep, regions), targetDb)
    }

    /**
     * A follow-up playback for the corrected regions of [m] that missed [targetDb], or null (Python `plan_top_up`).
     * Sweep-to-sweep variation is mostly slow drift of the chain shared within a playback, so a top-up counts
     * as one more independent sample of it whatever its repeats; noise shrinks with time and repeats.
     */
    fun planTopUp(m: Measurement, sequence: SweepSequence, targetDb: Double = 0.5, maxRepeats: Int = MAX_TOP_UP_REPEATS,
                  regions: List<Region> = Regions.DEFAULT): TopUp? {
        val p = m.primary
        val uNow = m.regionalUncertaintyDb() ?: return null
        if (p.tEffS == null) return null
        val base = if (sequence.sweep.shaped) sequence.sweep.copy(shapeHz = emptyList(), shapeWeights = emptyList()) else sequence.sweep
        val freqs = p.response.freqs
        val now = regionMedians(freqs, uNow, base, regions)
        val failing = Quality.CORRECTED_REGIONS.filter { (now[it] ?: 0.0) > targetDb }.sortedBy { n -> regions.indexOfFirst { it.name == n } }
        if (failing.isEmpty()) return null
        val noise1 = predicted(m, base, 1, regions)
        val own1 = predicted(m, referenceSweep(m), 1, regions)
        val part = Uncertainty.regional(freqs, regions) { p.uncertaintyDb(it)!! }
        val sys1 = DoubleArray(freqs.size) { max(part[it] * part[it] * p.nAvg - own1[it] * own1[it], 0.0) }
        val sel = BooleanArray(freqs.size)
        for (r in regions) if (r.name in failing) for (i in freqs.indices) if (freqs[i] >= r.fLo && freqs[i] < min(r.fHi, base.fEnd)) sel[i] = true
        val selIdx = freqs.indices.filter { sel[it] }
        val noiseMed = Uncertainty.median(DoubleArray(selIdx.size) { noise1[selIdx[it]].pow(2) })
        val sysMed = Uncertainty.median(DoubleArray(selIdx.size) { sys1[selIdx[it]] })
        val cause = if (noiseMed > sysMed) "noise" else "repeatability"
        val want = DoubleArray(freqs.size) { 1 / sqrt(max(1 / (targetDb * targetDb) - 1 / (uNow[it] * uNow[it]), 1e-12)) }
        val edges = shapeEdges(base.fStart, base.fEnd)
        var best: TopUp? = null
        for (n in 2..max(maxRepeats, 2)) {
            var sweep = base
            var w = DoubleArray(freqs.size) { 1.0 }
            if (cause == "noise") {
                val need = DoubleArray(freqs.size) {
                    val room = n * want[it] * want[it] - sys1[it]
                    if (!sel[it]) 0.0 else if (room > 0) noise1[it].pow(2) / max(room, 1e-12) else MAX_BOOST
                }
                val seg = segmentMean(freqs, cap(freqs, need, p.response.db, base.fEnd), edges)
                if (seg.max() >= MIN_GAIN) {
                    sweep = shaped(base, edges, fitWeights(seg, edges))
                    w = relativeRate(sweep, freqs)
                }
            }
            val merged = DoubleArray(freqs.size) {
                val top2 = noise1[it].pow(2) / (w[it] * n) + sys1[it]
                1 / sqrt(1 / uNow[it].pow(2) + 1 / top2)
            }
            val medians = regionMedians(freqs, merged, base, regions)
            best = TopUp(sequence.copy(sweep = sweep, repeats = n), failing, cause, medians, targetDb)
            if (cause == "repeatability" || failing.all { (medians[it] ?: 0.0) <= targetDb }) break
        }
        return best
    }

    /** Each frequency's sweep rate relative to the plain sweep of the same range and duration. */
    private fun relativeRate(sweep: LogSweep, freqs: DoubleArray): DoubleArray {
        val seg = sweep.segments()
        return DoubleArray(freqs.size) { seg.rateAt(freqs[it]) / sweep.rate }
    }
}
