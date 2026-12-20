"""Ambient noise profile (PLAN_002 P1).

Captured explicitly before a session (a few seconds of silence) or, failing that, taken
from a recording's leading silence. Gives the noise power spectral density on the
analysis grid and how steady the noise is, so every measured point can be given an
uncertainty from its own signal-to-noise ratio.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np
from scipy import signal, special

NPERSEG = 16384            # 2.9 Hz at 48 kHz: resolves the bass grid
FRAME_S = 0.25             # stationarity frames
MIN_FRAMES = 4             # stationarity needs >= 1 s of noise
BURSTY_DB = 3.0            # excess frame-level std that marks a band as bursty (below ~100 Hz a 4 s capture
                           # cannot confirm steadiness to better than about this)
THIRD_OCTAVE = tuple(float(f) for f in 1000.0 * 2.0 ** (np.arange(-15, 14) / 3))  # 31.5 Hz … 16 kHz


@dataclass(frozen=True)
class NoiseProfile:
    freqs: np.ndarray          # analysis grid (Hz)
    psd: np.ndarray            # one-sided power spectral density on the grid (full-scale²/Hz)
    bands_hz: tuple[float, ...]
    band_level_db: np.ndarray  # 1/3-octave band levels (dBFS)
    stationarity_db: np.ndarray  # frame-level std per 1/3-octave band beyond what steady noise shows (dB): >3 = bursty
    duration_s: float
    fs: int

    @property
    def psd_db(self) -> np.ndarray:
        return 10 * np.log10(np.maximum(self.psd, 1e-30))

    def psd_at(self, f: np.ndarray) -> np.ndarray:
        """PSD interpolated log-log to arbitrary frequencies (clamped at the grid ends)."""
        lf = np.log(np.clip(np.asarray(f, float), self.freqs[0], self.freqs[-1]))
        return np.exp(np.interp(lf, np.log(self.freqs), np.log(np.maximum(self.psd, 1e-30))))

    def to_dict(self) -> dict[str, Any]:
        return {"freqs": self.freqs.tolist(), "psd": self.psd.tolist(), "bands_hz": list(self.bands_hz),
                "band_level_db": self.band_level_db.tolist(), "stationarity_db": self.stationarity_db.tolist(),
                "duration_s": self.duration_s, "fs": self.fs}

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "NoiseProfile":
        return cls(np.asarray(d["freqs"], float), np.asarray(d["psd"], float), tuple(d["bands_hz"]),
                   np.asarray(d["band_level_db"], float), np.asarray(d["stationarity_db"], float),
                   float(d["duration_s"]), int(d["fs"]))


def noise_profile(noise: np.ndarray, fs: int, freqs: np.ndarray, points_per_octave: int = 48) -> NoiseProfile:
    """Profile ``noise`` (mono, DC removed here). Needs at least ~0.5 s; 3–5 s is recommended."""
    x = np.asarray(noise, float)
    x = x - x.mean()
    if x.size < fs // 4:
        raise ValueError("noise recording too short (need >= 0.25 s)")
    nper = min(NPERSEG, x.size)
    f_w, p_w = signal.welch(x, fs, nperseg=nper)
    psd = grid_average(f_w, p_w, np.asarray(freqs, float), points_per_octave)
    levels, stat = _band_stats(x, fs)
    return NoiseProfile(np.asarray(freqs, float), psd, THIRD_OCTAVE, levels, stat, x.size / fs, fs)


def grid_average(f_bins: np.ndarray, p: np.ndarray, freqs: np.ndarray, points_per_octave: int) -> np.ndarray:
    """Mean of ``p`` over each grid point's ±1/(2·ppo)-octave cell; nearest-bin interpolation where a cell is empty."""
    half = 2.0 ** (0.5 / points_per_octave)
    lo = np.searchsorted(f_bins, freqs / half, side="left")
    hi = np.searchsorted(f_bins, freqs * half, side="right")
    c = np.concatenate([[0.0], np.cumsum(p)])
    out = np.interp(freqs, f_bins, p)
    has = hi > lo
    out[has] = (c[hi[has]] - c[lo[has]]) / (hi[has] - lo[has])
    return out


def _band_stats(x: np.ndarray, fs: int) -> tuple[np.ndarray, np.ndarray]:
    n = int(FRAME_S * fs)
    frames = max(1, x.size // n)
    win = np.hanning(n)
    norm = 2.0 / (fs * np.sum(win**2))  # one-sided density
    f = np.fft.rfftfreq(n, 1 / fs)
    edge = 2.0 ** (1 / 6)
    per_frame = []
    for i in range(frames):
        seg = x[i * n:(i + 1) * n]
        if seg.size < n:
            break
        p = np.abs(np.fft.rfft((seg - seg.mean()) * win)) ** 2 * norm
        df = f[1]
        per_frame.append([10 * np.log10(max(np.sum(p[(f >= fc / edge) & (f < fc * edge)]) * df, 1e-30))
                          for fc in THIRD_OCTAVE])
    m = np.array(per_frame)
    # Steady Gaussian noise already fluctuates: band energy is χ² with k ≈ 2·B·T degrees of freedom
    # (T: Hann effective duration, 2/3 of the frame), whose dB std is 4.34·√ψ'(k/2). Report only the
    # excess, so a number means "bursty".
    bw = np.array(THIRD_OCTAVE) * (edge - 1 / edge)
    k = np.maximum(2.0, 2 * bw * FRAME_S * 2 / 3)
    expected = 10 / np.log(10) * np.sqrt(special.polygamma(1, k / 2))
    if len(m) < MIN_FRAMES:  # too few frames to judge: report "unknown" as 0
        return 10 * np.log10(np.mean(10 ** (m / 10), axis=0)), np.zeros(len(THIRD_OCTAVE))
    std = m.std(axis=0, ddof=1)
    return 10 * np.log10(np.mean(10 ** (m / 10), axis=0)), np.sqrt(np.maximum(std**2 - expected**2, 0.0))
