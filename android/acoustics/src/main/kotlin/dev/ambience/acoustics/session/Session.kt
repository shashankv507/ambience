package dev.ambience.acoustics.session

import dev.ambience.acoustics.analysis.Analysis
import dev.ambience.acoustics.analysis.AnalysisContext
import dev.ambience.acoustics.analysis.AnalysisPass
import dev.ambience.acoustics.analysis.AnalysisReport
import dev.ambience.acoustics.analysis.AnalysisSettings
import dev.ambience.acoustics.analysis.RoomInfo
import dev.ambience.acoustics.core.FrequencyResponse
import dev.ambience.acoustics.core.ImpulseResponse
import dev.ambience.acoustics.core.Region
import dev.ambience.acoustics.core.Regions
import dev.ambience.acoustics.fit.FitConstraints
import dev.ambience.acoustics.fit.Fitter
import dev.ambience.acoustics.fit.PeqFitter
import dev.ambience.acoustics.fit.TonalSettings
import dev.ambience.acoustics.fit.Tonal
import dev.ambience.acoustics.measure.Drift
import dev.ambience.acoustics.measure.DriftEstimate
import dev.ambience.acoustics.measure.LogSweep
import dev.ambience.acoustics.measure.Noise
import dev.ambience.acoustics.measure.NoiseProfile
import dev.ambience.acoustics.measure.HarmonicDistortion
import dev.ambience.acoustics.measure.HarmonicDistortions
import dev.ambience.acoustics.measure.Quality
import dev.ambience.acoustics.measure.QualityReport
import dev.ambience.acoustics.measure.QualityThresholds
import dev.ambience.acoustics.measure.Robust
import dev.ambience.acoustics.measure.SweepSequence
import dev.ambience.acoustics.measure.Uncertainty
import dev.ambience.acoustics.response.Averager
import dev.ambience.acoustics.response.FractionalOctave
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
import kotlin.math.abs
import kotlin.math.log10
import kotlin.math.pow

data class SessionConfig(
    val excitation: LogSweep = LogSweep(),
    val grid: Grid.FrequencyGrid = Grid.DEFAULT,
    val window: Window = TimeWindow(),
    val averager: Averager = PowerAverage,
    val fitSmoother: Smoother = RoomEqSmoothing(),
    val irLengthS: Double = 1.0,
    val thresholds: QualityThresholds = QualityThresholds(),
    val analysis: AnalysisSettings = AnalysisSettings(),
    /** Estimate and remove recorder clock drift (ADR_012). */
    val compensateDrift: Boolean = true,
)

/** The regions a sweep measures, clipped to its range (a band-limited sweep has no top treble). */
fun sweptRegions(sweep: LogSweep, regions: List<Region> = Regions.DEFAULT): List<Region> =
    regions.filter { it.fLo < sweep.fEnd && it.fHi > sweep.fStart }
        .map { it.copy(fLo = maxOf(it.fLo, sweep.fStart), fHi = minOf(it.fHi, sweep.fEnd)) }

private fun QualityReport.withDrift(dr: DriftEstimate?): QualityReport =
    if (dr == null || dr.bands == 0) this else copy(driftPpm = dr.ppm, driftMethod = if (dr.applied) dr.method else null)

