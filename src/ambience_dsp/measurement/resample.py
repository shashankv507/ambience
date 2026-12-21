"""Undo recorder clock drift by resampling (PLAN_002 P5).

Sweeps avoid resampling: a stretched exponential sweep is again an exact sweep (ADR_012). Periodic
excitations cannot: their synchronous average needs the recording to repeat every N samples exactly, and
a drift d moves each period N·d samples (~130 samples per 1.4 s period at the TD-17's 0.2 %). So the
recording is read on the player's clock: ``out[n] = y(n·(1 + d))``, by Blackman-windowed sinc
interpolation. Written as a plain loop over taps so the Kotlin port is the same arithmetic.
"""
from __future__ import annotations

import numpy as np

HALF_WIDTH = 32  # taps each side: stopband ≈ -75 dB, passband flat within 0.01 dB to 0.9·Nyquist


def stretch(y: np.ndarray, drift: float, half_width: int = HALF_WIDTH) -> np.ndarray:
    """``y`` resampled at times n·(1 + drift): a recording made ``drift`` slow, put back on the player's
    clock. Samples beyond either end of ``y`` count as zero."""
    y = np.asarray(y, float)
    if drift == 0:
        return y.copy()
    k = 1.0 + drift
    n_out = int(np.floor((y.size - 1) / k)) + 1
    t = np.arange(n_out) * k
    base = np.floor(t).astype(np.int64)
    frac = t - base
    out = np.zeros(n_out)
    for j in range(-half_width + 1, half_width + 1):
        idx = base + j
        x = j - frac                        # distance from the read point, in samples
        w = _kernel(x, half_width)
        ok = (idx >= 0) & (idx < y.size)
        out[ok] += w[ok] * y[idx[ok]]
    return out


def _kernel(x: np.ndarray, half_width: int) -> np.ndarray:
    """sinc(x) under a Blackman window spanning ±half_width samples."""
    u = np.clip(x / half_width, -1.0, 1.0)
    window = 0.42 + 0.5 * np.cos(np.pi * u) + 0.08 * np.cos(2 * np.pi * u)
    return np.sinc(x) * window
