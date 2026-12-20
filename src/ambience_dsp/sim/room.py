"""Synthetic speaker + room system providing ground truth for tests and demos.

Model (time domain, at ``fs``):
    speaker = high-pass (woofer/port roll-off) · low-pass
    room    = direct path
              + Σ modes: 2nd-order resonators (decay τ = Q / πf), position-weighted
              + discrete reflections (comb-filter dips)
              + exponentially decaying diffuse tail (RT60)
Room modes as resonators summed with the direct path reproduce both the peaks
and the inter-mode cancellation dips seen in real small rooms.
"""
from __future__ import annotations

from dataclasses import dataclass, field

import numpy as np
from scipy import signal

from ..core.types import ImpulseResponse
from ..filters import biquad


@dataclass(frozen=True)
class SimMode:
    freq: float
    gain: float  # resonator weight relative to direct path (1.0 ≈ +6 dB peak)
    q: float = 8.0


@dataclass(frozen=True)
class SimReflection:
    delay_ms: float
    gain: float


@dataclass(frozen=True)
class SimulatedRoom:
    fs: int = 48000
    speaker_hp_hz: float = 45.0
    speaker_hp_order: int = 4
    speaker_lp_hz: float = 18000.0
    modes: tuple[SimMode, ...] = (
        SimMode(42.0, 1.2, 10), SimMode(63.0, 2.0, 12), SimMode(97.0, 1.0, 9), SimMode(141.0, 0.8, 8),
    )
    reflections: tuple[SimReflection, ...] = (SimReflection(4.1, 0.35), SimReflection(9.7, 0.2))
    rt60_s: float = 0.45
    diffuse_level: float = 0.02
    length_s: float = 1.2
    position_variation: float = 0.35
    seed: int = 7

    def _speaker_sos(self) -> np.ndarray:
        hp = biquad.butterworth(self.speaker_hp_hz, self.speaker_hp_order, self.fs, high=True)
        lp = biquad.butterworth(self.speaker_lp_hz, 2, self.fs, high=False)
        return np.vstack([hp, lp])

    def _position_weights(self, position: int) -> np.ndarray:
        if position == 0:
            return np.ones(len(self.modes))
        rng = np.random.default_rng(self.seed * 1000 + position)
        return 1 + self.position_variation * rng.uniform(-1, 1, len(self.modes))

    def impulse_response(self, position: int = 0) -> np.ndarray:
        n = int(self.length_s * self.fs)
        impulse = np.zeros(n)
        impulse[0] = 1.0
        direct = signal.sosfilt(self._speaker_sos(), impulse)
        out = direct.copy()
        for mode, w in zip(self.modes, self._position_weights(position)):
            out += mode.gain * w * signal.sosfilt(biquad.band_pass(mode.freq, mode.q, self.fs), direct)
        rng = np.random.default_rng(self.seed + position)
        for refl in self.reflections:
            d = int(refl.delay_ms * 1e-3 * self.fs * (1 + 0.1 * position))
            if d < n:
                out[d:] += refl.gain * direct[: n - d]
        t = np.arange(n) / self.fs
        tail = rng.standard_normal(n) * np.exp(-6.91 * t / self.rt60_s) * self.diffuse_level
        tail[: int(0.012 * self.fs)] = 0  # diffuse field starts after early reflections
        out += signal.sosfilt(self._speaker_sos(), tail)
        return out

    def impulse(self, position: int = 0) -> ImpulseResponse:
        return ImpulseResponse(self.impulse_response(position), self.fs, 0, 0.0, {"source": "sim", "position": position})


def simulate_recording(room: SimulatedRoom, playback: np.ndarray, position: int = 0, delay_s: float = 0.0,
                       gain_db: float = -6.0, noise_dbfs: float = -80.0, distortion: float = 0.0,
                       seed: int = 0, drift: float = 0.0) -> np.ndarray:
    """Pass ``playback`` through speaker+room, add latency, noise and optional distortion.

    ``drift``: the recorder's clock runs slow by this fraction (a Bluetooth link), so the recording is
    the played sound stretched by (1 + drift); applied by band-limited (FFT) resampling."""
    x = np.asarray(playback, float)
    if distortion > 0:
        x = np.tanh(distortion * x) / distortion
    y = signal.fftconvolve(x, room.impulse_response(position))[: x.size]
    y *= 10 ** (gain_db / 20)
    d = int(round(delay_s * room.fs))
    y = np.concatenate([np.zeros(d), y])[: x.size]
    if drift:
        y = signal.resample(y, int(round(y.size * (1 + drift))))
    rng = np.random.default_rng(seed)
    y += rng.standard_normal(y.size) * 10 ** (noise_dbfs / 20)
    return y
