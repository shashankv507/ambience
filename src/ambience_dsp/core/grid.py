"""Log-spaced frequency grids shared by every curve in the system."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np


@dataclass(frozen=True)
class FrequencyGrid:
    """Logarithmically spaced frequencies from ``f_min`` to ``f_max`` (inclusive).

    48 points/octave resolves Q≈12 room modes while keeping curves small
    enough to ship between Python, C++ and Kotlin.
    """

    f_min: float = 20.0
    f_max: float = 20000.0
    points_per_octave: int = 48

    def __post_init__(self) -> None:
        if not 0 < self.f_min < self.f_max:
            raise ValueError(f"need 0 < f_min < f_max, got {self.f_min}, {self.f_max}")
        if self.points_per_octave < 1:
            raise ValueError("points_per_octave must be >= 1")

    @property
    def octaves(self) -> float:
        return float(np.log2(self.f_max / self.f_min))

    @property
    def size(self) -> int:
        return int(round(self.octaves * self.points_per_octave)) + 1

    def freqs(self) -> np.ndarray:
        return np.geomspace(self.f_min, self.f_max, self.size)


DEFAULT_GRID = FrequencyGrid()


def band_mask(freqs: np.ndarray, f_lo: float, f_hi: float) -> np.ndarray:
    """Boolean mask of ``freqs`` within ``[f_lo, f_hi]``."""
    freqs = np.asarray(freqs)
    return (freqs >= f_lo) & (freqs <= f_hi)


def log_interp(x_new: np.ndarray, x: np.ndarray, y: np.ndarray) -> np.ndarray:
    """Interpolate ``y(x)`` linearly in log-frequency; edges are held constant."""
    return np.interp(np.log(np.asarray(x_new, float)), np.log(np.asarray(x, float)), np.asarray(y, float))


def is_log_uniform(freqs: np.ndarray, rtol: float = 1e-6) -> bool:
    lf = np.diff(np.log(freqs))
    return bool(lf.size and np.allclose(lf, lf[0], rtol=rtol, atol=0))
