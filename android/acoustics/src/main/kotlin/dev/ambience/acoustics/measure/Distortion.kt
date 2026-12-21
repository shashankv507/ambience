package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.math.Signal
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.acoustics.response.Spectrum
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow

/** THD per fundamental frequency; NaN where not measurable. */
class HarmonicDistortion(val freqs: DoubleArray, val thdDb: DoubleArray, val floorDb: DoubleArray, val orders: List<Int>) {
    /** (median THD in %, noise-limited) over the region, or null where it is not measurable. */
    fun region(r: Region): Pair<Double, Boolean>? {
        val sel = freqs.indices.filter { freqs[it] >= r.fLo && freqs[it] < r.fHi && !thdDb[it].isNaN() }
        if (sel.isEmpty()) return null
        val thd = Signal.median(DoubleArray(sel.size) { thdDb[sel[it]] })
        val floor = DoubleArray(sel.size) { floorDb[sel[it]] }
        val limited = floor.none { it.isNaN() } && thd - Signal.median(floor) < HarmonicDistortions.LIMITED_MARGIN_DB
        return 100 * 10.0.pow(thd / 20) to limited
    }
}

/**
 * Harmonic distortion from the sweep's harmonic impulse responses (port of Python
 * `measurement.distortion`, PLAN_002 P5, review 2.3b). Plain sweeps only.
 */
object HarmonicDistortions {
    val ORDERS = listOf(2, 3, 4, 5)
    const val LEAD_S = 0.002
    const val GAP_FRACTION = 0.8
    const val MAX_WINDOW_S = 0.4
    const val TAPER = 0.25
    const val NOISE_AFTER_S = 1.0
    const val SMOOTHING = 6.0
    const val LIMITED_MARGIN_DB = 3.0

    private fun window(n: Int, fs: Int): DoubleArray {
        val w = DoubleArray(n) { 1.0 }
        val lead = min((LEAD_S * fs).toInt(), n / 4)
        for (i in 0 until lead) w[i] = 0.5 - 0.5 * cos(PI * i / lead)
        val tail = (TAPER * n).toInt()
        for (i in 0 until tail) w[n - tail + i] = 0.5 + 0.5 * cos(PI * i / tail)
        return w
    }

    private fun power(h: DoubleArray, start: Int, length: Int, fs: Int, freqs: DoubleArray): DoubleArray {
        val w = window(length, fs)
        val seg = DoubleArray(length) { h[Math.floorMod(start + it, h.size)] * w[it] }
        return Spectrum.magnitudeAt(seg, fs, freqs).let { db -> DoubleArray(db.size) { 10.0.pow(db[it] / 10) } }
    }

    private class Powers(val fund: Map<Int, DoubleArray>, val harm: Map<Int, DoubleArray>, val noise: Map<Int, DoubleArray>)

    private fun powers(sweep: LogSweep, recording: DoubleArray, peak: Int, freqs: DoubleArray, orders: List<Int>): Powers {
        val h = sweep.deconvolve(recording)
        val fs = sweep.fs
        val lead = (LEAD_S * fs).toInt()
        val noiseStart = peak + (NOISE_AFTER_S * fs).toInt()
        val fund = HashMap<Int, DoubleArray>(); val harm = HashMap<Int, DoubleArray>(); val noise = HashMap<Int, DoubleArray>()
        for (k in orders) {
            val gap = sweep.rate * (ln(k.toDouble()) - ln(k - 1.0))
            val length = (min(GAP_FRACTION * gap, MAX_WINDOW_S) * fs).toInt()
            val centre = peak - Math.rint(sweep.harmonicOffsetS(k) * fs).toInt()
            val kf = DoubleArray(freqs.size) { k * freqs[it] }
            fund[k] = power(h, peak - lead, length, fs, freqs)
            harm[k] = power(h, centre - lead, length, fs, kf)
            if (noiseStart + length <= recording.size) noise[k] = power(h, noiseStart, length, fs, kf)
        }
        return Powers(fund, harm, noise)
    }

    fun measure(sweep: LogSweep, recordings: List<DoubleArray>, peaks: List<Int>, freqs: DoubleArray,
                orders: List<Int> = ORDERS): HarmonicDistortion? {
        if (sweep.shaped || recordings.isEmpty()) return null
        val top = min(sweep.fEnd, 0.45 * sweep.fs)
        val used = orders.filter { it * sweep.fStart < top }
        val parts = recordings.indices.map { powers(sweep, recordings[it], peaks[it], freqs, used) }
        val sm = FractionalOctave(SMOOTHING, Mean.POWER)
        fun smoothed(p: DoubleArray): DoubleArray {
            val db = sm.apply(FrequencyResponse(freqs, DoubleArray(p.size) { 10 * log10(max(p[it], 1e-30)) })).db
            return DoubleArray(db.size) { 10.0.pow(db[it] / 10) }
        }
        fun mean(maps: List<DoubleArray>) = DoubleArray(freqs.size) { i -> maps.sumOf { it[i] } / maps.size }
        val thd = DoubleArray(freqs.size)
        val floor = DoubleArray(freqs.size)
        val haveFloor = parts.all { p -> used.all { it in p.noise } }
        for (k in used) {
            val fund = smoothed(mean(parts.map { it.fund.getValue(k) }))
            val harm = smoothed(mean(parts.map { it.harm.getValue(k) }))
            val nz = if (haveFloor) smoothed(mean(parts.map { it.noise.getValue(k) })) else null
            for (i in freqs.indices) {
                if (k * freqs[i] > top) continue
                thd[i] += harm[i] / fund[i]
                if (nz != null) floor[i] += nz[i] / fund[i]
            }
        }
        val thdDb = DoubleArray(freqs.size) { if (2 * freqs[it] <= top) 10 * log10(max(thd[it], 1e-30)) else Double.NaN }
        val floorDb = DoubleArray(freqs.size) { if (2 * freqs[it] <= top && haveFloor) 10 * log10(max(floor[it], 1e-30)) else Double.NaN }
        return HarmonicDistortion(freqs, thdDb, floorDb, used)
    }

    /** [regions] with their distortion figures filled in (unchanged where not measurable). */
    fun withDistortion(regions: List<RegionQuality>, d: HarmonicDistortion?): List<RegionQuality> {
        if (d == null) return regions
        return regions.map { rq ->
            val v = d.region(Region(rq.name, rq.fLo, rq.fHi, rq.fraction))
            if (v == null) rq else rq.copy(distortionPct = v.first, distortionLimited = v.second)
        }
    }
}
