package dev.ambience.acoustics.math

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.exp
import kotlin.math.hypot
import kotlin.math.sin
import kotlin.math.sqrt
import kotlin.math.tan

/** numpy/scipy equivalents used by the measurement pipeline. */
object Signal {

    /** `np.interp`: piecewise-linear, edges held. [xp] must be increasing. */
    fun interp(x: Double, xp: DoubleArray, fp: DoubleArray): Double {
        if (x <= xp[0]) return fp[0]
        if (x >= xp[xp.size - 1]) return fp[fp.size - 1]
        var lo = 0; var hi = xp.size - 1
        while (hi - lo > 1) { val mid = (lo + hi) ushr 1; if (xp[mid] <= x) lo = mid else hi = mid }
        val t = (x - xp[lo]) / (xp[hi] - xp[lo])
        return fp[lo] + t * (fp[hi] - fp[lo])
    }

    fun interp(x: DoubleArray, xp: DoubleArray, fp: DoubleArray) = DoubleArray(x.size) { interp(x[it], xp, fp) }

    fun median(values: DoubleArray): Double {
        require(values.isNotEmpty()) { "median of empty array" }
        val s = values.sortedArray()
        val n = s.size
        return if (n % 2 == 1) s[n / 2] else (s[n / 2 - 1] + s[n / 2]) / 2
    }

    fun geomspace(a: Double, b: Double, n: Int): DoubleArray {
        val la = kotlin.math.ln(a); val lb = kotlin.math.ln(b)
        return DoubleArray(n) { i -> if (i == 0) a else if (i == n - 1) b else exp(la + (lb - la) * i / (n - 1)) }
    }

    /** Slope and intercept of the least-squares line (`np.polyfit(x, y, 1)`). */
    fun polyfit1(x: DoubleArray, y: DoubleArray): Pair<Double, Double> {
        val mx = x.average(); val my = y.average()
        var sxy = 0.0; var sxx = 0.0
        for (i in x.indices) { sxy += (x[i] - mx) * (y[i] - my); sxx += (x[i] - mx) * (x[i] - mx) }
        val slope = sxy / sxx
        return slope to (my - slope * mx)
    }

    // -- IIR filtering (sections are [b0, b1, b2, a0, a1, a2]) ------------------

    /** Transposed direct form II, optional per-section initial state [zi] (n×2). */
    fun sosfilt(sos: List<DoubleArray>, x: DoubleArray, zi: Array<DoubleArray>? = null): DoubleArray {
        val y = x.copyOf()
        sos.forEachIndexed { s, c ->
            val b0 = c[0] / c[3]; val b1 = c[1] / c[3]; val b2 = c[2] / c[3]; val a1 = c[4] / c[3]; val a2 = c[5] / c[3]
            var z0 = zi?.get(s)?.get(0) ?: 0.0
            var z1 = zi?.get(s)?.get(1) ?: 0.0
            for (i in y.indices) {
                val xi = y[i]
                val yi = b0 * xi + z0
                z0 = b1 * xi - a1 * yi + z1
                z1 = b2 * xi - a2 * yi
                y[i] = yi
            }
        }
        return y
    }

    /** scipy `sosfilt_zi`: steady-state initial conditions for a unit step. */
    fun sosfiltZi(sos: List<DoubleArray>): Array<DoubleArray> {
        var scale = 1.0
        return Array(sos.size) { s ->
            val c = sos[s]
            val b0 = c[0] / c[3]; val b1 = c[1] / c[3]; val b2 = c[2] / c[3]; val a1 = c[4] / c[3]; val a2 = c[5] / c[3]
            val bb0 = b1 - a1 * b0; val bb1 = b2 - a2 * b0
            val det = 1 + a1 + a2
            val zi = doubleArrayOf(scale * (bb0 + bb1) / det, scale * ((1 + a1) * bb1 - a2 * bb0) / det)
            scale *= (b0 + b1 + b2) / (1 + a1 + a2)
            zi
        }
    }

    /** scipy `sosfiltfilt` (odd extension padding, steady-state initial conditions). */
    fun sosfiltfilt(sos: List<DoubleArray>, x: DoubleArray): DoubleArray {
        var ntaps = 2 * sos.size + 1
        ntaps -= minOf(sos.count { it[2] == 0.0 }, sos.count { it[5] == 0.0 })
        val edge = 3 * ntaps
        require(x.size > edge) { "signal too short for filtfilt" }
        val n = x.size
        val ext = DoubleArray(n + 2 * edge)
        for (i in 0 until edge) ext[i] = 2 * x[0] - x[edge - i]
        x.copyInto(ext, edge)
        for (i in 0 until edge) ext[edge + n + i] = 2 * x[n - 1] - x[n - 2 - i]
        val zi = sosfiltZi(sos)
        var y = sosfilt(sos, ext, Array(zi.size) { s -> DoubleArray(2) { zi[s][it] * ext[0] } })
        y.reverse()
        y = sosfilt(sos, y, Array(zi.size) { s -> DoubleArray(2) { zi[s][it] * y[0] } })
        y.reverse()
        return y.copyOfRange(edge, edge + n)
    }

