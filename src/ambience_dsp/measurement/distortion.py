"""Harmonic distortion from the sweep itself (PLAN_002 P5, review item 2.3b).

Deconvolving an exponential sweep puts the k-th harmonic's impulse response L·ln(k) *before* the linear
one (Farina). The measurement already excludes it; here it is cut out and read. The k-th harmonic of the
fundamental f appears at k·f in that IR, with the inverse filter's 1/f weighting cancelling the sweep's
own, so |H_k(k·f)| / |H_1(f)| is directly the harmonic's amplitude relative to the fundamental.

Each order k gets a window from just before its arrival to 80 % of the way to order k-1; the fundamental
is read through a window of the same length, so the room's reverberation weighs equally on both. The
same window placed on a stretch of the deconvolution after the room has decayed (noise only) gives the
floor below which a distortion figure means nothing.

Plain sweeps only: a shaped sweep's harmonics are dispersed in time (their offset varies per segment).
"""
from __future__ import annotations

from dataclasses import dataclass, replace
from typing import Sequence

import numpy as np

from ..core.regions import Region
from ..core.types import FrequencyResponse
from ..response import FractionalOctave
from ..response.transform import spectrum_at
from .quality import RegionQuality
from .sweep import LogSweep

ORDERS = (2, 3, 4, 5)
LEAD_S = 0.002           # window start before each arrival
GAP_FRACTION = 0.8       # window length: this fraction of the time to the next-lower order's IR
MAX_WINDOW_S = 0.4
TAPER = 0.25             # half-Hann fade over the window's last quarter
NOISE_AFTER_S = 1.0      # the noise window starts this long after the linear peak (room decayed)
SMOOTHING = 6.0
LIMITED_MARGIN_DB = 3.0  # distortion within this of the noise floor is reported as noise-limited


@dataclass(frozen=True)
class HarmonicDistortion:
    freqs: np.ndarray        # fundamental frequency (Hz)
    thd_db: np.ndarray       # orders 2..5 (those inside the swept band) relative to the fundamental
    floor_db: np.ndarray     # what noise alone would read as THD (NaN when no noise stretch was available)
    orders: tuple[int, ...]

    def region(self, r: Region) -> tuple[float, bool] | None:
        """(median THD in %, noise-limited) over the region, or None where it is not measurable."""
        sel = (self.freqs >= r.f_lo) & (self.freqs < r.f_hi) & np.isfinite(self.thd_db)
        if not sel.any():
            return None
        thd = float(np.median(self.thd_db[sel]))
        floor = self.floor_db[sel]
        limited = bool(np.isfinite(floor).all() and thd - float(np.median(floor)) < LIMITED_MARGIN_DB)
        return 100 * 10 ** (thd / 20), limited


def _window(n: int, fs: int) -> np.ndarray:
    w = np.ones(n)
    lead = min(int(LEAD_S * fs), n // 4)
    if lead:
        w[:lead] = 0.5 - 0.5 * np.cos(np.pi * np.arange(lead) / lead)
    tail = int(TAPER * n)
    if tail:
        w[n - tail:] = 0.5 + 0.5 * np.cos(np.pi * np.arange(tail) / tail)
    return w


def _power(h: np.ndarray, start: int, length: int, fs: int, freqs: np.ndarray) -> np.ndarray:
    idx = (start + np.arange(length)) % h.size  # harmonics may wrap to the end of the circular result
    mag_db, _ = spectrum_at(h[idx] * _window(length, fs), fs, freqs)
    return 10 ** (mag_db / 10)


def harmonic_powers(sweep: LogSweep, recording: np.ndarray, peak: int, freqs: np.ndarray,
                    orders: Sequence[int] = ORDERS) -> dict[str, dict[int, np.ndarray]]:
    """Unsmoothed powers on ``freqs`` (fundamental axis): 'fund'[k] = |H_1(f)|² and 'harm'[k] = |H_k(k·f)|²
    through order k's window, 'noise'[k] = the noise stretch at k·f through the same window."""
    h = sweep.deconvolve(recording)
    fs = sweep.fs
    lead = int(LEAD_S * fs)
    out: dict[str, dict[int, np.ndarray]] = {"fund": {}, "harm": {}, "noise": {}}
    noise_start = peak + int(NOISE_AFTER_S * fs)
    for k in orders:
        gap = sweep.rate * (np.log(k) - np.log(k - 1))
        length = int(min(GAP_FRACTION * gap, MAX_WINDOW_S) * fs)
        centre = peak - int(round(sweep.harmonic_offset_s(k) * fs))
        out["fund"][k] = _power(h, peak - lead, length, fs, freqs)
        out["harm"][k] = _power(h, centre - lead, length, fs, k * freqs)
        if noise_start + length <= np.asarray(recording).size:
            out["noise"][k] = _power(h, noise_start, length, fs, k * freqs)
    return out


def harmonic_distortion(sweep: LogSweep, recordings: Sequence[np.ndarray], peaks: Sequence[int],
                        freqs: np.ndarray, orders: Sequence[int] = ORDERS) -> HarmonicDistortion | None:
    """THD per fundamental frequency, power-averaged over one or more sweeps of the same playback.
    ``peaks``: each recording's linear-IR peak (``source_peak_index``). None for shaped sweeps."""
    if sweep.shaped or not recordings:
        return None
    f = np.asarray(freqs, float)
    top = min(sweep.f_end, 0.45 * sweep.fs)
    used = tuple(k for k in orders if k * sweep.f_start < top)
    parts = [harmonic_powers(sweep, rec, int(p), f, used) for rec, p in zip(recordings, peaks)]
    sm = FractionalOctave(SMOOTHING, "power")

    def smoothed(p: np.ndarray) -> np.ndarray:
        return 10 ** (sm.apply(FrequencyResponse(f, 10 * np.log10(np.maximum(p, 1e-30)))).magnitude_db / 10)

    thd = np.zeros(f.size)
    floor = np.zeros(f.size)
    have_floor = all(k in p["noise"] for p in parts for k in used)
    for k in used:
        fund = smoothed(np.mean([p["fund"][k] for p in parts], axis=0))
        ok = k * f <= top  # this order is only measured where its harmonic was swept
        thd += np.where(ok, smoothed(np.mean([p["harm"][k] for p in parts], axis=0)) / fund, 0.0)
        if have_floor:
            floor += np.where(ok, smoothed(np.mean([p["noise"][k] for p in parts], axis=0)) / fund, 0.0)
    measurable = 2 * f <= top
    thd_db = np.where(measurable, 10 * np.log10(np.maximum(thd, 1e-30)), np.nan)
    floor_db = np.where(measurable & have_floor, 10 * np.log10(np.maximum(floor, 1e-30)), np.nan)
    return HarmonicDistortion(f, thd_db, floor_db, used)


def with_distortion(regions: Sequence[RegionQuality], d: HarmonicDistortion | None) -> tuple[RegionQuality, ...]:
    """``regions`` with their distortion figures filled in (unchanged where it is not measurable)."""
    if d is None:
        return tuple(regions)
    out = []
    for rq in regions:
        v = d.region(Region(rq.name, rq.f_lo, rq.f_hi, rq.fraction))
        out.append(rq if v is None else replace(rq, distortion_pct=v[0], distortion_limited=v[1]))
    return tuple(out)
