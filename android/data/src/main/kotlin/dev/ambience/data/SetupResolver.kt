package dev.ambience.data

import dev.ambience.dsp.ChainConfig
import dev.ambience.dsp.Layer
import dev.ambience.dsp.Layers

/**
 * Builds the active [ChainConfig] for a device from its setup (ADR_001 layer order:
 * protection → room correction × strength → tone correction × strength (ADR_006) → sound style). Pure, so it is unit-tested
 * and identical whether called from the UI preview or the EQ service.
 */
object SetupResolver {
    fun resolve(state: AppState, setup: DeviceSetup, style: SoundStyle, profile: StoredProfile?): ChainConfig {
        val layers = mutableListOf<Layer>()
        setup.protectionHz?.let { layers += Layers.protection(it) }
        if (profile != null) {
            layers += Layers.correction(
                profile.doc.correction,
                setup.correctionStrength.coerceIn(0.0, 1.0),
                enabled = setup.correctionEnabled,
            )
            profile.doc.tone?.takeIf { it.filters.filters.isNotEmpty() }?.let { tone ->
                layers += Layers.tone(tone.filters, setup.toneStrength.coerceIn(0.0, 1.0), enabled = setup.toneEnabled)
            }
        }
        layers += Layers.style(style.filters, style.name)
        return ChainConfig(layers, state.safety)
    }
}
