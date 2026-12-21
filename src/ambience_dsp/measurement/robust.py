"""Dropping a sweep that disagrees with the rest (PLAN_002 P5).

The 8-sweep stability run on the TD-17 chain had single sweeps up to 1.4 dB off in the mids while the
others agreed within a few tenths: a glitch in the stream, not noise. Averaged in, such a sweep shifts the
result and inflates the spread for every region.

Each sweep is compared, per region at the region's resolution, with the median of all sweeps. It is an
outlier when its median absolute deviation in some region exceeds both ``OUTLIER_DB`` and ``OUTLIER_FACTOR`` times the
median sweep's deviation there. Needs three sweeps (with two, neither can be blamed), and at most a
minority is dropped, worst first.
"""
from __future__ import annotations

from typing import Sequence

import numpy as np

from ..core.regions import DEFAULT_REGIONS, Region
from .uncertainty import _smooth

MIN_SWEEPS = 3
OUTLIER_DB = 1.0
OUTLIER_FACTOR = 3.0


def sweep_deviation_db(freqs: np.ndarray, sweeps_db: np.ndarray,
                       regions: Sequence[Region] = DEFAULT_REGIONS) -> np.ndarray:
    """(sweeps × regions) median absolute deviation of each sweep from the median sweep, at each region's
    resolution. Median, not RMS: deep room nulls swing by many dB between sweeps and would dominate."""
    s = np.asarray(sweeps_db, float)
    out = np.zeros((s.shape[0], len(regions)))
    for j, r in enumerate(regions):
        sel = (freqs >= r.f_lo) & (freqs < r.f_hi)
        if not sel.any():
            continue
        sm = np.array([_smooth(freqs, row, r.fraction)[sel] for row in s])
        med = np.median(sm, axis=0)
        out[:, j] = np.median(np.abs(sm - med), axis=1)
    return out


def outlier_sweeps(freqs: np.ndarray, sweeps_db: np.ndarray,
                   regions: Sequence[Region] = DEFAULT_REGIONS) -> tuple[int, ...]:
    """Indices of the sweeps to leave out (sorted), possibly none."""
    n = len(sweeps_db)
    if n < MIN_SWEEPS:
        return ()
    dev = sweep_deviation_db(freqs, sweeps_db, regions)
    limit = np.maximum(OUTLIER_DB, OUTLIER_FACTOR * np.median(dev, axis=0))
    score = np.max(dev / limit, axis=1)
    worst = [int(i) for i in np.argsort(-score) if score[i] > 1]
    return tuple(sorted(worst[: (n - 1) // 2]))
