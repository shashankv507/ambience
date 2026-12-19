package dev.ambience.dsp

import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.asinh
import kotlin.math.cos
import kotlin.math.ln
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/**
 * Biquad designs (RBJ Audio EQ Cookbook) — mirror of `ambience_dsp.filters.biquad`.
 * A section is `[b0, b1, b2, 1, a1, a2]`, normalised by a0.
 */
object Biquad {
    private fun w0(fc: Double, fs: Double): Double {
        require(fs > 0) { "fs must be positive" }
        require(fc > 0 && fc < fs / 2) { "fc=$fc Hz must lie in (0, fs/2=${fs / 2} Hz)" }
        return 2 * PI * fc / fs
    }

    private fun row(b0: Double, b1: Double, b2: Double, a0: Double, a1: Double, a2: Double) =
        doubleArrayOf(b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0)

    fun peaking(fc: Double, gainDb: Double, q: Double, fs: Double): List<DoubleArray> {
        val w = w0(fc, fs)
        val a = 10.0.pow(gainDb / 40)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return listOf(row(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a))
    }

    fun lowShelf(fc: Double, gainDb: Double, q: Double, fs: Double): List<DoubleArray> {
        val w = w0(fc, fs)
        val a = 10.0.pow(gainDb / 40)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        val k = 2 * sqrt(a) * alpha
        return listOf(
            row(
                a * ((a + 1) - (a - 1) * c + k), 2 * a * ((a - 1) - (a + 1) * c), a * ((a + 1) - (a - 1) * c - k),
                (a + 1) + (a - 1) * c + k, -2 * ((a - 1) + (a + 1) * c), (a + 1) + (a - 1) * c - k,
            ),
        )
    }

    fun highShelf(fc: Double, gainDb: Double, q: Double, fs: Double): List<DoubleArray> {
        val w = w0(fc, fs)
        val a = 10.0.pow(gainDb / 40)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        val k = 2 * sqrt(a) * alpha
        return listOf(
            row(
                a * ((a + 1) + (a - 1) * c + k), -2 * a * ((a - 1) + (a + 1) * c), a * ((a + 1) + (a - 1) * c - k),
                (a + 1) - (a - 1) * c + k, 2 * ((a - 1) - (a + 1) * c), (a + 1) - (a - 1) * c - k,
            ),
        )
    }

    private fun pass2(fc: Double, q: Double, fs: Double, high: Boolean): DoubleArray {
        val w = w0(fc, fs)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        val (b0, b1) = if (high) ((1 + c) / 2) to -(1 + c) else ((1 - c) / 2) to (1 - c)
        return row(b0, b1, b0, 1 + alpha, -2 * c, 1 - alpha)
    }

    private fun pass1(fc: Double, fs: Double, high: Boolean): DoubleArray {
        w0(fc, fs)
        val k = tan(PI * fc / fs)
        val a1 = (k - 1) / (k + 1)
        return if (high) doubleArrayOf(1 / (1 + k), -1 / (1 + k), 0.0, 1.0, a1, 0.0)
        else doubleArrayOf(k / (1 + k), k / (1 + k), 0.0, 1.0, a1, 0.0)
    }

    /**
     * High/low-pass. Order 2 honours [q]; other orders are Butterworth, built as cascaded
     * bilinear sections with Butterworth Qs (same magnitude as scipy's `butter`).
     */
    fun butterworth(fc: Double, order: Int, fs: Double, high: Boolean, q: Double? = null): List<DoubleArray> {
        require(order in 1..8) { "order must be 1..8" }
        if (order == 2) return listOf(pass2(fc, q ?: (1 / sqrt(2.0)), fs, high))
        val sections = mutableListOf<DoubleArray>()
        for (k in 1..order / 2) {
            val theta = (2 * k - 1) * PI / (2 * order)
            sections += pass2(fc, 1 / (2 * cos(theta)), fs, high)
        }
        if (order % 2 == 1) sections += pass1(fc, fs, high)
        return sections
    }

    fun notch(fc: Double, q: Double, fs: Double): List<DoubleArray> {
        val w = w0(fc, fs)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return listOf(row(1.0, -2 * c, 1.0, 1 + alpha, -2 * c, 1 - alpha))
    }

    fun bandPass(fc: Double, q: Double, fs: Double): List<DoubleArray> {
        val w = w0(fc, fs)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return listOf(row(alpha, 0.0, -alpha, 1 + alpha, -2 * c, 1 - alpha))
    }

    fun allPass(fc: Double, q: Double, fs: Double): List<DoubleArray> {
        val w = w0(fc, fs)
        val alpha = sin(w) / (2 * q)
        val c = cos(w)
        return listOf(row(1 - alpha, -2 * c, 1 + alpha, 1 + alpha, -2 * c, 1 - alpha))
    }

    /** |H(f)|² of cascaded sections, evaluated exactly on the unit circle. */
    fun powerResponse(sections: List<DoubleArray>, freqs: DoubleArray, fs: Double): DoubleArray =
        DoubleArray(freqs.size) { i ->
            val w = 2 * PI * freqs[i] / fs
            val c1 = cos(w); val s1 = -sin(w)
            val c2 = cos(2 * w); val s2 = -sin(2 * w)
            var p = 1.0
            for (s in sections) {
                val nr = s[0] + s[1] * c1 + s[2] * c2
                val ni = s[1] * s1 + s[2] * s2
                val dr = s[3] + s[4] * c1 + s[5] * c2
                val di = s[4] * s1 + s[5] * s2
                p *= (nr * nr + ni * ni) / (dr * dr + di * di)
            }
            p
        }

    fun powerToDb(p: Double, floorDb: Double = -300.0): Double =
        max(10 * log10(max(p, 1e-30)), floorDb)

    fun octaveBandwidthToQ(bwOctaves: Double): Double {
        val t = 2.0.pow(bwOctaves)
        return sqrt(t) / (t - 1)
    }

    fun qToOctaveBandwidth(q: Double): Double = 2 / ln(2.0) * asinh(1 / (2 * q))

    internal fun approxEqual(a: Double, b: Double, tol: Double) = abs(a - b) <= tol
}
