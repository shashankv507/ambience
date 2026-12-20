"""Repeated sweeps in one continuous playback (review item 2.3).

On Bluetooth the first sweep after playback starts is unreliable: the stream comes
up with extra latency and the sink may ramp its level, which hits the bass because
the sweep starts there. A short warm-up sweep absorbs that. The measured sweeps
then share one stream, so their latency is identical and their impulse responses
line up sample for sample: averaging them coherently lowers noise by 10·log10(N) dB.
The spread between them is reported as a quality figure.
"""
from __future__ import annotations

from dataclasses import dataclass, replace
from typing import Any, Sequence

import numpy as np

from ..core.types import FrequencyResponse, ImpulseResponse
from .sweep import LogSweep


WARMUP_POST_S = 1.5


@dataclass(frozen=True)
class SweepSequence:
    sweep: LogSweep = LogSweep()
    repeats: int = 2
    warmup_s: float = 1.5  # 0 disables the warm-up sweep

    def __post_init__(self) -> None:
        if self.repeats < 1 or self.warmup_s < 0:
            raise ValueError("need repeats >= 1 and warmup_s >= 0")

    @property
    def warmup(self) -> LogSweep | None:
        if self.warmup_s == 0:
            return None
        # Trailing silence must outlast Bluetooth latency (0.55–0.85 s measured) plus room decay,
        # or the warm-up's end lands in the first measured slot.
        return replace(self.sweep, duration_s=self.warmup_s, pre_silence_s=0.2, post_silence_s=WARMUP_POST_S,
                       fade_in_s=min(self.sweep.fade_in_s, self.warmup_s / 4))

    @property
    def fs(self) -> int:
        return self.sweep.fs

    def signal(self) -> np.ndarray:
        parts = ([self.warmup.signal()] if self.warmup else []) + [self.sweep.signal()] * self.repeats
        return np.concatenate(parts)

    def segments(self, recording: np.ndarray, drift: float = 0.0) -> list[np.ndarray]:
        """One recording slice per measured sweep. Each slice runs a full slot plus the next
        slot's leading silence, so a late arrival (Bluetooth) still has its tail.

        ``drift``: slice on the recorder's stretched time axis (ADR_012), so every slice starts at the
        same point of its sweep and the arrivals coincide."""
        rec = np.asarray(recording, float)
        start = self.warmup.signal().size if self.warmup else 0
        slot = self.sweep.signal().size
        extra = int(self.sweep.pre_silence_s * self.fs)
        if drift == 0:
            return [rec[start + i * slot: start + (i + 1) * slot + extra] for i in range(self.repeats)]
        k = 1 + drift
        return [rec[int(round((start + i * slot) * k)): int(round((start + (i + 1) * slot + extra) * k))]
                for i in range(self.repeats)]

    def to_dict(self) -> dict[str, Any]:
        return {"sweep": self.sweep.to_dict(), "repeats": self.repeats, "warmup_s": self.warmup_s}

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "SweepSequence":
        return cls(LogSweep.from_dict(d["sweep"]), int(d.get("repeats", 2)), float(d.get("warmup_s", 1.5)))


def coherent_average(irs: Sequence[ImpulseResponse], max_misalign: int = 1) -> ImpulseResponse | None:
    """Sample-by-sample mean of IRs whose main arrivals coincide (within ``max_misalign``
    samples); None when they don't, and the caller should average magnitudes instead."""
    if not irs:
        raise ValueError("no impulse responses")
    peaks = [ir.meta.get("source_peak_index", ir.peak_index) for ir in irs]
    if max(peaks) - min(peaks) > max_misalign or len({ir.peak_index for ir in irs}) != 1:
        return None
    n = min(ir.samples.size for ir in irs)
    mean = np.mean([ir.samples[:n] for ir in irs], axis=0)
    delays = [ir.delay_s for ir in irs if ir.delay_s is not None]
    return ImpulseResponse(mean, irs[0].fs, irs[0].peak_index, float(np.mean(delays)) if delays else None,
                           meta={**dict(irs[0].meta), "averaged": len(irs)})


def repeat_spread_db(responses: Sequence[FrequencyResponse], band: tuple[float, float] = (40.0, 10000.0)) -> float:
    """RMS deviation of each response from their mean (dB), each first offset to the mean by its median
    (overall level is not under test). Callers should pass smoothed responses: unsmoothed notches dominate."""
    f = responses[0].freqs
    sel = (f >= band[0]) & (f <= band[1])
    m = np.array([r.interpolate(f).magnitude_db[sel] for r in responses])
    mean = m.mean(axis=0)
    d = m - mean
    d = d - np.median(d, axis=1, keepdims=True)
    return float(np.sqrt(np.mean(d**2)))
