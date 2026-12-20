package dev.ambience.dsp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlin.math.abs
import kotlin.math.exp
import kotlin.math.ln
import kotlin.math.ln1p
import kotlin.math.max
import kotlin.math.pow

/** Layer roles (ADR_001). */
object Roles {
    const val CORRECTION = "correction"
    const val STYLE = "style"
    const val PROTECTION = "protection"
    const val CUSTOM = "custom"
}

/** Extension point: an EQ layer contributes a dB curve. Polymorphic on JSON key `type`. */
@Serializable
sealed interface Layer {
    val name: String
    val role: String
    val strength: Double
    val enabled: Boolean
    fun curveDb(freqs: DoubleArray, fs: Double): DoubleArray
}

@Serializable
@SerialName("filters")
data class FilterLayer(
    override val name: String,
    val filters: FilterSet,
    override val role: String = Roles.STYLE,
    override val strength: Double = 1.0,
    override val enabled: Boolean = true,
) : Layer {
    init {
        require(strength in 0.0..1.0) { "strength must be within [0, 1]" }
    }

    val effective: FilterSet get() = if (enabled) filters.scaled(strength) else FilterSet()

    override fun curveDb(freqs: DoubleArray, fs: Double): DoubleArray =
        if (!enabled || strength == 0.0) DoubleArray(freqs.size) else effective.responseDb(freqs, fs)
}

@Serializable
@SerialName("curve")
data class CurveLayer(
    override val name: String,
    val freqs: List<Double>,
    @SerialName("gains_db") val gainsDb: List<Double>,
    override val role: String = Roles.CUSTOM,
    override val strength: Double = 1.0,
    override val enabled: Boolean = true,
) : Layer {
    override fun curveDb(freqs: DoubleArray, fs: Double): DoubleArray {
        if (!enabled) return DoubleArray(freqs.size)
        val v = Grid.logInterp(freqs, this.freqs.toDoubleArray(), gainsDb.toDoubleArray())
        return DoubleArray(v.size) { v[it] * strength }
    }
}

object Layers {
    fun correction(filters: FilterSet, strength: Double = 1.0, enabled: Boolean = true) =
        FilterLayer("Room correction", filters, Roles.CORRECTION, strength, enabled)

    /** Broad tonal correction above the room-mode region (ADR_006), blended separately. */
    fun tone(filters: FilterSet, strength: Double = 1.0, enabled: Boolean = true) =
        FilterLayer("Tone correction", filters, Roles.CORRECTION, strength, enabled)

    fun style(filters: FilterSet, name: String = "Sound style") = FilterLayer(name, filters, Roles.STYLE)

    fun protection(highpassHz: Double, order: Int = 4) = FilterLayer(
        "Speaker protection", FilterSet(listOf(FilterSpec(FilterKinds.HIGH_PASS, highpassHz, order = order))), Roles.PROTECTION,
    )
}

/** Non-negotiable output safety; the limiter is always on. */
@Serializable
data class SafetyConfig(
    @SerialName("max_total_boost_db") val maxTotalBoostDb: Double = 6.0,
    @SerialName("knee_db") val kneeDb: Double = 0.5,
    @SerialName("auto_headroom") val autoHeadroom: Boolean = true,
    @SerialName("headroom_margin_db") val headroomMarginDb: Double = 0.5,
    @SerialName("limiter_threshold_dbfs") val limiterThresholdDbfs: Double = -1.0,
    @SerialName("limiter_attack_ms") val limiterAttackMs: Double = 1.0,
    @SerialName("limiter_release_ms") val limiterReleaseMs: Double = 60.0,
) {
    init {
        require(maxTotalBoostDb >= 0 && kneeDb > 0) { "max_total_boost_db must be >= 0 and knee_db > 0" }
        require(limiterThresholdDbfs <= 0) { "limiter threshold must be <= 0 dBFS" }
    }

    val limiterEnabled: Boolean get() = true
}

