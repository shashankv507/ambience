package dev.ambience.acoustics.math

import kotlin.math.PI
import kotlin.math.cos
import kotlin.math.sin

/**
 * FFT for any length: mixed radix 2/3/5 (the sizes scipy's `next_fast_len` picks,
 * so Kotlin transforms match the Python reference bin-for-bin), with a Bluestein
 * fallback for lengths with larger prime factors.
 */
object Fft {

    /** Smallest 2·3·5-smooth integer >= [target] (scipy `next_fast_len(real=True)`). */
    fun nextFastLen(target: Int): Int {
        if (target <= 6) return maxOf(target, 1)
        var best = Int.MAX_VALUE
        var p5 = 1L
        while (p5 < best) {
            var p35 = p5
            while (p35 < best) {
                var n = p35
                while (n < target) n *= 2
                if (n < best) best = n.toInt()
                p35 *= 3
            }
            p5 *= 5
        }
        return best
    }

    /** In-place complex transform. [inverse] uses e^{+i} and does not scale. */
    fun transform(re: DoubleArray, im: DoubleArray, inverse: Boolean = false) {
        val n = re.size
        require(im.size == n) { "re/im size mismatch" }
        if (n <= 1) return
        if (isSmooth(n)) mixedRadix(re, im, inverse) else bluestein(re, im, inverse)
    }

    /** One-sided spectrum of real [x] zero-padded/truncated to [n]: n/2+1 bins. */
    fun rfft(x: DoubleArray, n: Int): Pair<DoubleArray, DoubleArray> {
        val re = DoubleArray(n) { if (it < x.size) x[it] else 0.0 }
        val im = DoubleArray(n)
        transform(re, im)
        val m = n / 2 + 1
        return re.copyOf(m) to im.copyOf(m)
    }

    /** Inverse of [rfft] (numpy semantics: imaginary parts of DC/Nyquist are ignored). */
    fun irfft(specRe: DoubleArray, specIm: DoubleArray, n: Int): DoubleArray {
        val re = DoubleArray(n)
        val im = DoubleArray(n)
        val m = n / 2 + 1
        for (k in 0 until minOf(m, specRe.size)) {
            re[k] = specRe[k]; im[k] = specIm[k]
            if (k in 1 until n - k) { re[n - k] = specRe[k]; im[n - k] = -specIm[k] }
        }
        im[0] = 0.0
        if (n % 2 == 0) im[n / 2] = 0.0
        transform(re, im, inverse = true)
        return DoubleArray(n) { re[it] / n }
    }

    private fun isSmooth(n: Int): Boolean {
        var m = n
        for (p in intArrayOf(2, 3, 5)) while (m % p == 0) m /= p
        return m == 1
    }

    private fun mixedRadix(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        val sign = if (inverse) 1.0 else -1.0
        val wr = DoubleArray(n) { cos(2 * PI * it / n) }
        val wi = DoubleArray(n) { sign * sin(2 * PI * it / n) }
        val outRe = DoubleArray(n)
        val outIm = DoubleArray(n)
        recurse(n, re, im, 0, 1, outRe, outIm, 0, wr, wi, 1)
        outRe.copyInto(re); outIm.copyInto(im)
    }

    /** Decimation in time; sub-transform r of size m lands in out[outOff + r·m ...]. */
    private fun recurse(
        n: Int, xr: DoubleArray, xi: DoubleArray, xOff: Int, stride: Int,
        yr: DoubleArray, yi: DoubleArray, yOff: Int, wr: DoubleArray, wi: DoubleArray, wStep: Int,
    ) {
        if (n == 1) { yr[yOff] = xr[xOff]; yi[yOff] = xi[xOff]; return }
        val p = when { n % 2 == 0 -> 2; n % 3 == 0 -> 3; else -> 5 }
        val m = n / p
        for (r in 0 until p) recurse(m, xr, xi, xOff + r * stride, stride * p, yr, yi, yOff + r * m, wr, wi, wStep * p)
        val total = wr.size
        val tr = DoubleArray(p); val ti = DoubleArray(p)
        for (k in 0 until m) {
            for (r in 0 until p) {
                val idx = yOff + r * m + k
                val w = (r * k * wStep) % total
                tr[r] = yr[idx] * wr[w] - yi[idx] * wi[w]
                ti[r] = yr[idx] * wi[w] + yi[idx] * wr[w]
            }
            for (q in 0 until p) {
                var sr = 0.0; var si = 0.0
                for (r in 0 until p) {
                    val w = ((r * q) % p) * (total / p)
                    sr += tr[r] * wr[w] - ti[r] * wi[w]
                    si += tr[r] * wi[w] + ti[r] * wr[w]
                }
                yr[yOff + k + q * m] = sr; yi[yOff + k + q * m] = si
            }
        }
    }

    private fun bluestein(re: DoubleArray, im: DoubleArray, inverse: Boolean) {
        val n = re.size
        val sign = if (inverse) 1.0 else -1.0
        val m = nextFastLen(2 * n - 1)
        val cr = DoubleArray(n); val ci = DoubleArray(n)
        for (k in 0 until n) {
            val a = PI * ((k.toLong() * k) % (2L * n)) / n
            cr[k] = cos(a); ci[k] = sign * sin(a)
        }
        val ar = DoubleArray(m); val ai = DoubleArray(m)
        for (k in 0 until n) { ar[k] = re[k] * cr[k] - im[k] * ci[k]; ai[k] = re[k] * ci[k] + im[k] * cr[k] }
        val br = DoubleArray(m); val bi = DoubleArray(m)
        br[0] = cr[0]; bi[0] = -ci[0]
        for (k in 1 until n) { br[k] = cr[k]; bi[k] = -ci[k]; br[m - k] = cr[k]; bi[m - k] = -ci[k] }
        transform(ar, ai); transform(br, bi)
        for (k in 0 until m) {
            val r = ar[k] * br[k] - ai[k] * bi[k]
            ai[k] = ar[k] * bi[k] + ai[k] * br[k]; ar[k] = r
        }
        transform(ar, ai, inverse = true)
        for (k in 0 until n) {
            val r = ar[k] / m; val i = ai[k] / m
            re[k] = r * cr[k] - i * ci[k]; im[k] = r * ci[k] + i * cr[k]
        }
    }
}
