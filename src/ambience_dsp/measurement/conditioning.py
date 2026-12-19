"""Recording conditioning: format normalisation, channel selection, resampling.

Clock drift note: between independent devices drift is typically < 100 ppm,
i.e. < 0.5 ms over a 5 s sweep — negligible for the < 300 Hz correction band.
A drift estimator (dual-sweep or pilot tone) can be added here if
repeatability checks show smearing at high frequencies.
"""
from __future__ import annotations

from fractions import Fraction

import numpy as np
from scipy import signal


def to_float(x: np.ndarray) -> np.ndarray:
    """Convert integer PCM to float in [-1, 1); floats pass through."""
    x = np.asarray(x)
    if np.issubdtype(x.dtype, np.floating):
        return x.astype(float)
    if x.dtype == np.uint8:
        return (x.astype(float) - 128) / 128
    if np.issubdtype(x.dtype, np.integer):
        return x.astype(float) / float(2 ** (8 * x.dtype.itemsize - 1))
    raise TypeError(f"unsupported dtype {x.dtype}")


def to_mono(x: np.ndarray, channel: int | None = None) -> np.ndarray:
    """Select ``channel`` or average channels of a (samples, channels) array."""
    x = np.asarray(x, float)
    if x.ndim == 1:
        return x
    if x.ndim != 2:
        raise ValueError("expected 1-D or 2-D audio")
    if channel is not None:
        return x[:, channel]
    return x.mean(axis=1)


def resample(x: np.ndarray, fs_from: int, fs_to: int) -> np.ndarray:
    if fs_from == fs_to:
        return np.asarray(x, float)
    ratio = Fraction(fs_to, fs_from).limit_denominator(1000)
    return signal.resample_poly(np.asarray(x, float), ratio.numerator, ratio.denominator)


def condition(x: np.ndarray, fs: int, target_fs: int, channel: int | None = None) -> np.ndarray:
    """Float, mono, DC-free recording at ``target_fs``."""
    y = to_mono(to_float(x), channel)
    y = resample(y, fs, target_fs)
    return y - np.mean(y)
