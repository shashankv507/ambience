"""Fractional-octave smoothing strategies (extension point ``Smoother``).

All smoothers work on a fine log-uniform resampling of the input, where an
octave fraction is a constant number of points; variable widths are handled
per point with cumulative sums (O(n)).
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Callable, Protocol

import numpy as np

from ..core.registry import Registry
from ..core.types import FrequencyResponse

_MEANS = {
    # forward transform (dB → linear domain), inverse transform
    "power": (lambda db: 10 ** (db / 10), lambda v: 10 * np.log10(np.maximum(v, 1e-30))),
    "db": (lambda db: db, lambda v: v),
    # cubic mean of amplitude emphasises peaks over dips (perceptual weighting)
    "cubic": (lambda db: 10 ** (3 * db / 20), lambda v: 20 / 3 * np.log10(np.maximum(v, 1e-30))),
}


class Smoother(Protocol):
    name: str

    def apply(self, response: FrequencyResponse) -> FrequencyResponse: ...


SMOOTHERS: Registry[type] = Registry("smoother")


def _smooth(response: FrequencyResponse, width_oct: Callable[[np.ndarray], np.ndarray], mean: str,
            ppo: int = 96) -> np.ndarray:
    fwd, inv = _MEANS[mean]
    f = response.freqs
    n = max(int(np.ceil(np.log2(f[-1] / f[0]) * ppo)) + 1, 2)
    fine = np.geomspace(f[0], f[-1], n)
    vals = fwd(np.interp(np.log(fine), np.log(f), response.magnitude_db))
    csum = np.concatenate([[0.0], np.cumsum(vals)])
    half = np.maximum(np.round(width_oct(fine) * ppo / 2).astype(int), 0)
    idx = np.arange(n)
    lo = np.maximum(idx - half, 0)
    hi = np.minimum(idx + half + 1, n)
    smoothed = inv((csum[hi] - csum[lo]) / (hi - lo))
    return np.interp(np.log(f), np.log(fine), smoothed)


@SMOOTHERS.register("fractional_octave")
@dataclass(frozen=True)
class FractionalOctave:
    """Constant 1/``fraction`` octave smoothing (fraction=6 → 1/6 octave)."""

    fraction: float = 6.0
    mean: str = "power"
    name: str = "fractional_octave"

    def apply(self, response: FrequencyResponse) -> FrequencyResponse:
        w = 1.0 / self.fraction
        mag = _smooth(response, lambda f: np.full_like(f, w), self.mean)
        return response.with_magnitude(mag, smoothing=f"1/{self.fraction:g} oct ({self.mean})")


@SMOOTHERS.register("psychoacoustic")
@dataclass(frozen=True)
class Psychoacoustic:
    """REW-style: 1/3 oct below 100 Hz, 1/6 oct above 1 kHz, log-interpolated
    between, with a cubic amplitude mean so audible peaks dominate."""

    low_fraction: float = 3.0
    high_fraction: float = 6.0
    low_hz: float = 100.0
    high_hz: float = 1000.0
    name: str = "psychoacoustic"

    def apply(self, response: FrequencyResponse) -> FrequencyResponse:
        def width(f: np.ndarray) -> np.ndarray:
            t = np.clip(np.log(f / self.low_hz) / np.log(self.high_hz / self.low_hz), 0, 1)
            return (1 / self.low_fraction) * (1 - t) + (1 / self.high_fraction) * t

        mag = _smooth(response, width, "cubic")
        return response.with_magnitude(mag, smoothing="psychoacoustic")


@SMOOTHERS.register("room_eq")
@dataclass(frozen=True)
class RoomEqSmoothing:
    """Smoothing for fitting low-frequency corrections: fine (1/12 oct) in the
    modal region so narrow modes stay visible, widening to 1/6 oct above
    ``high_hz``. Power mean, since positions are already averaged."""

    low_fraction: float = 12.0
    high_fraction: float = 6.0
    low_hz: float = 200.0
    high_hz: float = 1000.0
    name: str = "room_eq"

    def apply(self, response: FrequencyResponse) -> FrequencyResponse:
        def width(f: np.ndarray) -> np.ndarray:
            t = np.clip(np.log(f / self.low_hz) / np.log(self.high_hz / self.low_hz), 0, 1)
            return (1 / self.low_fraction) * (1 - t) + (1 / self.high_fraction) * t

        return response.with_magnitude(_smooth(response, width, "power"), smoothing="room_eq")


@SMOOTHERS.register("none")
@dataclass(frozen=True)
class NoSmoothing:
    name: str = "none"

    def apply(self, response: FrequencyResponse) -> FrequencyResponse:
        return response
