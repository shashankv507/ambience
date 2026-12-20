package dev.ambience.dsp

import kotlin.math.log2

/** Graphic EQ layouts expressed as peaking [FilterSet]s (mirror of Python `filters/graphic.py`). */
object GraphicEq {
    val ISO_5_BAND = doubleArrayOf(63.0, 250.0, 1000.0, 4000.0, 16000.0)
    val ISO_10_BAND = doubleArrayOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
    val ISO_15_BAND = doubleArrayOf(
        25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0, 1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0,
    )
    val ISO_31_BAND = doubleArrayOf(
        20.0, 25.0, 31.5, 40.0, 50.0, 63.0, 80.0, 100.0, 125.0, 160.0, 200.0, 250.0, 315.0, 400.0, 500.0, 630.0, 800.0,
        1000.0, 1250.0, 1600.0, 2000.0, 2500.0, 3150.0, 4000.0, 5000.0, 6300.0, 8000.0, 10000.0, 12500.0, 16000.0, 20000.0,
    )
    val BAND_COUNTS = listOf(5, 10, 15, 31)

    /** Band centres: 2-octave, octave, 2/3-octave or 1/3-octave (ISO 266). */
    fun layout(nBands: Int): DoubleArray = when (nBands) {
        5 -> ISO_5_BAND; 10 -> ISO_10_BAND; 15 -> ISO_15_BAND; 31 -> ISO_31_BAND
        else -> throw IllegalArgumentException("supported layouts: $BAND_COUNTS bands")
    }.copyOf()

    /** Peaking filters with Q matching band spacing; zero-gain bands are omitted (mirror of Python). */
    fun of(gainsDb: DoubleArray, centersHz: DoubleArray = layout(gainsDb.size), name: String = "graphic"): FilterSet {
        require(gainsDb.size == centersHz.size) { "gains and centers must have the same length" }
        val q = qFor(centersHz)
        return FilterSet(
            centersHz.indices.filter { gainsDb[it] != 0.0 }.map { FilterSpec(FilterKinds.PEAKING, centersHz[it], gainsDb[it], q) },
            name = name,
        )
    }

    /** Q shared by all bands of a layout: the median band spacing as an octave bandwidth. */
    fun qFor(centersHz: DoubleArray): Double {
        val spacing = if (centersHz.size > 1) {
            (1 until centersHz.size).map { log2(centersHz[it]) - log2(centersHz[it - 1]) }.sorted().let { d ->
                if (d.size % 2 == 1) d[d.size / 2] else (d[d.size / 2 - 1] + d[d.size / 2]) / 2
            }
        } else 1.0
        return Biquad.octaveBandwidthToQ(spacing)
    }

    /**
     * Fader gains for an [nBands] graphic EQ whose response matches [source] at the band
     * centres: a damped fixed-point iteration that accounts for neighbouring bands overlapping.
     * Gains are clipped to ±[maxGainDb]; the preamp is ignored.
     */
    fun fromResponse(
        source: FilterSet,
        nBands: Int,
        maxGainDb: Double = 12.0,
        iterations: Int = 30,
        step: Double = 0.7,
    ): DoubleArray {
        val centers = layout(nBands)
        val target = source.responseDb(centers, includePreamp = false)
        var gains = DoubleArray(nBands) { target[it].coerceIn(-maxGainDb, maxGainDb) }
        repeat(iterations) {
            val achieved = of(gains, centers).responseDb(centers, includePreamp = false)
            gains = DoubleArray(nBands) { (gains[it] + step * (target[it] - achieved[it])).coerceIn(-maxGainDb, maxGainDb) }
        }
        return gains
    }
}
