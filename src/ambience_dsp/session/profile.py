"""RoomProfile: the persisted result of measuring a speaker in a room."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping

import numpy as np

from ..analysis.room import RoomInfo
from ..analysis.runner import AnalysisReport
from ..chain.layers import FilterLayer, correction_layer, tone_layer
from ..core.serialization import jsonable, serializable
from ..core.types import FrequencyResponse
from ..filters import FilterSet
from ..fitting.constraints import FitConstraints
from ..fitting.tonal import ToneCorrection


@serializable
@dataclass(frozen=True, eq=False)
class RoomProfile:
    KIND = "room_profile"

    name: str
    created_utc: str
    measured: FrequencyResponse          # averaged + smoothed response the fit used
    target_db: np.ndarray
    target: Mapping[str, Any]            # target curve description (target_from_dict)
    correction: FilterSet
    constraints: FitConstraints
    report: AnalysisReport
    fit_metrics: Mapping[str, float]
    predicted: FrequencyResponse
    positions: int
    excitation: Mapping[str, Any] = field(default_factory=dict)
    device: Mapping[str, Any] = field(default_factory=dict)
    room: RoomInfo | None = None
    calibration_id: str | None = None
    tone: ToneCorrection | None = None   # broad correction above the modal region (ADR_006)
    measured_uncertainty_db: np.ndarray | None = None  # 1-σ of the room average, per region resolution (ADR_011)
    measured_noise_uncertainty_db: np.ndarray | None = None  # its measurement-noise part (before/after comparisons)

    def layer(self, strength: float = 1.0) -> FilterLayer:
        return correction_layer(self.correction, strength)

    def tone_layer(self, strength: float = 1.0) -> FilterLayer | None:
        return tone_layer(self.tone.filters, strength) if self.tone and len(self.tone.filters) else None

    def to_dict(self) -> dict[str, Any]:
        return {
            "name": self.name, "created_utc": self.created_utc, "measured": self.measured.to_dict(),
            "target_db": jsonable(self.target_db), "target": dict(self.target), "correction": self.correction.to_dict(),
            "constraints": self.constraints.to_dict(), "report": self.report.to_dict(),
            "fit_metrics": dict(self.fit_metrics), "predicted": self.predicted.to_dict(), "positions": self.positions,
            "excitation": dict(self.excitation), "device": dict(self.device),
            "room": self.room.to_dict() if self.room else None, "calibration_id": self.calibration_id,
            "tone": self.tone.to_dict() if self.tone else None,
            "measured_uncertainty_db": None if self.measured_uncertainty_db is None else jsonable(self.measured_uncertainty_db),
            "measured_noise_uncertainty_db": None if self.measured_noise_uncertainty_db is None
            else jsonable(self.measured_noise_uncertainty_db),
        }

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "RoomProfile":
        return cls(
            d["name"], d["created_utc"], FrequencyResponse.from_dict(d["measured"]), np.asarray(d["target_db"], float),
            d.get("target", {}), FilterSet.from_dict(d["correction"]), FitConstraints.from_dict(d["constraints"]),
            AnalysisReport.from_dict(d["report"]), d.get("fit_metrics", {}), FrequencyResponse.from_dict(d["predicted"]),
            int(d.get("positions", 0)), d.get("excitation", {}), d.get("device", {}),
            RoomInfo.from_dict(d["room"]) if d.get("room") else None, d.get("calibration_id"),
            ToneCorrection.from_dict(d["tone"]) if d.get("tone") else None,
            None if d.get("measured_uncertainty_db") is None else np.asarray(d["measured_uncertainty_db"], float),
            None if d.get("measured_noise_uncertainty_db") is None else np.asarray(d["measured_noise_uncertainty_db"], float),
        )
