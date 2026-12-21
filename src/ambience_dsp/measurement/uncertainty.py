"""Per-frequency measurement uncertainty (PLAN_002 P1, ADR_010).

Noise floor: stationary room noise of one-sided PSD S(f) passes the sweep deconvolution
(gain |G(f)|²) and the analysis time window w, giving an expected noise magnitude
    E|N(f)|² = fs/2 · S(f) · |G(f)|² · Σw²(f)
in the same units as the measured response (an unnormalised DFT of the windowed IR).

Uncertainty at 1/``fraction``-octave resolution: the noise phasor perturbs the magnitude by
σ ≈ 6.14·r dB (r = noise/signal amplitude), averaged over K independent values in the
smoothing band (see :func:`cells`). Sweep-to-sweep spread beyond what noise explains is
a systematic term; both shrink with the number of sweeps averaged.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Any, Sequence

import numpy as np

from ..core.regions import DEFAULT_REGIONS, Region
from ..core.types import FrequencyResponse, ImpulseResponse
from ..response.smoothing import FractionalOctave
from ..response.transform import FrequencyDependentWindow, TimeWindow, Window, _half_windows
from .noise import NoiseProfile
from .quality import RegionQuality
from .sweep import LogSweep

SIGMA_PER_R = 20 / np.log(10) / np.sqrt(2)  # 6.14 dB per unit amplitude ratio (small-noise limit)
SIGMA_CAP_DB = 6.0                          # beyond this the point carries no usable information
REPEAT_POOL = 3.0  # pool sweep-to-sweep variance over 1/3 octave: per point, 2 sweeps give a 1-dof estimate whose
                   # median is 0.67σ; pooled, real 2-sweep errors are matched (ADR_013)


@dataclass(frozen=True)
class WindowEnergy:
    sum_sq: np.ndarray  # Σw² per frequency
    t_eff_s: np.ndarray  # effective duration (Σw)²/Σw²/fs per frequency


def _time_window_energy(ir: ImpulseResponse, left_s: float, right_s: float, taper: float) -> tuple[float, float]:
    nl = min(int(round(left_s * ir.fs)), ir.peak_index)
    nr = min(int(round(right_s * ir.fs)), ir.samples.size - ir.peak_index)
    w = _half_windows(nl, nr, nl, int(nr * taper))
    s2 = float(np.sum(w**2))
    return s2, float(np.sum(w)) ** 2 / s2 / ir.fs


def window_energy(window: Window, ir: ImpulseResponse, freqs: np.ndarray) -> WindowEnergy:
    freqs = np.asarray(freqs, float)
    if isinstance(window, FrequencyDependentWindow):
        lengths = np.geomspace(window.min_s, window.max_s, window.bank_size)
        e = np.array([_time_window_energy(ir, window.left_s, L, 0.5) for L in lengths])
        want = np.clip(window.cycles / freqs, window.min_s, window.max_s)
        pos = np.interp(np.log(want), np.log(lengths), np.arange(lengths.size))
        return WindowEnergy(np.interp(pos, np.arange(lengths.size), e[:, 0]),
                            np.interp(pos, np.arange(lengths.size), e[:, 1]))
    w = window if isinstance(window, TimeWindow) else TimeWindow()
    s2, t = _time_window_energy(ir, w.left_s, w.right_s, w.taper)
    return WindowEnergy(np.full(freqs.size, s2), np.full(freqs.size, t))


def noise_floor_db(noise: NoiseProfile, sweep: LogSweep, recording_length: int, energy: WindowEnergy,
                   freqs: np.ndarray) -> np.ndarray:
    """Expected magnitude (dB) of the noise in a single-sweep response, on ``freqs``."""
    p = sweep.fs / 2 * noise.psd_at(freqs) * sweep.noise_gain(freqs, recording_length) * energy.sum_sq
    return 10 * np.log10(np.maximum(p, 1e-30))


def _smooth(freqs: np.ndarray, db: np.ndarray, fraction: float) -> np.ndarray:
    return FractionalOctave(fraction).apply(FrequencyResponse(freqs, db)).magnitude_db


def cells(freqs: np.ndarray, t_eff_s: np.ndarray, fraction: float) -> np.ndarray:
    """Independent values averaged by 1/fraction-octave smoothing: the band holds B·T_eff resolvable
    cells, but smoothing only sees the grid's samples, so at most points-per-octave/fraction of them
    (checked against Monte Carlo in tests/test_uncertainty.py)."""
    half = 2.0 ** (0.5 / fraction)
    ppo = 1.0 / np.log2(freqs[1] / freqs[0])
    return np.maximum(1.0, np.minimum(ppo / fraction, freqs * (half - 1 / half) * t_eff_s))


def uncertainty_db(freqs: np.ndarray, response_db: np.ndarray, floor_db: np.ndarray, t_eff_s: np.ndarray,
                   fraction: float, n_avg: int = 1, sweeps_db: np.ndarray | None = None) -> np.ndarray:
    """1-σ uncertainty (dB) of the 1/fraction-octave-smoothed magnitude of an ``n_avg``-sweep measurement."""
    snr = _smooth(freqs, response_db, fraction) - _smooth(freqs, floor_db, fraction)
    sigma = np.minimum(SIGMA_PER_R * 10 ** (-snr / 20), SIGMA_CAP_DB)
    u1 = sigma / np.sqrt(cells(freqs, t_eff_s, fraction))
    sys2 = np.zeros_like(u1)
    if sweeps_db is not None and len(sweeps_db) > 1:
        rep2 = pooled_variance(freqs, repeat_std_db(freqs, sweeps_db, fraction) ** 2)
        sys2 = np.maximum(rep2 - u1**2, 0.0)
    return np.sqrt((u1**2 + sys2) / max(n_avg, 1))


def pooled_variance(freqs: np.ndarray, var: np.ndarray, fraction: float = REPEAT_POOL) -> np.ndarray:
    """Mean of a variance over 1/fraction octave around each point (power-mean smoothing of its dB value)."""
    return 10 ** (_smooth(freqs, 10 * np.log10(np.maximum(var, 1e-12)), fraction) / 10)


def regional(freqs: np.ndarray, at_fraction, regions: Sequence[Region] = DEFAULT_REGIONS) -> np.ndarray:
    """Stitch a per-frequency quantity evaluated at each region's own resolution (``at_fraction(fraction)``)."""
    out = np.full(freqs.size, np.nan)
    for r in regions:
        sel = (freqs >= r.f_lo) & (freqs < r.f_hi)
        if sel.any():
            out[sel] = at_fraction(r.fraction)[sel]
    first, last = regions[0], regions[-1]
    out[freqs < first.f_lo] = at_fraction(first.fraction)[freqs < first.f_lo]
    out[freqs >= last.f_hi] = at_fraction(last.fraction)[freqs >= last.f_hi]
    return out


