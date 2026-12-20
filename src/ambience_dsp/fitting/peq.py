"""Constrained parametric-EQ fitter: greedy initialisation + joint least squares.

Objective (per frequency in band):
    r = (measured - target) + correction
    weight = 1 if r > 0 (residual peak) else dip_weight (residual dip)
so the optimiser prefers cutting peaks and only gently lifts broad shallow
dips. Hard limits: per-filter gain bounds, Q bounds, a soft penalty keeping the
summed correction below ``max_boost_db``, and no boosting below
``low_limit_hz``. Outside the band the correction itself is penalised so
filters do not spill into the midrange.
"""
from __future__ import annotations

import math
from dataclasses import dataclass

import numpy as np
from scipy import optimize

from ..core.types import FrequencyResponse
from ..filters import PEAKING, FilterSet, FilterSpec, biquad
from . import metrics
from .constraints import FITTERS, FitConstraints, FitResult

_SPILL_OCT = 1.0  # evaluate this far beyond the band to control spill
GATE_K = 2.0      # a filter's gain must exceed this many σ of the measurement at its centre (ADR_011)
U_REF_DB = 0.5    # uncertainty at which a point's fit weight halves


def _peaking_db(freqs: np.ndarray, fc: float, gain: float, q: float, fs: int) -> np.ndarray:
    return biquad.magnitude_db(biquad.sos_response(biquad.peaking(fc, gain, q, fs), freqs, fs))


@FITTERS.register("peq")
@dataclass(frozen=True)
class PeqFitter:
    name: str = "peq"
    spill_weight: float = 0.5
    boost_penalty: float = 10.0
    max_nfev: int = 2000

    def fit(self, measured: FrequencyResponse, target_db: np.ndarray, c: FitConstraints,
            uncertainty_db: np.ndarray | None = None) -> FitResult:
        """``uncertainty_db`` (1-σ, on ``measured.freqs``): uncertain points weigh less, no filter starts on
        a feature inside the uncertainty, and a filter must exceed GATE_K·σ at its centre to be kept."""
        freqs = measured.freqs
        error = measured.magnitude_db - np.asarray(target_db, float)
        band = metrics.evaluation_weights(freqs, c)
        lo, hi = c.f_min / 2**_SPILL_OCT, min(c.f_max * 2**_SPILL_OCT, c.fs * 0.45)
        sel = (freqs >= lo) & (freqs <= hi)
        f, e, w_band = freqs[sel], error[sel], band[sel]
        u = np.zeros(f.size) if uncertainty_db is None else np.asarray(uncertainty_db, float)[sel]
        w_band = w_band / (1 + (u / U_REF_DB) ** 2)
        in_range = (f >= c.f_min) & (f <= c.f_max)
        no_boost = (f < c.low_limit_hz) if c.low_limit_hz else np.zeros(f.size, bool)

        def keep(ps):
            return [p for p in ps if abs(p[1]) >= max(c.min_abs_gain_db, GATE_K * float(np.interp(p[0], f, u)))]

        params = self._greedy(f, e, w_band, c, u)
        if params:
            params = self._refine(f, e, w_band, in_range, no_boost, params, c)
            pruned = _merge_similar(keep(params), c)
            if pruned and len(pruned) != len(params):
                pruned = self._refine(f, e, w_band, in_range, no_boost, pruned, c)
            params = keep(pruned)

        specs = [FilterSpec(PEAKING, round(float(fc), 2), round(float(g), 2), round(float(q), 3))
                 for fc, g, q in sorted(params)]
        fset = _enforce_boost_cap(FilterSet.of(specs, name="room_correction"), freqs, c)
        correction = fset.response_db(freqs, c.fs) if specs else np.zeros(freqs.size)
        predicted = measured.with_magnitude(measured.magnitude_db + correction, stage="predicted")
        m = metrics.summary(error, error + correction, band)
        m["filters"] = float(len(specs))
        m["max_correction_boost_db"] = float(correction.max()) if specs else 0.0
        return FitResult(fset, correction, predicted, m)

    # -- greedy initialisation -------------------------------------------------
    def _greedy(self, f, e, w_band, c: FitConstraints, u=None) -> list[tuple[float, float, float]]:
        params: list[tuple[float, float, float]] = []
        corr = np.zeros(f.size)
        allow_boost = (w_band > 0) & ((f >= c.low_limit_hz) if c.low_limit_hz else True)
        if c.low_limit_hz:
            w_band = w_band * (f >= c.low_limit_hz)
        for _ in range(c.max_filters):
            r = e + corr
            score = np.where(r > 0, r, -r * c.dip_weight * allow_boost) * (w_band > 0)
            if u is not None:
                score = score - GATE_K * u * (w_band > 0)  # a feature inside the uncertainty is not a target
            i = int(np.argmax(score))
            if score[i] < c.tolerance_db:
                break
            gain = float(np.clip(-r[i], -c.max_cut_db, c.max_boost_db))
            q = self._estimate_q(f, r, i, c)
            if gain > 0:
                q = min(q, c.max_boost_q)
            params.append((float(f[i]), gain, q))
            corr += _peaking_db(f, f[i], gain, q, c.fs)
        return params

    @staticmethod
    def _estimate_q(f, r, i, c: FitConstraints) -> float:
        half = r[i] / 2
        sign = np.sign(r[i]) or 1.0
        j = i
        while j > 0 and sign * r[j] > sign * half:
            j -= 1
        k = i
        while k < f.size - 1 and sign * r[k] > sign * half:
            k += 1
        bw = max(math.log2(f[k] / f[j]), 1e-3)
        return float(np.clip(biquad.octave_bandwidth_to_q(bw), c.q_min, c.q_max))

    # -- joint refinement ------------------------------------------------------
    def _refine(self, f, e, w_band, in_range, no_boost, params, c: FitConstraints):
        n = len(params)
        x0 = np.array([[math.log2(fc), g, math.log2(q)] for fc, g, q in params]).ravel()
        f_lo = max(c.f_min, c.low_limit_hz or 0.0)
        x0[0::3] = np.maximum(x0[0::3], math.log2(f_lo))
        lb, ub = [], []
        for _, g, _ in params:  # each filter keeps the role (cut/boost) chosen by the greedy pass
            if g > 0:
                lb += [math.log2(f_lo), 0.0, math.log2(c.q_min)]
                ub += [math.log2(c.f_max), c.max_boost_db, math.log2(c.max_boost_q)]
            else:
                lb += [math.log2(f_lo), -c.max_cut_db, math.log2(c.q_min)]
                ub += [math.log2(c.f_max), 0.0, math.log2(c.q_max)]
        lb, ub = np.array(lb), np.array(ub)
        x0 = np.clip(x0, lb + 1e-9, ub - 1e-9)
        spill = (~in_range).astype(float) * self.spill_weight

        def correction(x: np.ndarray) -> np.ndarray:
            total = np.zeros(f.size)
            for lf, g, lq in x.reshape(n, 3):
                total += _peaking_db(f, 2**lf, g, 2**lq, c.fs)
            return total

        def residuals(x: np.ndarray) -> np.ndarray:
            corr = correction(x)
            r = e + corr
            w = np.where(r > 0, 1.0, c.dip_weight) * w_band
            w = np.where(no_boost & (r < 0), 0.0, w)
            over = np.maximum(corr - c.max_boost_db, 0) * self.boost_penalty
            boost_low = np.maximum(corr, 0) * no_boost * self.boost_penalty
            return np.concatenate([w * r, spill * corr, over, boost_low])

        sol = optimize.least_squares(residuals, x0, bounds=(lb, ub), method="trf", max_nfev=self.max_nfev, x_scale="jac")
        return [(2 ** lf, g, 2 ** lq) for lf, g, lq in sol.x.reshape(n, 3)]


