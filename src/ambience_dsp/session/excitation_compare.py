"""Comparing one position's response measured with different excitations (PLAN_002 P5).

Responses are compared per region at the region's resolution, after removing one overall level offset
(a dense noise and a sweep at the same peak level do not reach the speaker at the same loudness, and
Bluetooth may scale them differently; level is not what is being tested). A region *differs* when the
median difference exceeds what both measurements' uncertainties allow, and at least ``MIN_DIFF_DB``.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np

from ..core.regions import Region
from ..core.types import FrequencyResponse
from ..measurement.periodic_analysis import GapSpectrum
from ..response import FractionalOctave

ALIGN_BAND_HZ = (40.0, 10000.0)
ALIGN_FRACTION = 6.0
MIN_DIFF_DB = 0.5     # below this a difference does not matter for the correction (fitter tolerance is 1 dB)
COVERAGE = 2.0        # uncertainties multiply by this (≈95 %)


@dataclass(frozen=True)
class Difference:
    median_db: float   # other − sweep, level-aligned
    rms_db: float
    limit_db: float
    differs: bool

    def to_dict(self) -> dict[str, Any]:
        return dict(self.__dict__)


def _smoothed(r: FrequencyResponse, fraction: float) -> np.ndarray:
    return FractionalOctave(fraction, "power").apply(r).magnitude_db


def level_offset_db(other: FrequencyResponse, sweep: FrequencyResponse, band: tuple[float, float]) -> float:
    """Median 1/6-octave difference (other − sweep) over ``band``, on ``other``'s frequencies."""
    f = other.freqs
    sel = (f >= max(ALIGN_BAND_HZ[0], band[0])) & (f <= min(ALIGN_BAND_HZ[1], band[1]))
    d = _smoothed(other, ALIGN_FRACTION) - _smoothed(sweep, ALIGN_FRACTION)
    return float(np.median(d[sel])) if sel.any() else 0.0


def compare(other: FrequencyResponse, sweep: FrequencyResponse, region: Region, offset_db: float,
            u_other_db: float, u_sweep_db: float) -> Difference | None:
    """``sweep`` must be on ``other``'s frequencies (evaluate it there first for a sparse multitone)."""
    f = other.freqs
    sel = (f >= region.f_lo) & (f < region.f_hi)
    if not sel.any():
        return None
    d = (_smoothed(other, region.fraction) - _smoothed(sweep, region.fraction) - offset_db)[sel]
    med = float(np.median(d))
    limit = max(MIN_DIFF_DB, COVERAGE * float(np.hypot(u_other_db, u_sweep_db)))
    return Difference(med, float(np.sqrt(np.mean(d**2))), limit, abs(med) > limit)


def smoothed_u(freqs: np.ndarray, u_db: np.ndarray, region: Region) -> float:
    """A region's typical uncertainty at its resolution, from per-bin uncertainties of independent bins:
    each smoothing band averages M bins, which divides the uncertainty by √M."""
    f = np.asarray(freqs, float)
    sel = (f >= region.f_lo) & (f < region.f_hi)
    if not sel.any():
        return float("nan")
    half = 2 ** (0.5 / region.fraction)
    m = np.searchsorted(f, f * half, side="right") - np.searchsorted(f, f / half, side="left")
    return float(np.median((u_db / np.sqrt(np.maximum(m, 1)))[sel]))


@dataclass(frozen=True)
class GapLevels:
    nonlinear_db: float  # what repeats every period between the tones, relative to the tones' power
    noise_db: float      # what varies between periods (one period), relative to the tones' power
    nonlinear_limited: bool  # within 3 dB of what averaged noise alone leaves: the true level is at most this

    def to_dict(self) -> dict[str, Any]:
        return dict(self.__dict__)


LIMITED_MARGIN_DB = 3.0


def gap_levels(gap: GapSpectrum, region: Region, periods: int) -> GapLevels | None:
    """Gap power in the region relative to the tones' power there. The coherent part is estimated from
    ``periods`` averaged periods, so noise leaves about noise/periods in it even after the bias is removed."""
    g = (gap.freqs >= region.f_lo) & (gap.freqs < region.f_hi)
    t = (gap.tone_freqs >= region.f_lo) & (gap.tone_freqs < region.f_hi)
    if not g.any() or not t.any():
        return None
    tone = float(np.sum(gap.tone_power[t]))
    nonlinear = 10 * np.log10(max(float(np.sum(gap.coherent[g])), 1e-30) / tone)
    noise = 10 * np.log10(max(float(np.sum(gap.random[g])), 1e-30) / tone)
    return GapLevels(float(nonlinear), float(noise), bool(nonlinear < noise - 10 * np.log10(periods) + LIMITED_MARGIN_DB))

