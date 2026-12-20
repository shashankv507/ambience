package dev.ambience.acoustics.core

/** Frequency region with the smoothing its numbers are quoted at (port of Python `core.regions`, PLAN_002). */
data class Region(val name: String, val fLo: Double, val fHi: Double, val fraction: Double)

object Regions {
    val DEFAULT = listOf(
        Region("bass", 20.0, 250.0, 12.0),
        Region("low_mid", 250.0, 1000.0, 6.0),
        Region("mid", 1000.0, 5000.0, 6.0),
        Region("treble", 5000.0, 20000.0, 3.0),
    )
}
