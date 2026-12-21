package dev.ambience.app.measure

import android.app.Application
import android.os.Build
import androidx.lifecycle.AndroidViewModel
import androidx.lifecycle.viewModelScope
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.io.Wav
import dev.ambience.acoustics.measure.Noise
import kotlin.math.log10
import kotlin.math.max
import kotlin.math.pow
import dev.ambience.acoustics.response.PowerAverage
import dev.ambience.acoustics.session.Measurement
import dev.ambience.acoustics.session.MeasurementSession
import dev.ambience.acoustics.session.Planner
import dev.ambience.acoustics.session.TopUp
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.app.ui.planLine
import dev.ambience.acoustics.session.RoomProfile
import dev.ambience.acoustics.session.SessionConfig
import dev.ambience.acoustics.session.RegionVerifier
import dev.ambience.acoustics.session.Verification
import dev.ambience.app.EqService
import dev.ambience.app.graph
import dev.ambience.audio.Recording
import dev.ambience.dsp.BandEqConfig
import dev.ambience.dsp.Chain
import dev.ambience.dsp.ChainConfig
import dev.ambience.dsp.DynamicsProcessingRenderer
import dev.ambience.dsp.Layers
import java.io.File
import java.time.LocalDateTime
import java.time.format.DateTimeFormatter
import kotlinx.coroutines.Dispatchers
import kotlinx.coroutines.delay
import kotlinx.coroutines.flow.MutableStateFlow
import kotlinx.coroutines.flow.StateFlow
import kotlinx.coroutines.flow.update
import kotlinx.coroutines.launch
import kotlinx.coroutines.withContext
import kotlinx.coroutines.withTimeoutOrNull

/**
 * Drives the measurement wizard: level check → positions → analysis → save → verify.
 * All sweeps play with our EQ bypassed (override), except verification, which plays
 * through the room correction alone.
 */
class MeasureViewModel(app: Application) : AndroidViewModel(app) {
    private val graph = app.graph
    private val io = graph.measurementIo
    private val stamp = LocalDateTime.now().format(DateTimeFormatter.ofPattern("yyyyMMdd-HHmmss"))
    private val recordingsDir = File(app.filesDir, "measurements/$stamp")
    private val device = graph.active.value.device
    private val session = MeasurementSession(
        SessionConfig(excitation = Sweeps.MEASUREMENT_BASE),
        device = mapOf("output" to device.name, "output_key" to device.key, "phone" to Build.MODEL),
    )
    private var profile: RoomProfile? = null
    private var levelChecks = 0
    /** The measurement sweep planned from the latest level check (ADR_013); plain until then. */
    private var planned: SweepSequence = Sweeps.MEASUREMENT_SEQUENCE
    private val topUps = mutableMapOf<String, TopUp>()

    private val _ui = MutableStateFlow(MeasureUi(outputName = device.name, micDescription = describeMic()))
    val ui: StateFlow<MeasureUi> = _ui

    fun checkLevel() = run("Listening to the room (4 s, stay quiet)…") {
        captureNoise()
        _ui.update { it.copy(busy = "Playing a short test sweep…") }
        val rec = sweep(Sweeps.LEVEL_CHECK.signal(), Sweeps.LEVEL_CHECK.fs, bypass = true)
        val m = withContext(Dispatchers.Default) {
            MeasurementSession(SessionConfig(excitation = Sweeps.LEVEL_CHECK)).process(rec.samples, rec.fs)
        }
        val playback = LevelCheck.playback(rec.samples, rec.fs, Sweeps.LEVEL_CHECK, m.quality.delayS)
        val level = LevelCheck.judge(m.quality, phoneSpeaker = device.kind == "speaker", playback = playback)
        levelChecks += 1
        save(rec, "Level check $levelChecks")
        android.util.Log.i("Ambience", "level check $levelChecks: ${level.verdict} playback=$playback quality=${m.quality}")
        // Plan the measurement sweep from this recording, unless it heard nothing usable.
        val plan = if (level.verdict == LevelVerdict.NO_SIGNAL || level.verdict == LevelVerdict.TOO_LOUD) null else
            withContext(Dispatchers.Default) {
                runCatching { Planner.planSweep(Sweeps.MEASUREMENT_BASE, m, Sweeps.MEASUREMENT_SEQUENCE.repeats) }.getOrNull()
            }
        planned = Sweeps.MEASUREMENT_SEQUENCE.copy(sweep = plan?.sweep ?: Sweeps.MEASUREMENT_BASE)
        android.util.Log.i("Ambience", "sweep plan: shaped=${plan?.shaped} weights=${plan?.sweep?.shapeWeights} predicted=${plan?.regionUDb}")
        _ui.update { it.copy(step = Step.LEVEL, level = level, sweepPlan = plan?.let(::planLine)) }
    }

    fun measurePosition() = run("Measuring position ${session.measurements.size + 1}…") {
        val seq = planned
        val rec = sweep(seq.signal(), seq.fs, bypass = true)
        val label = "Position ${session.measurements.size + 1}"
        val m = withContext(Dispatchers.Default) { session.processSequence(rec.samples, rec.fs, seq, label) }
        android.util.Log.i("Ambience", "$label: sweeps=${m.quality.sweeps} spread=${m.quality.repeatRmsDb} delay=${m.quality.delayS} issues=${m.quality.issues}")
        save(rec, label)
        session.add(m)
        offerTopUp(m)
        refreshPositions()
    }

