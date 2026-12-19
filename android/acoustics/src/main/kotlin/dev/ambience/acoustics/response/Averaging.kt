package dev.ambience.acoustics.response

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.dsp.Grid
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.sqrt

/** Combines responses from several positions (extension point; Python `Averager`). */
interface Averager {
    val name: String
    fun combine(responses: List<FrequencyResponse>, weights: List<Double>? = null): FrequencyResponse
}

private fun stack(responses: List<FrequencyResponse>, weights: List<Double>?): Triple<DoubleArray, List<DoubleArray>, DoubleArray> {
    require(responses.isNotEmpty()) { "need at least one response" }
    val freqs = responses[0].freqs
    val mags = responses.map { r -> if (r.freqs.contentEquals(freqs)) r.db else r.interpolate(freqs).db }
    val w = weights?.toDoubleArray() ?: DoubleArray(responses.size) { 1.0 }
    require(w.size == responses.size && w.all { it >= 0 } && w.sum() > 0) { "invalid weights" }
    val total = w.sum()
    return Triple(freqs, mags, DoubleArray(w.size) { w[it] / total })
}

/** Energy average: what a listener moving through the area hears on average. */
object PowerAverage : Averager {
    override val name = "power"
    override fun combine(responses: List<FrequencyResponse>, weights: List<Double>?): FrequencyResponse {
        val (f, mags, w) = stack(responses, weights)
        return FrequencyResponse(f, DoubleArray(f.size) { i -> 10 * log10(mags.indices.sumOf { w[it] * 10.0.pow(mags[it][i] / 10) }) },
            mapOf("average" to name, "count" to responses.size.toString()))
    }
}

/** Mean of dB values: de-emphasises deep position-specific nulls. */
object DbAverage : Averager {
    override val name = "db"
    override fun combine(responses: List<FrequencyResponse>, weights: List<Double>?): FrequencyResponse {
        val (f, mags, w) = stack(responses, weights)
        return FrequencyResponse(f, DoubleArray(f.size) { i -> mags.indices.sumOf { w[it] * mags[it][i] } },
            mapOf("average" to name, "count" to responses.size.toString()))
    }
}

/** Population standard deviation across positions at each frequency (dB). */
fun spreadDb(responses: List<FrequencyResponse>): FrequencyResponse {
    val (f, mags, _) = stack(responses, null)
    return FrequencyResponse(f, DoubleArray(f.size) { i ->
        val m = mags.sumOf { it[i] } / mags.size
        sqrt(mags.sumOf { (it[i] - m) * (it[i] - m) } / mags.size)
    })
}

/** A microphone's deviation from flat, subtracted from measurements (USB mics, future phone models). */
class MicCalibration(val micId: String, val freqs: DoubleArray, val gainDb: DoubleArray) {
    init {
        require(freqs.size == gainDb.size && freqs.size >= 2) { "calibration needs >= 2 points" }
    }

    fun apply(r: FrequencyResponse): FrequencyResponse {
        val g = Grid.logInterp(r.freqs, freqs, gainDb)
        return r.withDb(DoubleArray(r.size) { r.db[it] - g[it] }, "calibration" to micId)
    }
}
