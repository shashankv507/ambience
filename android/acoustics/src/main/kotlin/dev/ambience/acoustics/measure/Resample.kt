package dev.ambience.acoustics.measure

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.floor
import kotlin.math.sin

/**
 * Undo recorder clock drift by resampling (port of Python `measurement.resample`, PLAN_002 P5).
 * Periodic excitations need the recording to repeat every N samples exactly, so it is read on the
 * player's clock: out[n] = y(n·(1 + d)), by Blackman-windowed sinc interpolation.
 */
object Resample {
    const val HALF_WIDTH = 32

    fun stretch(y: DoubleArray, drift: Double, halfWidth: Int = HALF_WIDTH): DoubleArray {
        if (drift == 0.0) return y.copyOf()
        val k = 1.0 + drift
        val nOut = floor((y.size - 1) / k).toInt() + 1
        val out = DoubleArray(nOut)
        for (n in 0 until nOut) {
            val t = n * k
            val base = floor(t).toLong()
            val frac = t - base
            var acc = 0.0
            for (j in -halfWidth + 1..halfWidth) {
                val idx = base + j
                if (idx < 0 || idx >= y.size) continue
                acc += kernel(j - frac, halfWidth) * y[idx.toInt()]
            }
            out[n] = acc
        }
        return out
    }

    private fun kernel(x: Double, halfWidth: Int): Double {
        val u = (x / halfWidth).coerceIn(-1.0, 1.0)
        val window = 0.42 + 0.5 * cos(PI * u) + 0.08 * cos(2 * PI * u)
        val sinc = if (x == 0.0) 1.0 else sin(PI * x) / (PI * x)
        return sinc * window
    }
}
