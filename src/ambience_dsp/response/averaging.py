"""Combining responses from several positions (extension point ``Averager``)."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol, Sequence

import numpy as np

from ..core.registry import Registry
from ..core.types import FrequencyResponse


class Averager(Protocol):
    name: str

    def combine(self, responses: Sequence[FrequencyResponse], weights: Sequence[float] | None = None) -> FrequencyResponse: ...


AVERAGERS: Registry[type] = Registry("averager")


def _stack(responses: Sequence[FrequencyResponse], weights: Sequence[float] | None) -> tuple[np.ndarray, np.ndarray, np.ndarray]:
    if not responses:
        raise ValueError("need at least one response")
    freqs = responses[0].freqs
    mags = np.array([r.interpolate(freqs).magnitude_db if r.freqs.shape != freqs.shape or not np.allclose(r.freqs, freqs)
                     else r.magnitude_db for r in responses])
    w = np.ones(len(responses)) if weights is None else np.asarray(weights, float)
    if w.shape != (len(responses),) or np.any(w < 0) or w.sum() <= 0:
        raise ValueError("weights must be non-negative, one per response, not all zero")
    return freqs, mags, w / w.sum()


@AVERAGERS.register("power")
@dataclass(frozen=True)
class PowerAverage:
    """Energy average: what a listener moving through the area hears on average."""

    name: str = "power"

    def combine(self, responses, weights=None) -> FrequencyResponse:
        freqs, mags, w = _stack(responses, weights)
        avg = 10 * np.log10(np.tensordot(w, 10 ** (mags / 10), axes=1))
        return FrequencyResponse(freqs, avg, None, {"average": self.name, "count": len(responses)})


@AVERAGERS.register("db")
@dataclass(frozen=True)
class DbAverage:
    """Mean of dB values: de-emphasises deep position-specific nulls."""

    name: str = "db"

    def combine(self, responses, weights=None) -> FrequencyResponse:
        freqs, mags, w = _stack(responses, weights)
        return FrequencyResponse(freqs, np.tensordot(w, mags, axes=1), None, {"average": self.name, "count": len(responses)})


def spread_db(responses: Sequence[FrequencyResponse]) -> FrequencyResponse:
    """Standard deviation across positions at each frequency (dB)."""
    freqs, mags, _ = _stack(responses, None)
    return FrequencyResponse(freqs, mags.std(axis=0), None, {"statistic": "std_db"})
