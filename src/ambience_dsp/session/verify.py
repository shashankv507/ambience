"""Verification: compare a measurement taken *with* correction against the prediction."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

from ..core.types import FrequencyResponse
from ..fitting import metrics
from ..response import RoomEqSmoothing, Smoother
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


def verify(profile: RoomProfile, corrected: FrequencyResponse, smoother: Smoother | None = None) -> VerificationResult:
    """``corrected``: averaged response measured with the correction active."""
    smoother = smoother or RoomEqSmoothing()
    after = smoother.apply(corrected.interpolate(profile.measured.freqs))
    w = metrics.evaluation_weights(profile.measured.freqs, profile.constraints)
    # Level may shift with headroom gain: align on the reference band before comparing.
    offset = float(np.median((after.magnitude_db - profile.measured.magnitude_db)[
        (after.freqs >= 300) & (after.freqs <= 3000)]))
    err_after = after.magnitude_db - offset - profile.target_db
    err_before = profile.measured.magnitude_db - profile.target_db
    pred = after.magnitude_db - offset - profile.predicted.magnitude_db
    return VerificationResult(
        metrics.peak_rms_db(err_before, w), metrics.peak_rms_db(err_after, w), metrics.max_peak_db(err_after, w),
        metrics.rms_db(pred, w),
    )
