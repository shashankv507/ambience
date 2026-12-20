package dev.ambience.acoustics.measure

import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.Signal
import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.pow
import kotlin.math.sqrt

/** Ambient noise profile on the analysis grid (port of Python `measurement.noise`, PLAN_002 P1). */
class NoiseProfile(
    val freqs: DoubleArray,
    /** One-sided PSD on the grid (full-scale²/Hz). */
    val psd: DoubleArray,
    val bandsHz: DoubleArray,
    val bandLevelDb: DoubleArray,
    /** Frame-level std per 1/3-octave band beyond what steady noise shows (dB); > [Noise.BURSTY_DB] = bursty. */
    val stationarityDb: DoubleArray,
    val durationS: Double,
    val fs: Int,
) {
    val psdDb: DoubleArray get() = DoubleArray(psd.size) { 10 * log10(max(psd[it], 1e-30)) }

    fun psdAt(f: DoubleArray): DoubleArray {
        val lx = DoubleArray(freqs.size) { ln(freqs[it]) }
        val ly = DoubleArray(psd.size) { ln(max(psd[it], 1e-30)) }
        return DoubleArray(f.size) { exp(Signal.interp(ln(f[it].coerceIn(freqs.first(), freqs.last())), lx, ly)) }
    }
}

object Noise {
    const val NPERSEG = 16384
    const val FRAME_S = 0.25
    const val BURSTY_DB = 3.0
    const val MIN_FRAMES = 4
    val THIRD_OCTAVE = DoubleArray(29) { 1000.0 * 2.0.pow((it - 15) / 3.0) }

    fun profile(noise: DoubleArray, fs: Int, freqs: DoubleArray, pointsPerOctave: Int = 48): NoiseProfile {
        require(noise.size >= fs / 4) { "noise recording too short (need >= 0.25 s)" }
        val mean = noise.average()
        val x = DoubleArray(noise.size) { noise[it] - mean }
        val (fw, pw) = Signal.welch(x, fs.toDouble(), min(NPERSEG, x.size))
        val (levels, stat) = bandStats(x, fs)
        return NoiseProfile(freqs, gridAverage(fw, pw, freqs, pointsPerOctave), THIRD_OCTAVE, levels, stat, x.size.toDouble() / fs, fs)
    }

    /** Mean over each grid point's ±1/(2·ppo)-octave cell; linear interpolation where a cell holds no bin. */
    fun gridAverage(fBins: DoubleArray, p: DoubleArray, freqs: DoubleArray, pointsPerOctave: Int): DoubleArray {
        val half = 2.0.pow(0.5 / pointsPerOctave)
        val c = DoubleArray(p.size + 1).also { for (i in p.indices) it[i + 1] = it[i] + p[i] }
        return DoubleArray(freqs.size) { i ->
            val lo = lowerBound(fBins, freqs[i] / half)
            val hi = upperBound(fBins, freqs[i] * half)
            if (hi > lo) (c[hi] - c[lo]) / (hi - lo) else Signal.interp(freqs[i], fBins, p)
        }
    }

    private fun lowerBound(a: DoubleArray, v: Double): Int { var l = 0; var h = a.size; while (l < h) { val m = (l + h) / 2; if (a[m] < v) l = m + 1 else h = m }; return l }
    private fun upperBound(a: DoubleArray, v: Double): Int { var l = 0; var h = a.size; while (l < h) { val m = (l + h) / 2; if (a[m] <= v) l = m + 1 else h = m }; return l }

    private fun bandStats(x: DoubleArray, fs: Int): Pair<DoubleArray, DoubleArray> {
        val n = (FRAME_S * fs).toInt()
        val frames = max(1, x.size / n)
        val win = DoubleArray(n) { 0.5 - 0.5 * cos(2 * PI * it / (n - 1)) } // numpy hanning (symmetric)
        val norm = 2.0 / (fs * win.sumOf { it * it })
        val df = fs.toDouble() / n
        val edge = 2.0.pow(1.0 / 6)
        val m = Array(frames) { i ->
            val segMean = (0 until n).sumOf { x[i * n + it] } / n
            val (re, im) = Fft.rfft(DoubleArray(n) { (x[i * n + it] - segMean) * win[it] }, n)
            DoubleArray(THIRD_OCTAVE.size) { b ->
                val fc = THIRD_OCTAVE[b]
                var s = 0.0
                for (k in re.indices) { val f = k * df; if (f >= fc / edge && f < fc * edge) s += (re[k] * re[k] + im[k] * im[k]) * norm }
                10 * log10(max(s * df, 1e-30))
            }
        }
        val bands = THIRD_OCTAVE.size
        val levels = DoubleArray(bands) { b -> 10 * log10(m.sumOf { 10.0.pow(it[b] / 10) } / frames) }
        val stat = DoubleArray(bands) { b ->
            if (frames < MIN_FRAMES) return@DoubleArray 0.0 // too few frames to judge: "unknown"
            val mu = m.sumOf { it[b] } / frames
            val std = sqrt(m.sumOf { (it[b] - mu) * (it[b] - mu) } / (frames - 1))
            val bw = THIRD_OCTAVE[b] * (edge - 1 / edge)
            val k = max(2.0, 2 * bw * FRAME_S * 2 / 3)
            val expected = 10 / ln(10.0) * sqrt(trigamma(k / 2))
            sqrt(max(std * std - expected * expected, 0.0))
        }
        return levels to stat
    }

    /** ψ'(x) for x > 0: recurrence up to x ≥ 6, then the asymptotic series (|error| < 1e-10). */
    fun trigamma(x0: Double): Double {
        var x = x0; var acc = 0.0
        while (x < 6) { acc += 1 / (x * x); x += 1 }
        val x2 = 1 / (x * x)
        return acc + 1 / x + x2 / 2 + (1.0 / 6 - x2 * (1.0 / 30 - x2 * (1.0 / 42 - x2 / 30))) * x2 / x
    }
}
