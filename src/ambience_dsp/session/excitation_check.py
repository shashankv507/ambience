"""Cross-excitation check (PLAN_002 P5): does the chain treat a sweep and a dense noise the same?

One playback, so all parts share the Bluetooth stream and the mic position: warm-up and sweeps (the
measurement the app normally makes), then periodic pink noise, then a log multitone. Each part is
analysed on its own, and pink and multitone are compared with the sweep per region.

What the answers mean:
- *Agree*: sweeps are a fair stand-in for music on this chain; the measurement can be trusted as is.
- *Pink differs*: the chain (Bluetooth's codec most likely, or a dynamic processor in the speaker)
  responds to the kind of signal. A correction measured with sweeps would then be wrong for music, and
  noise or music-like excitation (P6) is the better reference.
- *Multitone gap levels*: what the chain adds between the tones. The part that repeats every period is
  distortion or codec error, the rest is noise; either well above the room's noise points at the codec.
"""
from __future__ import annotations

from dataclasses import dataclass, replace
from typing import Any

import numpy as np

from ..core.regions import DEFAULT_REGIONS
from ..core.types import FrequencyResponse
from ..measurement import LogSweep, SweepSequence, condition
from ..measurement.drift import DriftEstimate
from ..measurement.periodic import PeriodicExcitation
from ..measurement.periodic_analysis import PeriodicResult, analyse_periodic
from ..response import ir_to_response
from .excitation_compare import Difference, GapLevels, compare, gap_levels, level_offset_db, smoothed_u
from .measurement import Measurement
from .session import MeasurementSession, SessionConfig, swept_regions

TAIL_S = 1.0  # each part's slice runs this far past its nominal end (latency)


@dataclass(frozen=True)
class ExcitationCheckPlan:
    sequence: SweepSequence
    pink: PeriodicExcitation
    multitone: PeriodicExcitation

    @classmethod
    def for_sweep(cls, sweep: LogSweep, repeats: int = 2) -> "ExcitationCheckPlan":
        """Periodic parts over the sweep's band at its peak level."""
        common = dict(f_start=sweep.f_start, f_end=sweep.f_end, fs=sweep.fs, level_dbfs=sweep.level_dbfs)
        return cls(SweepSequence(sweep, repeats), PeriodicExcitation("pink", **common),
                   PeriodicExcitation("multitone", **common))

    def parts(self) -> list[np.ndarray]:
        return [self.sequence.signal(), self.pink.signal(), self.multitone.signal()]

    def signal(self) -> np.ndarray:
        return np.concatenate(self.parts())

    @property
    def fs(self) -> int:
        return self.sequence.fs

    def slices(self, recording: np.ndarray) -> list[np.ndarray]:
        out, start = [], 0
        tail = int(TAIL_S * self.fs)
        for p in self.parts():
            out.append(recording[start: min(start + p.size + tail, recording.size)])
            start += p.size
        return out

    def to_dict(self) -> dict[str, Any]:
        return {"sequence": self.sequence.to_dict(), "pink": self.pink.to_dict(), "multitone": self.multitone.to_dict()}

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "ExcitationCheckPlan":
        return cls(SweepSequence.from_dict(d["sequence"]), PeriodicExcitation.from_dict(d["pink"]),
                   PeriodicExcitation.from_dict(d["multitone"]))


@dataclass(frozen=True)
class RegionCheck:
    name: str
    f_lo: float
    f_hi: float
    pink: Difference | None
    multitone: Difference | None
    gap: GapLevels | None
    sweep_distortion_pct: float | None
    sweep_distortion_limited: bool

    @property
    def differs(self) -> bool:
        return any(d is not None and d.differs for d in (self.pink, self.multitone))

    def to_dict(self) -> dict[str, Any]:
        return {"name": self.name, "f_lo": self.f_lo, "f_hi": self.f_hi,
                "pink": None if self.pink is None else self.pink.to_dict(),
                "multitone": None if self.multitone is None else self.multitone.to_dict(),
                "gap": None if self.gap is None else self.gap.to_dict(),
                "sweep_distortion_pct": self.sweep_distortion_pct,
                "sweep_distortion_limited": self.sweep_distortion_limited, "differs": self.differs}


