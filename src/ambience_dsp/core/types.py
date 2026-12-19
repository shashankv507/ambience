"""Core immutable data types exchanged between modules."""
from __future__ import annotations

from dataclasses import dataclass, field, replace
from typing import Any, Mapping

import numpy as np

from .grid import band_mask, log_interp
from .serialization import jsonable, serializable


def _as_1d(name: str, value: Any) -> np.ndarray:
    arr = np.asarray(value, dtype=float)
    if arr.ndim != 1:
        raise ValueError(f"{name} must be 1-D")
    return arr


@serializable
@dataclass(frozen=True, eq=False)
class FrequencyResponse:
    """Magnitude (dB) and optional phase (radians) at strictly increasing frequencies."""

    KIND = "frequency_response"

    freqs: np.ndarray
    magnitude_db: np.ndarray
    phase_rad: np.ndarray | None = None
    meta: Mapping[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        f = _as_1d("freqs", self.freqs)
        m = _as_1d("magnitude_db", self.magnitude_db)
        if f.shape != m.shape:
            raise ValueError("freqs and magnitude_db must have the same length")
        if f.size == 0 or f[0] <= 0 or np.any(np.diff(f) <= 0):
            raise ValueError("freqs must be positive and strictly increasing")
        if not np.all(np.isfinite(m)):
            raise ValueError("magnitude_db must be finite")
        object.__setattr__(self, "freqs", f)
        object.__setattr__(self, "magnitude_db", m)
        if self.phase_rad is not None:
            p = _as_1d("phase_rad", self.phase_rad)
            if p.shape != f.shape:
                raise ValueError("phase_rad must match freqs")
            object.__setattr__(self, "phase_rad", p)
        object.__setattr__(self, "meta", dict(self.meta))

    def __len__(self) -> int:
        return self.freqs.size

    def with_magnitude(self, magnitude_db: np.ndarray, keep_phase: bool = False, **meta: Any) -> "FrequencyResponse":
        return replace(
            self,
            magnitude_db=magnitude_db,
            phase_rad=self.phase_rad if keep_phase else None,
            meta={**self.meta, **meta},
        )

    def offset(self, db: float) -> "FrequencyResponse":
        return self.with_magnitude(self.magnitude_db + db, keep_phase=True)

    def interpolate(self, freqs: np.ndarray) -> "FrequencyResponse":
        """Resample onto ``freqs`` (log-frequency interpolation, edges held)."""
        freqs = np.asarray(freqs, float)
        mag = log_interp(freqs, self.freqs, self.magnitude_db)
        phase = None
        if self.phase_rad is not None:
            phase = log_interp(freqs, self.freqs, np.unwrap(self.phase_rad))
        return FrequencyResponse(freqs, mag, phase, self.meta)

    def band_level(self, f_lo: float, f_hi: float, stat: str = "median") -> float:
        sel = band_mask(self.freqs, f_lo, f_hi)
        if not sel.any():
            raise ValueError(f"no points in band {f_lo}-{f_hi} Hz")
        values = self.magnitude_db[sel]
        if stat == "median":
            return float(np.median(values))
        if stat == "mean":
            return float(np.mean(values))
        if stat == "power":
            return float(10 * np.log10(np.mean(10 ** (values / 10))))
        raise ValueError(f"unknown stat {stat!r}")

    def to_dict(self) -> dict[str, Any]:
        return {
            "freqs": jsonable(self.freqs),
            "magnitude_db": jsonable(self.magnitude_db),
            "phase_rad": None if self.phase_rad is None else jsonable(self.phase_rad),
            "meta": jsonable(self.meta),
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "FrequencyResponse":
        return cls(data["freqs"], data["magnitude_db"], data.get("phase_rad"), data.get("meta", {}))


@serializable
@dataclass(frozen=True, eq=False)
class ImpulseResponse:
    """A measured or simulated impulse response.

    ``peak_index`` locates the main arrival inside ``samples``; ``delay_s`` is the
    system latency (e.g. Bluetooth) recovered during extraction, if known.
    """

    KIND = "impulse_response"

    samples: np.ndarray
    fs: int
    peak_index: int = 0
    delay_s: float | None = None
    meta: Mapping[str, Any] = field(default_factory=dict)

    def __post_init__(self) -> None:
        s = _as_1d("samples", self.samples)
        if s.size == 0:
            raise ValueError("samples must not be empty")
        if self.fs <= 0:
            raise ValueError("fs must be positive")
        if not 0 <= self.peak_index < s.size:
            raise ValueError("peak_index out of range")
        object.__setattr__(self, "samples", s)
        object.__setattr__(self, "fs", int(self.fs))
        object.__setattr__(self, "peak_index", int(self.peak_index))
        object.__setattr__(self, "meta", dict(self.meta))

    @property
    def duration_s(self) -> float:
        return self.samples.size / self.fs

    @property
    def times_s(self) -> np.ndarray:
        """Sample times relative to the main peak."""
        return (np.arange(self.samples.size) - self.peak_index) / self.fs

    def to_dict(self) -> dict[str, Any]:
        return {
            "samples": jsonable(self.samples),
            "fs": self.fs,
            "peak_index": self.peak_index,
            "delay_s": self.delay_s,
            "meta": jsonable(self.meta),
        }

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "ImpulseResponse":
        return cls(data["samples"], data["fs"], data.get("peak_index", 0), data.get("delay_s"), data.get("meta", {}))
