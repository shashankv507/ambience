"""Graphic EQ helpers: band layouts expressed as peaking FilterSets.

The app's graphic EQ is just a FilterSet, so the chain, renderers and exports
treat graphic and parametric EQ identically.
"""
from __future__ import annotations

from typing import Sequence

import numpy as np

from .biquad import octave_bandwidth_to_q
from .spec import FilterSet, FilterSpec
from .types import PEAKING

ISO_10_BAND = (31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)
ISO_31_BAND = (
    20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400, 500, 630, 800,
    1000, 1250, 1600, 2000, 2500, 3150, 4000, 5000, 6300, 8000, 10000, 12500, 16000, 20000,
)


def band_layout(n_bands: int) -> tuple[float, ...]:
    if n_bands == 10:
        return ISO_10_BAND
    if n_bands == 31:
        return tuple(float(f) for f in ISO_31_BAND)
    raise ValueError("supported layouts: 10 or 31 bands")


def graphic_eq(gains_db: Sequence[float], centers_hz: Sequence[float] | None = None, name: str = "graphic") -> FilterSet:
    """Peaking filters at ``centers_hz`` with Q matching the band spacing.

    Zero-gain bands are omitted. Q is derived from the spacing (1 octave → Q≈1.41,
    1/3 octave → Q≈4.32) so adjacent bands sum smoothly.
    """
    centers = tuple(centers_hz) if centers_hz is not None else band_layout(len(gains_db))
    if len(centers) != len(gains_db):
        raise ValueError("gains and centers must have the same length")
    if len(centers) > 1:
        spacing = float(np.median(np.diff(np.log2(centers))))
    else:
        spacing = 1.0
    q = octave_bandwidth_to_q(spacing)
    filters = [FilterSpec(PEAKING, float(fc), float(g), q) for fc, g in zip(centers, gains_db) if g != 0]
    return FilterSet.of(filters, name=name)