@dataclass(frozen=True)
class ExcitationCheckResult:
    sweep: Measurement
    pink: PeriodicResult
    multitone: PeriodicResult
    pink_response: FrequencyResponse       # on the session grid, windowed like the sweep
    regions: tuple[RegionCheck, ...]
    offset_db: dict[str, float]             # overall level, other − sweep
    drift_ppm: dict[str, float]             # each part's own estimate (they share one stream)

    @property
    def verdict(self) -> str:
        return "differ" if any(r.differs for r in self.regions) else "agree"

    def to_dict(self) -> dict[str, Any]:
        return {"verdict": self.verdict, "regions": [r.to_dict() for r in self.regions],
                "offset_db": self.offset_db, "drift_ppm": self.drift_ppm}


def _sweep_at(m: Measurement, freqs: np.ndarray, config: SessionConfig) -> FrequencyResponse:
    """The sweep measurement's response at arbitrary frequencies (drift relabel as the session does)."""
    d = (m.quality.drift_ppm or 0.0) * 1e-6 if m.quality.drift_method else 0.0
    r = ir_to_response(m.ir, np.asarray(freqs) / (1 + d), config.window)
    return FrequencyResponse(np.asarray(freqs, float), r.magnitude_db)


def stream_drift(*parts: PeriodicResult) -> DriftEstimate | None:
    """The playback's clock drift from the periodic parts, for the sweeps that share their stream.

    Lining up repeated periods measures it to ~0.1 ppm (the TD-17 runs agreed to 0.1 ppm), far better
    than two sweep arrivals can. None when no part's estimate was applied: the sweeps then estimate their
    own."""
    applied = [p.drift for p in parts if p.drift.applied]
    if not applied:
        return None
    d = float(np.mean([e.drift for e in applied]))
    return DriftEstimate(d, d, max(e.residual_s for e in applied), sum(e.bands for e in applied), True, "periodic")


def run_check(plan: ExcitationCheckPlan, recording: np.ndarray, fs: int, channel: int | None = None,
              config: SessionConfig | None = None) -> ExcitationCheckResult:
    config = replace(config or SessionConfig(), excitation=plan.sequence.sweep)
    rec = condition(recording, fs, plan.fs, channel)
    s_rec, p_rec, m_rec = plan.slices(rec)
    pink = analyse_periodic(plan.pink, p_rec, config.compensate_drift)
    mt = analyse_periodic(plan.multitone, m_rec, config.compensate_drift)
    m = MeasurementSession(config).add_sequence(s_rec, plan.fs, plan.sequence, drift=stream_drift(pink, mt))

    grid = m.response.freqs
    pink_resp = ir_to_response(pink.impulse_response(config.ir_length_s), grid, config.window)
    mt_resp = mt.response()
    sweep_at_tones = _sweep_at(m, mt_resp.freqs, config)
    band = (plan.sequence.sweep.f_start, plan.sequence.sweep.f_end)
    offsets = {"pink": level_offset_db(pink_resp, m.response, band),
               "multitone": level_offset_db(mt_resp, sweep_at_tones, band)}
    sweep_q = {r.name: r for r in m.quality.regions}
    regions = []
    for r in swept_regions(plan.sequence.sweep, DEFAULT_REGIONS):
        q = sweep_q.get(r.name)
        u_sweep = q.uncertainty_db if q is not None else 0.0
        regions.append(RegionCheck(
            r.name, r.f_lo, r.f_hi,
            compare(pink_resp, m.response, r, offsets["pink"], smoothed_u(pink.freqs, pink.u_db, r), u_sweep),
            compare(mt_resp, sweep_at_tones, r, offsets["multitone"], smoothed_u(mt.freqs, mt.u_db, r), u_sweep),
            gap_levels(mt.gap, r, mt.periods) if mt.gap is not None else None,
            None if q is None else q.distortion_pct, bool(q is not None and q.distortion_limited)))
    drift = {"sweeps": m.quality.drift_ppm or 0.0, "pink": pink.drift.ppm, "multitone": mt.drift.ppm}
    return ExcitationCheckResult(m, pink, mt, pink_resp, tuple(regions), offsets, drift)
