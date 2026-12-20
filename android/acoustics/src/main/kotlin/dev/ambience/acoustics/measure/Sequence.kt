package dev.ambience.acoustics.measure

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.min
import kotlin.math.sqrt

/**
 * Repeated sweeps in one continuous playback (port of Python `SweepSequence`, review item 2.3).
 * A short warm-up sweep absorbs Bluetooth start-up (extra latency, sink level ramp). The measured
 * sweeps then share one stream, so their impulse responses line up and average coherently.
 */
@Serializable
data class SweepSequence(
    val sweep: LogSweep = LogSweep(),
    val repeats: Int = 2,
    @SerialName("warmup_s") val warmupS: Double = 1.5,
) {
    init { require(repeats >= 1 && warmupS >= 0) { "need repeats >= 1 and warmup_s >= 0" } }

    /** Trailing silence outlasts Bluetooth latency plus room decay, so the warm-up stays out of the first slot. */
    val warmup: LogSweep?
        get() = if (warmupS == 0.0) null else sweep.copy(durationS = warmupS, preSilenceS = 0.2,
            postSilenceS = WARMUP_POST_S, fadeInS = min(sweep.fadeInS, warmupS / 4))

    val fs: Int get() = sweep.fs

    fun signal(): DoubleArray {
        val parts = listOfNotNull(warmup?.signal()) + List(repeats) { sweep.signal() }
        return parts.reduce { a, b -> a + b }
    }

    /** One slice per measured sweep: its slot plus the next slot's leading silence (late arrivals keep their tail). */
    /** [drift]: slice on the recorder's stretched time axis (ADR_012) so the arrivals coincide. */
    fun segments(recording: DoubleArray, drift: Double = 0.0): List<DoubleArray> {
        val start = warmup?.signal()?.size ?: 0
        val slot = sweep.signal().size
        val extra = (sweep.preSilenceS * fs).toInt()
        val k = 1 + drift
        // Math.rint: half to even, as Python's round().
        val at = { x: Int -> if (drift == 0.0) x else Math.rint(x * k).toInt() }
        return List(repeats) { i ->
            val a = min(at(start + i * slot), recording.size)
            recording.copyOfRange(a, min(at(start + (i + 1) * slot + extra), recording.size))
        }
    }

    companion object {
        const val WARMUP_POST_S = 1.5

        /** Sample-by-sample mean of IRs whose arrivals coincide; null when they don't (average magnitudes instead). */
        fun coherentAverage(irs: List<ImpulseResponse>, maxMisalign: Int = 1): ImpulseResponse? {
            require(irs.isNotEmpty()) { "no impulse responses" }
            val peaks = irs.map { it.sourcePeakIndex ?: it.peakIndex }
            if (peaks.max() - peaks.min() > maxMisalign || irs.map { it.peakIndex }.toSet().size != 1) return null
            val n = irs.minOf { it.samples.size }
            val mean = DoubleArray(n) { i -> irs.sumOf { it.samples[i] } / irs.size }
            val delays = irs.mapNotNull { it.delayS }
            return ImpulseResponse(mean, irs[0].fs, irs[0].peakIndex, if (delays.isEmpty()) null else delays.average(),
                irs[0].sourcePeakIndex)
        }

        /** RMS deviation of each (smoothed) response from the mean, each median-offset first (dB). */
        fun repeatSpreadDb(responses: List<FrequencyResponse>, band: Pair<Double, Double> = 40.0 to 10000.0): Double {
            val f = responses[0].freqs
            val idx = f.indices.filter { f[it] >= band.first && f[it] <= band.second }
            val m = responses.map { r -> val d = r.interpolate(f).db; DoubleArray(idx.size) { d[idx[it]] } }
            val mean = DoubleArray(idx.size) { j -> m.sumOf { it[j] } / m.size }
            var sum = 0.0
            for (row in m) {
                val d = DoubleArray(idx.size) { row[it] - mean[it] }
                val med = median(d)
                for (v in d) sum += (v - med) * (v - med)
            }
            return sqrt(sum / (m.size * idx.size))
        }

        private fun median(x: DoubleArray): Double {
            val s = x.sorted(); val n = s.size
            return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
        }
    }
}
