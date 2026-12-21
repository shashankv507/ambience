"""Uncertainty-weighted room average (PLAN_002 P2, ADR_011).

Random-effects weighting: each position's weight is 1/(u_i² + τ²), where u_i is its
measurement uncertainty and τ² the genuine position-to-position variance (estimated per
frequency, DerSimonian–Laird, then smoothed over 1/3 octave). When measurement error is
small against real spatial variation (the usual case) the weights are equal, exactly the
plain power average. A badly measured position is down-weighted. The average's own
uncertainty, √(1/Σw), includes how well a handful of positions pins down the room average,
so corrections are only made where the positions agree (review item 2.2).
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

from ..core.types import FrequencyResponse
from ..response.smoothing import FractionalOctave

U_FLOOR_DB = 1e-3       # keeps weights finite for near-noiseless measurements
TAU_SMOOTHING = 3.0     # 1/3 octave: few positions make τ² noisy per point


@dataclass(frozen=True)
class WeightedAverage:
    magnitude_db: np.ndarray
    uncertainty_db: np.ndarray   # 1-σ uncertainty of the room average (measurement + spatial sampling): for fitting
    noise_uncertainty_db: np.ndarray  # measurement part only: for before/after comparisons at the same positions
    tau_db: np.ndarray           # position-to-position std (dB)
    weights: np.ndarray          # P×F normalised weights


def weighted_average(freqs: np.ndarray, mags_db: np.ndarray, u_db: np.ndarray,
                     smoothed_db: np.ndarray | None = None, tau_fraction: float = TAU_SMOOTHING) -> WeightedAverage:
    """``smoothed_db``: the same responses smoothed at the resolution ``u_db`` refers to. τ² must be
    estimated there; unsmoothed, position-specific comb notches would inflate it several-fold.
    ``tau_fraction``: τ² is then averaged over 1/tau_fraction octave."""
    mags = np.atleast_2d(np.asarray(mags_db, float))
    sm = mags if smoothed_db is None else np.atleast_2d(np.asarray(smoothed_db, float))
    u2 = np.maximum(np.atleast_2d(np.asarray(u_db, float)), U_FLOOR_DB) ** 2
    p = mags.shape[0]
    tau2 = np.zeros(mags.shape[1])
    if p > 1:
        w = 1 / u2
        sw = w.sum(axis=0)
        mean = (w * sm).sum(axis=0) / sw
        q = (w * (sm - mean) ** 2).sum(axis=0)
        c = sw - (w**2).sum(axis=0) / sw
        tau2 = np.maximum((q - (p - 1)) / c, 0.0)
        tau2 = 10 ** (FractionalOctave(tau_fraction).apply(
            FrequencyResponse(freqs, 10 * np.log10(np.maximum(tau2, 1e-12)))).magnitude_db / 10)
    ws = 1 / (u2 + tau2)
    norm = ws / ws.sum(axis=0)
    avg = 10 * np.log10((norm * 10 ** (mags / 10)).sum(axis=0))
    return WeightedAverage(avg, np.sqrt(1 / ws.sum(axis=0)), np.sqrt((norm**2 * u2).sum(axis=0)), np.sqrt(tau2), norm)
