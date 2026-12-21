package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.response.FractionalOctave
import kotlin.math.abs
import kotlin.math.max

/**
 * Dropping a sweep that disagrees with the rest (port of Python `measurement.robust`, PLAN_002 P5):
 * per region, each sweep's median absolute deviation from the median sweep; an outlier exceeds both
 * [OUTLIER_DB] and [OUTLIER_FACTOR] × the median sweep's deviation. Needs 3 sweeps; drops a minority.
 */
object Robust {
    const val MIN_SWEEPS = 3
    const val OUTLIER_DB = 1.0
    const val OUTLIER_FACTOR = 3.0

    fun deviationDb(freqs: DoubleArray, sweepsDb: List<DoubleArray>, regions: List<Region> = Regions.DEFAULT): Array<DoubleArray> {
        val out = Array(sweepsDb.size) { DoubleArray(regions.size) }
        for ((j, r) in regions.withIndex()) {
            val sel = freqs.indices.filter { freqs[it] >= r.fLo && freqs[it] < r.fHi }
            if (sel.isEmpty()) continue
            val sm = sweepsDb.map { FractionalOctave(r.fraction).apply(FrequencyResponse(freqs, it)).db }
            val med = DoubleArray(sel.size) { k -> Signal.median(DoubleArray(sm.size) { sm[it][sel[k]] }) }
            for (i in sm.indices) out[i][j] = Signal.median(DoubleArray(sel.size) { abs(sm[i][sel[it]] - med[it]) })
        }
        return out
    }

    /** Indices of the sweeps to leave out (sorted), possibly none. */
    fun outliers(freqs: DoubleArray, sweepsDb: List<DoubleArray>, regions: List<Region> = Regions.DEFAULT): List<Int> {
        val n = sweepsDb.size
        if (n < MIN_SWEEPS) return emptyList()
        val dev = deviationDb(freqs, sweepsDb, regions)
        val limit = DoubleArray(regions.size) { j -> max(OUTLIER_DB, OUTLIER_FACTOR * Signal.median(DoubleArray(n) { dev[it][j] })) }
        val score = DoubleArray(n) { i -> regions.indices.maxOf { dev[i][it] / limit[it] } }
        // worst first (exact ties in score do not occur in practice)
        val worst = (0 until n).sortedBy { -score[it] }.filter { score[it] > 1 }
        return worst.take((n - 1) / 2).sorted()
    }
}