    /**
     * scipy `butter(order, [lo, hi], 'bandpass', fs, output='sos')`: analog Butterworth
     * prototype → band-pass → bilinear. Each section holds one conjugate pole pair and
     * zeros at z = ±1; the overall gain goes in the first section.
     */
    fun butterBandpass(order: Int, lo: Double, hi: Double, fs: Double): List<DoubleArray> {
        val w0 = 4 * tan(PI * (2 * lo / fs) / 2)
        val w1 = 4 * tan(PI * (2 * hi / fs) / 2)
        val bw = w1 - w0
        val wo = sqrt(w0 * w1)
        val poles = mutableListOf<Complex>()
        for (m in (-order + 1) until order step 2) {
            val p = Complex(-cos(PI * m / (2 * order)), -sin(PI * m / (2 * order))) * (bw / 2)
            val root = (p * p - Complex(wo * wo, 0.0)).sqrt()
            poles += p + root; poles += p - root
        }
        // bilinear (fs2 = 4): zeros at 0 → +1, `order` extra zeros at -1
        var gainNum = Complex(1.0, 0.0); var gainDen = Complex(1.0, 0.0)
        val zPoles = poles.map { p ->
            gainDen *= Complex(4.0, 0.0) - p
            (Complex(4.0, 0.0) + p) / (Complex(4.0, 0.0) - p)
        }
        repeat(order) { gainNum *= Complex(4.0, 0.0) }
        val k = Math.pow(bw, order.toDouble()) * (gainNum / gainDen).re
        val upper = zPoles.filter { it.im > 0 }.sortedBy { it.abs() }
        require(upper.size == order) { "band too wide for paired sections" }
        return upper.mapIndexed { i, p ->
            val g = if (i == 0) k else 1.0
            doubleArrayOf(g, 0.0, -g, 1.0, -2 * p.re, p.abs() * p.abs())
        }
    }

    /**
     * Welch PSD (Hann, 50% overlap, constant detrend, one-sided density) — only
     * ratios of band sums are used, so the absolute scale is not significant.
     */
    fun welch(x: DoubleArray, fs: Double, nperseg: Int): Pair<DoubleArray, DoubleArray> {
        val win = DoubleArray(nperseg) { 0.5 - 0.5 * cos(2 * PI * it / nperseg) }
        val noverlap = nperseg / 2
        val step = nperseg - noverlap
        val segments = (x.size - noverlap) / step
        val bins = nperseg / 2 + 1
        val psd = DoubleArray(bins)
        val scale = 1.0 / (fs * win.sumOf { it * it })
        for (s in 0 until segments) {
            val off = s * step
            var mean = 0.0
            for (i in 0 until nperseg) mean += x[off + i]
            mean /= nperseg
            val seg = DoubleArray(nperseg) { (x[off + it] - mean) * win[it] }
            val (re, im) = Fft.rfft(seg, nperseg)
            for (k in 0 until bins) {
                var p = (re[k] * re[k] + im[k] * im[k]) * scale
                if (k != 0 && !(nperseg % 2 == 0 && k == bins - 1)) p *= 2
                psd[k] += p / segments
            }
        }
        return DoubleArray(bins) { it * fs / nperseg } to psd
    }
}

/** Minimal complex number for filter design. */
data class Complex(val re: Double, val im: Double) {
    operator fun plus(o: Complex) = Complex(re + o.re, im + o.im)
    operator fun minus(o: Complex) = Complex(re - o.re, im - o.im)
    operator fun times(o: Complex) = Complex(re * o.re - im * o.im, re * o.im + im * o.re)
    operator fun times(s: Double) = Complex(re * s, im * s)
    operator fun div(o: Complex): Complex {
        val d = o.re * o.re + o.im * o.im
        return Complex((re * o.re + im * o.im) / d, (im * o.re - re * o.im) / d)
    }
    fun abs() = hypot(re, im)

    /** Principal square root (numpy `sqrt` on complex). */
    fun sqrt(): Complex {
        val r = abs()
        val a = sqrt((r + re) / 2)
        val b = sqrt((r - re) / 2)
        return Complex(a, if (im < 0) -b else b)
    }
}