private class NoiseModel(val floorDb: DoubleArray, val tEffS: DoubleArray, val sweepsDb: List<DoubleArray>?, val nAvg: Int)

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
        val dr = if (config.compensateDrift) Drift.estimate(ex, rec, config.irLengthS) else null
        val sw = if (dr != null) ex.stretched(dr.drift) else ex
        val ir = sw.extractIr(rec, config.irLengthS)
        val quality = Quality.assess(rec, ir, sw.fs, sw.preSilenceS, config.thresholds, sweep = sw).withDrift(dr)
        val dist = HarmonicDistortions.measure(sw, listOf(rec), listOf(ir.sourcePeakIndex ?: ir.peakIndex), freqs)
        return finish(label, ir, response(ir, dr?.drift ?: 0.0), quality, noiseModel(sw, listOf(rec), listOf(ir), null), ex, dist)
    }

    /** Profile a few seconds of room silence captured before measuring (reported; P4 plans sweeps from it). */
    var noise: NoiseProfile? = null
        private set

    fun setNoise(recording: DoubleArray, fs: Int): NoiseProfile {
        require(fs == config.excitation.fs) { "recording rate $fs Hz differs from sweep rate ${config.excitation.fs} Hz" }
        return Noise.profile(recording, fs, freqs, config.grid.pointsPerOctave).also { noise = it }
    }

    private fun noiseModel(sweep: LogSweep, recs: List<DoubleArray>, irs: List<ImpulseResponse>, sweepsDb: List<DoubleArray>?): NoiseModel {
        val energy = Uncertainty.windowEnergy(config.window as? TimeWindow ?: TimeWindow(), irs[0], freqs)
        val sum = DoubleArray(freqs.size)
        recs.indices.forEach { i ->
            val prof = Noise.profile(sweep.residual(recs[i], irs[i]), sweep.fs, freqs, config.grid.pointsPerOctave)
            val fl = Uncertainty.noiseFloorDb(prof, sweep, recs[i].size, energy, freqs)
            for (j in sum.indices) sum[j] += 10.0.pow(fl[j] / 10)
        }
        val floor = DoubleArray(freqs.size) { 10 * log10(sum[it] / recs.size) }
        return NoiseModel(floor, energy.tEffS, sweepsDb?.takeIf { it.size > 1 }, irs.size)
    }

    private fun finish(label: String, ir: ImpulseResponse, response: FrequencyResponse, quality: QualityReport, noise: NoiseModel,
                       sweep: LogSweep, distortion: HarmonicDistortion? = null): Measurement {
        val regions = HarmonicDistortions.withDistortion(
            Uncertainty.regionQuality(freqs, response.db, noise.floorDb, noise.tEffS, noise.nAvg, noise.sweepsDb, sweptRegions(sweep)),
            distortion)
        var resp = response
        var floor = noise.floorDb
        var sweeps = noise.sweepsDb
        calibration?.let { cal ->
            val calibrated = cal.apply(resp)
            val shift = DoubleArray(freqs.size) { calibrated.db[it] - resp.db[it] }
            resp = calibrated
            floor = DoubleArray(freqs.size) { floor[it] + shift[it] }
            sweeps = sweeps?.map { s -> DoubleArray(s.size) { s[it] + shift[it] } }
        }
        val q = quality.copy(regions = regions, issues = quality.issues + Quality.regionIssues(regions, config.thresholds) +
            Quality.distortionIssues(regions))
        return Measurement(label, ir, resp, q, floor, noise.tEffS, sweeps, noise.nAvg, sweep = sweep)
    }

    /**
     * One position measured with repeated sweeps in one playback ([SweepSequence]; Python `add_sequence`).
     * Coherent IR average when arrivals coincide, else power average of per-sweep responses.
     */
    fun processSequence(recording: DoubleArray, fs: Int, sequence: SweepSequence,
                        label: String = "Position ${_measurements.size + 1}", known: DriftEstimate? = null): Measurement {
        val nominal = sequence.sweep
        require(fs == nominal.fs) { "recording rate $fs Hz differs from sweep rate ${nominal.fs} Hz" }
        val mean = recording.average()
        val rec = DoubleArray(recording.size) { recording[it] - mean }
        var segs = sequence.segments(rec)
        // known: the stream's drift when something more accurate already measured it (the excitation check).
        val dr = if (config.compensateDrift && known != null) known else if (config.compensateDrift) {
            val bands = Drift.estimate(nominal, segs[0], config.irLengthS)
            // Peaks from roughly compensated (compact) IRs; their sweep-to-sweep slope is the whole drift.
            val rough = nominal.stretched(if (abs(bands.measured) <= Drift.MAX_DRIFT) bands.measured else 0.0)
            Drift.sequence(nominal.signal().size, segs.map { rough.extractIr(it, config.irLengthS) }, bands)
        } else null
        val drift = dr?.drift ?: 0.0
        val sw = nominal.stretched(drift)
        if (drift != 0.0) segs = sequence.segments(rec, drift)
        var irs = segs.map { sw.extractIr(it, config.irLengthS) }
        var qs = segs.indices.map { Quality.assess(segs[it], irs[it], sw.fs, sw.preSilenceS, config.thresholds, sweep = sw) }
        var perSweep = irs.map { response(it, drift) }
        val total = irs.size
        val dropped = if (total >= Robust.MIN_SWEEPS) Robust.outliers(freqs, perSweep.map { it.db }, sweptRegions(nominal)) else emptyList()
        if (dropped.isNotEmpty()) {
            val keep = (0 until total).filter { it !in dropped }
            segs = keep.map { segs[it] }; irs = keep.map { irs[it] }; qs = keep.map { qs[it] }; perSweep = keep.map { perSweep[it] }
        }
        val spread = if (irs.size > 1) SweepSequence.repeatSpreadDb(perSweep.map { FractionalOctave(12.0).apply(it) }) else null
        val avgIr = SweepSequence.coherentAverage(irs)
        val gain = if (avgIr != null) 10 * log10(irs.size.toDouble()) else 0.0
        val bands = qs[0].bandSnrDb.keys.associateWith { k -> qs.map { it.bandSnrDb[k] ?: Double.NaN }.average() + gain }
        val pk = qs.maxOf { it.peakDbfs }
        val clip = qs.maxOf { it.clipFraction }
        val ir = avgIr ?: irs[0]
        val snr = if (avgIr != null) Quality.irSnrDb(avgIr) else qs.map { it.irSnrDb }.average()
        val issues = Quality.issues(pk, clip, snr, bands.mapKeys { it.key.toDouble() }, config.thresholds) +  // repeats: per region
            Quality.rejectedIssue(dropped, total)
        val quality = QualityReport(pk, clip, snr, bands, ir.delayS, issues, irs.size, spread, rejectedSweeps = dropped).withDrift(dr)
        val resp = if (avgIr != null) response(avgIr, drift) else PowerAverage.combine(perSweep)
        val dist = HarmonicDistortions.measure(sw, segs, irs.map { it.sourcePeakIndex ?: it.peakIndex }, freqs)
        return finish(label, ir, resp, quality, noiseModel(sw, segs, irs, perSweep.map { it.db }), nominal, dist)
    }

    /** Merge a targeted top-up playback ([Planner.planTopUp]) into the position [label] (ADR_013). */
    fun addTopUp(label: String, recording: DoubleArray, fs: Int, sequence: SweepSequence): Measurement {
        val i = _measurements.indexOfFirst { it.label == label }
        require(i >= 0) { "no measurement labelled $label" }
        val part = processSequence(recording, fs, sequence, label)
        return Merge.merge(_measurements[i], part, config.thresholds).also { _measurements[i] = it }
    }

    /**
     * IR → response on the session grid. A drift-compensated IR runs on the recorder's clock, where every
     * frequency reads (1 + drift) low: evaluate there and label with the true frequencies (Python `_response`).
     */
    private fun response(ir: ImpulseResponse, drift: Double): FrequencyResponse {
        if (drift == 0.0) return Spectrum.irToResponse(ir, freqs, config.window)
        val r = Spectrum.irToResponse(ir, DoubleArray(freqs.size) { freqs[it] / (1 + drift) }, config.window)
        return FrequencyResponse(freqs, r.db, r.meta + ("drift" to drift.toString()))
    }

    fun add(m: Measurement): Measurement = m.also { _measurements += it }

    fun addRecording(recording: DoubleArray, fs: Int, label: String? = null) =
        add(process(recording, fs, label ?: "Position ${_measurements.size + 1}"))

    fun remove(label: String) { _measurements.removeAll { it.label == label } }

    /**
     * Room average. With noise models on every position and the power averager, positions are weighted
     * by their uncertainty ([weighted]); otherwise the configured averager.
     */
    fun average(weights: List<Double>? = null): FrequencyResponse {
        require(_measurements.isNotEmpty()) { "no measurements in session" }
        val wa = if (weights == null) weighted() else null
        if (wa != null) return FrequencyResponse(freqs, wa.db, mapOf("average" to "uncertainty_weighted", "count" to _measurements.size.toString()))
        return config.averager.combine(_measurements.map { it.response }, weights)
    }

    /**
     * Uncertainty-weighted average and its uncertainty, at each region's resolution or at 1/[fraction]
     * octave; null if any position lacks a noise model (Python `weighted`).
     */
    fun weighted(fraction: Double? = null): WeightedAverage? {
        require(_measurements.isNotEmpty()) { "no measurements in session" }
        if (config.averager !== PowerAverage) return null
        val us = _measurements.map { if (fraction == null) it.regionalUncertaintyDb() else it.uncertaintyDb(fraction) }
        if (us.any { it == null }) return null
        val mags = _measurements.map { it.response.interpolate(freqs).db }
        val smoothed = mags.map { db ->
            val r = FrequencyResponse(freqs, db)
            val at = { fr: Double -> FractionalOctave(fr).apply(r).db }
            if (fraction == null) Uncertainty.regional(freqs, atFraction = at) else at(fraction)
        }
        return Combine.weightedAverage(freqs, mags, us.map { it!! }, smoothed)
    }

    fun averageUncertaintyDb(): DoubleArray? = weighted()?.uncertaintyDb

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
        val wa = weighted()
        val result = fitter.fit(measured, targetDb, c, wa?.uncertaintyDb)
        val avg = average()
        val toneFit = tone?.let {
            Tonal.fit(avg, t.evaluate(avg.freqs), result.filters, c, it, calibrated = calibration != null,
                uncertaintyDb = weighted(it.smoothingFraction)?.uncertaintyDb)
        }
        return RoomProfile(
            name, Instant.now().truncatedTo(ChronoUnit.SECONDS).toString(), measured, targetDb, t, result.filters, c,
            report, result.metrics, result.predicted, _measurements.size, config.excitation, device, room, calibration?.micId, toneFit,
            wa?.uncertaintyDb, wa?.noiseUncertaintyDb,
        )
    }
}
