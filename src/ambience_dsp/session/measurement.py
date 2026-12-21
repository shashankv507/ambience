"""One measured position, and merging a top-up playback into it (PLAN_002 P4, ADR_013).

A position is normally one playback (one sweep or a :class:`SweepSequence`). A targeted top-up adds a
second playback at the same spot; the two are combined per frequency by their uncertainties with the
random-effects average of ADR_011, so the top-up dominates where it was aimed and a disagreement
between the playbacks widens the result's uncertainty instead of hiding.
"""
from __future__ import annotations

from dataclasses import dataclass, replace
from typing import Sequence

import numpy as np

from ..core.regions import DEFAULT_REGIONS, Region
from ..core.types import FrequencyResponse, ImpulseResponse
from ..measurement import LogSweep, QualityReport, QualityThresholds
from ..measurement.quality import RegionQuality, region_issues
from ..measurement.uncertainty import regional, uncertainty_db
from ..response import FractionalOctave
from .combine import WeightedAverage, weighted_average


@dataclass(frozen=True, eq=False)
class Measurement:
    label: str
    ir: ImpulseResponse
    response: FrequencyResponse
    quality: QualityReport
    noise_floor_db: np.ndarray | None = None  # expected single-sweep noise magnitude on the response grid (ADR_010)
    t_eff_s: np.ndarray | None = None         # effective analysis-window length per frequency
    sweeps_db: np.ndarray | None = None       # per-sweep magnitudes (N×F) when repeated sweeps were averaged
    n_avg: int = 1
    parts: tuple["Measurement", ...] = ()     # playbacks merged into this position (first = the original)
    sweep: LogSweep | None = None             # the (nominal) sweep that measured it

    @property
    def primary(self) -> "Measurement":
        """The playback that defines this position's sweep, noise floor and impulse response."""
        return self.parts[0] if self.parts else self

    def regional_uncertainty_db(self) -> np.ndarray | None:
        """Uncertainty at each region's own resolution (bass 1/12 octave … treble 1/3)."""
        if self.primary.noise_floor_db is None:
            return None
        return regional(self.response.freqs, self.uncertainty_db)

    def uncertainty_db(self, fraction: float) -> np.ndarray | None:
        """1-σ uncertainty of the 1/fraction-octave-smoothed response (None without a noise model)."""
        if self.parts:
            wa = _combine(self.parts, fraction)
            return None if wa is None else wa.uncertainty_db
        if self.noise_floor_db is None or self.t_eff_s is None:
            return None
        return uncertainty_db(self.response.freqs, self.response.magnitude_db, self.noise_floor_db, self.t_eff_s,
                              fraction, self.n_avg, self.sweeps_db)


def _smoothed(freqs: np.ndarray, db: np.ndarray, fraction: float) -> np.ndarray:
    return FractionalOctave(fraction).apply(FrequencyResponse(freqs, db)).magnitude_db


def _combine(parts: Sequence[Measurement], fraction: float) -> WeightedAverage | None:
    """Random-effects combination of same-position playbacks at 1/``fraction`` octave. Unlike positions,
    playbacks differ by little except in deep nulls, so their τ² is pooled only at that resolution:
    pooled wider, one null's disagreement would spread over its neighbours."""
    us = [p.uncertainty_db(fraction) for p in parts]
    if any(u is None for u in us):
        return None
    freqs = parts[0].response.freqs
    mags = np.array([p.response.interpolate(freqs).magnitude_db for p in parts])
    return weighted_average(freqs, mags, np.array(us), np.array([_smoothed(freqs, m, fraction) for m in mags]), fraction)


def _combined_magnitude(parts: Sequence[Measurement], regions: Sequence[Region]) -> np.ndarray | None:
    """The merged response, each region combined at its own resolution."""
    freqs = parts[0].response.freqs
    out = {}
    for fr in {r.fraction for r in regions}:
        wa = _combine(parts, fr)
        if wa is None:
            return None
        out[fr] = wa.magnitude_db
    return regional(freqs, lambda fr: out[fr], regions)


