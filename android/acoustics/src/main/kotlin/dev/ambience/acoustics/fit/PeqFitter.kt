package dev.ambience.acoustics.fit

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.math.LeastSquares
import dev.ambience.dsp.Biquad
import dev.ambience.dsp.FilterKinds
import dev.ambience.dsp.FilterSet
import dev.ambience.dsp.FilterSpec
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToLong
import kotlin.math.sin
import kotlin.math.sign

/**
 * Constrained parametric-EQ fitter (port of Python `PeqFitter`): greedy placement,
 * then joint least squares over (log2 fc, gain, log2 Q). Residual peaks weigh 1,
 * residual dips [FitConstraints.dipWeight]; no boosts below the speaker limit;
 * boosts capped (soft penalty, then a hard [enforceBoostCap] guarantee).
 */
class PeqFitter(
    private val spillWeight: Double = 0.5,
    private val boostPenalty: Double = 10.0,
    private val maxEvaluations: Int = 2000,
) : Fitter {
    override val name = "peq"

    private data class P(val fc: Double, val gain: Double, val q: Double)

    /**
     * [uncertaintyDb] (ADR_011): uncertain points weigh less, no filter starts on a feature inside the
     * uncertainty, and a filter must exceed [GATE_K]·σ at its centre to be kept.
     */
    override fun fit(measured: FrequencyResponse, targetDb: DoubleArray, c: FitConstraints, uncertaintyDb: DoubleArray?): FitResult {
        val freqs = measured.freqs
        val error = DoubleArray(freqs.size) { measured.db[it] - targetDb[it] }
        val band = FitMetrics.evaluationWeights(freqs, c)
        val lo = c.fMin / 2; val hi = min(c.fMax * 2, c.fs * 0.45)
        val sel = freqs.indices.filter { freqs[it] >= lo && freqs[it] <= hi }
        val u = DoubleArray(sel.size) { uncertaintyDb?.get(sel[it]) ?: 0.0 }
        val wBand = DoubleArray(sel.size) { band[sel[it]] / (1 + (u[it] / U_REF_DB).pow(2)) }
        val ctx = Ctx(DoubleArray(sel.size) { freqs[sel[it]] }, DoubleArray(sel.size) { error[sel[it]] }, wBand, c,
            if (uncertaintyDb != null) u else null)
        val keep = { ps: List<P> -> ps.filter { abs(it.gain) >= max(c.minAbsGainDb, GATE_K * interp(it.fc, ctx.f, u)) } }

        var params = greedy(ctx)
        if (params.isNotEmpty()) {
            params = refine(ctx, params)
            val pruned = mergeSimilar(keep(params), c)
            params = if (pruned.isNotEmpty() && pruned.size != params.size) refine(ctx, pruned) else pruned
            params = keep(params)
        }
        val specs = params.sortedBy { it.fc }.map { FilterSpec(FilterKinds.PEAKING, round(it.fc, 2), round(it.gain, 2), round(it.q, 3)) }
        val fset = enforceBoostCap(FilterSet(specs, name = "room_correction"), freqs, c)
        val correction = if (specs.isNotEmpty()) fset.responseDb(freqs, c.fs.toDouble()) else DoubleArray(freqs.size)
        val predicted = measured.withDb(DoubleArray(freqs.size) { measured.db[it] + correction[it] }, "stage" to "predicted")
        val m = FitMetrics.summary(error, DoubleArray(freqs.size) { error[it] + correction[it] }, band)
        m["filters"] = specs.size.toDouble()
        m["max_correction_boost_db"] = if (specs.isNotEmpty()) correction.max() else 0.0
        return FitResult(fset, correction, predicted, m)
    }

    /** Fitting data restricted to the band Â± spill; trig of the grid precomputed for fast evaluation. */
    private class Ctx(val f: DoubleArray, val e: DoubleArray, val wBand: DoubleArray, val c: FitConstraints, val u: DoubleArray? = null) {
        val inRange = BooleanArray(f.size) { f[it] >= c.fMin && f[it] <= c.fMax }
        val noBoost = BooleanArray(f.size) { c.lowLimitHz != null && f[it] < c.lowLimitHz }
        private val cos1 = DoubleArray(f.size) { cos(2 * PI * f[it] / c.fs) }
        private val sin1 = DoubleArray(f.size) { -sin(2 * PI * f[it] / c.fs) }
        private val cos2 = DoubleArray(f.size) { cos(4 * PI * f[it] / c.fs) }
        private val sin2 = DoubleArray(f.size) { -sin(4 * PI * f[it] / c.fs) }

        /**
         * Peaking filter magnitude in dB on the grid. Numerator and denominator are
         * evaluated as complex values before squaring: expanding |H|² into a cosine
         * polynomial cancels ~7 digits for high-Q bass filters and makes the cost
         * surface too jagged for the optimiser's finite-difference Jacobian.
         */
        fun peakingDb(fc: Double, gain: Double, q: Double, out: DoubleArray, add: Boolean = true) {
            val s = Biquad.peaking(fc, gain, q, c.fs.toDouble())[0]
            val b0 = s[0] / s[3]; val b1 = s[1] / s[3]; val b2 = s[2] / s[3]; val a1 = s[4] / s[3]; val a2 = s[5] / s[3]
            for (i in f.indices) {
                val nr = b0 + b1 * cos1[i] + b2 * cos2[i]; val ni = b1 * sin1[i] + b2 * sin2[i]
                val dr = 1 + a1 * cos1[i] + a2 * cos2[i]; val di = a1 * sin1[i] + a2 * sin2[i]
                val db = 10 * log10(max((nr * nr + ni * ni) / (dr * dr + di * di), 1e-30))
                out[i] = if (add) out[i] + db else db
            }
        }
    }

    private fun greedy(x: Ctx): List<P> {
        val c = x.c
        val params = mutableListOf<P>()
        val corr = DoubleArray(x.f.size)
        val w = DoubleArray(x.f.size) { if (c.lowLimitHz != null && x.f[it] < c.lowLimitHz) 0.0 else x.wBand[it] }
        repeat(c.maxFilters) {
            var best = -1; var bestScore = Double.NEGATIVE_INFINITY
            for (i in x.f.indices) {
                val r = x.e[i] + corr[i]
                val allowBoost = x.wBand[i] > 0 && (c.lowLimitHz == null || x.f[i] >= c.lowLimitHz)
                var score = (if (r > 0) r else -r * c.dipWeight * (if (allowBoost) 1.0 else 0.0)) * (if (w[i] > 0) 1.0 else 0.0)
                // A feature inside the uncertainty is not a target.
                if (x.u != null) score -= GATE_K * x.u[i] * (if (w[i] > 0) 1.0 else 0.0)
                if (score > bestScore) { bestScore = score; best = i }
            }
            if (bestScore < c.toleranceDb) return params
            val r = DoubleArray(x.f.size) { x.e[it] + corr[it] }
            val gain = (-r[best]).coerceIn(-c.maxCutDb, c.maxBoostDb)
            var q = estimateQ(x.f, r, best, c)
            if (gain > 0) q = min(q, c.maxBoostQ)
            params += P(x.f[best], gain, q)
            x.peakingDb(x.f[best], gain, q, corr)
        }
        return params
    }

    private fun estimateQ(f: DoubleArray, r: DoubleArray, i: Int, c: FitConstraints): Double {
        val half = r[i] / 2
        val sgn = if (r[i] == 0.0) 1.0 else sign(r[i])
        var j = i
        while (j > 0 && sgn * r[j] > sgn * half) j--
        var k = i
        while (k < f.size - 1 && sgn * r[k] > sgn * half) k++
        val bw = max(log2(f[k] / f[j]), 1e-3)
        return Biquad.octaveBandwidthToQ(bw).coerceIn(c.qMin, c.qMax)
    }

    private fun refine(x: Ctx, params: List<P>): List<P> {
        val c = x.c
        val n = params.size
        val fLo = max(c.fMin, c.lowLimitHz ?: 0.0)
        val lb = DoubleArray(3 * n); val ub = DoubleArray(3 * n)
        params.forEachIndexed { k, p -> // each filter keeps the role (cut/boost) chosen by the greedy pass
            lb[3 * k] = log2(fLo); ub[3 * k] = log2(c.fMax)
            if (p.gain > 0) { lb[3 * k + 1] = 0.0; ub[3 * k + 1] = c.maxBoostDb; lb[3 * k + 2] = log2(c.qMin); ub[3 * k + 2] = log2(c.maxBoostQ) }
            else { lb[3 * k + 1] = -c.maxCutDb; ub[3 * k + 1] = 0.0; lb[3 * k + 2] = log2(c.qMin); ub[3 * k + 2] = log2(c.qMax) }
        }
        val x0 = DoubleArray(3 * n) { i ->
            val p = params[i / 3]
            val v = when (i % 3) { 0 -> max(log2(p.fc), log2(fLo)); 1 -> p.gain; else -> log2(p.q) }
            v.coerceIn(lb[i] + 1e-9, ub[i] - 1e-9)
        }
        val m = x.f.size
        val corr = DoubleArray(m)
        val residuals = { v: DoubleArray ->
            corr.fill(0.0)
            for (k in 0 until n) x.peakingDb(2.0.pow(v[3 * k]), v[3 * k + 1], 2.0.pow(v[3 * k + 2]), corr)
            val out = DoubleArray(4 * m)
            for (i in 0 until m) {
                val r = x.e[i] + corr[i]
                var w = (if (r > 0) 1.0 else c.dipWeight) * x.wBand[i]
                if (x.noBoost[i] && r < 0) w = 0.0
                out[i] = w * r
                out[m + i] = (if (x.inRange[i]) 0.0 else spillWeight) * corr[i]
                out[2 * m + i] = max(corr[i] - c.maxBoostDb, 0.0) * boostPenalty
                out[3 * m + i] = (if (x.noBoost[i]) max(corr[i], 0.0) else 0.0) * boostPenalty
            }
            out
        }
        val sol = LeastSquares(maxEvaluations).solve(residuals, x0, lb, ub).x
        return List(n) { k -> P(2.0.pow(sol[3 * k]), sol[3 * k + 1], 2.0.pow(sol[3 * k + 2])) }
    }

    /** Merge same-role filters with near-identical fc and Q (gains add, capped). */
    private fun mergeSimilar(params: List<P>, c: FitConstraints, octTol: Double = 1.0 / 6, qRatio: Double = 1.5): List<P> {
        val merged = mutableListOf<P>()
        for (p in params.sortedWith(compareBy<P>({ it.fc }, { it.gain }, { it.q }))) {
            val i = merged.indexOfFirst { m ->
                (p.gain > 0) == (m.gain > 0) && abs(log2(p.fc / m.fc)) <= octTol && max(p.q, m.q) / min(p.q, m.q) <= qRatio
            }
            if (i >= 0) merged[i] = merged[i].copy(gain = (merged[i].gain + p.gain).coerceIn(-c.maxCutDb, c.maxBoostDb))
            else merged += p
        }
        return merged
    }

    companion object {
        /** A filter's gain must exceed this many σ of the measurement at its centre (ADR_011). */
        const val GATE_K = 2.0
        /** Uncertainty at which a point's fit weight halves. */
        const val U_REF_DB = 0.5

        /** Linear interpolation of [y] over increasing [x], clamped at the ends (numpy `interp`). */
        internal fun interp(x0: Double, x: DoubleArray, y: DoubleArray): Double {
            if (x.isEmpty()) return 0.0
            if (x0 <= x[0]) return y[0]
            if (x0 >= x[x.size - 1]) return y[y.size - 1]
            var j = java.util.Arrays.binarySearch(x, x0)
            if (j >= 0) return y[j]
            j = -j - 1
            val t = (x0 - x[j - 1]) / (x[j] - x[j - 1])
            return y[j - 1] + t * (y[j] - y[j - 1])
        }

        /** Hard guarantee: the summed correction never exceeds the boost cap anywhere. */
        fun enforceBoostCap(set: FilterSet, freqs: DoubleArray, c: FitConstraints): FilterSet {
            val fs = c.fs.toDouble()
            val dense = dev.ambience.acoustics.math.Signal.geomspace(max(c.fMin / 4, 10.0), min(c.fMax * 8, fs * 0.45), 2000)
            val grid = (dense.toList() + freqs.filter { it < fs * 0.45 }).distinct().sorted().toDoubleArray()
            var s = set
            repeat(20) {
                val peak = if (s.filters.isNotEmpty()) s.responseDb(grid, fs).max() else 0.0
                if (peak <= c.maxBoostDb) return s
                val scale = max(0.0, 1 - (peak - c.maxBoostDb) / peak - 1e-3)
                s = s.copy(filters = s.filters.map { if (it.gainDb > 0) it.copy(gainDb = round(it.gainDb * scale, 3)) else it })
            }
            return s
        }

        private fun round(v: Double, digits: Int): Double {
            val m = 10.0.pow(digits)
            return (v * m).roundToLong() / m
        }
    }
}
