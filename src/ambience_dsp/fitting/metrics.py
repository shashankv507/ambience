"""Error metrics for evaluating a correction against its target."""
from __future__ import annotations

import numpy as np

from .constraints import FitConstraints


def evaluation_weights(freqs: np.ndarray, c: FitConstraints) -> np.ndarray:
    """1 inside the correction band, 0 outside and in protected bands."""
    w = ((freqs >= c.f_min) & (freqs <= c.f_max)).astype(float)
    for lo, hi in c.protected_bands:
        w[(freqs >= lo) & (freqs <= hi)] = 0.0
    if c.low_limit_hz is not None:
        w[freqs < c.low_limit_hz] = 0.0
    return w


def rms_db(error_db: np.ndarray, weights: np.ndarray) -> float:
    if weights.sum() == 0:
        return 0.0
    return float(np.sqrt(np.sum(weights * error_db**2) / weights.sum()))


def max_peak_db(error_db: np.ndarray, weights: np.ndarray) -> float:
    sel = weights > 0
    return float(error_db[sel].max()) if sel.any() else 0.0


def peak_rms_db(error_db: np.ndarray, weights: np.ndarray) -> float:
    """RMS of the positive (above-target) error only: what correction promises to fix."""
    return rms_db(np.maximum(error_db, 0), weights)


def summary(before_db: np.ndarray, after_db: np.ndarray, weights: np.ndarray) -> dict[str, float]:
    rb, ra = rms_db(before_db, weights), rms_db(after_db, weights)
    return {
        "rms_before_db": rb,
        "rms_after_db": ra,
        "rms_improvement_pct": 100.0 * (1 - ra / rb) if rb > 0 else 0.0,
        "peak_rms_before_db": peak_rms_db(before_db, weights),
        "peak_rms_after_db": peak_rms_db(after_db, weights),
        "max_peak_before_db": max_peak_db(before_db, weights),
        "max_peak_after_db": max_peak_db(after_db, weights),
    }
