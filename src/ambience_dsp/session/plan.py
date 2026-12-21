"""Smart sweep planning (PLAN_002 P4, ADR_013).

Measured fact behind the design: on a loud chain (TD-17 → Thump) room noise adds only ~0.02 dB of
uncertainty; sweep-to-sweep variation dominates. Re-shaping the sweep cannot reduce that and could
hurt it, so the planner does no harm by construction:

- :func:`plan_sweep` predicts, from a reference measurement (the level check or an earlier position),
  the noise-only uncertainty the planned measurement would have. Bands where noise would use more than
  its budget (half the target variance) get more time; every other band keeps the plain sweep's
  rate, minus whatever the needy bands borrow (down to ``MIN_SHARE``). If no band needs help, the
  plain sweep comes back unchanged.
- :func:`band_limited` stops the sweep where its data stops being used (an octave-ish above the tone
  correction's top), which also removes the shrillest part.
- :func:`plan_top_up` turns a region that missed its target into a follow-up playback: more repeats
  when the sweeps disagreed, more time in that band when noise was the cause.

Prediction uses the P1 model (ADR_010): a sweep's noise floor scales with its deconvolution gain
|G(f)|² (:meth:`LogSweep.noise_gain`), so the reference's floor transfers exactly to any other sweep.
"""
from __future__ import annotations

from dataclasses import dataclass, replace
from typing import Sequence

import numpy as np

from ..core.regions import DEFAULT_REGIONS, Region
from ..core.types import FrequencyResponse
from ..fitting import TonalSettings
from ..measurement import LogSweep, SweepSequence
from ..measurement.quality import CORRECTED_REGIONS
from ..measurement.uncertainty import SIGMA_PER_R, cells, regional, uncertainty_db
from ..response import FractionalOctave
from .measurement import Measurement

KNOTS_PER_OCTAVE = 3      # shape resolution: 1/3 octave
MAX_BOOST = 8.0           # most time a band gets relative to the plain sweep (+9 dB SNR)
MIN_SHARE = 0.5           # least a band keeps when others borrow (−3 dB SNR, harmless where noise is negligible)
MIN_GAIN = 1.25           # shape only when some band needs at least 25 % more time
SUBSONIC_HZ = 40.0        # never dwell longer than the plain sweep below this (driver excursion)
NOISE_BUDGET = 0.5        # share of the target variance noise may use; the rest is left for sweep-to-sweep variation
SPEAKER_RANGE_DB = 15.0   # bands this far below the 200 Hz–2 kHz level are outside the speaker's range
TOP_MARGIN_OCT = 2 / 3    # band limit above the tone correction's top: room for its 1/3-octave smoothing
MAX_TOP_UP_REPEATS = 6


def band_limited(sweep: LogSweep, calibrated: bool, tone: TonalSettings = TonalSettings()) -> LogSweep:
    """``sweep`` ending ``TOP_MARGIN_OCT`` above the top of the tone correction (8 kHz with a phone mic)."""
    top = (tone.f_max if calibrated else tone.uncalibrated_f_max) * 2.0 ** TOP_MARGIN_OCT
    if top >= sweep.f_end:
        return sweep
    return replace(sweep, f_end=top, shape_hz=(), shape_weights=())


@dataclass(frozen=True)
class SweepPlan:
    sweep: LogSweep
    predicted_u_db: np.ndarray       # noise-only regional uncertainty the planned measurement should reach
    region_u_db: dict[str, float]    # its median per region
    target_db: float

    @property
    def shaped(self) -> bool:
        return self.sweep.shaped

    @property
    def meets_target(self) -> bool:
        return all(u <= self.target_db for n, u in self.region_u_db.items() if n in CORRECTED_REGIONS)


@dataclass(frozen=True)
class TopUp:
    sequence: SweepSequence
    regions: tuple[str, ...]          # regions it is aimed at
    cause: str                        # "noise" or "repeatability"
    region_u_db: dict[str, float]     # predicted uncertainty per region after merging
    target_db: float

    @property
    def duration_s(self) -> float:
        return self.sequence.signal().size / self.sequence.fs


# -- prediction ------------------------------------------------------------------------------------
def _reference_sweep(m: Measurement) -> LogSweep:
    p = m.primary
    if p.sweep is None:
        raise ValueError("planning needs a sweep measurement")
    return p.sweep


def transfer_floor(floor_db: np.ndarray, source: LogSweep, target: LogSweep, freqs: np.ndarray) -> np.ndarray:
    """A single-sweep noise floor measured with ``source`` as it would be with ``target``."""
    n = max(source.signal().size, target.signal().size)
    g_src = np.maximum(source.noise_gain(freqs, n), 1e-300)
    g_tgt = np.maximum(target.noise_gain(freqs, n), 1e-300)
    return floor_db + 10 * np.log10(g_tgt / g_src)


