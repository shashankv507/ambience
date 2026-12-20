package dev.ambience.data

import dev.ambience.dsp.FilterSet
import dev.ambience.dsp.GraphicEq
import dev.ambience.dsp.RoomProfileDoc
import dev.ambience.dsp.SafetyConfig
import kotlinx.serialization.SerialName
import kotlinx.serialization.Serializable

/** A user EQ ("what I want"). Graphic styles keep their slider gains for editing. */
@Serializable
data class SoundStyle(
    val id: String,
    val name: String,
    val filters: FilterSet,
    @SerialName("graphic_gains") val graphicGains: List<Double>? = null,
    val builtIn: Boolean = false,
) {
    val isGraphic: Boolean get() = graphicGains != null

    fun withGraphicGains(gains: List<Double>) =
        copy(graphicGains = gains, filters = GraphicEq.of(gains.toDoubleArray(), name = name))
}

/** A measured room correction imported from a profile document (scripts/analyze.py now, the wizard in M2). */
@Serializable
data class StoredProfile(val id: String, val doc: RoomProfileDoc)

/** What is active for one output device. */
@Serializable
data class DeviceSetup(
    @SerialName("style_id") val styleId: String = BuiltInStyles.FLAT.id,
    @SerialName("profile_id") val profileId: String? = null,
    @SerialName("correction_enabled") val correctionEnabled: Boolean = true,
    @SerialName("correction_strength") val correctionStrength: Double = 1.0,
    @SerialName("tone_enabled") val toneEnabled: Boolean = true,
    @SerialName("tone_strength") val toneStrength: Double = 1.0,
    @SerialName("protection_hz") val protectionHz: Double? = null,
)

@Serializable
data class AppState(
    val enabled: Boolean = true,
    val setups: Map<String, DeviceSetup> = emptyMap(),
    val safety: SafetyConfig = SafetyConfig(),
    @SerialName("band_count") val bandCount: Int = 128,
    /**
     * DynamicsProcessing frame duration (ms): longer = finer bass resolution, more latency. 80 ms measured on
     * the S25 Ultra: bass cuts land where set (10 ms smeared a 45–90 Hz cut out to ~170 Hz), +~85 ms delay (ADR_008).
     */
    @SerialName("engine_frame_ms") val engineFrameMs: Double = 80.0,
    /** Capture path for measurements (`MicSource.key`); "auto" = UNPROCESSED if supported, else voice recognition. */
    @SerialName("mic_source") val micSource: String = "auto",
) {
    fun setupFor(deviceKey: String): DeviceSetup = setups[deviceKey] ?: DeviceSetup()
}

object BuiltInStyles {
    private fun graphic(id: String, name: String, vararg g: Double) =
        SoundStyle(id, name, GraphicEq.of(g, name = name), g.toList(), builtIn = true)

    val FLAT = graphic("flat", "Flat", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0)
    val all: List<SoundStyle> = listOf(
        FLAT,
        graphic("warm", "Warm", 3.0, 2.5, 1.5, 0.5, 0.0, 0.0, -0.5, -1.0, -1.5, -2.0),
        graphic("bass", "Bass boost", 5.0, 4.0, 2.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 0.0),
        graphic("vocal", "Vocal clarity", -2.0, -1.5, -1.0, 0.0, 1.0, 2.0, 2.5, 1.5, 0.5, 0.0),
        graphic("drums", "Drums: punchy", 2.0, 3.0, 0.0, -2.0, -1.0, 0.0, 1.5, 2.5, 1.5, 1.0),
        graphic("air", "Bright & airy", 0.0, 0.0, 0.0, 0.0, 0.0, 0.0, 1.0, 2.0, 3.0, 3.5),
    )
}
