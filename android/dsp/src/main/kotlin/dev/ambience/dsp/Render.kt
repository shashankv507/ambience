package dev.ambience.dsp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import java.util.PriorityQueue
import kotlin.math.abs
import kotlin.math.log2
import kotlin.math.pow
import kotlin.math.sqrt

@Serializable
data class LimiterConfig(
    @SerialName("threshold_dbfs") val thresholdDbfs: Double,
    @SerialName("attack_ms") val attackMs: Double,
    @SerialName("release_ms") val releaseMs: Double,
    val ratio: Double = 20.0,
)

/** Engine-ready DynamicsProcessing config. Band i spans (cutoff[i-1], cutoff[i]]. */
@Serializable
data class BandEqConfig(
    @SerialName("input_gain_db") val inputGainDb: Double,
    @SerialName("cutoffs_hz") val cutoffsHz: List<Double>,
    @SerialName("gains_db") val gainsDb: List<Double>,
    val limiter: LimiterConfig,
    @SerialName("rms_error_db") val rmsErrorDb: Double = 0.0,
    @SerialName("max_error_db") val maxErrorDb: Double = 0.0,
    val warnings: List<String> = emptyList(),
) {
    fun reconstructDb(freqs: DoubleArray): DoubleArray = DoubleArray(freqs.size) { i ->
        // searchsorted(side="left"): first cutoff >= f
        var idx = cutoffsHz.indexOfFirst { it >= freqs[i] }
        if (idx < 0) idx = cutoffsHz.size
        gainsDb[minOf(idx, gainsDb.size - 1)]
    }

    companion object {
        /** Flat pass-through (used when EQ is off but the limiter must stay active). */
        fun bypass(limiter: LimiterConfig, fs: Int = 48000) =
            BandEqConfig(0.0, listOf(fs / 2.0), listOf(0.0), limiter)
    }
}

/** Extension point for engine configurations (mirror of Python `Renderer`). */
fun interface Renderer<T> {
    fun render(curve: CombinedCurve): T
}

private fun limiterOf(curve: CombinedCurve): LimiterConfig {
    val s = curve.chain.safety
    return LimiterConfig(s.limiterThresholdDbfs, s.limiterAttackMs, s.limiterReleaseMs)
}

/**
 * Adaptive band allocation: greedily split the band with the largest squared error.
 * Same algorithm and tie-breaking as Python `DynamicsProcessingRenderer` (golden-tested).
 */
class DynamicsProcessingRenderer(
    val nBands: Int = 128,
    val fMin: Double = 20.0,
    val fMax: Double = 20000.0,
    val initialBands: Int = 16,
) : Renderer<BandEqConfig> {

    private data class Band(val negErr: Double, val lo: Double, val hi: Double)

    override fun render(curve: CombinedCurve): BandEqConfig {
        val sel = curve.freqs.indices.filter { curve.freqs[it] >= fMin && curve.freqs[it] <= fMax }
        val f = DoubleArray(sel.size) { curve.freqs[sel[it]] }
        val y = DoubleArray(sel.size) { curve.totalDb[sel[it]] }
        val lf = DoubleArray(f.size) { log2(f[it]) }
        val n0 = minOf(initialBands, nBands)
        val step = (lf.last() - lf.first()) / n0
        val edges = DoubleArray(n0 + 1) { if (it == n0) lf.last() else lf.first() + it * step }

        fun stats(lo: Double, hi: Double, first: Boolean): Triple<Double, Double, Int> {
            var sum = 0.0; var cnt = 0
            for (i in lf.indices) if ((lf[i] > lo || (first && lf[i] >= lo)) && lf[i] <= hi) { sum += y[i]; cnt++ }
            if (cnt == 0) return Triple(0.0, 0.0, 0)
            val g = sum / cnt
            var err = 0.0
            for (i in lf.indices) if ((lf[i] > lo || (first && lf[i] >= lo)) && lf[i] <= hi) err += (y[i] - g).let { it * it }
            return Triple(err, g, cnt)
        }

        val heap = PriorityQueue(compareBy<Band>({ it.negErr }, { it.lo }, { it.hi }))
        for (i in 0 until n0) {
            val (err, _, cnt) = stats(edges[i], edges[i + 1], i == 0)
            heap += Band(if (cnt >= 2) -err else 0.0, edges[i], edges[i + 1])
        }
        var bands = n0
        while (bands < nBands && heap.isNotEmpty() && heap.peek().negErr < 0) {
            val b = heap.poll()
            val mid = (b.lo + b.hi) / 2
            for ((a, c) in listOf(b.lo to mid, mid to b.hi)) {
                val (err, _, cnt) = stats(a, c, a == lf.first())
                heap += Band(if (cnt >= 2) -err else 0.0, a, c)
            }
            bands++
        }
        val intervals = heap.toList().sortedWith(compareBy({ it.lo }, { it.hi }))
        val cutoffs = mutableListOf<Double>()
        val gains = mutableListOf<Double>()
        intervals.forEachIndexed { i, b ->
            var (_, g, cnt) = stats(b.lo, b.hi, i == 0)
            if (cnt == 0 && gains.isNotEmpty()) g = gains.last()
            cutoffs += 2.0.pow(b.hi)
            gains += g
        }
        cutoffs[cutoffs.lastIndex] = curve.chain.fs / 2.0
        val cfg = BandEqConfig(curve.preampDb, cutoffs, gains, limiterOf(curve), warnings = curve.warnings)
        val rec = cfg.reconstructDb(f)
        val err = DoubleArray(f.size) { rec[it] - y[it] }
        return cfg.copy(
            rmsErrorDb = sqrt(err.sumOf { it * it } / err.size),
            maxErrorDb = err.maxOf { abs(it) },
        )
    }
}
