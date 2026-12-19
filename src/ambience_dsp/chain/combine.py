"""Combining layers into the final curve with safety invariants applied."""
from __future__ import annotations

from dataclasses import asdict, dataclass, field
from typing import Any, Mapping, Sequence

import numpy as np

from ..core.grid import DEFAULT_GRID
from ..core.serialization import serializable
from .layers import Layer, layer_from_dict


@dataclass(frozen=True)
class SafetyConfig:
    """Non-negotiable output safety. The limiter is always on (not configurable)."""

    max_total_boost_db: float = 6.0
    knee_db: float = 0.5
    auto_headroom: bool = True
    headroom_margin_db: float = 0.5
    limiter_threshold_dbfs: float = -1.0
    limiter_attack_ms: float = 1.0
    limiter_release_ms: float = 60.0

    def __post_init__(self) -> None:
        if self.max_total_boost_db < 0 or self.knee_db <= 0:
            raise ValueError("max_total_boost_db must be >= 0 and knee_db > 0")
        if self.limiter_threshold_dbfs > 0:
            raise ValueError("limiter threshold must be <= 0 dBFS")

    @property
    def limiter_enabled(self) -> bool:
        return True

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "SafetyConfig":
        return cls(**{k: v for k, v in d.items() if k in cls.__dataclass_fields__})


@serializable
@dataclass(frozen=True)
class ChainConfig:
    """What the user has active: ordered layers + safety. Persisted per output device."""

    KIND = "chain_config"

    layers: tuple[Layer, ...] = ()
    safety: SafetyConfig = field(default_factory=SafetyConfig)
    fs: int = 48000

    def __post_init__(self) -> None:
        object.__setattr__(self, "layers", tuple(self.layers))

    def layer(self, role: str) -> Layer | None:
        return next((l for l in self.layers if l.role == role), None)

    def replace_layer(self, new: Layer) -> "ChainConfig":
        layers = [new if l.name == new.name else l for l in self.layers]
        if new.name not in {l.name for l in self.layers}:
            layers.append(new)
        return ChainConfig(tuple(layers), self.safety, self.fs)

    def to_dict(self) -> dict[str, Any]:
        return {"layers": [l.to_dict() for l in self.layers], "safety": self.safety.to_dict(), "fs": self.fs}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "ChainConfig":
        return cls(tuple(layer_from_dict(l) for l in d.get("layers", [])), SafetyConfig.from_dict(d.get("safety", {})),
                   int(d.get("fs", 48000)))


@dataclass(frozen=True, eq=False)
class CombinedCurve:
    freqs: np.ndarray
    total_db: np.ndarray       # after boost cap, before preamp
    uncapped_db: np.ndarray
    layer_curves: Mapping[str, np.ndarray]
    preamp_db: float
    chain: ChainConfig
    warnings: tuple[str, ...] = ()

    @property
    def final_db(self) -> np.ndarray:
        """What the listener gets relative to bypass (includes headroom gain)."""
        return self.total_db + self.preamp_db

    @property
    def max_boost_db(self) -> float:
        return float(self.total_db.max())


def soft_cap(x: np.ndarray, cap: float, knee: float) -> np.ndarray:
    """Smooth min(x, cap): strictly below ``cap``, ≈x well below it."""
    return cap - knee * np.logaddexp(0.0, (cap - x) / knee)


def combine(chain: ChainConfig, freqs: np.ndarray | None = None) -> CombinedCurve:
    f = DEFAULT_GRID.freqs() if freqs is None else np.asarray(freqs, float)
    f = f[f < chain.fs / 2]
    s = chain.safety
    curves = {l.name: l.curve_db(f, chain.fs) for l in chain.layers}
    uncapped = np.sum(list(curves.values()), axis=0) if curves else np.zeros(f.size)
    total = np.minimum(uncapped, soft_cap(uncapped, s.max_total_boost_db, s.knee_db))
    warnings: list[str] = []
    limited = (uncapped - total) > 0.5
    if limited.any():
        lo, hi = f[limited][0], f[limited][-1]
        warnings.append(f"Total boost limited to +{s.max_total_boost_db:g} dB between {lo:.0f} and {hi:.0f} Hz "
                        "to protect the speaker.")
    peak = float(total.max())
    preamp = -(peak + s.headroom_margin_db) if (s.auto_headroom and peak > 0) else 0.0
    return CombinedCurve(f, total, uncapped, curves, preamp, chain, tuple(warnings))
