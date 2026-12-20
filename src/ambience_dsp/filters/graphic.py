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
ISO_5_BAND = (63.0, 250.0, 1000.0, 4000.0, 16000.0)
ISO_15_BAND = (25.0, 40.0, 63.0, 100.0, 160.0, 250.0, 400.0, 630.0, 1000.0, 1600.0, 2500.0, 4000.0, 6300.0, 10000.0, 16000.0)
ISO_31_BAND = (
    20, 25, 31.5, 40, 50, 63, 80, 100, 125, 160, 200, 250, 315, 400, 500, 630, 800,
    1000, 1250, 1600, 2000, 2500, 3150, 4000, 5000, 6300, 8000, 10000, 12500, 16000, 20000,
)


BAND_COUNTS = (5, 10, 15, 31)


def band_layout(n_bands: int) -> tuple[float, ...]:
    """Band centres for a graphic EQ: 2-octave, octave, 2/3-octave or 1/3-octave (ISO 266)."""
    layouts = {5: ISO_5_BAND, 10: ISO_10_BAND, 15: ISO_15_BAND, 31: ISO_31_BAND}
    if n_bands not in layouts:
        raise ValueError(f"supported layouts: {BAND_COUNTS} bands")
    return tuple(float(f) for f in layouts[n_bands])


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


def graphic_from_response(
    source: FilterSet,
    n_bands: int,
    max_gain_db: float = 12.0,
    iterations: int = 30,
    step: float = 0.7,
) -> list[float]:
    """Fader gains for an ``n_bands`` graphic EQ whose response matches ``source`` at the band centres.

    Used to change a graphic EQ's band count and to turn free bands back into faders.
    Neighbouring bands overlap, so setting each fader to the source level would
    overshoot; a damped fixed-point iteration (gain += step × error at each centre)
    corrects for the overlap. Gains are clipped to ±``max_gain_db``. The preamp is ignored.
    """
    centers = np.asarray(band_layout(n_bands))
    target = source.response_db(centers, include_preamp=False)
    gains = np.clip(target, -max_gain_db, max_gain_db)
    for _ in range(iterations):
        achieved = graphic_eq(gains, centers).response_db(centers, include_preamp=False)
        gains = np.clip(gains + step * (target - achieved), -max_gain_db, max_gain_db)
    return [float(g) for g in gains]
