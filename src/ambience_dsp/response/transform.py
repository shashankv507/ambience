"""Impulse response → frequency response, with pluggable windowing (extension point ``Window``)."""
from __future__ import annotations

from dataclasses import dataclass
from typing import Protocol

import numpy as np
from scipy import fft

from ..core.types import FrequencyResponse, ImpulseResponse


class Window(Protocol):
    name: str

    def response(self, ir: ImpulseResponse, freqs: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        """Return (magnitude_db, phase_rad) at ``freqs``; phase referenced to the IR peak."""
        ...


def spectrum_at(samples: np.ndarray, fs: int, freqs: np.ndarray, t_ref_s: float = 0.0,
                min_resolution_hz: float = 0.25) -> tuple[np.ndarray, np.ndarray]:
    """Zero-padded FFT interpolated to arbitrary ``freqs``.

    Zero padding to ``min_resolution_hz`` makes linear interpolation of the complex
    spectrum accurate even on dense low-frequency grids.
    """
    n = fft.next_fast_len(max(samples.size, int(np.ceil(fs / min_resolution_hz))), real=True)
    h = fft.rfft(samples, n)
    bins = fft.rfftfreq(n, 1 / fs)
    re = np.interp(freqs, bins, h.real)
    im = np.interp(freqs, bins, h.imag)
    hz = (re + 1j * im) * np.exp(2j * np.pi * freqs * t_ref_s)
    mag = 20 * np.log10(np.maximum(np.abs(hz), 1e-12))
    return mag, np.angle(hz)


def _half_windows(n_left: int, n_right: int, taper_left: int, taper_right: int) -> np.ndarray:
    w = np.ones(n_left + n_right)
    if taper_left > 0:
        w[:taper_left] = 0.5 - 0.5 * np.cos(np.pi * np.arange(taper_left) / taper_left)
    if taper_right > 0:
        w[-taper_right:] = 0.5 + 0.5 * np.cos(np.pi * np.arange(taper_right) / taper_right)
    return w


def _windowed(ir: ImpulseResponse, left_s: float, right_s: float, taper: float) -> tuple[np.ndarray, int]:
    nl = min(int(round(left_s * ir.fs)), ir.peak_index)
    nr = min(int(round(right_s * ir.fs)), ir.samples.size - ir.peak_index)
    seg = ir.samples[ir.peak_index - nl: ir.peak_index + nr]
    w = _half_windows(nl, nr, nl, int(nr * taper))
    return seg * w, nl


@dataclass(frozen=True)
class TimeWindow:
    """Fixed asymmetric window around the peak. Long windows (≥300 ms) include the
    room's modal behaviour — what we want for low-frequency room correction."""

    left_s: float = 0.005
    right_s: float = 0.5
    taper: float = 0.25
    name: str = "time"

    def response(self, ir: ImpulseResponse, freqs: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        seg, nl = _windowed(ir, self.left_s, self.right_s, self.taper)
        return spectrum_at(seg, ir.fs, freqs, t_ref_s=nl / ir.fs)


@dataclass(frozen=True)
class FrequencyDependentWindow:
    """Window length of ``cycles``/f per frequency (REW-style FDW), bounded to
    [min_s, max_s]. Computed by blending a log-spaced bank of fixed windows."""

    cycles: float = 15.0
    min_s: float = 0.003
    max_s: float = 0.5
    bank_size: int = 16
    left_s: float = 0.002
    name: str = "fdw"

    def response(self, ir: ImpulseResponse, freqs: np.ndarray) -> tuple[np.ndarray, np.ndarray]:
        lengths = np.geomspace(self.min_s, self.max_s, self.bank_size)
        mags = []
        phases = []
        for length in lengths:
            m, p = TimeWindow(self.left_s, length, 0.5).response(ir, freqs)
            mags.append(m)
            phases.append(p)
        mags_a = np.array(mags)
        phases_a = np.array(phases)
        want = np.clip(self.cycles / freqs, self.min_s, self.max_s)
        pos = np.interp(np.log(want), np.log(lengths), np.arange(lengths.size))
        lo = np.floor(pos).astype(int)
        hi = np.minimum(lo + 1, lengths.size - 1)
        frac = pos - lo
        cols = np.arange(freqs.size)
        mag = mags_a[lo, cols] * (1 - frac) + mags_a[hi, cols] * frac
        phase = np.where(frac < 0.5, phases_a[lo, cols], phases_a[hi, cols])
        return mag, phase


def ir_to_response(ir: ImpulseResponse, freqs: np.ndarray, window: Window | None = None) -> FrequencyResponse:
    window = window or TimeWindow()
    freqs = np.asarray(freqs, float)
    mag, phase = window.response(ir, freqs)
    return FrequencyResponse(freqs, mag, phase, {"window": window.name, "fs": ir.fs})
