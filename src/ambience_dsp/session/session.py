"""MeasurementSession: recordings → measurements → analysis → RoomProfile.

This is the orchestration the Android wizard mirrors step by step.
"""
from __future__ import annotations

from dataclasses import dataclass, field, replace
from datetime import datetime, timezone
from typing import Any, Mapping, Sequence

import numpy as np

from ..analysis import AnalysisContext, AnalysisReport, AnalysisSettings, RoomInfo, analyze
from ..analysis.runner import DEFAULT_PASSES
from ..core.grid import DEFAULT_GRID, FrequencyGrid
from ..core.regions import DEFAULT_REGIONS, Region
from ..core.types import FrequencyResponse, ImpulseResponse
from ..fitting import FitConstraints, Fitter, PeqFitter, TonalSettings, fit_tone
from ..measurement import (
    LogSweep, QualityReport, QualityThresholds, SweepSequence, assess, coherent_average, condition, ir_snr_db, quality_issues,
    repeat_spread_db,
)
from ..measurement.distortion import HarmonicDistortion, harmonic_distortion, with_distortion
from ..measurement.drift import MAX_DRIFT, DriftEstimate, estimate_drift, sequence_drift
from ..measurement.quality import distortion_issues, region_issues, rejected_issue
from ..measurement.robust import MIN_SWEEPS, outlier_sweeps
from ..measurement.noise import NoiseProfile, noise_profile
from ..measurement.uncertainty import noise_floor_db, region_quality, regional, window_energy
from .combine import WeightedAverage, weighted_average
from ..response import (
    Averager, FractionalOctave, MicCalibration, PowerAverage, RoomEqSmoothing, Smoother, TimeWindow, Window, ir_to_response,
)
from ..targets import HouseCurve, RolloffTarget, TargetCurve, align
from .measurement import Measurement, merge
from .profile import RoomProfile


def swept_regions(sweep: LogSweep, regions: Sequence[Region] = DEFAULT_REGIONS) -> tuple[Region, ...]:
    """The regions a sweep measures, clipped to its range (a band-limited sweep has no top treble)."""
    return tuple(replace(r, f_lo=max(r.f_lo, sweep.f_start), f_hi=min(r.f_hi, sweep.f_end))
                 for r in regions if r.f_lo < sweep.f_end and r.f_hi > sweep.f_start)


def _with_drift(q: QualityReport, dr: DriftEstimate | None) -> QualityReport:
    if dr is None or dr.bands == 0:
        return q
    return replace(q, drift_ppm=dr.ppm, drift_method=dr.method if dr.applied else None)


@dataclass(frozen=True)
class SessionConfig:
    excitation: LogSweep = field(default_factory=LogSweep)
    grid: FrequencyGrid = DEFAULT_GRID
    window: Window = field(default_factory=TimeWindow)
    averager: Averager = field(default_factory=PowerAverage)
    fit_smoother: Smoother = field(default_factory=RoomEqSmoothing)
    ir_length_s: float = 1.0
    thresholds: QualityThresholds = field(default_factory=QualityThresholds)
    analysis: AnalysisSettings = field(default_factory=AnalysisSettings)
    compensate_drift: bool = True  # estimate and remove recorder clock drift (ADR_012)


@dataclass(frozen=True)
class _NoiseModel:
    floor_db: np.ndarray
    t_eff_s: np.ndarray
    sweeps_db: np.ndarray | None
    n_avg: int


def derive_constraints(report: AnalysisReport, base: FitConstraints = FitConstraints()) -> FitConstraints:
    """Tighten ``base`` with what analysis learned: speaker limit, modal range, nulls."""
    upper = float(report.metrics.get("correction_upper_hz", base.f_max))
    cutoff = report.metrics.get("low_cutoff_hz")
    low_limit = base.low_limit_hz if base.low_limit_hz is not None else cutoff
    return replace(
        base,
        f_max=max(upper, base.f_min * 2),
        low_limit_hz=low_limit,
        protected_bands=tuple(base.protected_bands) + report.protected_bands,
    )