def _merge_similar(params, c: FitConstraints, oct_tol: float = 1 / 6, q_ratio: float = 1.5):
    """Merge filters of the same role with near-identical fc and Q (gains add, capped)."""
    merged: list[list[float]] = []
    for fc, g, q in sorted(params):
        for m in merged:
            same_role = (g > 0) == (m[1] > 0)
            if same_role and abs(math.log2(fc / m[0])) <= oct_tol and max(q, m[2]) / min(q, m[2]) <= q_ratio:
                m[1] = float(np.clip(m[1] + g, -c.max_cut_db, c.max_boost_db))
                break
        else:
            merged.append([fc, g, q])
    return [tuple(m) for m in merged]


def _enforce_boost_cap(fset: FilterSet, freqs: np.ndarray, c: FitConstraints) -> FilterSet:
    """Hard guarantee: summed correction never exceeds ``max_boost_db`` anywhere.

    The optimiser's penalty keeps it close; this scales boost gains down to
    remove any residual overshoot (a safety invariant must not be "soft").
    """
    dense = np.geomspace(max(c.f_min / 4, 10.0), min(c.f_max * 8, c.fs * 0.45), 2000)
    grid = np.union1d(dense, freqs[freqs < c.fs * 0.45])
    for _ in range(20):
        peak = float(fset.response_db(grid, c.fs).max()) if len(fset) else 0.0
        if peak <= c.max_boost_db:
            return fset
        scale = max(0.0, 1 - (peak - c.max_boost_db) / peak - 1e-3)
        fset = fset.with_filters([
            FilterSpec(s.kind, s.fc, round(s.gain_db * scale, 3), s.q) if s.gain_db > 0 else s for s in fset.filters
        ])
    return fset
