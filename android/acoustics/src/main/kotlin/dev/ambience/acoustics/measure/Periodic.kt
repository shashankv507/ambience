package dev.ambience.acoustics.measure

import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.Signal
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.log2
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/**
 * Periodic pink noise or log multitone (port of Python `measurement.periodic`, PLAN_002 P5). One period
 * of N samples is built on exact FFT bins and played [periods] times; the first [discard] and the last
 * are not analysed. Phases come from splitmix64, so both platforms generate the identical signal.
 */
@Serializable
data class PeriodicExcitation(
    val kind: String = "pink",
    @SerialName("period_n") val periodN: Int = 65536,
    val periods: Int = 7,
    val discard: Int = 2,
    @SerialName("f_start") val fStart: Double = 20.0,
    @SerialName("f_end") val fEnd: Double = 20000.0,
    val fs: Int = 48000,
    @SerialName("level_dbfs") val levelDbfs: Double = -6.0,
    @SerialName("tones_per_octave") val tonesPerOctave: Double = 48.0,
    val seed: Long = 1,
    @SerialName("pre_silence_s") val preSilenceS: Double = 0.5,
    @SerialName("post_silence_s") val postSilenceS: Double = 0.5,
    val name: String = "periodic",
) {
    init {
        require(kind in KINDS) { "kind must be one of $KINDS" }
        require(fStart > 0 && fStart < fEnd && fEnd < fs / 2.0) { "need 0 < f_start < f_end < fs/2" }
        require(periodN >= 1024 && periodN % 2 == 0) { "period_n must be even and >= 1024" }
        require(discard >= 1 && periods - discard - 1 >= 2) { "need discard >= 1 and at least 2 analysed periods" }
        require(levelDbfs <= 0) { "level must be <= 0 dBFS" }
    }

    val df: Double get() = fs.toDouble() / periodN
    val analysed: IntRange get() = discard until periods - 1

    fun edgeWeight(f: Double): Double {
        val inside = if (f >= fStart && f <= fEnd) 1.0 else 0.0
        if (kind == "multitone") return inside
        val lf = log2(max(f, 1e-9))
        val below = ((log2(fStart) - lf) / EDGE_OCT).coerceIn(0.0, 1.0)
        val above = ((lf - log2(fEnd)) / EDGE_OCT).coerceIn(0.0, 1.0)
        val w = 0.5 + 0.5 * cos(PI * max(below, above))
        return if (f < 0.95 * fs / 2) w else 0.0
    }

    fun bins(): IntArray {
        if (kind == "pink") return (1..periodN / 2).filter { edgeWeight(it * df) > 0 }.toIntArray()
        val n = max(Math.rint(tonesPerOctave * log2(fEnd / fStart)).toInt(), 2)
        val target = Signal.geomspace(fStart, fEnd, n)
        val out = sortedSetOf<Int>()
        for (t in target) {
            val odd = 2 * floor(t / df / 2) + 1
            if (odd * df >= fStart && odd * df <= fEnd) out.add(odd.toInt())
        }
        return out.toIntArray()
    }

    /** Complex rfft of one period (N/2 + 1 bins), peak-normalised. */
    fun spectrum(): Pair<DoubleArray, DoubleArray> {
        val b = bins()
        val phase = uniform(seed, b.size)
        val re = DoubleArray(periodN / 2 + 1)
        val im = DoubleArray(periodN / 2 + 1)
        for (i in b.indices) {
            val f = b[i] * df
            val amp = (if (kind == "pink") 1 / sqrt(f) else 1.0) * edgeWeight(f)
            re[b[i]] = amp * cos(2 * PI * phase[i])
            im[b[i]] = amp * sin(2 * PI * phase[i])
        }
        val x = Fft.irfft(re, im, periodN)
        val scale = 10.0.pow(levelDbfs / 20) / x.maxOf { abs(it) }
        for (k in re.indices) { re[k] *= scale; im[k] *= scale }
        return re to im
    }

    fun period(): DoubleArray { val (re, im) = spectrum(); return Fft.irfft(re, im, periodN) }

    fun signal(): DoubleArray {
        val p = period()
        val pre = Math.rint(preSilenceS * fs).toInt()
        val post = Math.rint(postSilenceS * fs).toInt()
        val body = periods * periodN
        val nf = (FADE_S * fs).toInt()
        return DoubleArray(pre + body + post) { i ->
            val j = i - pre
            if (j < 0 || j >= body) 0.0 else {
                var v = p[j % periodN]
                if (j < nf) v *= 0.5 - 0.5 * cos(PI * j / nf)
                val fromEnd = body - 1 - j
                if (fromEnd < nf) v *= 0.5 - 0.5 * cos(PI * fromEnd / nf)
                v
            }
        }
    }

    fun blockStart(i: Int) = Math.rint(preSilenceS * fs).toInt() + i * periodN

    companion object {
        val KINDS = listOf("pink", "multitone")
        const val EDGE_OCT = 0.5
        const val FADE_S = 0.05

        /** n uniform numbers in [0, 1) from splitmix64. */
        fun uniform(seed: Long, n: Int): DoubleArray {
            var s = seed.toULong()
            return DoubleArray(n) {
                s += 0x9E3779B97F4A7C15uL
                var z = s
                z = (z xor (z shr 30)) * 0xBF58476D1CE4E5B9uL
                z = (z xor (z shr 27)) * 0x94D049BB133111EBuL
                z = z xor (z shr 31)
                (z shr 11).toDouble() * 2.0.pow(-53)
            }
        }
    }
}
