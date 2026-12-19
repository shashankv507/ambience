package dev.ambience.acoustics.analysis

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Mean
import dev.ambience.acoustics.math.Signal
import kotlin.math.log2
import kotlin.math.sqrt
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

enum class Severity(val id: String, val rank: Int) { INFO("info", 0), NOTICE("notice", 1), WARNING("warning", 2) }

/** A plain-language result; [kind] is a stable machine id (UI icons, translations). */
data class Finding(
    val kind: String,
    val title: String,
    val detail: String,
    val severity: Severity = Severity.INFO,
    val frequencyHz: Double? = null,
    val value: Double? = null,
    val suggestion: String? = null,
    val data: Map<String, Any?> = emptyMap(),
)

data class AnalysisSettings(
    val referenceBand: Pair<Double, Double> = 300.0 to 3000.0,
    val modeProminenceDb: Double = 3.0,
    val nullDepthDb: Double = 6.0,
    val nullMaxWidthOct: Double = 0.4,
    val spreadWarnDb: Double = 4.0,
    val rt60WarnS: Double = 0.6,
    val lowCutoffDropDb: Double = 6.0,
    val defaultUpperHz: Double = 300.0,
    val speedOfSound: Double = 343.0,
)

/** Optional room dimensions: enable mode prediction and the Schroeder frequency. */
@Serializable
data class RoomInfo(
    @SerialName("length_m") val lengthM: Double,
    @SerialName("width_m") val widthM: Double,
    @SerialName("height_m") val heightM: Double,
) {
    init { require(minOf(lengthM, widthM, heightM) > 0) { "room dimensions must be positive" } }

    val volumeM3 get() = lengthM * widthM * heightM

    data class Mode(val freq: Double, val indices: List<Int>) {
        val type get() = when (indices.count { it != 0 }) { 1 -> "axial"; 2 -> "tangential"; else -> "oblique" }
        val description: String get() {
            if (type != "axial") return "$type mode (${indices.joinToString()})"
            val i = indices.indexOfFirst { it != 0 }
            val order = indices[i]
            return "${if (order == 1) "first" else "order-$order"} ${listOf("length", "width", "height")[i]} mode"
        }
    }

    fun modes(maxHz: Double = 300.0, c: Double = 343.0, maxOrder: Int = 8): List<Mode> {
        val dims = doubleArrayOf(lengthM, widthM, heightM)
        val out = mutableListOf<Mode>()
        for (a in 0..maxOrder) for (b in 0..maxOrder) for (d in 0..maxOrder) {
            if (a == 0 && b == 0 && d == 0) continue
            val idx = intArrayOf(a, b, d)
            val f = c / 2 * sqrt((0..2).sumOf { (idx[it] / dims[it]).let { v -> v * v } })
            if (f <= maxHz) out += Mode(f, idx.toList())
        }
        return out.sortedBy { it.freq }
    }

    /** Closest predicted mode within [tolerance]; axial preferred (strongest). */
    fun match(freq: Double, tolerance: Double = 0.05, c: Double = 343.0): Mode? {
        val rank = mapOf("axial" to 0, "tangential" to 1, "oblique" to 2)
        return modes(freq * 1.2, c).filter { kotlin.math.abs(it.freq / freq - 1) <= tolerance }
            .minWithOrNull(compareBy<Mode>({ rank.getValue(it.type) }, { kotlin.math.abs(it.freq - freq) }))
    }
}

class AnalysisContext(
    val average: FrequencyResponse,
    val positions: List<FrequencyResponse> = emptyList(),
    val impulseResponses: List<ImpulseResponse> = emptyList(),
    val qualities: List<QualityReport> = emptyList(),
    val room: RoomInfo? = null,
    val settings: AnalysisSettings = AnalysisSettings(),
    val metrics: MutableMap<String, Any?> = LinkedHashMap(),
) {
    val modalUpperHz: Double get() = (metrics["correction_upper_hz"] as Double?) ?: settings.defaultUpperHz
    val lowCutoffHz: Double get() = (metrics["low_cutoff_hz"] as Double?) ?: average.freqs[0]
}

/** One analysis step (extension point). Later passes may read metrics of earlier ones. */
fun interface AnalysisPass {
    fun run(ctx: AnalysisContext): List<Finding>
}

/** (finely smoothed dB, deviation from a broad local trend in dB). */
fun localDeviation(r: FrequencyResponse, fineFraction: Double = 24.0, trendFraction: Double = 1.0): Pair<DoubleArray, DoubleArray> {
    val fine = FractionalOctave(fineFraction, Mean.POWER).apply(r).db
    val trend = FractionalOctave(trendFraction, Mean.DB).apply(r.withDb(fine)).db
    return fine to DoubleArray(fine.size) { fine[it] - trend[it] }
}

/** Width in octaves between two fractional indices of [freqs]. */
fun widthOctaves(freqs: DoubleArray, leftIdx: Double, rightIdx: Double): Double {
    val idx = DoubleArray(freqs.size) { it.toDouble() }
    val lf = DoubleArray(freqs.size) { log2(freqs[it]) }
    return Signal.interp(rightIdx, idx, lf) - Signal.interp(leftIdx, idx, lf)
}

internal fun fmt(pattern: String, vararg args: Any?) = String.format(java.util.Locale.US, pattern, *args)
