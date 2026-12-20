"""Verification: compare a measurement taken *with* correction against the prediction."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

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
