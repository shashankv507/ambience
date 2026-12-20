"""Frequency regions (PLAN_002): the unit in which quality is reported and decisions are made.

Each region carries the smoothing resolution its numbers are quoted at: fine in the bass
(room modes are narrow), broader above (closer to how tonal balance is heard).
"""
from __future__ import annotations

from dataclasses import dataclass


@dataclass(frozen=True)
class Region:
    name: str
    f_lo: float
    f_hi: float
    fraction: float  # smoothing, 1/fraction octave

    def contains(self, f: float) -> bool:
        return self.f_lo <= f < self.f_hi


DEFAULT_REGIONS: tuple[Region, ...] = (
    Region("bass", 20.0, 250.0, 12.0),
    Region("low_mid", 250.0, 1000.0, 6.0),
    Region("mid", 1000.0, 5000.0, 6.0),
    Region("treble", 5000.0, 20000.0, 3.0),
)
