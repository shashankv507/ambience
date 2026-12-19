"""Target curves (extension point ``TargetCurve``) and level alignment."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Protocol, Sequence

import numpy as np

from ..core.grid import log_interp
from ..core.registry import Registry
from ..core.types import FrequencyResponse
from ..filters import biquad

FS_REF = 96000  # evaluate analog-like curves well below Nyquist artefacts


class TargetCurve(Protocol):
    name: str

    def evaluate(self, freqs: np.ndarray) -> np.ndarray:
        """Target shape in dB (relative; alignment sets absolute level)."""
        ...

    def to_dict(self) -> dict[str, Any]: ...


TARGETS: Registry[type] = Registry("target curve")


@TARGETS.register("flat")
@dataclass(frozen=True)
class FlatTarget:
    name: str = "flat"

    def evaluate(self, freqs: np.ndarray) -> np.ndarray:
        return np.zeros(np.shape(freqs))

    def to_dict(self) -> dict[str, Any]:
        return {"name": self.name}


@TARGETS.register("house")
@dataclass(frozen=True)
class HouseCurve:
    """Low-shelf bass lift plus a gentle downward tilt above ``tilt_from_hz``.

    Defaults (+4 dB below ~120 Hz, −0.5 dB/oct above 1 kHz) approximate the
    in-room response most listeners prefer over flat.
    """

    bass_gain_db: float = 4.0
    bass_corner_hz: float = 120.0
    tilt_db_per_octave: float = -0.5
    tilt_from_hz: float = 1000.0
    name: str = "house"

    def evaluate(self, freqs: np.ndarray) -> np.ndarray:
        f = np.asarray(freqs, float)
        shelf = biquad.magnitude_db(biquad.sos_response(biquad.low_shelf(self.bass_corner_hz, self.bass_gain_db, 0.6, FS_REF), f, FS_REF))
        tilt = self.tilt_db_per_octave * np.log2(np.maximum(f, self.tilt_from_hz) / self.tilt_from_hz)
        return shelf + tilt

    def to_dict(self) -> dict[str, Any]:
        return {"name": self.name, "bass_gain_db": self.bass_gain_db, "bass_corner_hz": self.bass_corner_hz,
                "tilt_db_per_octave": self.tilt_db_per_octave, "tilt_from_hz": self.tilt_from_hz}


@TARGETS.register("points")
@dataclass(frozen=True)
class PointsTarget:
    """User-defined curve through (freq, dB) points, log-interpolated."""

    points: tuple[tuple[float, float], ...]
    name: str = "points"

    def __post_init__(self) -> None:
        pts = tuple(sorted((float(f), float(g)) for f, g in self.points))
        if len(pts) < 2:
            raise ValueError("need at least two points")
        object.__setattr__(self, "points", pts)

    def evaluate(self, freqs: np.ndarray) -> np.ndarray:
        f, g = zip(*self.points)
        return log_interp(freqs, np.array(f), np.array(g))

    def to_dict(self) -> dict[str, Any]:
        return {"name": self.name, "points": [list(p) for p in self.points]}


@dataclass(frozen=True)
class RolloffTarget:
    """Wraps a target so it follows the speaker's natural low-frequency roll-off.

    Prevents the fitter from trying to extend a speaker below what it can
    physically reproduce (the main cause of over-excursion on boosted EQs).
    """

    base: TargetCurve
    highpass_hz: float
    order: int = 4
    name: str = "rolloff"

    def evaluate(self, freqs: np.ndarray) -> np.ndarray:
        hp = biquad.butterworth(self.highpass_hz, self.order, FS_REF, high=True)
        return self.base.evaluate(freqs) + biquad.magnitude_db(biquad.sos_response(hp, freqs, FS_REF))

    def to_dict(self) -> dict[str, Any]:
        return {"name": self.name, "base": self.base.to_dict(), "highpass_hz": self.highpass_hz, "order": self.order}


TARGETS.register("rolloff", RolloffTarget)


def target_from_dict(d: dict[str, Any]) -> TargetCurve:
    d = dict(d)
    name = d.pop("name")
    if name == "rolloff":
        return RolloffTarget(target_from_dict(d.pop("base")), **d)
    if name == "points":
        return PointsTarget(tuple(tuple(p) for p in d["points"]))
    return TARGETS.create(name, **d)


def align(target_db: np.ndarray, measured: FrequencyResponse, band: Sequence[float] = (300.0, 3000.0)) -> np.ndarray:
    """Shift the target so its median level matches the measurement in ``band``.

    The band sits above the room-mode region, so modal peaks do not bias the
    reference level (median is robust to remaining peaks/dips).
    """
    sel = (measured.freqs >= band[0]) & (measured.freqs <= band[1])
    if not sel.any():
        raise ValueError("alignment band outside measurement")
    return target_db + float(np.median(measured.magnitude_db[sel] - target_db[sel]))
