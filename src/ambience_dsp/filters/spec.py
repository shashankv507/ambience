"""FilterSpec / FilterSet: plain, serialisable EQ descriptions."""
from __future__ import annotations

import math
from dataclasses import dataclass, field, replace
from typing import Any, Iterable, Mapping, Sequence

import numpy as np

from ..core.serialization import serializable
from .biquad import magnitude_db, sos_response
from .types import FILTER_TYPES

DEFAULT_FS = 48000


@dataclass(frozen=True)
class FilterSpec:
    """One filter. ``kind`` names a registered ``FilterType``."""

    kind: str
    fc: float
    gain_db: float = 0.0
    q: float = 1 / math.sqrt(2)
    order: int = 2
    enabled: bool = True

    def __post_init__(self) -> None:
        ftype = FILTER_TYPES.get(self.kind)  # validates kind
        if self.fc <= 0 or not math.isfinite(self.fc):
            raise ValueError("fc must be positive")
        if self.q <= 0 or not math.isfinite(self.q):
            raise ValueError("q must be positive")
        if not math.isfinite(self.gain_db):
            raise ValueError("gain_db must be finite")
        if not ftype.has_gain and self.gain_db != 0.0:
            raise ValueError(f"{self.kind} has no gain parameter")

    @property
    def type(self):
        return FILTER_TYPES.get(self.kind)

    def sos(self, fs: float = DEFAULT_FS) -> np.ndarray:
        return self.type.sos(self, fs)

    def response(self, freqs: np.ndarray, fs: float = DEFAULT_FS) -> np.ndarray:
        if not self.enabled:
            return np.ones(np.shape(freqs), complex)
        return sos_response(self.sos(fs), freqs, fs)

    def scaled(self, strength: float) -> "FilterSpec":
        """Scale gain in dB. Gain-less types are kept unless strength is 0."""
        if self.type.has_gain:
            return replace(self, gain_db=self.gain_db * strength)
        return replace(self, enabled=self.enabled and strength > 0)

    def to_dict(self) -> dict[str, Any]:
        return {
            "kind": self.kind, "fc": self.fc, "gain_db": self.gain_db,
            "q": self.q, "order": self.order, "enabled": self.enabled,
        }

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "FilterSpec":
        return cls(
            d["kind"], float(d["fc"]), float(d.get("gain_db", 0.0)),
            float(d.get("q", 1 / math.sqrt(2))), int(d.get("order", 2)), bool(d.get("enabled", True)),
        )


@serializable
@dataclass(frozen=True)
class FilterSet:
    """Ordered cascade of filters plus a broadband preamp gain."""

    KIND = "filter_set"

    filters: tuple[FilterSpec, ...] = ()
    preamp_db: float = 0.0
    name: str = ""
    meta: Mapping[str, Any] = field(default_factory=dict, compare=False)

    def __post_init__(self) -> None:
        object.__setattr__(self, "filters", tuple(self.filters))
        object.__setattr__(self, "meta", dict(self.meta))

    @classmethod
    def of(cls, filters: Iterable[FilterSpec], preamp_db: float = 0.0, name: str = "") -> "FilterSet":
        return cls(tuple(filters), preamp_db, name)

    def __len__(self) -> int:
        return len(self.filters)

    def __iter__(self):
        return iter(self.filters)

    @property
    def active(self) -> tuple[FilterSpec, ...]:
        return tuple(f for f in self.filters if f.enabled)

    def response(self, freqs: np.ndarray, fs: float = DEFAULT_FS, include_preamp: bool = True) -> np.ndarray:
        h = np.ones(np.shape(freqs), complex)
        for spec in self.active:
            h *= spec.response(freqs, fs)
        if include_preamp:
            h *= 10 ** (self.preamp_db / 20)
        return h

    def response_db(self, freqs: np.ndarray, fs: float = DEFAULT_FS, include_preamp: bool = True) -> np.ndarray:
        return magnitude_db(self.response(freqs, fs, include_preamp))

    def sos(self, fs: float = DEFAULT_FS) -> np.ndarray:
        rows = [spec.sos(fs) for spec in self.active]
        return np.vstack(rows) if rows else np.zeros((0, 6))

    def scaled(self, strength: float) -> "FilterSet":
        if strength < 0:
            raise ValueError("strength must be >= 0")
        return replace(self, filters=tuple(f.scaled(strength) for f in self.filters), preamp_db=self.preamp_db * strength)

    def with_filters(self, filters: Sequence[FilterSpec]) -> "FilterSet":
        return replace(self, filters=tuple(filters))

    def concat(self, other: "FilterSet", name: str | None = None) -> "FilterSet":
        return FilterSet(self.filters + other.filters, self.preamp_db + other.preamp_db, name or self.name)

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name, "preamp_db": self.preamp_db,
            "filters": [f.to_dict() for f in self.filters], "meta": dict(self.meta),
        }

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "FilterSet":
        return cls(
            tuple(FilterSpec.from_dict(f) for f in d.get("filters", [])),
            float(d.get("preamp_db", 0.0)), d.get("name", ""), d.get("meta", {}),
        )
