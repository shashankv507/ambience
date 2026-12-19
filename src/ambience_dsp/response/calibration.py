"""Microphone calibration (extension point ``CalibrationProvider``).

A calibration describes the mic's own deviation from flat; it is subtracted
from measurements. Providers: per-file (UMIK-style), a library of built-ins
keyed by mic/phone model, and later an ML estimate for unknown phones.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping, Protocol

import numpy as np

from ..core.grid import log_interp
from ..core.serialization import jsonable, serializable
from ..core.types import FrequencyResponse


@serializable
@dataclass(frozen=True, eq=False)
class MicCalibration:
    KIND = "mic_calibration"

    mic_id: str
    freqs: np.ndarray
    gain_db: np.ndarray
    sensitivity_db: float | None = None
    meta: Mapping[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        f = np.asarray(self.freqs, float)
        g = np.asarray(self.gain_db, float)
        if f.ndim != 1 or f.shape != g.shape or f.size < 2 or np.any(np.diff(f) <= 0):
            raise ValueError("calibration needs >= 2 strictly increasing points")
        object.__setattr__(self, "freqs", f)
        object.__setattr__(self, "gain_db", g)

    @classmethod
    def flat(cls, mic_id: str = "flat") -> "MicCalibration":
        return cls(mic_id, np.array([1.0, 48000.0]), np.zeros(2))

    def at(self, freqs: np.ndarray) -> np.ndarray:
        return log_interp(freqs, self.freqs, self.gain_db)

    def apply(self, response: FrequencyResponse) -> FrequencyResponse:
        return response.with_magnitude(response.magnitude_db - self.at(response.freqs), keep_phase=True,
                                       calibration=self.mic_id)

    def to_dict(self) -> dict[str, Any]:
        return {"mic_id": self.mic_id, "freqs": jsonable(self.freqs), "gain_db": jsonable(self.gain_db),
                "sensitivity_db": self.sensitivity_db, "meta": jsonable(self.meta)}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "MicCalibration":
        return cls(d["mic_id"], d["freqs"], d["gain_db"], d.get("sensitivity_db"), d.get("meta", {}))


class CalibrationProvider(Protocol):
    def get(self, mic_id: str) -> MicCalibration | None: ...


class CalibrationLibrary:
    """In-memory provider; the app persists entries and seeds built-ins."""

    def __init__(self) -> None:
        self._items: dict[str, MicCalibration] = {"flat": MicCalibration.flat()}

    def add(self, cal: MicCalibration) -> None:
        self._items[cal.mic_id] = cal

    def get(self, mic_id: str) -> MicCalibration | None:
        return self._items.get(mic_id)

    def ids(self) -> list[str]:
        return sorted(self._items)
