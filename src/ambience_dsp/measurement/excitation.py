"""Excitation extension point.

An excitation produces a playback signal and turns a recording of the system's
output back into an impulse response. Implementations: ``LogSweep`` (v1), ``PeriodicExcitation``
(pink noise, multitone; P5); planned: music-as-reference (P6).
"""
from __future__ import annotations

from typing import Any, Protocol

import numpy as np

from ..core.registry import Registry
from ..core.types import ImpulseResponse


class Excitation(Protocol):
    name: str
    fs: int

    def signal(self) -> np.ndarray:
        """Full playback signal (including any leading/trailing silence)."""
        ...

    def extract_ir(self, recording: np.ndarray, ir_length_s: float = 1.0) -> ImpulseResponse:
        """Recover the system impulse response from a recording at ``self.fs``."""
        ...

    def to_dict(self) -> dict[str, Any]: ...


EXCITATIONS: Registry[type] = Registry("excitation")


def excitation_from_dict(data: dict[str, Any]) -> Excitation:
    cls = EXCITATIONS.get(data["name"])
    return cls.from_dict(data)  # type: ignore[attr-defined]
