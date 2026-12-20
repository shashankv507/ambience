package dev.ambience.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ambience.audio.MicSource
import dev.ambience.data.DeviceSetup
import dev.ambience.data.SoundStyle
import dev.ambience.dsp.FilterSet
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.util.UUID

class AppViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    val repository = graph.repository
    val active = graph.active
    val engineStatus = graph.engine.status

    fun setEnabled(on: Boolean) {
        repository.updateState { it.copy(enabled = on) }
        if (on) EqService.start(getApplication())
    }

    fun updateSetup(transform: (DeviceSetup) -> DeviceSetup) =
        repository.updateSetup(active.value.device.key, transform)

    /** A new flat 10-band custom EQ with a unique "My EQ n" name. */
    fun newCustomStyle(): SoundStyle {
        val names = repository.allStyles().map { it.name }.toSet()
        val name = generateSequence(1) { it + 1 }.map { if (it == 1) "My EQ" else "My EQ $it" }.first { it !in names }
        val gains = List(10) { 0.0 }
        return repository.saveStyle(SoundStyle(UUID.randomUUID().toString(), name, FilterSet(name = name), gains).withGraphicGains(gains))
    }

    fun importProfile(uri: Uri, onResult: (String) -> Unit) = viewModelScope.launch {
        val message = withContext(Dispatchers.IO) {
            runCatching {
                val text = getApplication<Application>().contentResolver.openInputStream(uri)!!.use {
                    it.readBytes().decodeToString()
                }
                val p = repository.importProfile(text)
                "Imported \"${p.doc.name}\" (${p.doc.correction.filters.size} filters)"
            }.getOrElse { "Import failed: ${it.message}" }
        }
        onResult(message)
    }

    /** Engine frame duration experiment (ADR_008): persisted, effects re-created. */
    fun setEngineFrameMs(ms: Double) {
        repository.updateState { it.copy(engineFrameMs = ms) }
        graph.engine.setFrameDuration(ms)
        graph.engine.apply(graph.applied.value)
    }

    fun setMicSource(source: MicSource) {
        repository.updateState { it.copy(micSource = source.key) }
        graph.measurementIo.setSource(source)
    }

    fun reattach() {
        graph.engine.release()
        if (repository.state.value.enabled) {
            graph.engine.attachGlobal()
            graph.engine.apply(graph.applied.value)
        }
    }
}
