package dev.ambience.app

import android.app.Application
import android.net.Uri
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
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

    fun newGraphicStyle(name: String): SoundStyle =
        repository.saveStyle(SoundStyle(UUID.randomUUID().toString(), name, FilterSet(), List(10) { 0.0 })
            .withGraphicGains(List(10) { 0.0 }))

    fun newParametricStyle(name: String): SoundStyle =
        repository.saveStyle(SoundStyle(UUID.randomUUID().toString(), name, FilterSet(name = name)))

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

    fun reattach() {
        graph.engine.release()
        if (repository.state.value.enabled) {
            graph.engine.attachGlobal()
            graph.engine.apply(graph.applied.value)
        }
    }
}
