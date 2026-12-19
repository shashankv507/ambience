package dev.ambience.acoustics.math

/** A peak found by [Peaks.find]; widths are fractional sample indices at half prominence. */
data class Peak(val index: Int, val prominence: Double, val leftIp: Double, val rightIp: Double)

/** scipy `find_peaks(x, prominence=p)` + `peak_widths(x, peaks, rel_height=0.5)`. */
object Peaks {

    fun find(x: DoubleArray, minProminence: Double, relHeight: Double = 0.5): List<Peak> =
        localMaxima(x).mapNotNull { i ->
            val (prom, leftBase, rightBase) = prominence(x, i)
            if (prom < minProminence) return@mapNotNull null
            val (l, r) = widths(x, i, prom, leftBase, rightBase, relHeight)
            Peak(i, prom, l, r)
        }

    /** Plateau midpoints are reported, as in scipy `_local_maxima_1d`. */
    fun localMaxima(x: DoubleArray): List<Int> {
        val out = mutableListOf<Int>()
        var i = 1
        val iMax = x.size - 1
        while (i < iMax) {
            if (x[i - 1] < x[i]) {
                var ahead = i + 1
                while (ahead < iMax && x[ahead] == x[i]) ahead++
                if (x[ahead] < x[i]) {
                    out += (i + ahead - 1) / 2
                    i = ahead
                }
            }
            i++
        }
        return out
    }

    /** (prominence, left base, right base) with an unbounded window. */
    fun prominence(x: DoubleArray, peak: Int): Triple<Double, Int, Int> {
        var leftMin = x[peak]; var leftBase = peak
        var i = peak
        while (i >= 0 && x[i] <= x[peak]) {
            if (x[i] < leftMin) { leftMin = x[i]; leftBase = i }
            i--
        }
        var rightMin = x[peak]; var rightBase = peak
        i = peak
        while (i <= x.size - 1 && x[i] <= x[peak]) {
            if (x[i] < rightMin) { rightMin = x[i]; rightBase = i }
            i++
        }
        return Triple(x[peak] - maxOf(leftMin, rightMin), leftBase, rightBase)
    }

    private fun widths(x: DoubleArray, peak: Int, prom: Double, leftBase: Int, rightBase: Int, rel: Double): Pair<Double, Double> {
        val height = x[peak] - prom * rel
        var i = peak
        while (leftBase < i && height < x[i]) i--
        var left = i.toDouble()
        if (x[i] < height) left += (height - x[i]) / (x[i + 1] - x[i])
        i = peak
        while (i < rightBase && height < x[i]) i++
        var right = i.toDouble()
        if (x[i] < height) right -= (height - x[i]) / (x[i - 1] - x[i])
        return left to right
    }
}
