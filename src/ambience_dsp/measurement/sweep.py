"""Exponential (logarithmic) sine sweep excitation — Farina's method.

Deconvolution uses regularised spectral division, giving unity system gain in
band and suppressing out-of-band noise. The main peak's position yields the
playback latency (e.g. Bluetooth); harmonic distortion products land before the
peak at ``-L·ln(k)`` and are excluded by the IR window.
"""
from __future__ import annotations

import math
from dataclasses import asdict, dataclass, replace
from typing import Any

import numpy as np
from scipy import fft, signal

from ..core.types import ImpulseResponse
from .excitation import EXCITATIONS
from .shape import Segments, segments, validate


@dataclass(frozen=True)
class LogSweep:
    f_start: float = 20.0
    f_end: float = 20000.0
    duration_s: float = 5.0
    fs: int = 48000
    level_dbfs: float = -6.0
    fade_in_s: float = 0.05
    fade_out_s: float = 0.01
    pre_silence_s: float = 0.5
    post_silence_s: float = 2.0
    name: str = "log_sweep"
    shape_hz: tuple[float, ...] = ()       # interior knots of a shaped sweep (ADR_013); empty = plain
    shape_weights: tuple[float, ...] = ()  # relative time per unit log-frequency, one per segment

    def __post_init__(self) -> None:
        if not 0 < self.f_start < self.f_end < self.fs / 2:
            raise ValueError("need 0 < f_start < f_end < fs/2")
        if self.duration_s <= 0 or self.level_dbfs > 0:
            raise ValueError("duration must be > 0 and level <= 0 dBFS")
        if self.fade_in_s + self.fade_out_s >= self.duration_s:
            raise ValueError("fades longer than sweep")
        validate(self.f_start, self.f_end, self.shape_hz, self.shape_weights)

    @property
    def shaped(self) -> bool:
        return bool(self.shape_weights)

    def segments(self) -> Segments:
        return segments(self.f_start, self.f_end, self.duration_s, self.shape_hz, self.shape_weights)

    @property
    def rate(self) -> float:
        """L: time for the sweep frequency to grow by a factor e (the mean over a shaped sweep)."""
        return self.duration_s / math.log(self.f_end / self.f_start)

    @property
    def min_rate(self) -> float:
        return float(self.segments().rate.min()) if self.shaped else self.rate

    def time_at(self, f):
        """When the sweep body plays frequency ``f`` (s)."""
        if self.shaped:
            return self.segments().time_at(f)
        return self.rate * np.log(np.asarray(f, float) / self.f_start)

    def sweep(self) -> np.ndarray:
        """The sweep body without silence."""
        n = int(round(self.duration_s * self.fs))
        t = np.arange(n) / self.fs
        if self.shaped:
            x = np.sin(2 * np.pi * self.segments().cycles(t))
        else:
            L = self.rate
            x = np.sin(2 * np.pi * self.f_start * L * (np.exp(t / L) - 1))
        x *= _fades(n, int(self.fade_in_s * self.fs), int(self.fade_out_s * self.fs))
        return x * 10 ** (self.level_dbfs / 20)

    def signal(self) -> np.ndarray:
        pre = np.zeros(int(round(self.pre_silence_s * self.fs)))
        post = np.zeros(int(round(self.post_silence_s * self.fs)))
        return np.concatenate([pre, self.sweep(), post])

    def stretched(self, drift: float) -> "LogSweep":
        """This sweep as recorded by a clock running ``drift`` slow relative to the player's (received
        duration × (1 + drift)). A stretched exponential sweep is again an exact exponential sweep with
        every frequency divided and every duration multiplied by (1 + drift) (ADR_012)."""
        if drift == 0:
            return self
        k = 1 + drift
        return replace(self, f_start=self.f_start / k, f_end=self.f_end / k, duration_s=self.duration_s * k,
                       shape_hz=tuple(f / k for f in self.shape_hz),
                       fade_in_s=self.fade_in_s * k, fade_out_s=self.fade_out_s * k,
                       pre_silence_s=self.pre_silence_s * k, post_silence_s=self.post_silence_s * k)

    def harmonic_offset_s(self, k: int) -> float:
        """How far before the linear peak the k-th harmonic IR appears (at least, for a shaped sweep)."""
        return self.min_rate * math.log(k)

    def deconvolve(self, recording: np.ndarray) -> np.ndarray:
        """Raw (circular) deconvolution of ``recording`` by the sweep body."""
        x = self.sweep()
        y = np.asarray(recording, float)
        n = fft.next_fast_len(y.size + x.size, real=True)
        X = fft.rfft(x, n)
        Y = fft.rfft(y, n)
        f = fft.rfftfreq(n, 1 / self.fs)
        power = np.abs(X) ** 2
        reg = _regularisation(f, self.f_start, self.f_end) * power.max()
        return fft.irfft(Y * np.conj(X) / (power + reg), n)

    def noise_gain(self, freqs: np.ndarray, recording_length: int) -> np.ndarray:
        """|G(f)|² of the deconvolution filter used by :meth:`deconvolve` for a recording of this length:
        stationary noise of one-sided PSD S(f) comes out of deconvolution with PSD S(f)·|G(f)|²."""
        x = self.sweep()
        n = fft.next_fast_len(recording_length + x.size, real=True)
        X = fft.rfft(x, n)
        f = fft.rfftfreq(n, 1 / self.fs)
        power = np.abs(X) ** 2
        g2 = power / (power + _regularisation(f, self.f_start, self.f_end) * power.max()) ** 2
        return np.interp(np.asarray(freqs, float), f, g2)

    def residual(self, recording: np.ndarray, ir: ImpulseResponse, guard_s: float = 0.2) -> np.ndarray:
        """What the linear model does not explain while the sweep plays: recording minus sweep ⊛ IR,
        from ``guard_s`` after the arrival to the sweep's end. It holds the noise (and distortion) that
        actually landed in the measurement, unlike leading silence, which can miss bursts or catch
        start-up transients. Insensitive to the slow clock drift of Bluetooth links."""
        y = np.asarray(recording, float)
        start = int(ir.meta.get("source_peak_index", ir.peak_index)) - ir.peak_index
        h = np.concatenate([np.zeros(max(start, 0)), ir.samples])
        yhat = signal.fftconvolve(self.sweep(), h)[: y.size]
        yhat = np.concatenate([yhat, np.zeros(y.size - yhat.size)])
        a = int(round((self.pre_silence_s + (ir.delay_s or 0.0)) * self.fs))
        lo = min(a + int(guard_s * self.fs), y.size)
        hi = min(a + int(round(self.duration_s * self.fs)), y.size)
        return (y - yhat)[lo:hi]

    def extract_ir(self, recording: np.ndarray, ir_length_s: float = 1.0, pre_peak_s: float = 0.01) -> ImpulseResponse:
        h = self.deconvolve(recording)
        y_len = np.asarray(recording).size
        # The causal part lives in the first len(recording) samples; harmonics wrap to the end.
        causal = h[:y_len]
        peak = int(np.argmax(np.abs(causal)))
        pre = int(round(pre_peak_s * self.fs))
        max_pre = int(self.harmonic_offset_s(2) * self.fs * 0.5)
        pre = min(pre, max_pre, peak)
        start = peak - pre
        stop = min(start + pre + int(round(ir_length_s * self.fs)), y_len)
        delay = peak / self.fs - self.pre_silence_s
        return ImpulseResponse(
            causal[start:stop].copy(), self.fs, pre, delay,
            meta={"excitation": self.to_dict(), "source_peak_index": peak},
        )

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        if not self.shaped:  # plain sweeps serialise as before
            del d["shape_hz"], d["shape_weights"]
        else:
            d["shape_hz"], d["shape_weights"] = list(self.shape_hz), list(self.shape_weights)
        return d

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "LogSweep":
        fields = {k: (tuple(v) if k in ("shape_hz", "shape_weights") else v)
                  for k, v in data.items() if k in cls.__dataclass_fields__}
        return cls(**fields)


EXCITATIONS.register("log_sweep", LogSweep)


def _fades(n: int, n_in: int, n_out: int) -> np.ndarray:
    env = np.ones(n)
    if n_in > 0:
        env[:n_in] = 0.5 - 0.5 * np.cos(np.pi * np.arange(n_in) / n_in)
    if n_out > 0:
        env[n - n_out:] = 0.5 + 0.5 * np.cos(np.pi * np.arange(n_out) / n_out)
    return env


def _regularisation(f: np.ndarray, f_lo: float, f_hi: float,
                    eps_in: float = 1e-7, eps_out: float = 1e-1, transition_oct: float = 0.5) -> np.ndarray:
    """Relative regulariser: tiny in band, large outside, log-smooth transition."""
    with np.errstate(divide="ignore"):
        lf = np.log2(np.maximum(f, 1e-9))
    below = np.clip((np.log2(f_lo) - lf) / transition_oct, 0, 1)
    above = np.clip((lf - np.log2(f_hi)) / transition_oct, 0, 1)
    w = np.maximum(below, above)
    w = 0.5 - 0.5 * np.cos(np.pi * w)
    return 10 ** (np.log10(eps_in) * (1 - w) + np.log10(eps_out) * w)
