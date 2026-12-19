"""Filter type registry (extension point ``FilterType``).

A filter type turns a ``FilterSpec`` into second-order sections. Adding a new
type (e.g. a Linkwitz transform) means registering one more ``FilterType``;
FilterSet, renderers, formats and the C++ core look types up by name.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import TYPE_CHECKING, Callable, Protocol

import numpy as np

from ..core.registry import Registry
from . import biquad

if TYPE_CHECKING:
    from .spec import FilterSpec


class FilterType(Protocol):
    name: str
    has_gain: bool
    uses_q: bool
    uses_order: bool

    def sos(self, spec: "FilterSpec", fs: float) -> np.ndarray: ...


@dataclass(frozen=True)
class _SimpleType:
    name: str
    has_gain: bool
    uses_q: bool
    uses_order: bool
    design: Callable[["FilterSpec", float], np.ndarray]

    def sos(self, spec: "FilterSpec", fs: float) -> np.ndarray:
        return self.design(spec, fs)


FILTER_TYPES: Registry[FilterType] = Registry("filter type")

PEAKING = "peaking"
LOW_SHELF = "low_shelf"
HIGH_SHELF = "high_shelf"
HIGH_PASS = "high_pass"
LOW_PASS = "low_pass"
NOTCH = "notch"
BAND_PASS = "band_pass"
ALL_PASS = "all_pass"

for _t in (
    _SimpleType(PEAKING, True, True, False, lambda s, fs: biquad.peaking(s.fc, s.gain_db, s.q, fs)),
    _SimpleType(LOW_SHELF, True, True, False, lambda s, fs: biquad.low_shelf(s.fc, s.gain_db, s.q, fs)),
    _SimpleType(HIGH_SHELF, True, True, False, lambda s, fs: biquad.high_shelf(s.fc, s.gain_db, s.q, fs)),
    _SimpleType(HIGH_PASS, False, True, True, lambda s, fs: biquad.butterworth(s.fc, s.order, fs, True, s.q)),
    _SimpleType(LOW_PASS, False, True, True, lambda s, fs: biquad.butterworth(s.fc, s.order, fs, False, s.q)),
    _SimpleType(NOTCH, False, True, False, lambda s, fs: biquad.notch(s.fc, s.q, fs)),
    _SimpleType(BAND_PASS, False, True, False, lambda s, fs: biquad.band_pass(s.fc, s.q, fs)),
    _SimpleType(ALL_PASS, False, True, False, lambda s, fs: biquad.all_pass(s.fc, s.q, fs)),
):
    FILTER_TYPES.register(_t.name, _t)