def _linear_noise_u(freqs: np.ndarray, resp_db: np.ndarray, floor_db: np.ndarray, t_eff_s: np.ndarray,
                    repeats: int, regions: Sequence[Region]) -> np.ndarray:
    """Noise-only uncertainty per region resolution without the σ cap (it must scale with time)."""
    def at(fraction: float) -> np.ndarray:
        sm = lambda db: FractionalOctave(fraction).apply(FrequencyResponse(freqs, db)).magnitude_db
        snr = sm(resp_db) - sm(floor_db)
        return SIGMA_PER_R * 10 ** (-snr / 20) / np.sqrt(cells(freqs, t_eff_s, fraction) * repeats)
    return regional(freqs, at, regions)


def _predicted(m: Measurement, sweep: LogSweep, repeats: int, regions: Sequence[Region]) -> np.ndarray:
    p = m.primary
    floor = transfer_floor(p.noise_floor_db, _reference_sweep(m), sweep, p.response.freqs)
    return regional(p.response.freqs, lambda fr: uncertainty_db(p.response.freqs, p.response.magnitude_db, floor,
                                                                p.t_eff_s, fr, repeats), regions)


def _region_medians(freqs: np.ndarray, u: np.ndarray, sweep: LogSweep, regions: Sequence[Region]) -> dict[str, float]:
    out = {}
    for r in regions:
        sel = (freqs >= max(r.f_lo, sweep.f_start)) & (freqs < min(r.f_hi, sweep.f_end))
        if sel.any():
            out[r.name] = float(np.median(u[sel]))
    return out


# -- shaping ---------------------------------------------------------------------------------------
def shape_edges(f_start: float, f_end: float) -> np.ndarray:
    """Segment edges every 1/``KNOTS_PER_OCTAVE`` octave; a last sliver under half a step joins its neighbour."""
    step = 2.0 ** (1 / KNOTS_PER_OCTAVE)
    inner = []
    f = f_start * step
    while f < f_end / np.sqrt(step):
        inner.append(f)
        f *= step
    return np.array([f_start, *inner, f_end])


def _segment_mean(freqs: np.ndarray, values: np.ndarray, edges: np.ndarray) -> np.ndarray:
    out = np.empty(edges.size - 1)
    for i in range(out.size):
        sel = (freqs >= edges[i]) & (freqs < edges[i + 1])
        out[i] = values[sel].mean() if sel.any() else np.interp(np.sqrt(edges[i] * edges[i + 1]), freqs, values)
    return out


def fit_weights(need: np.ndarray, edges: np.ndarray) -> np.ndarray:
    """Segment weights (1 = the plain sweep's rate) giving each segment max(need, c) with the same total
    time as the plain sweep; c ∈ [MIN_SHARE, 1] is found by bisection. When even c = MIN_SHARE does
    not fit, the needs are returned as they are and the sweep's normalisation scales them all down."""
    ln = np.log(edges[1:] / edges[:-1])
    total = ln.sum()
    used = lambda c: float(np.sum(np.maximum(need, c) * ln))
    if used(MIN_SHARE) >= total:
        return np.maximum(need, MIN_SHARE)
    lo, hi = MIN_SHARE, 1.0
    for _ in range(60):
        mid = 0.5 * (lo + hi)
        lo, hi = (mid, hi) if used(mid) < total else (lo, mid)
    return np.maximum(need, 0.5 * (lo + hi))


def _cap(freqs: np.ndarray, need: np.ndarray, resp_db: np.ndarray, f_end: float) -> np.ndarray:
    """Bound the time asked for: never beyond MAX_BOOST, never more than plain below SUBSONIC_HZ,
    outside the speaker's range (no output there to measure) or in the sweep's top 1/3 octave (its
    uncertainty is the band edge's, which more time would not fix)."""
    sm = FractionalOctave(3).apply(FrequencyResponse(freqs, resp_db)).magnitude_db
    ref = np.median(sm[(freqs >= 200) & (freqs <= 2000)])
    plain_only = (freqs < SUBSONIC_HZ) | (sm < ref - SPEAKER_RANGE_DB) | (freqs > f_end / 2.0 ** (1 / KNOTS_PER_OCTAVE))
    limit = np.where(plain_only, 1.0, MAX_BOOST)
    return np.minimum(need, limit)


def _shaped(base: LogSweep, edges: np.ndarray, weights: np.ndarray) -> LogSweep:
    return replace(base, shape_hz=tuple(float(f) for f in edges[1:-1]), shape_weights=tuple(float(w) for w in weights))


