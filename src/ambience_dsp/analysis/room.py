"""Optional room geometry: enables mode prediction and the Schroeder frequency."""
from __future__ import annotations

import itertools
import math
from dataclasses import dataclass
from typing import Any, Mapping


@dataclass(frozen=True)
class PredictedMode:
    freq: float
    indices: tuple[int, int, int]

    @property
    def type(self) -> str:
        nonzero = sum(1 for n in self.indices if n)
        return {1: "axial", 2: "tangential", 3: "oblique"}[nonzero]

    @property
    def description(self) -> str:
        axis = ("length", "width", "height")
        if self.type == "axial":
            i = next(k for k, n in enumerate(self.indices) if n)
            order = self.indices[i]
            return f"{'first' if order == 1 else f'order-{order}'} {axis[i]} mode"
        return f"{self.type} mode {self.indices}"


@dataclass(frozen=True)
class RoomInfo:
    length_m: float
    width_m: float
    height_m: float

    def __post_init__(self) -> None:
        if min(self.length_m, self.width_m, self.height_m) <= 0:
            raise ValueError("room dimensions must be positive")

    @property
    def volume_m3(self) -> float:
        return self.length_m * self.width_m * self.height_m

    def modes(self, max_hz: float = 300.0, c: float = 343.0, max_order: int = 8) -> list[PredictedMode]:
        dims = (self.length_m, self.width_m, self.height_m)
        out = []
        for idx in itertools.product(range(max_order + 1), repeat=3):
            if not any(idx):
                continue
            f = c / 2 * math.sqrt(sum((n / d) ** 2 for n, d in zip(idx, dims)))
            if f <= max_hz:
                out.append(PredictedMode(f, idx))
        return sorted(out, key=lambda m: m.freq)

    def match(self, freq: float, tolerance: float = 0.05, c: float = 343.0) -> PredictedMode | None:
        """Closest predicted mode within ``tolerance``; axial modes preferred (strongest)."""
        cands = [m for m in self.modes(freq * 1.2, c) if abs(m.freq / freq - 1) <= tolerance]
        if not cands:
            return None
        rank = {"axial": 0, "tangential": 1, "oblique": 2}
        return min(cands, key=lambda m: (rank[m.type], abs(m.freq - freq)))

    def to_dict(self) -> dict[str, Any]:
        return {"length_m": self.length_m, "width_m": self.width_m, "height_m": self.height_m}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "RoomInfo":
        return cls(float(d["length_m"]), float(d["width_m"]), float(d["height_m"]))
