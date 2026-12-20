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
from ..core.types import FrequencyResponse, ImpulseResponse
from ..fitting import FitConstraints, Fitter, PeqFitter, TonalSettings, fit_tone
from ..measurement import LogSweep, QualityReport, QualityThresholds, assess, condition, ir_snr_db
from ..response import Averager, MicCalibration, PowerAverage, RoomEqSmoothing, Smoother, TimeWindow, Window, ir_to_response
from ..targets import HouseCurve, RolloffTarget, TargetCurve, align
from .profile import RoomProfile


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


@dataclass(frozen=True, eq=False)
class Measurement:
    label: str
    ir: ImpulseResponse
    response: FrequencyResponse
    quality: QualityReport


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
        self._freqs = self.config.grid.freqs()

    # -- input -------------------------------------------------------------------
    def add_recording(self, recording: np.ndarray, fs: int, label: str | None = None,
                      channel: int | None = None) -> Measurement:
        ex = self.config.excitation
        rec = condition(recording, fs, ex.fs, channel)
        ir = ex.extract_ir(rec, self.config.ir_length_s)
        quality = assess(rec, ir, ex.fs, ex.pre_silence_s, self.config.thresholds, sweep=ex)
        return self._add(ir, quality, label)

    def add_impulse_response(self, ir: ImpulseResponse, label: str | None = None) -> Measurement:
        snr = ir_snr_db(ir)
        issues = () if snr >= self.config.thresholds.min_peak_snr_db else (f"Low signal-to-noise ratio ({snr:.0f} dB).",)
        return self._add(ir, QualityReport(0.0, 0.0, snr, {}, ir.delay_s, issues), label)

    def _add(self, ir: ImpulseResponse, quality: QualityReport, label: str | None) -> Measurement:
        resp = ir_to_response(ir, self._freqs, self.config.window)
        if self.calibration is not None:
            resp = self.calibration.apply(resp)
        m = Measurement(label or f"Position {len(self.measurements) + 1}", ir, resp, quality)
        self.measurements.append(m)
        return m

    def remove(self, label: str) -> None:
        self.measurements = [m for m in self.measurements if m.label != label]

    # -- processing --------------------------------------------------------------
    def _require(self) -> None:
        if not self.measurements:
            raise ValueError("no measurements in session")

    def average(self, weights: Sequence[float] | None = None) -> FrequencyResponse:
        self._require()
        return self.config.averager.combine([m.response for m in self.measurements], weights)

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
        result = (fitter or PeqFitter()).fit(measured, target_db, c)
        average = self.average()
        tone_fit = fit_tone(average, target.evaluate(average.freqs), result.filters, c, tone,
                           calibrated=self.calibration is not None) if tone else None
        return RoomProfile(
            name=name, created_utc=datetime.now(timezone.utc).isoformat(timespec="seconds"), measured=measured,
            target_db=target_db, target=target.to_dict(), correction=result.filters, constraints=c, report=report,
            fit_metrics=dict(result.metrics), predicted=result.predicted, positions=len(self.measurements),
            excitation=self.config.excitation.to_dict(), device=self.device, room=self.room,
            calibration_id=self.calibration.mic_id if self.calibration else None, tone=tone_fit,
        )
