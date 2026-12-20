package dev.ambience.acoustics.session

import dev.ambience.acoustics.analysis.Analysis
import dev.ambience.acoustics.analysis.AnalysisContext
import dev.ambience.acoustics.analysis.AnalysisPass
import dev.ambience.acoustics.analysis.AnalysisReport
import dev.ambience.acoustics.analysis.AnalysisSettings
import dev.ambience.acoustics.analysis.RoomInfo
import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.fit.FitConstraints
import dev.ambience.acoustics.fit.Fitter
import dev.ambience.acoustics.fit.PeqFitter
import dev.ambience.acoustics.fit.TonalSettings
import dev.ambience.acoustics.fit.Tonal
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.Quality
import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.acoustics.measure.QualityThresholds
import dev.ambience.acoustics.response.Averager
import dev.ambience.acoustics.response.MicCalibration
import dev.ambience.acoustics.response.PowerAverage
import dev.ambience.acoustics.response.RoomEqSmoothing
import dev.ambience.acoustics.response.Smoother
import dev.ambience.acoustics.response.Spectrum
import dev.ambience.acoustics.response.TimeWindow
import dev.ambience.acoustics.response.Window
import dev.ambience.acoustics.target.HouseCurve
import dev.ambience.acoustics.target.RolloffTarget
import dev.ambience.acoustics.target.TargetCurve
import dev.ambience.acoustics.target.Targets
import dev.ambience.dsp.Grid
import java.time.Instant
import java.time.temporal.ChronoUnit

data class SessionConfig(
    val excitation: LogSweep = LogSweep(),
    val grid: Grid.FrequencyGrid = Grid.DEFAULT,
    val window: Window = TimeWindow(),
    val averager: Averager = PowerAverage,
    val fitSmoother: Smoother = RoomEqSmoothing(),
    val irLengthS: Double = 1.0,
    val thresholds: QualityThresholds = QualityThresholds(),
    val analysis: AnalysisSettings = AnalysisSettings(),
)

class Measurement(val label: String, val ir: ImpulseResponse, val response: FrequencyResponse, val quality: QualityReport)

/** Tighten [base] with what analysis learned: speaker limit, modal range, protected nulls. */
fun deriveConstraints(report: AnalysisReport, base: FitConstraints = FitConstraints()): FitConstraints {
    val upper = report.correctionUpperHz ?: base.fMax
    return base.copy(
        fMax = maxOf(upper, base.fMin * 2),
        lowLimitHz = base.lowLimitHz ?: report.lowCutoffHz,
        protectedBands = base.protectedBands + report.protectedBands.map { listOf(it.first, it.second) },
    )
}

/** Recordings → measurements → analysis → [RoomProfile]; the wizard drives it step by step. */
class MeasurementSession(
    val config: SessionConfig = SessionConfig(),
    val calibration: MicCalibration? = null,
    val room: RoomInfo? = null,
    val device: Map<String, String> = emptyMap(),
) {
    private val freqs = config.grid.freqs()
    private val _measurements = mutableListOf<Measurement>()
    val measurements: List<Measurement> get() = _measurements

    /** Analyse one recording at the excitation's rate (mono; DC removed here). */
    fun process(recording: DoubleArray, fs: Int, label: String = "Position ${_measurements.size + 1}"): Measurement {
        val ex = config.excitation
        require(fs == ex.fs) { "recording rate $fs Hz differs from sweep rate ${ex.fs} Hz" }
        val mean = recording.average()
        val rec = DoubleArray(recording.size) { recording[it] - mean }
        val ir = ex.extractIr(rec, config.irLengthS)
        val quality = Quality.assess(rec, ir, ex.fs, ex.preSilenceS, config.thresholds, sweep = ex)
        var resp = Spectrum.irToResponse(ir, freqs, config.window)
        calibration?.let { resp = it.apply(resp) }
        return Measurement(label, ir, resp, quality)
    }

    fun add(m: Measurement): Measurement = m.also { _measurements += it }

    fun addRecording(recording: DoubleArray, fs: Int, label: String? = null) =
        add(process(recording, fs, label ?: "Position ${_measurements.size + 1}"))

    fun remove(label: String) { _measurements.removeAll { it.label == label } }

    fun average(weights: List<Double>? = null): FrequencyResponse {
        require(_measurements.isNotEmpty()) { "no measurements in session" }
        return config.averager.combine(_measurements.map { it.response }, weights)
    }

    fun analyze(passes: List<AnalysisPass> = Analysis.DEFAULT_PASSES.map { it.second }): AnalysisReport {
        val ctx = AnalysisContext(average(), _measurements.map { it.response }, _measurements.map { it.ir },
            _measurements.map { it.quality }, room, config.analysis)
        return Analysis.run(ctx, passes)
    }

    fun buildProfile(
        name: String,
        target: TargetCurve = HouseCurve(),
        constraints: FitConstraints = FitConstraints(fs = config.excitation.fs),
        fitter: Fitter = PeqFitter(),
        report: AnalysisReport = analyze(),
        followSpeakerRolloff: Boolean = true,
        useAnalysisLimits: Boolean = true,
        /** Null skips the tone layer (room-mode correction only). */
        tone: TonalSettings? = TonalSettings(),
    ): RoomProfile {
        val c = if (useAnalysisLimits) deriveConstraints(report, constraints) else constraints
        val cutoff = report.lowCutoffHz
        val t = if (followSpeakerRolloff && cutoff != null && cutoff > freqs[0] * 1.01) RolloffTarget(target, cutoff) else target
        val measured = config.fitSmoother.apply(average())
        val targetDb = Targets.align(t.evaluate(measured.freqs), measured, config.analysis.referenceBand)
        val result = fitter.fit(measured, targetDb, c)
        val avg = average()
        val toneFit = tone?.let { Tonal.fit(avg, t.evaluate(avg.freqs), result.filters, c, it, calibrated = calibration != null) }
        return RoomProfile(
            name, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), measured, targetDb, t, result.filters, c,
            report, result.metrics, result.predicted, _measurements.size, config.excitation, device, room, calibration?.micId, toneFit,
        )
    }
}
