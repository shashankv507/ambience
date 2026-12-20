package dev.ambience.app

import android.content.Context
import dev.ambience.audio.AndroidMeasurementIo
import dev.ambience.audio.MicSource
import dev.ambience.audio.MeasurementIo
import dev.ambience.data.AmbienceRepository
import dev.ambience.data.AppState
import dev.ambience.data.OutputDevice
import dev.ambience.data.OutputDeviceMonitor
import dev.ambience.data.SetupResolver
import dev.ambience.data.SoundStyle
import dev.ambience.dsp.BandEqConfig
import dev.ambience.dsp.Chain
import dev.ambience.dsp.ChainConfig
import dev.ambience.dsp.CombinedCurve
import dev.ambience.dsp.DynamicsProcessingRenderer
import dev.ambience.engine.DynamicsProcessingEngine
import dev.ambience.engine.EqEngine
import kotlinx.coroutines.CoroutineScope
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.SupervisorJob
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.SharingStarted
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.combine
import kotlinx.coroutines.flow.conflate
import kotlinx.coroutines.flow.flowOn
import kotlinx.coroutines.flow.map
import kotlinx.coroutines.flow.stateIn
import java.io.File

/** Everything the active device should sound like, computed once and shared by UI and service. */
data class ActiveOutput(
    val device: OutputDevice,
    val state: AppState,
    val chain: ChainConfig,
    val curve: CombinedCurve,
    val bands: BandEqConfig,
    /** True while the custom EQ editor is playing an unsaved draft instead of the selected style. */
    val previewing: Boolean = false,
)

/**
 * Manual dependency graph (app-scoped singletons). The pipeline
 * state → chain → combined curve → band config runs here, so the UI preview and
 * the audio engine always agree.
 */
class AppGraph(context: Context) {
    val scope = CoroutineScope(SupervisorJob() + Dispatchers.Default)
    val repository = AmbienceRepository(File(context.filesDir, "ambience"))
    val devices = OutputDeviceMonitor(context)
    val engine: EqEngine = DynamicsProcessingEngine(
        bandCount = repository.state.value.bandCount, frameDurationMs = repository.state.value.engineFrameMs,
    )
    val measurementIo: MeasurementIo = AndroidMeasurementIo(context).also {
        it.setSource(MicSource.of(repository.state.value.micSource))
    }

    private val previewStyle = MutableStateFlow<SoundStyle?>(null)

    val active: StateFlow<ActiveOutput> = combine(
        repository.state, repository.userStyles, repository.profiles, devices.current, previewStyle,
    ) { state, _, _, device, preview -> build(state, device, preview) }
        .conflate()
        .flowOn(Dispatchers.Default)
        .stateIn(scope, SharingStarted.Eagerly, build(repository.state.value, devices.current.value, null))

    private fun build(state: AppState, device: OutputDevice, preview: SoundStyle?): ActiveOutput {
        val setup = state.setupFor(device.key)
        val chain = SetupResolver.resolve(
            state, setup, preview ?: repository.style(setup.styleId), repository.profile(setup.profileId),
        )
        val curve = Chain.combine(chain)
        val bands = DynamicsProcessingRenderer(nBands = state.bandCount).render(curve)
        return ActiveOutput(device, state, chain, curve, bands, previewing = preview != null)
    }

    /**
     * Play [style] in place of the device's selected style (custom EQ live preview), or
     * null to return to the selection. Correction, tone and every safety layer still
     * apply, because only the style layer is swapped. Nothing is persisted.
     */
    fun setPreviewStyle(style: SoundStyle?) { previewStyle.value = style }

    val enabled = repository.state.map { it.enabled }

    private val override = MutableStateFlow<BandEqConfig?>(null)

    /**
     * What the engine should apply: normally the active output's config; during a
     * measurement an override (flat bypass for sweeps, correction-only for
     * verification). The service is the single owner of the engine and applies this.
     */
    val applied: StateFlow<BandEqConfig> = combine(active, override) { a, o -> o ?: a.bands }
        .stateIn(scope, SharingStarted.Eagerly, active.value.bands)

    fun setOverride(config: BandEqConfig?) { override.value = config }
}
