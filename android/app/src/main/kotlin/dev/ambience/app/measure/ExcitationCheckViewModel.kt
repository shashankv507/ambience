package dev.ambience.app.measure

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.session.ExcitationCheck
import dev.ambience.acoustics.session.ExcitationCheckPlan
import dev.ambience.acoustics.session.ExcitationCheckResult
import dev.ambience.app.graph
import dev.ambience.dsp.BandEqConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

data class ExcitationCheckUi(val busy: String? = null, val result: ExcitationCheckResult? = null, val error: String? = null)

/**
 * Cross-excitation check (PLAN_002 P5): sweeps, pink noise and a multitone in one playback with the EQ off,
 * compared per region. Tells whether the chain (Bluetooth codec, speaker DSP) treats a sweep like music.
 * Saves the recording so it can be re-analysed.
 */
class ExcitationCheckViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private val _ui = MutableStateFlow(ExcitationCheckUi())
    val ui: StateFlow<ExcitationCheckUi> = _ui.asStateFlow()
    val plan = ExcitationCheckPlan.forSweep(Sweeps.MEASUREMENT)
    val durationS: Double by lazy { plan.signal().size.toDouble() / plan.fs }

    fun run() {
        if (_ui.value.busy != null) return
        viewModelScope.launch {
            _ui.value = ExcitationCheckUi(busy = "Playing sweeps, then noise, then tones…")
            try {
                graph.ensureEngineAttached(getApplication())
                graph.setOverride(BandEqConfig.bypass(graph.active.value.bands.limiter))
                val rec = try {
                    delay(600)
                    graph.measurementIo.playAndRecord(plan.signal(), plan.fs, tailS = Sweeps.TAIL_S) { }
                } finally { graph.setOverride(null) }
                _ui.value = ExcitationCheckUi(busy = "Comparing…")
                val result = withContext(Dispatchers.Default) { ExcitationCheck.run(plan, rec.samples, rec.fs) }
                save(rec.samples, rec.fs, rec.source, result)
                _ui.value = ExcitationCheckUi(result = result)
            } catch (e: Exception) {
                _ui.value = ExcitationCheckUi(error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private suspend fun save(x: DoubleArray, fs: Int, source: String, r: ExcitationCheckResult) = withContext(Dispatchers.IO) {
        val lines = buildList {
            add("source=$source verdict=${r.verdict} offset_db=${r.offsetDb} drift_ppm=${r.driftPpm}")
            r.regions.forEach { g ->
                add("region=${g.name} pink=${g.pink?.medianDb} multitone=${g.multitone?.medianDb} limit=${g.pink?.limitDb} " +
                    "gap_nonlinear=${g.gap?.nonlinearDb} gap_noise=${g.gap?.noiseDb} gap_limited=${g.gap?.nonlinearLimited} " +
                    "sweep_thd=${g.sweepDistortionPct} thd_limited=${g.sweepDistortionLimited}")
            }
        }
        lines.forEach { Log.i("Ambience", "excitation: $it") }
        runCatching {
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            val dir = File(getApplication<Application>().filesDir, "measurements/excitation-$stamp").apply { mkdirs() }
            File(dir, "recording.wav").writeBytes(Wav.writeFloat(FloatArray(x.size) { x[it].toFloat() }, fs))
            File(dir, "result.txt").writeText(lines.joinToString("\n") + "\n")
        }
    }
}
