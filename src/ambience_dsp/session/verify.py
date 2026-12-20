"""Verification: compare a measurement taken *with* correction against the prediction."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence

import numpy as np

from ..core.regions import DEFAULT_REGIONS, Region
from ..core.types import FrequencyResponse
from ..fitting import metrics
from ..response import FractionalOctave, RoomEqSmoothing, Smoother
from .profile import RoomProfile


@dataclass(frozen=True)
class VerificationResult:
    peak_rms_before_db: float
    peak_rms_after_db: float
    max_peak_after_db: float
    prediction_error_rms_db: float

    @property
    def improved(self) -> bool:
        return self.peak_rms_after_db < self.peak_rms_before_db

    @property
    def matches_prediction(self) -> bool:
        return self.prediction_error_rms_db <= 2.0


@dataclass(frozen=True)
class ToneVerificationResult:
    rms_before_db: float
    rms_after_db: float
    prediction_error_rms_db: float

    @property
    def improved(self) -> bool:
        return self.rms_after_db < self.rms_before_db

    @property
    def matches_prediction(self) -> bool:
        return self.prediction_error_rms_db <= 2.0


def _tone_db(profile: RoomProfile, freqs: np.ndarray, include_tone: bool) -> np.ndarray:
    if not include_tone or profile.tone is None or not len(profile.tone.filters):
        return np.zeros(freqs.size)
    return profile.tone.filters.response_db(freqs, profile.constraints.fs)


def verify(profile: RoomProfile, corrected: FrequencyResponse, smoother: Smoother | None = None,
           include_tone: bool = False) -> VerificationResult:
    """``corrected``: averaged response measured with the correction active.

    ``include_tone``: the tone layer was active too, so it is part of the expected
    response (it shapes the reference band used for level alignment).
    """
    smoother = smoother or RoomEqSmoothing()
    f = profile.measured.freqs
    after = smoother.apply(corrected.interpolate(f))
    w = metrics.evaluation_weights(f, profile.constraints)
    tone = _tone_db(profile, f, include_tone)
    # Level may shift with headroom gain: align on the reference band before comparing.
    offset = float(np.median((after.magnitude_db - profile.measured.magnitude_db - tone)[(f >= 300) & (f <= 3000)]))
    err_after = after.magnitude_db - offset - profile.target_db
    err_before = profile.measured.magnitude_db - profile.target_db
    pred = after.magnitude_db - offset - profile.predicted.magnitude_db - tone
    return VerificationResult(
        metrics.peak_rms_db(err_before, w), metrics.peak_rms_db(err_after, w), metrics.max_peak_db(err_after, w),
        metrics.rms_db(pred, w),
    )


def verify_tone(profile: RoomProfile, corrected: FrequencyResponse) -> ToneVerificationResult | None:
    """Broad-balance check of the tone layer, on the same 1/3-octave smoothing the fit used.

    ``corrected`` was measured with room and tone correction active. Level is aligned
    by the mean over the tone band, as in the fit, so only the shape is compared.
    """
    tone = profile.tone
    if tone is None:
        return None
    f = tone.measured.freqs
    after = FractionalOctave(3.0, "power").apply(corrected.interpolate(f)).magnitude_db
    w = metrics.evaluation_weights(f, tone.constraints)
    if w.sum() == 0:
        return None
    offset = float(np.sum(w * (after - tone.predicted.magnitude_db)) / w.sum())
    err_before = tone.measured.magnitude_db - tone.target_db
    err_after = after - offset - tone.target_db
    return ToneVerificationResult(metrics.rms_db(err_before, w), metrics.rms_db(err_after, w),
                                  metrics.rms_db(after - offset - tone.predicted.magnitude_db, w))


@dataclass(frozen=True)
class RegionVerification:
    """Before/after deviation from target in one region, with the uncertainty of the change (ADR_011).
    ``peaks_only``: modal regions are judged on peaks above target (dips are left alone by design)."""
    name: str
    f_lo: float
    f_hi: float
    rms_before_db: float
    rms_after_db: float
    uncertainty_db: float
    peaks_only: bool = False

    @property
    def improvement_db(self) -> float:
        return self.rms_before_db - self.rms_after_db

    @property
    def verdict(self) -> str:
        """improved / worse beyond 2σ of the change; otherwise no reliable change."""
        if self.improvement_db > 2 * self.uncertainty_db:
            return "improved"
        if self.improvement_db < -2 * self.uncertainty_db:
            return "worse"
        return "unchanged"


def verify_regions(profile: RoomProfile, corrected: FrequencyResponse, corrected_uncertainty_db: np.ndarray | None = None,
                   include_tone: bool = False, regions: Sequence[Region] = DEFAULT_REGIONS,
                   before: FrequencyResponse | None = None,
                   before_uncertainty_db: np.ndarray | None = None) -> tuple[RegionVerification, ...]:
    """Per-region verification: deviation from target before and after (``corrected``), each smoothed at the
    region's resolution and level-aligned as in :func:`verify`. Only regions the correction covers are reported.

    ``before``: the uncorrected response at the same position as ``corrected`` (with its uncertainty). Without it
    the profile's room average is the reference, which is right only when ``corrected`` is a room average too."""
    f = profile.measured.freqs
    after = corrected.interpolate(f)
    ref = profile.measured.magnitude_db if before is None else before.interpolate(f).magnitude_db
    tone = _tone_db(profile, f, include_tone)
    offset = float(np.median((after.magnitude_db - ref - tone)[(f >= 300) & (f <= 3000)]))
    f_hi = max(profile.constraints.f_max, profile.tone.constraints.f_max if include_tone and profile.tone else 0.0)
    f_lo = max(profile.constraints.f_min, profile.constraints.low_limit_hz or 0.0)
    # Same positions before and after: spatial sampling cancels, only measurement noise counts.
    if before is not None:
        ub = np.zeros(f.size) if before_uncertainty_db is None else np.interp(f, before.freqs, before_uncertainty_db)
    elif profile.measured_noise_uncertainty_db is not None:
        ub = profile.measured_noise_uncertainty_db
    else:
        ub = np.zeros(f.size)
    ua = np.zeros(f.size) if corrected_uncertainty_db is None else np.interp(f, corrected.freqs, corrected_uncertainty_db)
    out = []
    for r in regions:
        sel = (f >= max(r.f_lo, f_lo)) & (f < min(r.f_hi, f_hi))
        if sel.sum() < 3:
            continue
        sm = lambda db: FractionalOctave(r.fraction).apply(FrequencyResponse(f, db)).magnitude_db
        eb = sm(ref) - profile.target_db
        ea = sm(after.magnitude_db - offset) - profile.target_db
        peaks = float(np.sqrt(r.f_lo * r.f_hi)) <= profile.constraints.f_max
        rms = lambda e: float(np.sqrt(np.mean((np.maximum(e, 0) if peaks else e)[sel] ** 2)))
        out.append(RegionVerification(r.name, r.f_lo, r.f_hi, rms(eb), rms(ea),
                                      float(np.sqrt(np.median(ub[sel] ** 2) + np.median(ua[sel] ** 2))), peaks))
    return tuple(out)