ALIGN_BAND_HZ = (40.0, 10000.0)  # level alignment band (as the sweep-to-sweep spread)


def level_offset_db(ref: Measurement, other: Measurement) -> float:
    """Overall level of ``other`` relative to ``ref`` (median 1/6-octave difference over their common band).
    The Bluetooth sink's level can still be settling (0.8 dB measured on the first sweep after the
    warm-up); overall level is not under test, so playbacks are compared at equal level."""
    freqs = ref.response.freqs
    d = _smoothed(freqs, other.response.interpolate(freqs).magnitude_db, 6) - _smoothed(freqs, ref.response.magnitude_db, 6)
    lo = max(ALIGN_BAND_HZ[0], *(_sweep_range(m)[0] for m in (ref, other)))
    hi = min(ALIGN_BAND_HZ[1], *(_sweep_range(m)[1] for m in (ref, other)))
    sel = (freqs >= lo) & (freqs <= hi)
    return float(np.median(d[sel])) if sel.any() else 0.0


def _sweep_range(m: Measurement) -> tuple[float, float]:
    return (m.sweep.f_start, m.sweep.f_end) if m.sweep is not None else (0.0, np.inf)


def _shifted(m: Measurement, db: float) -> Measurement:
    if db == 0:
        return m
    return replace(m, response=m.response.with_magnitude(m.response.magnitude_db + db, level_shift_db=db),
                   noise_floor_db=None if m.noise_floor_db is None else m.noise_floor_db + db,
                   sweeps_db=None if m.sweeps_db is None else m.sweeps_db + db)


def merge(base: Measurement, top_up: Measurement, thresholds: QualityThresholds = QualityThresholds(),
          regions: Sequence[Region] = DEFAULT_REGIONS) -> Measurement:
    """``base`` with ``top_up`` (same position, another playback) merged in, level-aligned to the
    original playback. Both need noise models."""
    first = base.primary
    parts = (*base.parts, _shifted(top_up, -level_offset_db(first, top_up))) if base.parts else \
        (base, _shifted(top_up, -level_offset_db(first, top_up)))
    mag = _combined_magnitude(parts, regions)
    if mag is None:
        raise ValueError("merging playbacks needs a noise model on each")
    freqs = base.response.freqs
    merged = Measurement(base.label, base.primary.ir, FrequencyResponse(freqs, mag, None, {"merged": len(parts)}),
                         base.quality, base.primary.noise_floor_db, base.primary.t_eff_s, None, base.primary.n_avg, parts,
                         base.primary.sweep)
    return replace(merged, quality=_merged_quality(merged, thresholds, regions))


def _merged_quality(m: Measurement, thresholds: QualityThresholds, regions: Sequence[Region]) -> QualityReport:
    first = m.primary.quality
    freqs = m.response.freqs
    by_name = {r.name: r for r in regions}
    out = []
    for rq in first.regions:
        r = by_name.get(rq.name)
        if r is None:
            continue
        sel = (freqs >= rq.f_lo) & (freqs < rq.f_hi)
        u = m.uncertainty_db(rq.fraction)
        part_q = [next((x for x in p.quality.regions if x.name == rq.name), None) for p in m.parts]
        snrs = [x.snr_db for x in part_q if x is not None]
        reps = [x.repeat_db for x in part_q if x is not None and x.repeat_db is not None]
        out.append(RegionQuality(rq.name, rq.f_lo, rq.f_hi, rq.fraction,
                                 float(10 * np.log10(np.sum(10 ** (np.array(snrs) / 10)))),
                                 float(np.median(u[sel])), min(reps) if reps else None))
    stale = set(region_issues(first.regions, thresholds))
    issues = tuple(i for i in first.issues if i not in stale) + region_issues(out, thresholds)
    return replace(first, regions=tuple(out), issues=issues, sweeps=sum(p.quality.sweeps for p in m.parts))
