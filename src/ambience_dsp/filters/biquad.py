"""Biquad designs (RBJ Audio EQ Cookbook) and exact digital responses.

All designs return second-order sections as rows ``[b0, b1, b2, 1, a1, a2]``
(normalised by a0), the same layout as ``scipy.signal`` SOS and the C++ core.
"""
from __future__ import annotations

import math

import numpy as np
from scipy import signal


def _check(fc: float, fs: float) -> float:
    if fs <= 0:
        raise ValueError("fs must be positive")
    if not 0 < fc < fs / 2:
        raise ValueError(f"fc={fc} Hz must lie in (0, fs/2={fs / 2} Hz)")
    return 2 * math.pi * fc / fs


def _row(b0: float, b1: float, b2: float, a0: float, a1: float, a2: float) -> np.ndarray:
    return np.array([[b0 / a0, b1 / a0, b2 / a0, 1.0, a1 / a0, a2 / a0]])


def peaking(fc: float, gain_db: float, q: float, fs: float) -> np.ndarray:
    w0 = _check(fc, fs)
    a = 10 ** (gain_db / 40)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    return _row(1 + alpha * a, -2 * c, 1 - alpha * a, 1 + alpha / a, -2 * c, 1 - alpha / a)


def low_shelf(fc: float, gain_db: float, q: float, fs: float) -> np.ndarray:
    w0 = _check(fc, fs)
    a = 10 ** (gain_db / 40)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    k = 2 * math.sqrt(a) * alpha
    return _row(
        a * ((a + 1) - (a - 1) * c + k),
        2 * a * ((a - 1) - (a + 1) * c),
        a * ((a + 1) - (a - 1) * c - k),
        (a + 1) + (a - 1) * c + k,
        -2 * ((a - 1) + (a + 1) * c),
        (a + 1) + (a - 1) * c - k,
    )


def high_shelf(fc: float, gain_db: float, q: float, fs: float) -> np.ndarray:
    w0 = _check(fc, fs)
    a = 10 ** (gain_db / 40)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    k = 2 * math.sqrt(a) * alpha
    return _row(
        a * ((a + 1) + (a - 1) * c + k),
        -2 * a * ((a - 1) + (a + 1) * c),
        a * ((a + 1) + (a - 1) * c - k),
        (a + 1) - (a - 1) * c + k,
        2 * ((a - 1) - (a + 1) * c),
        (a + 1) - (a - 1) * c - k,
    )


def _pass(fc: float, q: float, fs: float, high: bool) -> np.ndarray:
    w0 = _check(fc, fs)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    if high:
        b0, b1 = (1 + c) / 2, -(1 + c)
    else:
        b0, b1 = (1 - c) / 2, 1 - c
    return _row(b0, b1, b0, 1 + alpha, -2 * c, 1 - alpha)


def butterworth(fc: float, order: int, fs: float, high: bool, q: float | None = None) -> np.ndarray:
    """High/low-pass. Order 2 honours ``q`` (RBJ); other orders are Butterworth."""
    _check(fc, fs)
    if not 1 <= order <= 8:
        raise ValueError("order must be 1..8")
    if order == 2:
        return _pass(fc, q if q is not None else 1 / math.sqrt(2), fs, high)
    return signal.butter(order, fc, btype="highpass" if high else "lowpass", fs=fs, output="sos")


def notch(fc: float, q: float, fs: float) -> np.ndarray:
    w0 = _check(fc, fs)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    return _row(1, -2 * c, 1, 1 + alpha, -2 * c, 1 - alpha)


def band_pass(fc: float, q: float, fs: float) -> np.ndarray:
    """Constant 0 dB peak gain band-pass."""
    w0 = _check(fc, fs)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    return _row(alpha, 0, -alpha, 1 + alpha, -2 * c, 1 - alpha)


def all_pass(fc: float, q: float, fs: float) -> np.ndarray:
    w0 = _check(fc, fs)
    alpha = math.sin(w0) / (2 * q)
    c = math.cos(w0)
    return _row(1 - alpha, -2 * c, 1 + alpha, 1 + alpha, -2 * c, 1 - alpha)


def sos_response(sos: np.ndarray, freqs: np.ndarray, fs: float) -> np.ndarray:
    """Complex response of cascaded sections at arbitrary ``freqs`` (vectorised)."""
    sos = np.atleast_2d(np.asarray(sos, float))
    z1 = np.exp(-2j * np.pi * np.asarray(freqs, float) / fs)
    z2 = z1 * z1
    h = np.ones_like(z1)
    for b0, b1, b2, a0, a1, a2 in sos:
        h *= (b0 + b1 * z1 + b2 * z2) / (a0 + a1 * z1 + a2 * z2)
    return h


def magnitude_db(h: np.ndarray, floor_db: float = -300.0) -> np.ndarray:
    return np.maximum(20 * np.log10(np.maximum(np.abs(h), 1e-15)), floor_db)


def octave_bandwidth_to_q(bw_octaves: float) -> float:
    two_bw = 2.0 ** bw_octaves
    return math.sqrt(two_bw) / (two_bw - 1)


def q_to_octave_bandwidth(q: float) -> float:
    return 2 / math.log(2) * math.asinh(1 / (2 * q))
