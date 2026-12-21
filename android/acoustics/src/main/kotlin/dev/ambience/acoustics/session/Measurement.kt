package dev.ambience.acoustics.session

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.Quality
import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.acoustics.measure.QualityThresholds
import dev.ambience.acoustics.measure.RegionQuality
import dev.ambience.acoustics.measure.Uncertainty
import dev.ambience.acoustics.response.FractionalOctave
import kotlin.math.log10
import kotlin.math.pow

/**
 * One measured position (port of Python `session.measurement`). Normally one playback; a targeted
 * top-up adds another at the same spot, merged per frequency by uncertainty with the random-effects
 * average of ADR_011 (ADR_013).
 */
class Measurement(
    val label: String,
    val ir: ImpulseResponse,
    val response: FrequencyResponse,
    val quality: QualityReport,
    /** Expected single-sweep noise magnitude on the response grid (ADR_010). */
    val noiseFloorDb: DoubleArray? = null,
    val tEffS: DoubleArray? = null,
    /** Per-sweep magnitudes when repeated sweeps were averaged. */
    val sweepsDb: List<DoubleArray>? = null,
    val nAvg: Int = 1,
    /** Playbacks merged into this position (first = the original); empty for a single playback. */
    val parts: List<Measurement> = emptyList(),
    /** The (nominal) sweep that measured it. */
    val sweep: LogSweep? = null,
) {
    /** The playback that defines this position's sweep, noise floor and impulse response. */
    val primary: Measurement get() = parts.firstOrNull() ?: this

    /** Uncertainty at each region's own resolution (bass 1/12 octave … treble 1/3). */
    fun regionalUncertaintyDb(): DoubleArray? {
        if (primary.noiseFloorDb == null) return null
        return Uncertainty.regional(response.freqs) { uncertaintyDb(it)!! }
    }

    /** 1-σ uncertainty of the 1/fraction-octave-smoothed response (null without a noise model). */
    fun uncertaintyDb(fraction: Double): DoubleArray? {
        if (parts.isNotEmpty()) return Merge.combine(parts, fraction)?.uncertaintyDb
        val floor = noiseFloorDb ?: return null
        val t = tEffS ?: return null
        return Uncertainty.uncertaintyDb(response.freqs, response.db, floor, t, fraction, nAvg, sweepsDb)
    }

    internal fun copy(response: FrequencyResponse = this.response, quality: QualityReport = this.quality,
                      noiseFloorDb: DoubleArray? = this.noiseFloorDb, sweepsDb: List<DoubleArray>? = this.sweepsDb) =
        Measurement(label, ir, response, quality, noiseFloorDb, tEffS, sweepsDb, nAvg, parts, sweep)
}

/** Merging a top-up playback into a position (Python `merge`, `level_offset_db`). */
object Merge {
    val ALIGN_BAND_HZ = 40.0 to 10000.0

    private fun smoothed(freqs: DoubleArray, db: DoubleArray, fraction: Double) =
        FractionalOctave(fraction).apply(FrequencyResponse(freqs, db)).db

    /** Random-effects combination of same-position playbacks at 1/[fraction] octave, τ² pooled at that resolution. */
    fun combine(parts: List<Measurement>, fraction: Double): WeightedAverage? {
        val us = parts.map { it.uncertaintyDb(fraction) }
        if (us.any { it == null }) return null
        val freqs = parts[0].response.freqs
        val mags = parts.map { it.response.interpolate(freqs).db }
        return Combine.weightedAverage(freqs, mags, us.map { it!! }, mags.map { smoothed(freqs, it, fraction) }, fraction)
    }

    private fun sweepRange(m: Measurement): Pair<Double, Double> =
        m.sweep?.let { it.fStart to it.fEnd } ?: (0.0 to Double.POSITIVE_INFINITY)

    /** Overall level of [other] relative to [ref]: median 1/6-octave difference over their common band. */
    fun levelOffsetDb(ref: Measurement, other: Measurement): Double {
        val freqs = ref.response.freqs
        val a = smoothed(freqs, ref.response.db, 6.0)
        val b = smoothed(freqs, other.response.interpolate(freqs).db, 6.0)
        val lo = maxOf(ALIGN_BAND_HZ.first, sweepRange(ref).first, sweepRange(other).first)
        val hi = minOf(ALIGN_BAND_HZ.second, sweepRange(ref).second, sweepRange(other).second)
        val d = freqs.indices.filter { freqs[it] >= lo && freqs[it] <= hi }.map { b[it] - a[it] }
        return if (d.isEmpty()) 0.0 else Uncertainty.median(d.toDoubleArray())
    }

    private fun shifted(m: Measurement, db: Double): Measurement {
        if (db == 0.0) return m
        return m.copy(response = FrequencyResponse(m.response.freqs, DoubleArray(m.response.db.size) { m.response.db[it] + db }, m.response.meta),
            noiseFloorDb = m.noiseFloorDb?.let { f -> DoubleArray(f.size) { f[it] + db } },
            sweepsDb = m.sweepsDb?.map { s -> DoubleArray(s.size) { s[it] + db } })
    }

    /** [base] with [topUp] (same position, another playback) merged in, level-aligned to the original. */
    fun merge(base: Measurement, topUp: Measurement, thresholds: QualityThresholds = QualityThresholds(),
              regions: List<Region> = Regions.DEFAULT): Measurement {
        val first = base.primary
        val aligned = shifted(topUp, -levelOffsetDb(first, topUp))
        val parts = (if (base.parts.isNotEmpty()) base.parts else listOf(base)) + aligned
        val freqs = base.response.freqs
        val byFraction = HashMap<Double, DoubleArray>()
        for (fr in regions.map { it.fraction }.distinct()) {
            byFraction[fr] = combine(parts, fr)?.db ?: throw IllegalArgumentException("merging playbacks needs a noise model on each")
        }
        val mag = Uncertainty.regional(freqs, regions) { byFraction.getValue(it) }
        val merged = Measurement(base.label, first.ir, FrequencyResponse(freqs, mag, mapOf("merged" to parts.size.toString())),
            base.quality, first.noiseFloorDb, first.tEffS, null, first.nAvg, parts, first.sweep)
        return merged.copy(quality = mergedQuality(merged, thresholds, regions))
    }

    private fun mergedQuality(m: Measurement, thresholds: QualityThresholds, regions: List<Region>): QualityReport {
        val first = m.primary.quality
        val freqs = m.response.freqs
        val names = regions.map { it.name }.toSet()
        val out = first.regions.filter { it.name in names }.map { rq ->
            val idx = freqs.indices.filter { freqs[it] >= rq.fLo && freqs[it] < rq.fHi }
            val u = m.uncertaintyDb(rq.fraction)!!
            val pq = m.parts.mapNotNull { p -> p.quality.regions.firstOrNull { it.name == rq.name } }
            val snr = 10 * log10(pq.sumOf { 10.0.pow(it.snrDb / 10) })
            val reps = pq.mapNotNull { it.repeatDb }
            RegionQuality(rq.name, rq.fLo, rq.fHi, rq.fraction, snr, Uncertainty.median(DoubleArray(idx.size) { u[idx[it]] }),
                reps.minOrNull())
        }
        val stale = Quality.regionIssues(first.regions, thresholds).toSet()
        val issues = first.issues.filter { it !in stale } + Quality.regionIssues(out, thresholds)
        return first.copy(regions = out, issues = issues, sweeps = m.parts.sumOf { it.quality.sweeps })
    }
}