def plan_sweep(base: LogSweep, reference: Measurement, repeats: int = 1, target_db: float = 0.5,
               regions: Sequence[Region] = DEFAULT_REGIONS) -> SweepPlan:
    """Shape ``base`` (plain, already band-limited) so noise stays within budget, from ``reference``."""
    p = reference.primary
    if p.noise_floor_db is None or p.t_eff_s is None:
        raise ValueError("planning needs a reference measurement with a noise model")
    if base.shaped:
        raise ValueError("plan from a plain sweep")
    freqs = p.response.freqs
    floor = transfer_floor(p.noise_floor_db, _reference_sweep(reference), base, freqs)
    u = _linear_noise_u(freqs, p.response.magnitude_db, floor, p.t_eff_s, repeats, regions)
    need = _cap(freqs, (u / (target_db * np.sqrt(NOISE_BUDGET))) ** 2, p.response.magnitude_db, base.f_end)
    edges = shape_edges(base.f_start, base.f_end)
    seg = _segment_mean(freqs, need, edges)
    sweep = base if seg.max() < MIN_GAIN else _shaped(base, edges, fit_weights(seg, edges))
    pred = _predicted(reference, sweep, repeats, regions)
    return SweepPlan(sweep, pred, _region_medians(freqs, pred, sweep, regions), target_db)


def plan_top_up(m: Measurement, sequence: SweepSequence, target_db: float = 0.5,
                max_repeats: int = MAX_TOP_UP_REPEATS, regions: Sequence[Region] = DEFAULT_REGIONS) -> TopUp | None:
    """A follow-up playback for the corrected regions of ``m`` that missed ``target_db``, or None.

    Per frequency, the current uncertainty splits into a per-sweep noise part (shrinks with time spent
    at that frequency) and a sweep-to-sweep part. Real recordings (ADR_013) show the latter is mostly
    slow variation of the playback chain, shared by the sweeps of one playback: averaging more of them
    barely helps, so a top-up counts as one more independent sample of it whatever its repeats. The
    top-up gets the fewest repeats (≥ 2, for drift estimation) whose merged prediction meets the target;
    for a repeatability cause that is always 2."""
    p = m.primary
    u_now = m.regional_uncertainty_db()
    if u_now is None or p.t_eff_s is None:
        return None
    base = sequence.sweep
    if base.shaped:
        base = replace(base, shape_hz=(), shape_weights=())
    freqs = p.response.freqs
    now = _region_medians(freqs, u_now, base, regions)
    failing = tuple(n for n in CORRECTED_REGIONS if now.get(n, 0.0) > target_db)
    if not failing:
        return None
    noise1 = _predicted(m, base, 1, regions)                       # one top-up sweep, noise only
    own1 = _predicted(m, _reference_sweep(m), 1, regions)          # one sweep of the original playback
    total1 = regional(freqs, lambda fr: _part_u(p, fr), regions) ** 2 * p.n_avg
    sys1 = np.maximum(total1 - own1**2, 0.0)
    sel = np.zeros(freqs.size, bool)
    for r in regions:
        if r.name in failing:
            sel |= (freqs >= r.f_lo) & (freqs < min(r.f_hi, base.f_end))
    cause = "noise" if np.median(noise1[sel] ** 2) > np.median(sys1[sel]) else "repeatability"
    want = 1 / np.sqrt(np.maximum(1 / target_db**2 - 1 / u_now**2, 1e-12))  # what the top-up alone must reach
    edges = shape_edges(base.f_start, base.f_end)
    best = None
    for n in range(2, max(max_repeats, 2) + 1):
        sweep, w = base, np.ones(freqs.size)
        if cause == "noise":
            room = n * want**2 - sys1
            need = np.where(sel, np.where(room > 0, noise1**2 / np.maximum(room, 1e-12), MAX_BOOST), 0.0)
            need = _cap(freqs, need, p.response.magnitude_db, base.f_end)
            seg = _segment_mean(freqs, need, edges)
            if seg.max() >= MIN_GAIN:
                sweep = _shaped(base, edges, fit_weights(seg, edges))
                w = _relative_rate(sweep, freqs)
        top = np.sqrt(noise1**2 / (w * n) + sys1)
        merged = 1 / np.sqrt(1 / u_now**2 + 1 / top**2)
        medians = _region_medians(freqs, merged, base, regions)
        best = TopUp(replace(sequence, sweep=sweep, repeats=n), failing, cause, medians, target_db)
        if cause == "repeatability" or all(medians[name] <= target_db for name in failing):
            break
    return best


def _part_u(p: Measurement, fraction: float) -> np.ndarray:
    u = p.uncertainty_db(fraction)
    assert u is not None
    return u


def _relative_rate(sweep: LogSweep, freqs: np.ndarray) -> np.ndarray:
    """Each frequency's sweep rate relative to the plain sweep of the same range and duration."""
    seg = sweep.segments()
    f = np.clip(freqs, seg.f0[0], seg.f1[-1])
    i = np.clip(np.searchsorted(seg.f0, f, side="right") - 1, 0, seg.f0.size - 1)
    return seg.rate[i] / sweep.rate
