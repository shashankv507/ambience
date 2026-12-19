package dev.ambience.dsp

import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable
import kotlinx.serialization.json.JsonObject
import kotlin.math.log2
import kotlin.math.sqrt

/** Extension point: a filter type turns a [FilterSpec] into biquad sections (mirror of Python `FilterType`). */
interface FilterType {
    val name: String
    val hasGain: Boolean
    val usesQ: Boolean
    val usesOrder: Boolean
    fun sections(spec: FilterSpec, fs: Double): List<DoubleArray>
}

object FilterKinds {
    const val PEAKING = "peaking"
    const val LOW_SHELF = "low_shelf"
    const val HIGH_SHELF = "high_shelf"
    const val HIGH_PASS = "high_pass"
    const val LOW_PASS = "low_pass"
    const val NOTCH = "notch"
    const val BAND_PASS = "band_pass"
    const val ALL_PASS = "all_pass"
}

object FilterTypes {
    private class Simple(
        override val name: String,
        override val hasGain: Boolean,
        override val usesQ: Boolean,
        override val usesOrder: Boolean,
        val design: (FilterSpec, Double) -> List<DoubleArray>,
    ) : FilterType {
        override fun sections(spec: FilterSpec, fs: Double) = design(spec, fs)
    }

    private val registry = linkedMapOf<String, FilterType>()

    fun register(type: FilterType) {
        require(type.name !in registry) { "filter type '${type.name}' already registered" }
        registry[type.name] = type
    }

    fun get(name: String): FilterType =
        registry[name] ?: throw IllegalArgumentException("unknown filter type '$name' (known: ${registry.keys})")

    val names: List<String> get() = registry.keys.toList()

    init {
        listOf(
            Simple(FilterKinds.PEAKING, true, true, false) { s, fs -> Biquad.peaking(s.fc, s.gainDb, s.q, fs) },
            Simple(FilterKinds.LOW_SHELF, true, true, false) { s, fs -> Biquad.lowShelf(s.fc, s.gainDb, s.q, fs) },
            Simple(FilterKinds.HIGH_SHELF, true, true, false) { s, fs -> Biquad.highShelf(s.fc, s.gainDb, s.q, fs) },
            Simple(FilterKinds.HIGH_PASS, false, true, true) { s, fs -> Biquad.butterworth(s.fc, s.order, fs, true, s.q) },
            Simple(FilterKinds.LOW_PASS, false, true, true) { s, fs -> Biquad.butterworth(s.fc, s.order, fs, false, s.q) },
            Simple(FilterKinds.NOTCH, false, true, false) { s, fs -> Biquad.notch(s.fc, s.q, fs) },
            Simple(FilterKinds.BAND_PASS, false, true, false) { s, fs -> Biquad.bandPass(s.fc, s.q, fs) },
            Simple(FilterKinds.ALL_PASS, false, true, false) { s, fs -> Biquad.allPass(s.fc, s.q, fs) },
        ).forEach(::register)
    }
}

@Serializable
data class FilterSpec(
    val kind: String,
    val fc: Double,
    @SerialName("gain_db") val gainDb: Double = 0.0,
    val q: Double = 1 / sqrt(2.0),
    val order: Int = 2,
    val enabled: Boolean = true,
) {
    init {
        val t = FilterTypes.get(kind)
        require(fc > 0 && fc.isFinite()) { "fc must be positive" }
        require(q > 0 && q.isFinite()) { "q must be positive" }
        require(gainDb.isFinite()) { "gain must be finite" }
        require(t.hasGain || gainDb == 0.0) { "$kind has no gain parameter" }
    }

    val type: FilterType get() = FilterTypes.get(kind)

    fun sections(fs: Double): List<DoubleArray> = type.sections(this, fs)

    /** Scale gain in dB; gain-less types stay unless strength is 0 (mirror of Python). */
    fun scaled(strength: Double): FilterSpec =
        if (type.hasGain) copy(gainDb = gainDb * strength) else copy(enabled = enabled && strength > 0)
}

@Serializable
data class FilterSet(
    val filters: List<FilterSpec> = emptyList(),
    @SerialName("preamp_db") val preampDb: Double = 0.0,
    val name: String = "",
    val meta: JsonObject = JsonObject(emptyMap()),
) {
    val active: List<FilterSpec> get() = filters.filter { it.enabled }

    fun responseDb(freqs: DoubleArray, fs: Double = DEFAULT_FS, includePreamp: Boolean = true): DoubleArray {
        val sections = active.flatMap { it.sections(fs) }
        val p = Biquad.powerResponse(sections, freqs, fs)
        val pre = if (includePreamp) preampDb else 0.0
        return DoubleArray(freqs.size) { Biquad.powerToDb(p[it]) + pre }
    }

    fun scaled(strength: Double): FilterSet {
        require(strength >= 0) { "strength must be >= 0" }
        return copy(filters = filters.map { it.scaled(strength) }, preampDb = preampDb * strength)
    }

    fun concat(other: FilterSet, name: String = this.name) =
        FilterSet(filters + other.filters, preampDb + other.preampDb, name)

    companion object {
        const val DEFAULT_FS = 48000.0
    }
}

object GraphicEq {
    val ISO_10_BAND = doubleArrayOf(31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)

    /** Peaking filters with Q matching band spacing; zero-gain bands are omitted (mirror of Python). */
    fun of(gainsDb: DoubleArray, centersHz: DoubleArray = ISO_10_BAND, name: String = "graphic"): FilterSet {
        require(gainsDb.size == centersHz.size) { "gains and centers must have the same length" }
        val spacing = if (centersHz.size > 1) {
            (1 until centersHz.size).map { log2(centersHz[it]) - log2(centersHz[it - 1]) }.sorted().let { d ->
                if (d.size % 2 == 1) d[d.size / 2] else (d[d.size / 2 - 1] + d[d.size / 2]) / 2
            }
        } else 1.0
        val q = Biquad.octaveBandwidthToQ(spacing)
        return FilterSet(
            centersHz.indices.filter { gainsDb[it] != 0.0 }.map { FilterSpec(FilterKinds.PEAKING, centersHz[it], gainsDb[it], q) },
            name = name,
        )
    }
}