    /** Plays the follow-up offered for [label] and merges it into that position (ADR_013). */
    fun topUp(label: String) = run("Improving $label…") {
        val t = topUps[label] ?: return@run
        val rec = sweep(t.sequence.signal(), t.sequence.fs, bypass = true)
        val m = withContext(Dispatchers.Default) { session.addTopUp(label, rec.samples, rec.fs, t.sequence) }
        android.util.Log.i("Ambience", "$label top-up (${t.cause}, ${t.regions}): predicted=${t.regionUDb} got=${m.quality.regions.associate { it.name to it.uncertaintyDb }}")
        save(rec, "$label top-up ${m.parts.size - 1}")
        offerTopUp(m)
        refreshPositions()
    }

    private suspend fun offerTopUp(m: Measurement) {
        val t = if (m.parts.size > Sweeps.MAX_TOP_UPS) null else
            withContext(Dispatchers.Default) { runCatching { Planner.planTopUp(m, Sweeps.MEASUREMENT_SEQUENCE) }.getOrNull() }
        if (t == null) topUps.remove(m.label) else topUps[m.label] = t
    }

    fun removePosition(label: String) { session.remove(label); topUps.remove(label); refreshPositions() }

    fun analyze(name: String) = run("Analysing the room…") {
        val p = withContext(Dispatchers.Default) { session.buildProfile(name) }
        profile = p
        val f = p.measured.freqs
        _ui.update {
            it.copy(step = Step.RESULT, verify = null, savedProfileId = null, result = ProfileResult(
                p.name, Curve(f, p.measured.db), Curve(f, p.targetDb), Curve(f, p.predicted.db), p.report.findings,
                p.fitMetrics, p.correction, p.constraints.lowLimitHz, p.constraints.fMax, p.tone?.let { t ->
                    val tf = t.measured.freqs
                    ToneResult(Curve(tf, t.measured.db), Curve(tf, t.targetDb), Curve(tf, t.predicted.db), t.filters, t.metrics,
                        t.constraints.fMin, t.constraints.fMax)
                }, regionMedians(f, p.measuredUncertaintyDb)))
        }
    }

    /** Stores the profile and turns it on for the output that was measured. */
    fun saveProfile() = run("Saving…") {
        val p = profile ?: return@run
        val stored = graph.repository.importProfile(p.toDocument())
        graph.repository.updateSetup(device.key) { it.copy(profileId = stored.id, correctionEnabled = true, toneEnabled = true) }
        _ui.update { it.copy(savedProfileId = stored.id) }
    }

    /** Re-measures at the main position with only the room and tone corrections active, and compares with the predictions. */
    fun verify() = run("Checking the correction…") {
        val p = profile ?: return@run
        ensureEngineAttached()
        val state = graph.repository.state.value
        val tone = p.tone?.filters?.takeIf { it.filters.isNotEmpty() }
        val layers = listOfNotNull(Layers.correction(p.correction), tone?.let { Layers.tone(it) })
        val curve = Chain.combine(ChainConfig(layers, state.safety))
        val seq = planned
        val rec = sweep(seq.signal(), seq.fs, bypass = false, config = DynamicsProcessingRenderer(nBands = state.bandCount).render(curve))
        save(rec, "Verification")
        val v = withContext(Dispatchers.Default) {
            val m = MeasurementSession(SessionConfig(excitation = Sweeps.MEASUREMENT_BASE)).processSequence(rec.samples, rec.fs, seq, "Verification")
            val after = PowerAverage.combine(listOf(m.response))
            val result = Verification.verify(p, after, includeTone = tone != null)
            val toneCheck = p.tone?.takeIf { tone != null }?.let { t ->
                Verification.verifyTone(t, after)?.let { tv ->
                    val tf = t.measured.freqs
                    val a = dev.ambience.acoustics.response.FractionalOctave(3.0).apply(after.interpolate(tf)).db
                    // Same level alignment as verifyTone, so the curves overlay.
                    val w = dev.ambience.acoustics.fit.FitMetrics.evaluationWeights(tf, t.constraints)
                    val off = tf.indices.sumOf { w[it] * (a[it] - t.predicted.db[it]) } / w.sum()
                    ToneCheck(Curve(tf, t.measured.db), Curve(tf, DoubleArray(a.size) { a[it] - off }), Curve(tf, t.predicted.db),
                        tv.rmsBeforeDb, tv.rmsAfterDb, tv.predictionErrorRmsDb, tv.improved)
                }
            }
            val f = p.measured.freqs
            val smoothed = dev.ambience.acoustics.response.RoomEqSmoothing().apply(after.interpolate(f))
            // Per region, against the main position's own uncorrected measurement (same spot, so only the correction differs).
            val main = session.measurements.firstOrNull()
            val regions = RegionVerifier.verify(p, after, m.regionalUncertaintyDb(), includeTone = tone != null,
                before = main?.response, beforeUncertaintyDb = main?.regionalUncertaintyDb())
                .map { RegionCheck(it.name, it.rmsBeforeDb, it.rmsAfterDb, it.uncertaintyDb, it.peaksOnly, it.verdict) }
            VerifyResult(Curve(f, p.measured.db), Curve(f, smoothed.db), Curve(f, p.predicted.db),
                result.peakRmsBeforeDb, result.peakRmsAfterDb, result.predictionErrorRmsDb, result.improved, toneCheck, regions)
        }
        _ui.update { it.copy(verify = v) }
    }

