"""Synchronous averaging for periodic excitations (PLAN_002 P5).

1. Clock drift: on a recording stretched by (1 + d), period i arrives i·N·d samples later than period 0
   would put it. Each analysed period is cross-correlated with the first (phase transform over the
   excited bins, so the peak is sharp whatever the spectrum), and the lags are regressed on i.
2. The recording is resampled onto the player's clock (:func:`.resample.stretch`) when the drift matters.
3. Periods are cut at their nominal positions. Latency only rotates each block circularly, which the
   transfer function absorbs as delay; the discarded leading periods cover it (< 1.4 s).
4. H = mean(Y_i) / X on the excited bins. The scatter of the Y_i gives each bin's uncertainty.
5. Multitone only: bins between tones carry no linear response. Their power that survives averaging
   repeats every period (distortion, codec error); the rest is noise.
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

from ..core.types import FrequencyResponse, ImpulseResponse
from .drift import MAX_DRIFT, MAX_RESIDUAL_S, MIN_DRIFT, DriftEstimate
from .periodic import PeriodicExcitation
from .resample import stretch
from .uncertainty import SIGMA_CAP_DB, SIGMA_PER_R

DRIFT_PASSES = 2


@dataclass(frozen=True)
class GapSpectrum:
    """Multitone only: what arrives in the bins between tones, per bin (full-scale² per rfft bin)."""
    freqs: np.ndarray
    coherent: np.ndarray   # repeats every period: distortion, codec error (noise bias removed, >= 0)
    random: np.ndarray     # varies between periods: noise, per single period
    tone_freqs: np.ndarray
    tone_power: np.ndarray  # averaged power at the tones


@dataclass(frozen=True)
class PeriodicResult:
    excitation: PeriodicExcitation
    freqs: np.ndarray          # excited bins (Hz)
    h: np.ndarray              # transfer function at ``freqs`` (pink: times the band-edge weight)
    u_db: np.ndarray           # standard uncertainty of |H| at each bin (dB)
    drift: DriftEstimate
    periods: int               # averaged
    delay_s: float | None      # pink: playback latency from the IR peak
    gap: GapSpectrum | None    # multitone only

    def response(self) -> FrequencyResponse:
        """|H| on the excited bins (no time window): use for the multitone, whose bins are sparse."""
        mag = 20 * np.log10(np.maximum(np.abs(self.h), 1e-15))
        return FrequencyResponse(self.freqs, mag, np.angle(self.h), {"excitation": self.excitation.kind})

    def impulse_response(self, ir_length_s: float = 1.0, pre_peak_s: float = 0.01) -> ImpulseResponse:
        """Pink only: the periodic IR, rotated so the main arrival sits ``pre_peak_s`` from the start."""
        if self.excitation.kind != "pink":
            raise ValueError("a multitone's sparse bins do not define an impulse response")
        ex = self.excitation
        full = np.zeros(ex.period_n // 2 + 1, complex)
        full[np.round(self.freqs / ex.df).astype(np.int64)] = self.h
        h = np.fft.irfft(full, ex.period_n)
        peak = int(np.argmax(np.abs(h)))
        pre = int(round(pre_peak_s * ex.fs))
        n = min(pre + int(round(ir_length_s * ex.fs)), ex.period_n)
        return ImpulseResponse(np.roll(h, pre - peak)[:n].copy(), ex.fs, pre, peak / ex.fs,
                               meta={"excitation": ex.to_dict(), "source_peak_index": peak})


def _blocks(ex: PeriodicExcitation, rec: np.ndarray) -> np.ndarray:
    idx = list(ex.analysed)
    end = ex.block_start(idx[-1]) + ex.period_n
    if rec.size < end:
        raise ValueError(f"recording too short: need {end} samples, got {rec.size}")
    return np.array([np.fft.rfft(rec[ex.block_start(i): ex.block_start(i) + ex.period_n]) for i in idx])


def _lag(a: np.ndarray, b: np.ndarray, bins: np.ndarray, n: int) -> float:
    """Delay of block b relative to block a (samples). Whole samples from the phase-transform correlation
    peak; the fraction from the slope of the cross-spectrum phase, weighted by its magnitude (unbiased,
    unlike a parabola through the peak)."""
    cross = np.zeros(n // 2 + 1, complex)
    c = np.conj(a[bins]) * b[bins]
    cross[bins] = c / np.maximum(np.abs(c), 1e-300)
    i = int(np.argmax(np.fft.irfft(cross, n)))
    whole = i - n if i > n / 2 else i
    w = 2 * np.pi * bins / n
    phi = np.angle(c * np.exp(1j * w * whole))  # what is left: -w·frac, within ±pi/2 for |frac| <= 0.5
    mag = np.abs(c)
    return whole - float(np.sum(mag * w * phi) / np.sum(mag * w * w))


def _drift_pass(ex: PeriodicExcitation, rec: np.ndarray) -> tuple[float, float, int]:
    """(drift, RMS lag residual in s, periods) from the lags of each analysed period behind the first."""
    Y = _blocks(ex, rec)
    bins = ex.bins()
    steps = np.arange(Y.shape[0], dtype=float) * ex.period_n
    lags = np.array([0.0] + [_lag(Y[0], Y[i], bins, ex.period_n) for i in range(1, Y.shape[0])])
    slope, icept = np.polyfit(steps, lags, 1)
    resid = float(np.sqrt(np.mean((lags - (slope * steps + icept)) ** 2))) / ex.fs
    return float(slope), resid, Y.shape[0]


def periodic_drift(ex: PeriodicExcitation, recording: np.ndarray) -> DriftEstimate:
    """Two passes: drift also scales every frequency by (1 + d), ~27 bins at 10 kHz for 0.2 %, which
    decorrelates the high bins and biases the first lag fit by a few ppm. The second pass measures what
    is left after resampling, where that scaling is negligible."""
    rec = np.asarray(recording, float)
    d, resid, k = 0.0, 0.0, 0
    for _ in range(DRIFT_PASSES):
        step, resid, k = _drift_pass(ex, stretch(rec, d) if d else rec)
        d = (1 + d) * (1 + step) - 1
        if abs(d) > MAX_DRIFT or abs(d) < MIN_DRIFT:
            break
    ok = MIN_DRIFT <= abs(d) <= MAX_DRIFT and resid <= MAX_RESIDUAL_S
    return DriftEstimate(d if ok else 0.0, d, resid, k, ok, "periodic")


def analyse_periodic(ex: PeriodicExcitation, recording: np.ndarray, compensate_drift: bool = True) -> PeriodicResult:
    rec = np.asarray(recording, float)
    dr = periodic_drift(ex, rec) if compensate_drift else DriftEstimate(0.0, 0.0, 0.0, 0, False, "periodic")
    if dr.applied:
        rec = stretch(rec, dr.drift)
    Y = _blocks(ex, rec)
    k = Y.shape[0]
    mean = Y.mean(axis=0)
    var = np.sum(np.abs(Y - mean) ** 2, axis=0) / (k - 1)  # one period's noise power per bin
    X = ex.spectrum()
    b = ex.bins()
    f = b * ex.df
    h = mean[b] / X[b] * ex.edge_weight(f)
    r = np.sqrt(var[b] / k) / np.maximum(np.abs(mean[b]), 1e-300)
    u = np.minimum(SIGMA_PER_R * r, SIGMA_CAP_DB)
    gap = _gap(ex, b, mean, var, k) if ex.kind == "multitone" else None
    res = PeriodicResult(ex, f, h, u, dr, k, None, gap)
    if ex.kind == "pink":
        res = PeriodicResult(ex, f, h, u, dr, k, res.impulse_response().delay_s, gap)
    return res


def _gap(ex: PeriodicExcitation, tones: np.ndarray, mean: np.ndarray, var: np.ndarray, k: int) -> GapSpectrum:
    g = np.arange(int(tones[0]), int(tones[-1]) + 1)
    g = g[~np.isin(g, tones)]
    coherent = np.maximum(np.abs(mean[g]) ** 2 - var[g] / k, 0.0)
    return GapSpectrum(g * ex.df, coherent, var[g], tones * ex.df, np.abs(mean[tones]) ** 2)