def repeat_std_db(freqs: np.ndarray, sweeps_db: np.ndarray, fraction: float) -> np.ndarray:
    """Std across sweeps of their 1/fraction-octave-smoothed magnitudes, each median-aligned (level is not under test)."""
    m = np.array([_smooth(freqs, s, fraction) for s in sweeps_db])
    m = m - np.median(m - m.mean(axis=0), axis=1, keepdims=True)
    return m.std(axis=0, ddof=1)


def region_quality(freqs: np.ndarray, response_db: np.ndarray, floor_db: np.ndarray, t_eff_s: np.ndarray,
                   n_avg: int = 1, sweeps_db: np.ndarray | None = None,
                   regions: Sequence[Region] = DEFAULT_REGIONS) -> tuple[RegionQuality, ...]:
    out = []
    for r in regions:
        sel = (freqs >= r.f_lo) & (freqs < r.f_hi)
        if not sel.any():
            continue
        snr = _smooth(freqs, response_db, r.fraction) - _smooth(freqs, floor_db, r.fraction)
        u = uncertainty_db(freqs, response_db, floor_db, t_eff_s, r.fraction, n_avg, sweeps_db)
        rep = None
        if sweeps_db is not None and len(sweeps_db) > 1:
            rep = float(np.sqrt(np.mean(repeat_std_db(freqs, sweeps_db, r.fraction)[sel] ** 2)))
        # Medians: a region's edge can reach below the speaker's range (no output, capped σ), which would
        # dominate an RMS; the fitter uses the per-frequency values, these numbers summarise for people.
        out.append(RegionQuality(r.name, r.f_lo, r.f_hi, r.fraction, float(np.median(snr[sel])),
                                 float(np.median(u[sel])), rep))
    return tuple(out)