    private fun regionMedians(f: DoubleArray, u: DoubleArray?): List<Pair<String, Double>> = u?.let {
        Regions.DEFAULT.mapNotNull { r ->
            val v = f.indices.filter { i -> f[i] >= r.fLo && f[i] < r.fHi }.map { i -> u[i] }.sorted()
            if (v.isEmpty()) null else r.name to v[v.size / 2]
        }
    } ?: emptyList()

    fun dismissError() = _ui.update { it.copy(error = null) }

    fun back() = _ui.update { it.copy(step = Step.entries[maxOf(it.step.ordinal - 1, 0)]) }

    fun goTo(step: Step) = _ui.update { it.copy(step = step) }

    // -- internals ---------------------------------------------------------------

    private suspend fun sweep(signal: DoubleArray, fs: Int, bypass: Boolean, config: BandEqConfig? = null): Recording {
        val override = config ?: if (bypass) BandEqConfig.bypass(graph.active.value.bands.limiter) else null
        graph.setOverride(override)
        try {
            delay(400) // let the service apply the override before the sweep starts
            return io.playAndRecord(signal, fs, tailS = Sweeps.TAIL_S) { lvl -> _ui.update { it.copy(input = lvl) } }
        } finally {
            graph.setOverride(null)
            _ui.update { it.copy(input = null) }
        }
    }

    /** Records [Sweeps.NOISE_S] of silence through the same path as the sweeps and profiles it per region. */
    private suspend fun captureNoise() {
        val fs = Sweeps.MEASUREMENT.fs
        val rec = sweep(DoubleArray((Sweeps.NOISE_S * fs).toInt()), fs, bypass = true)
        val skip = (0.5 * fs).toInt() // output start-up transients
        val prof = withContext(Dispatchers.Default) { session.setNoise(rec.samples.copyOfRange(skip, rec.samples.size), fs) }
        val regions = Regions.DEFAULT.map { r ->
            val sum = prof.bandsHz.indices.filter { prof.bandsHz[it] >= r.fLo && prof.bandsHz[it] < r.fHi }
                .sumOf { 10.0.pow(prof.bandLevelDb[it] / 10) }
            r.name to 10 * log10(max(sum, 1e-30))
        }
        val bursty = prof.bandsHz.indices.filter { prof.stationarityDb[it] > Noise.BURSTY_DB }.map { prof.bandsHz[it] }
        save(rec, "Room noise")
        android.util.Log.i("Ambience", "noise: regions=$regions bursty=$bursty")
        _ui.update { it.copy(noise = NoiseSummary(regions, bursty, prof.durationS)) }
    }

    private suspend fun ensureEngineAttached() {
        if (!graph.repository.state.value.enabled) {
            graph.repository.updateState { it.copy(enabled = true) }
            EqService.start(getApplication())
        }
        withTimeoutOrNull(4000) { while (graph.engine.status.value.global?.attached != true && graph.engine.status.value.attachedCount == 0) delay(100) }
    }

    private fun refreshPositions() = _ui.update { ui ->
        ui.copy(step = Step.POSITIONS, positions = session.measurements.map { it.toResult() })
    }

    private fun Measurement.toResult(): PositionResult {
        val smoothed = dev.ambience.acoustics.response.FractionalOctave(12.0).apply(response)
        val offer = topUps[label]?.let { TopUpOffer(it.regions, it.cause, it.durationS, it.regionUDb) }
        return PositionResult(label, quality, Curve(smoothed.freqs, smoothed.db), offer, maxOf(parts.size, 1))
    }

    private suspend fun save(rec: Recording, label: String) = withContext(Dispatchers.IO) {
        runCatching {
            recordingsDir.mkdirs()
            File(recordingsDir, label.lowercase().replace(' ', '_') + ".wav")
                .writeBytes(Wav.writeFloat(FloatArray(rec.samples.size) { rec.samples[it].toFloat() }, rec.fs))
        }
    }

    private fun describeMic(): String {
        val mic = io.microphones().firstOrNull() ?: return "No microphone found"
        return mic.name + if (mic.unprocessed) " (raw input)" else " (processed input: bass readings less reliable)"
    }

    private fun run(busy: String, block: suspend () -> Unit) {
        if (_ui.value.busy != null) return
        viewModelScope.launch {
            _ui.update { it.copy(busy = busy, error = null) }
            try { block() } catch (e: Exception) {
                _ui.update { it.copy(error = e.message ?: e.javaClass.simpleName) }
            } finally { _ui.update { it.copy(busy = null) } }
        }
    }
}
