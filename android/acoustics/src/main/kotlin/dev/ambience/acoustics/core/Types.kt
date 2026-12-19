package dev.ambience.acoustics.core

import dev.ambience.acoustics.math.Signal
import dev.ambience.dsp.Grid
import kotlin.math.log10
import kotlin.math.pow

/** Magnitude (dB) at strictly increasing frequencies (Python `FrequencyResponse`, phase omitted). */
class FrequencyResponse(val freqs: DoubleArray, val db: DoubleArray, val meta: Map<String, String> = emptyMap()) {
    init {
        require(freqs.size == db.size && freqs.isNotEmpty()) { "freqs and db must match and be non-empty" }
        require(freqs[0] > 0 && (1 until freqs.size).all { freqs[it] > freqs[it - 1] }) { "freqs must increase" }
        require(db.all { it.isFinite() }) { "magnitude must be finite" }
    }

    val size get() = freqs.size

    fun withDb(db: DoubleArray, vararg meta: Pair<String, String>) = FrequencyResponse(freqs, db, this.meta + meta)

    fun interpolate(to: DoubleArray): FrequencyResponse = FrequencyResponse(to, Grid.logInterp(to, freqs, db), meta)

    fun mask(lo: Double, hi: Double) = BooleanArray(size) { freqs[it] >= lo && freqs[it] <= hi }

    fun bandLevel(lo: Double, hi: Double, stat: String = "median"): Double {
        val v = db.filterIndexed { i, _ -> freqs[i] >= lo && freqs[i] <= hi }.toDoubleArray()
        require(v.isNotEmpty()) { "no points in band $lo-$hi Hz" }
        return when (stat) {
            "median" -> Signal.median(v)
            "mean" -> v.average()
            "power" -> 10 * log10(v.map { 10.0.pow(it / 10) }.average())
            else -> throw IllegalArgumentException("unknown stat $stat")
        }
    }
}

/**
 * A measured impulse response. [peakIndex] locates the main arrival; [delayS] is the
 * playback latency (e.g. Bluetooth) recovered during extraction.
 */
class ImpulseResponse(
    val samples: DoubleArray,
    val fs: Int,
    val peakIndex: Int = 0,
    val delayS: Double? = null,
    val sourcePeakIndex: Int? = null,
) {
    init {
        require(samples.isNotEmpty() && fs > 0 && peakIndex in samples.indices) { "invalid impulse response" }
    }
}