class MeasurementSession:
    def __init__(self, config: SessionConfig | None = None, calibration: MicCalibration | None = None,
                 room: RoomInfo | None = None, device: Mapping[str, Any] | None = None) -> None:
        self.config = config or SessionConfig()
        self.calibration = calibration
        self.room = room
        self.device = dict(device or {})
        self.measurements: list[Measurement] = []
        self.noise: NoiseProfile | None = None
        self._freqs = self.config.grid.freqs()

    # -- input -------------------------------------------------------------------
    def add_recording(self, recording: np.ndarray, fs: int, label: str | None = None,
                      channel: int | None = None) -> Measurement:
        ex = self.config.excitation
        rec = condition(recording, fs, ex.fs, channel)
        dr = estimate_drift(ex, rec, self.config.ir_length_s) if self.config.compensate_drift else None
        sw = ex.stretched(dr.drift) if dr else ex
        ir = sw.extract_ir(rec, self.config.ir_length_s)
        quality = _with_drift(assess(rec, ir, sw.fs, sw.pre_silence_s, self.config.thresholds, sweep=sw), dr)
        noise = self._noise_model(sw, [rec], [ir]) if isinstance(ex, LogSweep) else None
        dist = harmonic_distortion(sw, [rec], [ir.meta["source_peak_index"]], self._freqs)
        return self._append(self._build(ir, quality, label, noise=noise, drift=dr.drift if dr else 0.0, sweep=ex,
                                        distortion=dist))

    def add_sequence(self, recording: np.ndarray, fs: int, sequence: SweepSequence, label: str | None = None,
                     channel: int | None = None, drift: DriftEstimate | None = None) -> Measurement:
        """One position measured with repeated sweeps in one playback (:class:`SweepSequence`).

        IRs are averaged coherently when their arrivals coincide (noise falls by 10·log10(N) dB);
        otherwise the per-sweep responses are power-averaged. Quality reports the spread between sweeps.
        ``drift``: the stream's clock drift when something more accurate already measured it (the
        excitation check's periodic parts share the playback); used instead of estimating it here.
        """
        return self._append(self._sequence(recording, fs, sequence, label, channel, drift))

    def add_top_up(self, label: str, recording: np.ndarray, fs: int, sequence: SweepSequence,
                   channel: int | None = None) -> Measurement:
        """Merge a targeted top-up playback (:func:`plan_top_up`) into the position ``label`` (ADR_013)."""
        i = next((k for k, m in enumerate(self.measurements) if m.label == label), None)
        if i is None:
            raise ValueError(f"no measurement labelled {label!r}")
        part = self._sequence(recording, fs, sequence, label, channel)
        self.measurements[i] = merge(self.measurements[i], part, self.config.thresholds)
        return self.measurements[i]

    def _sequence(self, recording: np.ndarray, fs: int, sequence: SweepSequence, label: str | None,
                  channel: int | None, known: DriftEstimate | None = None) -> Measurement:
        nominal = sequence.sweep
        rec = condition(recording, fs, nominal.fs, channel)
        segs = sequence.segments(rec)
        dr = None
        if self.config.compensate_drift and known is not None:
            dr = known
        elif self.config.compensate_drift:
            bands = estimate_drift(nominal, segs[0], self.config.ir_length_s)
            # Peaks from roughly compensated (compact) IRs; their sweep-to-sweep slope is the whole drift.
            rough = nominal.stretched(bands.measured if abs(bands.measured) <= MAX_DRIFT else 0.0)
            dr = sequence_drift(nominal.signal().size, [rough.extract_ir(seg, self.config.ir_length_s) for seg in segs], bands)
        drift = dr.drift if dr else 0.0
        sw = nominal.stretched(drift)
        if drift:
            segs = sequence.segments(rec, drift)
        irs = [sw.extract_ir(seg, self.config.ir_length_s) for seg in segs]
        qs = [assess(seg, ir, sw.fs, sw.pre_silence_s, self.config.thresholds, sweep=sw) for seg, ir in zip(segs, irs)]
        per_sweep = [self._response(ir, drift) for ir in irs]
        total = len(irs)
        dropped = (outlier_sweeps(self._freqs, np.array([r.magnitude_db for r in per_sweep]), swept_regions(nominal))
                   if total >= MIN_SWEEPS else ())
        if dropped:
            keep = [i for i in range(total) if i not in dropped]
            segs, irs, qs, per_sweep = ([x[i] for i in keep] for x in (segs, irs, qs, per_sweep))
        spread = repeat_spread_db([FractionalOctave(12).apply(r) for r in per_sweep]) if len(irs) > 1 else None
        avg_ir = coherent_average(irs)
        gain = 10 * np.log10(len(irs)) if avg_ir is not None else 0.0
        keys = qs[0].band_snr_db.keys()
        bands = {k: float(np.mean([q.band_snr_db.get(k, np.nan) for q in qs])) + gain for k in keys}
        pk = max(q.peak_dbfs for q in qs)
        clip = max(q.clip_fraction for q in qs)
        ir = avg_ir or irs[0]
        snr = ir_snr_db(ir) if avg_ir is not None else float(np.mean([q.ir_snr_db for q in qs]))
        issues = quality_issues(pk, clip, snr, bands, self.config.thresholds) + rejected_issue(dropped, total)  # repeats: per region
        quality = _with_drift(QualityReport(pk, clip, snr, bands, ir.delay_s, issues, sweeps=len(irs),
                                            repeat_rms_db=spread, rejected_sweeps=dropped), dr)
        noise = self._noise_model(sw, segs, irs, np.array([r.magnitude_db for r in per_sweep]))
        dist = harmonic_distortion(sw, segs, [i.meta["source_peak_index"] for i in irs], self._freqs)
        if avg_ir is not None:
            return self._build(avg_ir, quality, label, noise=noise, drift=drift, sweep=nominal, distortion=dist)
        resp = PowerAverage().combine(per_sweep)
        return self._build(irs[0], quality, label, response=resp, noise=noise, drift=drift, sweep=nominal,
                           distortion=dist)

    def add_impulse_response(self, ir: ImpulseResponse, label: str | None = None) -> Measurement:
        snr = ir_snr_db(ir)
        issues = () if snr >= self.config.thresholds.min_peak_snr_db else (f"Low signal-to-noise ratio ({snr:.0f} dB).",)
        return self._append(self._build(ir, QualityReport(0.0, 0.0, snr, {}, ir.delay_s, issues), label))

    def set_noise(self, recording: np.ndarray, fs: int, channel: int | None = None) -> NoiseProfile:
        """Profile a few seconds of room silence captured before measuring (reported; P4 uses it to plan sweeps)."""
        rec = condition(recording, fs, self.config.excitation.fs, channel)
        self.noise = noise_profile(rec, self.config.excitation.fs, self._freqs, self.config.grid.points_per_octave)
        return self.noise

    def _noise_model(self, sweep: LogSweep, recordings: Sequence[np.ndarray], irs: Sequence[ImpulseResponse],
                     sweeps_db: np.ndarray | None = None) -> "_NoiseModel":
        """Single-sweep noise floor from each sweep's in-sweep residual (power-mean over sweeps)."""
        floors = []
        energy = window_energy(self.config.window, irs[0], self._freqs)
        for rec, ir in zip(recordings, irs):
            prof = noise_profile(sweep.residual(rec, ir), sweep.fs, self._freqs, self.config.grid.points_per_octave)
            floors.append(10 ** (noise_floor_db(prof, sweep, rec.size, energy, self._freqs) / 10))
        floor = 10 * np.log10(np.mean(floors, axis=0))
        return _NoiseModel(floor, energy.t_eff_s, sweeps_db if sweeps_db is not None and len(sweeps_db) > 1 else None,
                           len(irs))

    def _response(self, ir: ImpulseResponse, drift: float = 0.0) -> FrequencyResponse:
        """IR → response on the session grid. A drift-compensated IR runs on the recorder's clock, where
        every frequency reads (1 + drift) low: evaluate there and label with the true frequencies."""
        if not drift:
            return ir_to_response(ir, self._freqs, self.config.window)
        r = ir_to_response(ir, self._freqs / (1 + drift), self.config.window)
        return FrequencyResponse(self._freqs, r.magnitude_db, r.phase_rad, {**r.meta, "drift": drift})

    def _build(self, ir: ImpulseResponse, quality: QualityReport, label: str | None,
               response: FrequencyResponse | None = None, noise: "_NoiseModel | None" = None,
               drift: float = 0.0, sweep: LogSweep | None = None,
               distortion: HarmonicDistortion | None = None) -> Measurement:
        resp = response if response is not None else self._response(ir, drift)
        floor = sweeps = None
        if noise is not None:
            regions = region_quality(self._freqs, resp.magnitude_db, noise.floor_db, noise.t_eff_s, noise.n_avg,
                                     noise.sweeps_db, swept_regions(sweep) if sweep is not None else DEFAULT_REGIONS)
            regions = with_distortion(regions, distortion)
            quality = replace(quality, regions=regions,
                              issues=tuple(quality.issues) + region_issues(regions, self.config.thresholds)
                              + distortion_issues(regions))
            floor, sweeps = noise.floor_db, noise.sweeps_db
        if self.calibration is not None:
            shift = self.calibration.apply(resp).magnitude_db - resp.magnitude_db  # same correction for signal and noise
            resp = self.calibration.apply(resp)
            floor = None if floor is None else floor + shift
            sweeps = None if sweeps is None else sweeps + shift
        return Measurement(label or f"Position {len(self.measurements) + 1}", ir, resp, quality,
                           floor, None if noise is None else noise.t_eff_s, sweeps, 1 if noise is None else noise.n_avg,
                           sweep=sweep)

    def _append(self, m: Measurement) -> Measurement:
        self.measurements.append(m)
        return m

    def remove(self, label: str) -> None:
        self.measurements = [m for m in self.measurements if m.label != label]

    # -- processing --------------------------------------------------------------
    def _require(self) -> None:
        if not self.measurements:
            raise ValueError("no measurements in session")

    def average(self, weights: Sequence[float] | None = None) -> FrequencyResponse:
        """Room average. With noise models on every position and the power averager, positions are
        weighted by their uncertainty (:func:`weighted_average`); otherwise the configured averager."""
        self._require()
        wa = self.weighted() if weights is None else None
        if wa is not None:
            return FrequencyResponse(self._freqs, wa.magnitude_db, None,
                                     {"average": "uncertainty_weighted", "count": len(self.measurements)})
        return self.config.averager.combine([m.response for m in self.measurements], weights)

    def weighted(self, fraction: float | None = None) -> WeightedAverage | None:
        """Uncertainty-weighted average and its uncertainty (at each region's resolution, or at 1/``fraction``
        octave), or None if any position lacks a noise model."""
        self._require()
        if not isinstance(self.config.averager, PowerAverage):
            return None
        us = [m.regional_uncertainty_db() if fraction is None else m.uncertainty_db(fraction) for m in self.measurements]
        if any(u is None for u in us):
            return None
        mags = np.array([m.response.interpolate(self._freqs).magnitude_db for m in self.measurements])
        def smoothed(db: np.ndarray) -> np.ndarray:
            resp = FrequencyResponse(self._freqs, db)
            at = lambda fr: FractionalOctave(fr).apply(resp).magnitude_db
            return regional(self._freqs, at) if fraction is None else at(fraction)
        return weighted_average(self._freqs, mags, np.array(us), np.array([smoothed(m) for m in mags]))

    def average_uncertainty_db(self) -> np.ndarray | None:
        wa = self.weighted()
        return None if wa is None else wa.uncertainty_db

    def analyze(self, passes: Sequence[Any] = DEFAULT_PASSES) -> AnalysisReport:
        self._require()
        ctx = AnalysisContext(
            self.average(), [m.response for m in self.measurements], [m.ir for m in self.measurements],
            [m.quality for m in self.measurements], self.room, self.config.analysis,
        )
        return analyze(ctx, passes)

    def build_profile(self, name: str, target: TargetCurve | None = None, constraints: FitConstraints | None = None,
                      fitter: Fitter | None = None, report: AnalysisReport | None = None,
                      follow_speaker_rolloff: bool = True, use_analysis_limits: bool = True,
                      tone: TonalSettings | None = TonalSettings()) -> RoomProfile:
        """``tone=None`` skips the tone layer (room-mode correction only)."""
        report = report or self.analyze()
        target = target or HouseCurve()
        base = constraints or FitConstraints(fs=self.config.excitation.fs)
        c = derive_constraints(report, base) if use_analysis_limits else base
        cutoff = report.metrics.get("low_cutoff_hz")
        if follow_speaker_rolloff and cutoff and cutoff > self._freqs[0] * 1.01:
            target = RolloffTarget(target, float(cutoff))
        measured = self.config.fit_smoother.apply(self.average())
        target_db = align(target.evaluate(measured.freqs), measured, self.config.analysis.reference_band)
        wa = self.weighted()
        u_fit = None if wa is None else wa.uncertainty_db
        result = (fitter or PeqFitter()).fit(measured, target_db, c, u_fit)
        average = self.average()
        tone_u = self.weighted(tone.smoothing_fraction) if tone else None
        tone_fit = fit_tone(average, target.evaluate(average.freqs), result.filters, c, tone,
                           calibrated=self.calibration is not None,
                           uncertainty_db=None if tone_u is None else tone_u.uncertainty_db) if tone else None
        return RoomProfile(
            name=name, created_utc=datetime.now(timezone.utc).isoformat(timespec="seconds"), measured=measured,
            target_db=target_db, target=target.to_dict(), correction=result.filters, constraints=c, report=report,
            fit_metrics=dict(result.metrics), predicted=result.predicted, positions=len(self.measurements),
            excitation=self.config.excitation.to_dict(), device=self.device, room=self.room,
            calibration_id=self.calibration.mic_id if self.calibration else None, tone=tone_fit,
            measured_uncertainty_db=u_fit, measured_noise_uncertainty_db=None if wa is None else wa.noise_uncertainty_db,
        )
