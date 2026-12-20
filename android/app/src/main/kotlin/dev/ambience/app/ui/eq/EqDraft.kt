package dev.ambience.app.ui.eq

import dev.ambience.data.SoundStyle
import dev.ambience.dsp.FilterKinds
import dev.ambience.dsp.FilterSet
import dev.ambience.dsp.FilterSpec
import dev.ambience.dsp.FilterTypes
import dev.ambience.dsp.GraphicEq
import kotlin.math.log10
import kotlin.math.pow
import kotlin.math.roundToInt

/**
 * The style being edited. Simple mode is a graphic EQ (fader [gains] on a fixed band
 * layout); Advanced mode is free [bands]. Every edit returns a new draft, so undo is a
 * stack of drafts and the editor can preview any of them.
 */
data class EqDraft(
    val name: String,
    val gains: List<Double>? = List(10) { 0.0 },
    val bands: List<FilterSpec> = emptyList(),
) {
    val isSimple: Boolean get() = gains != null
    val centers: DoubleArray get() = gains?.let { GraphicEq.layout(it.size) } ?: DoubleArray(0)

    fun filterSet(): FilterSet =
        gains?.let { GraphicEq.of(it.toDoubleArray(), name = name) } ?: FilterSet(bands, name = name)

    fun toStyle(id: String): SoundStyle = SoundStyle(id, name, filterSet(), gains)

    // --- Simple mode ---

    fun withGain(index: Int, db: Double): EqDraft =
        copy(gains = gains!!.toMutableList().also { it[index] = snapGain(db) })

    /** Change the fader count, keeping the overall shape (fitted at the new band centres). */
    fun withBandCount(n: Int): EqDraft =
        if (gains?.size == n) this else copy(gains = GraphicEq.fromResponse(filterSet(), n, MAX_GAIN_DB).map(::round1), bands = emptyList())

    /** Faders become free bells at the same places: the sound does not change. */
    fun toAdvanced(): EqDraft = if (!isSimple) this else copy(gains = null, bands = filterSet().filters)

    /** Free bands become faders fitted to the same curve (an approximation for cuts and narrow bands). */
    fun toSimple(n: Int = 10): EqDraft = if (isSimple) this else copy(gains = null).withBandCount(n)

    // --- Advanced mode ---

    fun withBand(index: Int, spec: FilterSpec): EqDraft =
        copy(bands = bands.toMutableList().also { it[index] = spec })

    fun addBand(fc: Double, db: Double = 0.0): EqDraft =
        copy(bands = bands + FilterSpec(FilterKinds.PEAKING, snapFreq(fc), snapGain(db), 1.0))

    fun removeBand(index: Int): EqDraft = copy(bands = bands.filterIndexed { i, _ -> i != index })

    fun reset(): EqDraft = copy(gains = gains?.map { 0.0 }, bands = emptyList())

    companion object {
        const val MAX_GAIN_DB = 12.0
        const val MAX_BANDS = 16
        const val MIN_HZ = 20.0
        const val MAX_HZ = 20000.0

        fun from(style: SoundStyle) = EqDraft(style.name, style.graphicGains, if (style.isGraphic) emptyList() else style.filters.filters)

        /** Half-dB steps, clipped to the editing range. */
        fun snapGain(db: Double) = ((db * 2).roundToInt() / 2.0).coerceIn(-MAX_GAIN_DB, MAX_GAIN_DB)

        /** Three significant figures (e.g. 1234 → 1230 Hz), clipped to the audible range. */
        fun snapFreq(f: Double): Double {
            val c = f.coerceIn(MIN_HZ, MAX_HZ)
            val scale = 10.0.pow(kotlin.math.floor(log10(c)) - 2)
            return ((c / scale).roundToInt() * scale).coerceIn(MIN_HZ, MAX_HZ)
        }

        private fun round1(v: Double) = (v * 10).roundToInt() / 10.0
    }
}

/** A band kind as the editor presents it: plain words instead of filter jargon. */
enum class BandKind(val kind: String, val label: String) {
    BELL(FilterKinds.PEAKING, "Bell"),
    BASS_SHELF(FilterKinds.LOW_SHELF, "Bass shelf"),
    TREBLE_SHELF(FilterKinds.HIGH_SHELF, "Treble shelf"),
    LOW_CUT(FilterKinds.HIGH_PASS, "Low cut"),
    HIGH_CUT(FilterKinds.LOW_PASS, "High cut"),
    NOTCH(FilterKinds.NOTCH, "Notch");

    val hasGain: Boolean get() = FilterTypes.get(kind).hasGain
    val isCut: Boolean get() = this == LOW_CUT || this == HIGH_CUT

    /** Switch [spec] to this kind with sensible defaults for what the new kind uses. */
    fun applyTo(spec: FilterSpec): FilterSpec = when {
        isCut -> spec.copy(kind = kind, gainDb = 0.0, q = 0.7071, order = if (spec.type.usesOrder) spec.order else 2)
        this == BASS_SHELF || this == TREBLE_SHELF -> spec.copy(kind = kind, q = 0.7071, order = 2)
        this == NOTCH -> spec.copy(kind = kind, gainDb = 0.0, q = 4.0, order = 2)
        else -> spec.copy(kind = kind, q = if (spec.kind == FilterKinds.PEAKING) spec.q else 1.0, order = 2)
    }

    companion object {
        fun of(spec: FilterSpec): BandKind = entries.firstOrNull { it.kind == spec.kind } ?: BELL
    }
}
