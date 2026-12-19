package dev.ambience.acoustics.response

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.Signal
import kotlin.math.PI
import kotlin.math.ceil
import kotlin.math.cos
import kotlin.math.hypot
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.min
import kotlin.math.roundToInt

/** IR → magnitude at given frequencies (extension point; Python `Window`). */
interface Window {
    val name: String
    fun magnitudeDb(ir: ImpulseResponse, freqs: DoubleArray): DoubleArray
}

/**
 * Fixed asymmetric window around the peak. Long windows (>= 300 ms) keep the room's
 * modal behaviour, which is what low-frequency correction needs.
 */
data class TimeWindow(val leftS: Double = 0.005, val rightS: Double = 0.5, val taper: Double = 0.25) : Window {
    override val name = "time"

    override fun magnitudeDb(ir: ImpulseResponse, freqs: DoubleArray): DoubleArray {
        val nl = min((leftS * ir.fs).roundToInt(), ir.peakIndex)
        val nr = min((rightS * ir.fs).roundToInt(), ir.samples.size - ir.peakIndex)
        val tl = nl; val tr = (nr * taper).toInt()
        val seg = DoubleArray(nl + nr) { i ->
            var w = 1.0
            if (i < tl) w = 0.5 - 0.5 * cos(PI * i / tl)
            if (i >= nl + nr - tr) w = 0.5 + 0.5 * cos(PI * (i - (nl + nr - tr)) / tr)
            ir.samples[ir.peakIndex - nl + i] * w
        }
        return Spectrum.magnitudeAt(seg, ir.fs, freqs)
    }
}

object Spectrum {
    /**
     * Zero-padded FFT linearly interpolated (complex) to arbitrary [freqs]. Padding
     * to [minResolutionHz] keeps interpolation accurate on dense bass grids.
     * Magnitude only, so the time reference of the Python version is not needed.
     */
    fun magnitudeAt(samples: DoubleArray, fs: Int, freqs: DoubleArray, minResolutionHz: Double = 0.25): DoubleArray {
        val n = Fft.nextFastLen(max(samples.size, ceil(fs / minResolutionHz).toInt()))
        val (re, im) = Fft.rfft(samples, n)
        val bins = DoubleArray(re.size) { it * fs.toDouble() / n }
        return DoubleArray(freqs.size) { i ->
            val r = Signal.interp(freqs[i], bins, re)
            val m = Signal.interp(freqs[i], bins, im)
            20 * log10(max(hypot(r, m), 1e-12))
        }
    }

    fun irToResponse(ir: ImpulseResponse, freqs: DoubleArray, window: Window = TimeWindow()) =
        FrequencyResponse(freqs, window.magnitudeDb(ir, freqs), mapOf("window" to window.name, "fs" to ir.fs.toString()))
}
