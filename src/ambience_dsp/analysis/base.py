"""Analysis framework: passes read a shared context and emit Findings + metrics.

Extension point ``AnalysisPass``: add a pass (e.g. waterfall resonance
detection, ML placement advice) and register it; the runner executes passes
in order so later passes can use metrics from earlier ones.
"""
from __future__ import annotations

from dataclasses import dataclass, field
from enum import Enum
from typing import Any, Mapping, Protocol, Sequence

import numpy as np

from ..core.registry import Registry
from ..core.types import FrequencyResponse, ImpulseResponse
from ..measurement.quality import QualityReport
from .room import RoomInfo


class Severity(str, Enum):
    INFO = "info"
    NOTICE = "notice"
    WARNING = "warning"

    @property
    def rank(self) -> int:
        return {"info": 0, "notice": 1, "warning": 2}[self.value]


@dataclass(frozen=True)
class Finding:
    """A plain-language result. ``kind`` is a stable machine id (UI icons, i18n)."""

    kind: str
    title: str
    detail: str
    severity: Severity = Severity.INFO
    frequency_hz: float | None = None
    value: float | None = None
    suggestion: str | None = None
    data: Mapping[str, Any] = field(default_factory=dict)

    def to_dict(self) -> dict[str, Any]:
        return {
            "kind": self.kind, "title": self.title, "detail": self.detail, "severity": self.severity.value,
            "frequency_hz": self.frequency_hz, "value": self.value, "suggestion": self.suggestion, "data": dict(self.data),
        }

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "Finding":
        return cls(d["kind"], d["title"], d["detail"], Severity(d.get("severity", "info")), d.get("frequency_hz"),
                   d.get("value"), d.get("suggestion"), d.get("data", {}))


@dataclass(frozen=True)
class AnalysisSettings:
    reference_band: tuple[float, float] = (300.0, 3000.0)
    mode_prominence_db: float = 3.0
    null_depth_db: float = 6.0
    null_max_width_oct: float = 0.4
    spread_warn_db: float = 4.0
    rt60_warn_s: float = 0.6
    low_cutoff_drop_db: float = 6.0
    default_upper_hz: float = 300.0
    speed_of_sound: float = 343.0


@dataclass
class AnalysisContext:
    average: FrequencyResponse
    positions: Sequence[FrequencyResponse] = ()
    impulse_responses: Sequence[ImpulseResponse] = ()
    qualities: Sequence[QualityReport] = ()
    room: RoomInfo | None = None
    settings: AnalysisSettings = field(default_factory=AnalysisSettings)
    metrics: dict[str, Any] = field(default_factory=dict)

    @property
    def modal_upper_hz(self) -> float:
        return float(self.metrics.get("correction_upper_hz", self.settings.default_upper_hz))

    @property
    def low_cutoff_hz(self) -> float:
        return float(self.metrics.get("low_cutoff_hz", self.average.freqs[0]))


class AnalysisPass(Protocol):
    name: str

    def run(self, ctx: AnalysisContext) -> list[Finding]: ...


ANALYSIS_PASSES: Registry[type] = Registry("analysis pass")


def local_deviation(resp: FrequencyResponse, fine_fraction: float = 24, trend_fraction: float = 1) -> tuple[np.ndarray, np.ndarray]:
    """(finely smoothed dB, deviation from a broad local trend in dB)."""
    from ..response.smoothing import FractionalOctave

    fine = FractionalOctave(fine_fraction, "power").apply(resp).magnitude_db
    trend = FractionalOctave(trend_fraction, "db").apply(resp.with_magnitude(fine)).magnitude_db
    return fine, fine - trend


def width_octaves(freqs: np.ndarray, left_idx: float, right_idx: float) -> float:
    idx = np.arange(freqs.size)
    lf = np.interp([left_idx, right_idx], idx, np.log2(freqs))
    return float(lf[1] - lf[0])
