"""EQ layers (extension point ``Layer``) — ADR_001.

The chain is an ordered list of layers whose dB curves add up. Roles:
``correction`` (room fix, strength 0–1), ``style`` (user EQ), ``protection``
(speaker high-pass), ``custom`` (e.g. Goal mode, loudness, ML suggestions).
"""
from __future__ import annotations

from dataclasses import dataclass, field, replace
from typing import Any, Mapping, Protocol

import numpy as np

from ..core.grid import log_interp
from ..core.registry import Registry
from ..filters import HIGH_PASS, FilterSet, FilterSpec

CORRECTION = "correction"
STYLE = "style"
PROTECTION = "protection"
CUSTOM = "custom"


class Layer(Protocol):
    name: str
    role: str
    enabled: bool

    def curve_db(self, freqs: np.ndarray, fs: int) -> np.ndarray: ...

    def to_dict(self) -> dict[str, Any]: ...


LAYERS: Registry[type] = Registry("layer")


@LAYERS.register("filters")
@dataclass(frozen=True)
class FilterLayer:
    """A FilterSet applied at ``strength`` (gains scale in dB)."""

    name: str
    filters: FilterSet
    role: str = STYLE
    strength: float = 1.0
    enabled: bool = True

    def __post_init__(self) -> None:
        if not 0 <= self.strength <= 1:
            raise ValueError("strength must be within [0, 1]")

    @property
    def effective(self) -> FilterSet:
        return self.filters.scaled(self.strength) if self.enabled else FilterSet()

    def curve_db(self, freqs: np.ndarray, fs: int) -> np.ndarray:
        if not self.enabled or self.strength == 0:
            return np.zeros(np.shape(freqs))
        return self.effective.response_db(freqs, fs)

    def with_strength(self, strength: float) -> "FilterLayer":
        return replace(self, strength=strength)

    def to_dict(self) -> dict[str, Any]:
        return {"type": "filters", "name": self.name, "role": self.role, "strength": self.strength,
                "enabled": self.enabled, "filters": self.filters.to_dict()}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "FilterLayer":
        return cls(d["name"], FilterSet.from_dict(d["filters"]), d.get("role", STYLE), float(d.get("strength", 1.0)),
                   bool(d.get("enabled", True)))


@LAYERS.register("curve")
@dataclass(frozen=True, eq=False)
class CurveLayer:
    """An arbitrary dB curve (log-interpolated). Not representable as biquads."""

    name: str
    freqs: np.ndarray
    gains_db: np.ndarray
    role: str = CUSTOM
    strength: float = 1.0
    enabled: bool = True
    meta: Mapping[str, Any] = field(default_factory=dict)

    def curve_db(self, freqs: np.ndarray, fs: int) -> np.ndarray:
        if not self.enabled:
            return np.zeros(np.shape(freqs))
        return self.strength * log_interp(freqs, np.asarray(self.freqs, float), np.asarray(self.gains_db, float))

    def to_dict(self) -> dict[str, Any]:
        return {"type": "curve", "name": self.name, "role": self.role, "strength": self.strength,
                "enabled": self.enabled, "freqs": list(map(float, self.freqs)), "gains_db": list(map(float, self.gains_db))}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "CurveLayer":
        return cls(d["name"], np.asarray(d["freqs"]), np.asarray(d["gains_db"]), d.get("role", CUSTOM),
                   float(d.get("strength", 1.0)), bool(d.get("enabled", True)))


def layer_from_dict(d: Mapping[str, Any]) -> Layer:
    return LAYERS.get(d["type"]).from_dict(d)  # type: ignore[attr-defined]


def correction_layer(filters: FilterSet, strength: float = 1.0, enabled: bool = True) -> FilterLayer:
    return FilterLayer("Room correction", filters, CORRECTION, strength, enabled)


def tone_layer(filters: FilterSet, strength: float = 1.0, enabled: bool = True) -> FilterLayer:
    """Broad tonal correction above the room-mode region (ADR_006), blended separately."""
    return FilterLayer("Tone correction", filters, CORRECTION, strength, enabled)


def style_layer(filters: FilterSet, name: str = "Sound style") -> FilterLayer:
    return FilterLayer(name, filters, STYLE)


def protection_layer(highpass_hz: float, order: int = 4) -> FilterLayer:
    """Speaker protection: removes content the speaker cannot reproduce (saves excursion and amp power)."""
    return FilterLayer("Speaker protection", FilterSet.of([FilterSpec(HIGH_PASS, highpass_hz, order=order)]), PROTECTION)