@Serializable
data class ChainConfig(
    val layers: List<Layer> = emptyList(),
    val safety: SafetyConfig = SafetyConfig(),
    val fs: Int = 48000,
) {
    fun layer(role: String): Layer? = layers.firstOrNull { it.role == role }

    fun replaceLayer(new: Layer): ChainConfig {
        val replaced = layers.map { if (it.name == new.name) new else it }
        return copy(layers = if (layers.any { it.name == new.name }) replaced else layers + new)
    }
}

class CombinedCurve(
    val freqs: DoubleArray,
    /** After boost cap, before preamp. */
    val totalDb: DoubleArray,
    val uncappedDb: DoubleArray,
    val layerCurves: Map<String, DoubleArray>,
    val preampDb: Double,
    val chain: ChainConfig,
    val warnings: List<String>,
) {
    val finalDb: DoubleArray get() = DoubleArray(totalDb.size) { totalDb[it] + preampDb }
    val maxBoostDb: Double get() = totalDb.max()
}

object Chain {
    /** Smooth min(x, cap): strictly below cap, ≈x well below it. */
    fun softCap(x: Double, cap: Double, knee: Double): Double = cap - knee * logAddExp0((cap - x) / knee)

    private fun logAddExp0(z: Double): Double = max(0.0, z) + ln1p(exp(-abs(z)))

    fun combine(chain: ChainConfig, freqs: DoubleArray = Grid.DEFAULT.freqs()): CombinedCurve {
        val fs = chain.fs.toDouble()
        val f = freqs.filter { it < fs / 2 }.toDoubleArray()
        val s = chain.safety
        val curves = linkedMapOf<String, DoubleArray>()
        for (l in chain.layers) curves[l.name] = l.curveDb(f, fs)
        val uncapped = DoubleArray(f.size) { i -> curves.values.sumOf { it[i] } }
        val total = DoubleArray(f.size) { i -> minOf(uncapped[i], softCap(uncapped[i], s.maxTotalBoostDb, s.kneeDb)) }
        val warnings = mutableListOf<String>()
        val limited = f.indices.filter { uncapped[it] - total[it] > 0.5 }
        if (limited.isNotEmpty()) {
            warnings += "Total boost limited to +${fmt(s.maxTotalBoostDb)} dB between ${f[limited.first()].toInt()} and " +
                "${f[limited.last()].toInt()} Hz to protect the speaker."
        }
        val peak = total.max()
        val preamp = if (s.autoHeadroom && peak > 0) -(peak + s.headroomMarginDb) else 0.0
        return CombinedCurve(f, total, uncapped, curves, preamp, chain, warnings)
    }

    private fun fmt(v: Double) = if (v == v.toLong().toDouble()) v.toLong().toString() else v.toString()
}

object Grid {
    /** Log-spaced grid, same point count rule as Python `FrequencyGrid`. */
    class FrequencyGrid(val fMin: Double = 20.0, val fMax: Double = 20000.0, val pointsPerOctave: Int = 48) {
        val size: Int get() = Math.round(kotlin.math.log2(fMax / fMin) * pointsPerOctave).toInt() + 1
        fun freqs(): DoubleArray {
            val a = ln(fMin); val b = ln(fMax); val n = size
            return DoubleArray(n) { i -> if (i == n - 1) fMax else if (i == 0) fMin else exp(a + (b - a) * i / (n - 1)) } // ends pinned, as numpy.geomspace
        }
    }

    val DEFAULT = FrequencyGrid()

    fun logInterp(xNew: DoubleArray, x: DoubleArray, y: DoubleArray): DoubleArray {
        val lx = DoubleArray(x.size) { ln(x[it]) }
        return DoubleArray(xNew.size) { i ->
            val v = ln(xNew[i])
            when {
                v <= lx.first() -> y.first()
                v >= lx.last() -> y.last()
                else -> {
                    var j = lx.indexOfFirst { it >= v }
                    if (j <= 0) j = 1
                    val t = (v - lx[j - 1]) / (lx[j] - lx[j - 1])
                    y[j - 1] + t * (y[j] - y[j - 1])
                }
            }
        }
    }

    fun dbToGain(db: Double) = 10.0.pow(db / 20)
}
