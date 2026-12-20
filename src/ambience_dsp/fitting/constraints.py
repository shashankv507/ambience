"""Fit constraints and result types shared by all fitters."""
from __future__ import annotations

from dataclasses import asdict, dataclass, field
from typing import Any, Mapping, Protocol

import numpy as np

from ..core.registry import Registry
from ..core.types import FrequencyResponse
from ..filters import FilterSet


@dataclass(frozen=True)
class FitConstraints:
    """Safety and scope limits for automatic correction.

    ``low_limit_hz``: below this the speaker cannot reproduce sound; dips there are
    ignored and boosts are never placed. ``protected_bands``: (lo, hi) ranges
    excluded from fitting, typically cancellation nulls found by analysis.
    ``max_boost_q``: boosts are restricted to broad filters, since narrow boosts
    are what "fill" cancellation nulls.
    """

    f_min: float = 20.0
    f_max: float = 300.0
    max_filters: int = 10
    max_boost_db: float = 3.0
    max_cut_db: float = 15.0
    q_min: float = 0.5
    q_max: float = 12.0
    max_boost_q: float = 2.0
    min_abs_gain_db: float = 0.5
    tolerance_db: float = 1.0
    dip_weight: float = 0.25
    low_limit_hz: float | None = None
    protected_bands: tuple[tuple[float, float], ...] = ()
    fs: int = 48000

    def __post_init__(self) -> None:
        if not 0 < self.f_min < self.f_max < self.fs / 2:
            raise ValueError("need 0 < f_min < f_max < fs/2")
        if self.max_boost_db < 0 or self.max_cut_db < 0:
            raise ValueError("max_boost_db and max_cut_db are magnitudes (>= 0)")
        if not 0 < self.q_min < self.q_max or not self.q_min <= self.max_boost_q:
            raise ValueError("need 0 < q_min < q_max and max_boost_q >= q_min")
        if not 0 <= self.dip_weight <= 1:
            raise ValueError("dip_weight must be in [0, 1]")
        object.__setattr__(self, "protected_bands", tuple(tuple(map(float, b)) for b in self.protected_bands))

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        d["protected_bands"] = [list(b) for b in self.protected_bands]
        return d

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "FitConstraints":
        d = dict(d)
        d["protected_bands"] = tuple(tuple(b) for b in d.get("protected_bands", ()))
        return cls(**{k: v for k, v in d.items() if k in cls.__dataclass_fields__})


@dataclass(frozen=True, eq=False)
class FitResult:
    filters: FilterSet
    correction_db: np.ndarray
    predicted: FrequencyResponse
    metrics: Mapping[str, float] = field(default_factory=dict)


class Fitter(Protocol):
    name: str

    def fit(self, measured: FrequencyResponse, target_db: np.ndarray, constraints: FitConstraints,
            uncertainty_db: np.ndarray | None = None) -> FitResult: ...


FITTERS: Registry[type] = Registry("fitter")
