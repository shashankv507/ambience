package dev.ambience.acoustics

import dev.ambience.acoustics.math.Fft
import dev.ambience.acoustics.math.LeastSquares
import kotlin.math.PI
import kotlin.math.abs
import kotlin.math.cos
import kotlin.math.sin
import kotlin.random.Random
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test

class MathTest {
    @Test fun nextFastLenMatchesScipy() {
        // scipy.fft.next_fast_len(n, real=True)
        mapOf(1 to 1, 7 to 8, 11 to 12, 97 to 100, 1000 to 1000, 1001 to 1024, 168001 to 168750, 1_000_001 to 1_012_500)
            .forEach { (n, want) -> assertEquals("n=$n", want, Fft.nextFastLen(n)) }
    }

    @Test fun fftMatchesNaiveDftForSmoothAndPrimeSizes() {
        val rnd = Random(4)
        for (n in listOf(2, 3, 5, 8, 12, 30, 45, 64, 7, 97, 126)) {
            val re = DoubleArray(n) { rnd.nextDouble(-1.0, 1.0) }
            val im = DoubleArray(n) { rnd.nextDouble(-1.0, 1.0) }
            val (wr, wi) = naive(re, im)
            val r = re.copyOf(); val i = im.copyOf()
            Fft.transform(r, i)
            for (k in 0 until n) {
                assertEquals("n=$n re[$k]", wr[k], r[k], 1e-9)
                assertEquals("n=$n im[$k]", wi[k], i[k], 1e-9)
            }
        }
    }

    @Test fun realRoundTrip() {
        val x = DoubleArray(1000) { sin(it * 0.37) + 0.1 * it % 3 }
        for (n in listOf(1000, 1024, 1350)) {
            val (re, im) = Fft.rfft(x, n)
            val y = Fft.irfft(re, im, n)
            for (k in x.indices) assertEquals(x[k], y[k], 1e-9)
        }
    }

    @Test fun boundedLeastSquaresRespectsBounds() {
        // fit y = a·exp(b·t) with b bounded above below its true value
        val t = DoubleArray(50) { it / 10.0 }
        val y = DoubleArray(50) { 2.0 * kotlin.math.exp(-0.7 * t[it]) }
        val free = LeastSquares().solve({ p -> DoubleArray(50) { p[0] * kotlin.math.exp(p[1] * t[it]) - y[it] } },
            doubleArrayOf(1.0, -0.1), doubleArrayOf(0.0, -5.0), doubleArrayOf(10.0, 0.0))
        assertEquals(2.0, free.x[0], 1e-5); assertEquals(-0.7, free.x[1], 1e-5)
        val bounded = LeastSquares().solve({ p -> DoubleArray(50) { p[0] * kotlin.math.exp(p[1] * t[it]) - y[it] } },
            doubleArrayOf(1.0, -0.1), doubleArrayOf(0.0, -0.5), doubleArrayOf(10.0, 0.0))
        assertTrue(bounded.x[1] >= -0.5 - 1e-12 && abs(bounded.x[1] + 0.5) < 1e-6)
    }

    private fun naive(re: DoubleArray, im: DoubleArray): Pair<DoubleArray, DoubleArray> {
        val n = re.size
        val or = DoubleArray(n); val oi = DoubleArray(n)
        for (k in 0 until n) for (j in 0 until n) {
            val a = -2 * PI * k * j / n
            or[k] += re[j] * cos(a) - im[j] * sin(a); oi[k] += re[j] * sin(a) + im[j] * cos(a)
        }
        return or to oi
    }
}
