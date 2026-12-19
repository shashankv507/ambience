package dev.ambience.acoustics.target

import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.math.Signal
import dev.ambience.dsp.Biquad
import dev.ambience.dsp.Grid
import kotlin.math.log2
import kotlin.math.max
import kotlinx.serialization.json.JsonObject
import kotlinx.serialization.json.buildJsonObject
import kotlinx.serialization.json.put
import kotlinx.serialization.json.putJsonArray
import kotlinx.serialization.json.add

private const val FS_REF = 96000.0 // evaluate analog-like curves well below Nyquist

/** Target shape in dB (extension point; Python `TargetCurve`). Level is set by [Targets.align]. */
interface TargetCurve {
    val name: String
    fun evaluate(freqs: DoubleArray): DoubleArray
    fun toJson(): JsonObject
}

object FlatTarget : TargetCurve {
    override val name = "flat"
    override fun evaluate(freqs: DoubleArray) = DoubleArray(freqs.size)
    override fun toJson() = buildJsonObject { put("name", name) }
}

/** Bass shelf lift plus a gentle tilt above [tiltFromHz] — the in-room response most listeners prefer. */
data class HouseCurve(
    val bassGainDb: Double = 4.0,
    val bassCornerHz: Double = 120.0,
    val tiltDbPerOctave: Double = -0.5,
    val tiltFromHz: Double = 1000.0,
) : TargetCurve {
    override val name = "house"
    override fun evaluate(freqs: DoubleArray): DoubleArray {
        val p = Biquad.powerResponse(Biquad.lowShelf(bassCornerHz, bassGainDb, 0.6, FS_REF), freqs, FS_REF)
        return DoubleArray(freqs.size) { Biquad.powerToDb(p[it]) + tiltDbPerOctave * log2(max(freqs[it], tiltFromHz) / tiltFromHz) }
    }
    override fun toJson() = buildJsonObject {
        put("name", name); put("bass_gain_db", bassGainDb); put("bass_corner_hz", bassCornerHz)
        put("tilt_db_per_octave", tiltDbPerOctave); put("tilt_from_hz", tiltFromHz)
    }
}

/** User curve through (freq, dB) points, log-interpolated. */
class PointsTarget(points: List<Pair<Double, Double>>) : TargetCurve {
    val points = points.sortedBy { it.first }.also { require(it.size >= 2) { "need at least two points" } }
    override val name = "points"
    override fun evaluate(freqs: DoubleArray) =
        Grid.logInterp(freqs, points.map { it.first }.toDoubleArray(), points.map { it.second }.toDoubleArray())
    override fun toJson() = buildJsonObject {
        put("name", name)
        putJsonArray("points") { points.forEach { (f, g) -> add(kotlinx.serialization.json.JsonArray(listOf(
            kotlinx.serialization.json.JsonPrimitive(f), kotlinx.serialization.json.JsonPrimitive(g)))) } }
    }
}

/** Follows the speaker's natural roll-off, so correction never tries to extend it (over-excursion). */
class RolloffTarget(val base: TargetCurve, val highpassHz: Double, val order: Int = 4) : TargetCurve {
    override val name = "rolloff"
    override fun evaluate(freqs: DoubleArray): DoubleArray {
        val b = base.evaluate(freqs)
        val p = Biquad.powerResponse(Biquad.butterworth(highpassHz, order, FS_REF, high = true), freqs, FS_REF)
        return DoubleArray(freqs.size) { b[it] + Biquad.powerToDb(p[it]) }
    }
    override fun toJson() = buildJsonObject {
        put("name", name); put("base", base.toJson()); put("highpass_hz", highpassHz); put("order", order)
    }
}

object Targets {
    /** Shift [targetDb] so its median level matches [measured] in [band] (above the modal region). */
    fun align(targetDb: DoubleArray, measured: FrequencyResponse, band: Pair<Double, Double> = 300.0 to 3000.0): DoubleArray {
        val d = measured.freqs.indices.filter { measured.freqs[it] >= band.first && measured.freqs[it] <= band.second }
            .map { measured.db[it] - targetDb[it] }
        require(d.isNotEmpty()) { "alignment band outside measurement" }
        val off = Signal.median(d.toDoubleArray())
        return DoubleArray(targetDb.size) { targetDb[it] + off }
    }
}
