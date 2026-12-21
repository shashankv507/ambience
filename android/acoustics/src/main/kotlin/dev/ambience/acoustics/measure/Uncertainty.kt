package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.TimeWindow
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.roundToInt
import kotlin.math.sqrt

/** Σw² and effective duration of the analysis window, per frequency. */
class WindowEnergy(val sumSq: DoubleArray, val tEffS: DoubleArray)

/** Per-frequency measurement uncertainty (port of Python `measurement.uncertainty`, ADR_010). */
object Uncertainty {
    val SIGMA_PER_R = 20 / ln(10.0) / sqrt(2.0)
    const val SIGMA_CAP_DB = 6.0
    /** Sweep-to-sweep variance is pooled over 1/3 octave: per point, 2 sweeps give a 1-dof estimate (ADR_013). */
    const val REPEAT_POOL = 3.0

    /** Mean of a variance over 1/[fraction] octave around each point (power-mean smoothing of its dB value). */
    fun pooledVariance(freqs: DoubleArray, variance: DoubleArray, fraction: Double = REPEAT_POOL): DoubleArray {
        val s = smooth(freqs, DoubleArray(variance.size) { 10 * log10(max(variance[it], 1e-12)) }, fraction)
        return DoubleArray(s.size) { 10.0.pow(s[it] / 10) }
    }

    fun windowEnergy(window: TimeWindow, ir: ImpulseResponse, freqs: DoubleArray): WindowEnergy {
        val nl = min((window.leftS * ir.fs).roundToInt(), ir.peakIndex)
        val nr = min((window.rightS * ir.fs).roundToInt(), ir.samples.size - ir.peakIndex)
        val tr = (nr * window.taper).toInt()
        var s1 = 0.0; var s2 = 0.0
        for (i in 0 until nl + nr) {
            var w = 1.0
            if (i < nl) w = 0.5 - 0.5 * cos(PI * i / nl)
            if (i >= nl + nr - tr) w = 0.5 + 0.5 * cos(PI * (i - (nl + nr - tr)) / tr)
            s1 += w; s2 += w * w
        }
        val t = s1 * s1 / s2 / ir.fs
        return WindowEnergy(DoubleArray(freqs.size) { s2 }, DoubleArray(freqs.size) { t })
    }

    /** Expected magnitude (dB) of the noise in a single-sweep response: fs/2 · S(f) · |G(f)|² · Σw². */
    fun noiseFloorDb(noise: NoiseProfile, sweep: LogSweep, recordingLength: Int, energy: WindowEnergy, freqs: DoubleArray): DoubleArray {
        val s = noise.psdAt(freqs)
        val g = sweep.noiseGain(freqs, recordingLength)
        return DoubleArray(freqs.size) { 10 * log10(max(sweep.fs / 2.0 * s[it] * g[it] * energy.sumSq[it], 1e-30)) }
    }

    private fun smooth(freqs: DoubleArray, db: DoubleArray, fraction: Double) = FractionalOctave(fraction).apply(FrequencyResponse(freqs, db)).db

    fun cells(freqs: DoubleArray, tEffS: DoubleArray, fraction: Double): DoubleArray {
        val half = 2.0.pow(0.5 / fraction)
        val ppo = 1.0 / log2(freqs[1] / freqs[0])
        return DoubleArray(freqs.size) { max(1.0, min(ppo / fraction, freqs[it] * (half - 1 / half) * tEffS[it])) }
    }

    fun uncertaintyDb(freqs: DoubleArray, responseDb: DoubleArray, floorDb: DoubleArray, tEffS: DoubleArray, fraction: Double,
                      nAvg: Int = 1, sweepsDb: List<DoubleArray>? = null): DoubleArray {
        val rs = smooth(freqs, responseDb, fraction); val fl = smooth(freqs, floorDb, fraction)
        val k = cells(freqs, tEffS, fraction)
        val u1 = DoubleArray(freqs.size) { min(SIGMA_PER_R * 10.0.pow(-(rs[it] - fl[it]) / 20), SIGMA_CAP_DB) / sqrt(k[it]) }
        val rep2 = if (sweepsDb != null && sweepsDb.size > 1) {
            val r = repeatStdDb(freqs, sweepsDb, fraction)
            pooledVariance(freqs, DoubleArray(r.size) { r[it] * r[it] })
        } else null
        return DoubleArray(freqs.size) {
            val sys2 = if (rep2 == null) 0.0 else max(rep2[it] - u1[it] * u1[it], 0.0)
            sqrt((u1[it] * u1[it] + sys2) / max(nAvg, 1))
        }
    }

    fun repeatStdDb(freqs: DoubleArray, sweepsDb: List<DoubleArray>, fraction: Double): DoubleArray {
        val m = sweepsDb.map { smooth(freqs, it, fraction) }
        val n = m.size
        val mean = DoubleArray(freqs.size) { j -> m.sumOf { it[j] } / n }
        val aligned = m.map { row -> val med = median(DoubleArray(row.size) { row[it] - mean[it] }); DoubleArray(row.size) { row[it] - med } }
        return DoubleArray(freqs.size) { j ->
            val mu = aligned.sumOf { it[j] } / n
            sqrt(aligned.sumOf { (it[j] - mu) * (it[j] - mu) } / (n - 1))
        }
    }

    fun regionQuality(freqs: DoubleArray, responseDb: DoubleArray, floorDb: DoubleArray, tEffS: DoubleArray, nAvg: Int = 1,
                      sweepsDb: List<DoubleArray>? = null, regions: List<Region> = Regions.DEFAULT): List<RegionQuality> =
        regions.mapNotNull { r ->
            val idx = freqs.indices.filter { freqs[it] >= r.fLo && freqs[it] < r.fHi }
            if (idx.isEmpty()) return@mapNotNull null
            val rs = smooth(freqs, responseDb, r.fraction); val fl = smooth(freqs, floorDb, r.fraction)
            val u = uncertaintyDb(freqs, responseDb, floorDb, tEffS, r.fraction, nAvg, sweepsDb)
            val rep = if (sweepsDb != null && sweepsDb.size > 1) {
                val s = repeatStdDb(freqs, sweepsDb, r.fraction); sqrt(idx.sumOf { s[it] * s[it] } / idx.size)
            } else null
            // Medians: a region edge below the speaker's range (capped σ) would dominate an RMS.
            RegionQuality(r.name, r.fLo, r.fHi, r.fraction, median(DoubleArray(idx.size) { rs[idx[it]] - fl[idx[it]] }),
                median(DoubleArray(idx.size) { u[idx[it]] }), rep)
        }

    /** Stitches a per-frequency quantity evaluated at each region's own resolution (Python `regional`). */
    fun regional(freqs: DoubleArray, regions: List<Region> = Regions.DEFAULT, atFraction: (Double) -> DoubleArray): DoubleArray {
        val out = DoubleArray(freqs.size) { Double.NaN }
        val cache = HashMap<Double, DoubleArray>()
        val at = { fr: Double -> cache.getOrPut(fr) { atFraction(fr) } }
        for (r in regions) for (i in freqs.indices) if (freqs[i] >= r.fLo && freqs[i] < r.fHi) out[i] = at(r.fraction)[i]
        val first = regions.first(); val last = regions.last()
        for (i in freqs.indices) {
            if (freqs[i] < first.fLo) out[i] = at(first.fraction)[i]
            if (freqs[i] >= last.fHi) out[i] = at(last.fraction)[i]
        }
        return out
    }

    internal fun median(x: DoubleArray): Double {
        val s = x.sorted(); val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }
}
