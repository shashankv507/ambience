"""Tone correction: broad, gentle EQ above the room-mode region (ADR_006).

Below the Schroeder frequency the room's resonances dominate and a detailed
correction holds across the listening area. Above it, a single microphone sees
position-specific comb filtering, so only the *broad* trend is corrected: the
speaker's own coloration (e.g. a phone speaker's 2-4 kHz peak) and overall
tonal balance. This module reuses :class:`PeqFitter` with tonal limits:

* the response is smoothed heavily (1/3 octave by default);
* a few wide filters only (Q 0.4-2, boosts Q <= 1), cuts preferred: dips
  count at half weight (room correction uses a quarter), since after heavy
  smoothing a remaining dip is a broad deficit rather than a cancellation;
* boosts capped at 2 dB, nothing boosted below the speaker's cutoff;
* the fit sees the room correction already applied, so layers do not fight;
* the target is aligned over the tone band itself, so the layer reshapes
  the response but never shifts its overall level.
"""
from __future__ import annotations

from dataclasses import asdict, dataclass, field, replace
from typing import Any, Mapping

import numpy as np

from ..core.types import FrequencyResponse
from ..filters import FilterSet
from ..response.smoothing import FractionalOctave
from .constraints import FitConstraints
from .metrics import evaluation_weights
from .peq import PeqFitter

TONE_SET_NAME = "tone_correction"


@dataclass(frozen=True)
class TonalSettings:
    smoothing_fraction: float = 3.0
    f_max: float = 10000.0            # top of the tone band with a calibrated mic
    uncalibrated_f_max: float = 5000.0  # without one: phone MEMS mics drift above ~5 kHz, and we must not "correct" the mic
    max_filters: int = 5
    max_boost_db: float = 2.0
    max_cut_db: float = 6.0
    q_min: float = 0.4
    q_max: float = 2.0
    max_boost_q: float = 1.0
    min_abs_gain_db: float = 0.5
    tolerance_db: float = 1.0
    dip_weight: float = 0.5   # broad smoothed dips are tonal deficits, not room nulls: lift > 2 dB ones
    min_octaves: float = 1.0  # skip when the usable band is narrower than this

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "TonalSettings":
        return cls(**{k: v for k, v in d.items() if k in cls.__dataclass_fields__})


@dataclass(frozen=True, eq=False)
class ToneCorrection:
    """Result of the tone fit, stored in a RoomProfile under ``tone``."""

    filters: FilterSet
    constraints: FitConstraints
    measured: FrequencyResponse   # smoothed average with the room correction applied
    target_db: np.ndarray         # aligned over the tone band
    predicted: FrequencyResponse  # measured + tone correction
    metrics: Mapping[str, float] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {"filters": self.filters.to_dict(), "constraints": self.constraints.to_dict(),
                "measured": self.measured.to_dict(), "target_db": [float(x) for x in self.target_db],
                "predicted": self.predicted.to_dict(), "metrics": {k: float(v) for k, v in self.metrics.items()}}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "ToneCorrection":
        return cls(FilterSet.from_dict(d["filters"]), FitConstraints.from_dict(d["constraints"]),
                   FrequencyResponse.from_dict(d["measured"]), np.asarray(d["target_db"], float),
                   FrequencyResponse.from_dict(d["predicted"]), d.get("metrics", {}))


def tonal_constraints(modal: FitConstraints, s: TonalSettings = TonalSettings(),
                      calibrated: bool = False) -> FitConstraints | None:
    """Tone band starts where the room correction stops (or at the speaker's cutoff) and ends
    at ``f_max`` with a calibrated mic, ``uncalibrated_f_max`` without one."""
    f_max = min(s.f_max if calibrated else s.uncalibrated_f_max, modal.fs * 0.45)
    f_min = max(modal.f_max, modal.low_limit_hz or 0.0)
    if f_max < f_min * 2 ** s.min_octaves:
        return None
    return FitConstraints(
        f_min=f_min, f_max=f_max, max_filters=s.max_filters, max_boost_db=s.max_boost_db, max_cut_db=s.max_cut_db,
        q_min=s.q_min, q_max=s.q_max, max_boost_q=s.max_boost_q, min_abs_gain_db=s.min_abs_gain_db,
        tolerance_db=s.tolerance_db, dip_weight=s.dip_weight, low_limit_hz=modal.low_limit_hz,
        protected_bands=modal.protected_bands, fs=modal.fs,
    )


def align_over(target_db: np.ndarray, measured: FrequencyResponse, c: FitConstraints) -> np.ndarray:
    """Shift the target so its mean matches the measurement inside the tone band."""
    w = evaluation_weights(measured.freqs, c)
    if w.sum() == 0:
        return np.asarray(target_db, float)
    offset = float(np.sum(w * (measured.magnitude_db - target_db)) / w.sum())
    return np.asarray(target_db, float) + offset


def fit_tone(average: FrequencyResponse, target_db: np.ndarray, modal_correction: FilterSet,
             modal: FitConstraints, s: TonalSettings = TonalSettings(),
             fitter: PeqFitter | None = None, calibrated: bool = False,
             uncertainty_db: np.ndarray | None = None) -> ToneCorrection | None:
    """Fit the tone layer. ``target_db`` is the (unaligned) target on ``average.freqs``;
    ``calibrated`` says whether a mic calibration was applied (widens the band, see :func:`tonal_constraints`)."""
    c = tonal_constraints(modal, s, calibrated)
    if c is None:
        return None
    smoothed = FractionalOctave(s.smoothing_fraction, "power").apply(average)
    with_modal = smoothed.magnitude_db + (modal_correction.response_db(smoothed.freqs, c.fs) if len(modal_correction) else 0.0)
    measured = smoothed.with_magnitude(with_modal, stage="tone_input")
    aligned = align_over(np.asarray(target_db, float), measured, c)
    result = (fitter or PeqFitter()).fit(measured, aligned, c, uncertainty_db)
    filters = replace(result.filters, name=TONE_SET_NAME)
    predicted = measured.with_magnitude(measured.magnitude_db + result.correction_db, stage="tone_predicted")
    return ToneCorrection(filters, c, measured, aligned, predicted, dict(result.metrics))
