package dev.ambience.app.measure

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.response.Spectrum
import dev.ambience.acoustics.response.TimeWindow
import dev.ambience.app.EqService
import dev.ambience.app.graph
import dev.ambience.dsp.BandEqConfig
import dev.ambience.dsp.Grid
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter

/** One sweep of a stability run: how far its response sits from the first sweep, and its arrival time. */
data class StabilityPoint(val index: Int, val startS: Double, val deviationDb: Double, val delayMs: Double)

data class StabilityUi(val busy: Boolean = false, val points: List<StabilityPoint> = emptyList(), val error: String? = null)

/**
 * Plays [REPEATS] sweeps in one unbroken playback with the EQ off. If they stay within ~1 dB of each other
 * while separate playbacks differ by 3–5 dB, the variation comes from (re)starting the playback stream.
 */
class StabilityCheckViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private val _ui = MutableStateFlow(StabilityUi())
    val ui: StateFlow<StabilityUi> = _ui.asStateFlow()

    fun run() {
        if (_ui.value.busy) return
        viewModelScope.launch {
            _ui.value = StabilityUi(busy = true)
            try {
                ensureEngineAttached()
                val seq = SweepSequence(Sweeps.MEASUREMENT, repeats = REPEATS)
                graph.setOverride(BandEqConfig.bypass(graph.active.value.bands.limiter))
                val rec = try {
                    delay(600)
                    graph.measurementIo.playAndRecord(seq.signal(), seq.fs, tailS = Sweeps.TAIL_S) { }
                } finally { graph.setOverride(null) }
                val points = withContext(Dispatchers.Default) { analyze(rec.samples, seq) }
                save(rec.samples, rec.fs, rec.source, points)
                points.forEach { Log.i("Ambience", "stability: source=${rec.source} sweep ${it.index} t=${it.startS}s dev=${it.deviationDb} delay=${it.delayMs}") }
                _ui.value = StabilityUi(points = points)
            } catch (e: Exception) {
                _ui.value = StabilityUi(error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun analyze(samples: DoubleArray, seq: SweepSequence): List<StabilityPoint> {
        val mean = samples.average()
        val rec = DoubleArray(samples.size) { samples[it] - mean }
        val freqs = Grid.FrequencyGrid().freqs()
        val irs = seq.segments(rec).map { seq.sweep.extractIr(it) }
        val resp = irs.map { FractionalOctave(12.0).apply(Spectrum.irToResponse(it, freqs, TimeWindow())) }
        val start = (seq.warmup?.signal()?.size ?: 0).toDouble() / seq.fs
        val slotS = seq.sweep.signal().size.toDouble() / seq.fs
        return irs.indices.map { i ->
            StabilityPoint(i + 1, start + i * slotS, deviation(resp[i], resp[0]), (irs[i].delayS ?: 0.0) * 1000)
        }
    }

    /** RMS of the level-aligned (median) difference over 100 Hz–10 kHz. */
    private fun deviation(a: FrequencyResponse, b: FrequencyResponse): Double {
        val idx = a.freqs.indices.filter { a.freqs[it] in 100.0..10000.0 }
        val d = idx.map { a.db[it] - b.db[it] }.sorted()
        val med = d[d.size / 2]
        return kotlin.math.sqrt(d.sumOf { (it - med) * (it - med) } / d.size)
    }

    private suspend fun ensureEngineAttached() {
        if (!graph.repository.state.value.enabled) {
            graph.repository.updateState { it.copy(enabled = true) }
            EqService.start(getApplication())
        }
        withTimeoutOrNull(4000) {
            while (graph.engine.status.value.global?.attached != true && graph.engine.status.value.attachedCount == 0) delay(100)
        }
    }

    private suspend fun save(x: DoubleArray, fs: Int, source: String, points: List<StabilityPoint>) = withContext(Dispatchers.IO) {
        runCatching {
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            val dir = File(getApplication<Application>().filesDir, "measurements/stability-$stamp").apply { mkdirs() }
            File(dir, "recording.wav").writeBytes(Wav.writeFloat(FloatArray(x.size) { x[it].toFloat() }, fs))
            File(dir, "result.txt").writeText("source=$source\nrepeats=$REPEATS\n" +
                points.joinToString("\n") { "sweep=${it.index} t=${it.startS} dev_db=${it.deviationDb} delay_ms=${it.delayMs}" } + "\n")
        }
    }

    companion object { const val REPEATS = 8 }
}
