package dev.ambience.app.measure

import android.app.Application
import android.util.Log
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.response.FractionalOctave
import dev.ambience.acoustics.session.EngineCheck
import dev.ambience.acoustics.session.EngineCheckResult
import dev.ambience.acoustics.session.MeasurementSession
import dev.ambience.acoustics.session.SessionConfig
import dev.ambience.app.EqService
import dev.ambience.app.graph
import dev.ambience.audio.Recording
import dev.ambience.dsp.BandEqConfig
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.asStateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlin.math.sqrt

data class EngineCheckUi(
    val busy: String? = null,
    val result: EngineCheckResult? = null,
    /** RMS difference between the two bypassed sweeps: the measurement's own noise floor. */
    val repeatabilityDb: Double? = null,
    /** Same, per region at each region's smoothing (PLAN_002): what the check can resolve in each range. */
    val repeatabilityByRegion: List<Pair<String, Double>> = emptyList(),
    val savedTo: String? = null,
    val error: String? = null,
)

/**
 * Measures how the engine really applies band gains (ADR_008): bypass, test pattern,
 * bypass again, all at one mic position. The two bypass runs bound the measurement noise.
 */
class EngineCheckViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private val io = graph.measurementIo
    private val _ui = MutableStateFlow(EngineCheckUi())
    val ui: StateFlow<EngineCheckUi> = _ui.asStateFlow()

    fun run() {
        if (_ui.value.busy != null) return
        viewModelScope.launch {
            _ui.value = EngineCheckUi(busy = "Starting the EQ engine…")
            try {
                ensureEngineAttached()
                val limiter = graph.active.value.bands.limiter
                val test = EngineCheck.testConfig(limiter, graph.engine.status.value.bandCount)
                // One held output stream for all three, so they meet the same Bluetooth link state.
                val (a, b, c) = io.holdingOutput {
                    delay(1500)
                    Triple(sweep("Sweep 1 of 3 (EQ off)", BandEqConfig.bypass(limiter)),
                        sweep("Sweep 2 of 3 (test pattern)", test),
                        sweep("Sweep 3 of 3 (EQ off)", BandEqConfig.bypass(limiter)))
                }
                _ui.update { it.copy(busy = "Analysing…") }
                val (result, rep) = withContext(Dispatchers.Default) { analyze(a, b, c, test) }
                val byRegion = withContext(Dispatchers.Default) { regionRepeatability(a, c) }
                val dir = save(listOf(a, b, c), result, rep, graph.engine.status.value.frameMs)
                val frame = graph.engine.status.value.frameMs
                Log.i("Ambience", "engine check: frame=${frame}ms source=${a.source} ${result.verdict} rms=${result.rmsDb} fit=${result.fitRmsDb} repeat=$rep regions=$byRegion")
                _ui.value = EngineCheckUi(result = result, repeatabilityDb = rep, repeatabilityByRegion = byRegion, savedTo = dir)
            } catch (e: Exception) {
                _ui.value = EngineCheckUi(error = e.message ?: e.javaClass.simpleName)
            }
        }
    }

    private fun analyze(a: Recording, b: Recording, c: Recording, test: BandEqConfig): Pair<EngineCheckResult, Double> {
        fun response(r: Recording) = MeasurementSession(SessionConfig(excitation = Sweeps.MEASUREMENT))
            .processSequence(r.samples, r.fs, Sweeps.MEASUREMENT_SEQUENCE).response
        val ra = response(a); val rb = response(b); val rc = response(c)
        val f = ra.freqs
        val rcI = rc.interpolate(f).db
        val bypass = FrequencyResponse(f, DoubleArray(f.size) { (ra.db[it] + rcI[it]) / 2 })
        val sel = f.indices.filter { f[it] >= EngineCheck.CHECK_BAND.first && f[it] <= EngineCheck.CHECK_BAND.second }
        val d = sel.map { ra.db[it] - rcI[it] }
        val mean = d.average()
        val rep = sqrt(d.sumOf { (it - mean) * (it - mean) } / d.size)
        return EngineCheck.analyze(bypass, rb, test) to rep
    }

    /** RMS difference of the two EQ-off runs per region, smoothed at the region's resolution, level-aligned over 200 Hz–5 kHz. */
    private fun regionRepeatability(a: Recording, c: Recording): List<Pair<String, Double>> {
        fun response(r: Recording) = MeasurementSession(SessionConfig(excitation = Sweeps.MEASUREMENT))
            .processSequence(r.samples, r.fs, Sweeps.MEASUREMENT_SEQUENCE).response
        val ra = response(a); val rc = response(c).interpolate(ra.freqs)
        val f = ra.freqs
        return Regions.DEFAULT.map { reg ->
            val sa = FractionalOctave(reg.fraction).apply(ra).db
            val sc = FractionalOctave(reg.fraction).apply(rc).db
            val d = DoubleArray(f.size) { sa[it] - sc[it] }
            val mid = f.indices.filter { f[it] in 200.0..5000.0 }.map { d[it] }.sorted()
            val off = mid[mid.size / 2]
            val idx = f.indices.filter { f[it] >= reg.fLo && f[it] < reg.fHi }
            reg.name to sqrt(idx.sumOf { (d[it] - off) * (d[it] - off) } / idx.size)
        }
    }

    private suspend fun sweep(label: String, config: BandEqConfig): Recording {
        _ui.update { it.copy(busy = label) }
        graph.setOverride(config)
        try {
            delay(600) // let the service push the config before the sweep starts
            val s = Sweeps.MEASUREMENT_SEQUENCE // warm-up + averaged pair: steadier than one cold sweep
            return io.playAndRecord(s.signal(), s.fs, tailS = Sweeps.TAIL_S) { }
        } finally {
            graph.setOverride(null)
        }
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

    private suspend fun save(recs: List<Recording>, r: EngineCheckResult, rep: Double, frameMs: Double): String? = withContext(Dispatchers.IO) {
        runCatching {
            val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
            val dir = File(getApplication<Application>().filesDir, "measurements/engine-check-$stamp").apply { mkdirs() }
            listOf("bypass_1", "test", "bypass_2").zip(recs).forEach { (name, rec) ->
                File(dir, "$name.wav").writeBytes(Wav.writeFloat(FloatArray(rec.samples.size) { rec.samples[it].toFloat() }, rec.fs))
            }
            File(dir, "result.txt").writeText(
                "frame_ms=$frameMs\nsource=${recs[0].source}\nverdict=${r.verdict}\nrms_db=${r.rmsDb}\nfit_rms_db=${r.fitRmsDb}\noffset_db=${r.offsetDb}\nrepeatability_db=$rep\n",
            )
            dir.path
        }.getOrNull()
    }
}
