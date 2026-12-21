"""Periodic excitations: pink noise and a log multitone (PLAN_002 P5).

One period of N samples is built in the frequency domain (exact FFT bins, so it repeats seamlessly) and
played several times. The first periods let the room and the Bluetooth sink settle and are discarded;
the last is dropped too (fade-out, end of stream). The rest are averaged synchronously
(:mod:`.periodic_analysis`): noise falls with the number of periods, and the transfer function is simply
the averaged spectrum divided by the known one, bin by bin.

Why have them next to the sweep:
- *Pink noise* excites every frequency all the time, like music. If Bluetooth's codec treats a pure
  gliding tone differently from a dense spectrum, sweep and pink disagree (the cross-excitation check).
- *The multitone* excites only some bins (odd ones, log-spaced). Whatever arrives in the bins between
  them is not the linear response: its part that repeats every period is distortion or codec error, its
  part that varies is noise. That separates the two directly.

Phases are random but reproducible on every platform (splitmix64), so the Kotlin port generates the
identical signal.
"""
from __future__ import annotations

import math
from dataclasses import asdict, dataclass
from typing import TYPE_CHECKING, Any

import numpy as np

from .excitation import EXCITATIONS

if TYPE_CHECKING:
    from ..core.types import ImpulseResponse

KINDS = ("pink", "multitone")
EDGE_OCT = 0.5     # pink: excitation (and the recovered response) taper to zero over this much outside the band
FADE_S = 0.05      # fade-in of the first period and fade-out of the last (both discarded)
_MASK = (1 << 64) - 1


@dataclass(frozen=True)
class PeriodicExcitation:
    kind: str = "pink"
    period_n: int = 65536          # 1.37 s at 48 kHz: 0.73 Hz bins, longer than the room's bass decay
    periods: int = 7               # played
    discard: int = 2               # leading periods not analysed (room and Bluetooth settling)
    f_start: float = 20.0
    f_end: float = 20000.0
    fs: int = 48000
    level_dbfs: float = -6.0       # peak level
    tones_per_octave: float = 48.0  # multitone density (the bass is limited by the bin spacing)
    seed: int = 1
    pre_silence_s: float = 0.5
    post_silence_s: float = 0.5
    name: str = "periodic"

    def __post_init__(self) -> None:
        if self.kind not in KINDS:
            raise ValueError(f"kind must be one of {KINDS}")
        if not 0 < self.f_start < self.f_end < self.fs / 2:
            raise ValueError("need 0 < f_start < f_end < fs/2")
        if self.period_n < 1024 or self.period_n % 2:
            raise ValueError("period_n must be even and >= 1024")
        if self.discard < 1 or self.periods - self.discard - 1 < 2:
            raise ValueError("need discard >= 1 and at least 2 analysed periods")
        if self.level_dbfs > 0:
            raise ValueError("level must be <= 0 dBFS")

    @property
    def df(self) -> float:
        return self.fs / self.period_n

    @property
    def analysed(self) -> range:
        """Indices of the periods that are averaged."""
        return range(self.discard, self.periods - 1)

    def edge_weight(self, f: np.ndarray) -> np.ndarray:
        """1 inside [f_start, f_end]; for pink, a raised-cosine taper to 0 over ``EDGE_OCT`` outside it
        (clipped at 0.95·Nyquist). Applied to the excitation and again to the recovered response, so the
        IR has no hard band edge to ring at and the taper never divides noise by a small number."""
        f = np.asarray(f, float)
        inside = ((f >= self.f_start) & (f <= self.f_end)).astype(float)
        if self.kind == "multitone":
            return inside
        with np.errstate(divide="ignore"):
            lf = np.log2(np.maximum(f, 1e-9))
        below = np.clip((math.log2(self.f_start) - lf) / EDGE_OCT, 0, 1)
        above = np.clip((lf - math.log2(self.f_end)) / EDGE_OCT, 0, 1)
        w = 0.5 + 0.5 * np.cos(np.pi * np.maximum(below, above))
        return np.where(f < 0.95 * self.fs / 2, w, 0.0)

    def bins(self) -> np.ndarray:
        """Excited FFT bins (indices into the period's rfft)."""
        k = np.arange(self.period_n // 2 + 1)
        if self.kind == "pink":
            return k[(k > 0) & (self.edge_weight(k * self.df) > 0)]
        n = max(int(round(self.tones_per_octave * math.log2(self.f_end / self.f_start))), 2)
        target = np.geomspace(self.f_start, self.f_end, n) / self.df
        odd = 2 * np.floor(target / 2) + 1  # odd bins only: even-order products land between tones
        odd = odd[(odd * self.df >= self.f_start) & (odd * self.df <= self.f_end)]
        return np.unique(odd.astype(np.int64))

    def spectrum(self) -> np.ndarray:
        """Complex rfft of one period (length N/2 + 1), before the peak normalisation of :meth:`period`."""
        b = self.bins()
        f = b * self.df
        amp = 1 / np.sqrt(f) if self.kind == "pink" else np.ones(b.size)  # pink: equal energy per octave
        amp = amp * self.edge_weight(f)
        phase = 2 * np.pi * _uniform(self.seed, b.size)
        spec = np.zeros(self.period_n // 2 + 1, complex)
        spec[b] = amp * np.exp(1j * phase)
        return spec * self._scale(spec)

    def _scale(self, spec: np.ndarray) -> float:
        x = np.fft.irfft(spec, self.period_n)
        return 10 ** (self.level_dbfs / 20) / float(np.max(np.abs(x)))

    def period(self) -> np.ndarray:
        return np.fft.irfft(self.spectrum(), self.period_n)

    def signal(self) -> np.ndarray:
        body = np.tile(self.period(), self.periods)
        nf = int(FADE_S * self.fs)
        ramp = 0.5 - 0.5 * np.cos(np.pi * np.arange(nf) / nf)
        body[:nf] *= ramp
        body[-nf:] *= ramp[::-1]
        pre = np.zeros(int(round(self.pre_silence_s * self.fs)))
        post = np.zeros(int(round(self.post_silence_s * self.fs)))
        return np.concatenate([pre, body, post])

    def block_start(self, i: int) -> int:
        """Where period ``i`` starts in :meth:`signal` (and, latency aside, in a drift-free recording)."""
        return int(round(self.pre_silence_s * self.fs)) + i * self.period_n

    def extract_ir(self, recording: np.ndarray, ir_length_s: float = 1.0) -> "ImpulseResponse":
        """The :class:`Excitation` protocol: pink only (a multitone's sparse bins define no IR)."""
        from .periodic_analysis import analyse_periodic  # analysis depends on this module
        return analyse_periodic(self, recording).impulse_response(ir_length_s)

    def to_dict(self) -> dict[str, Any]:
        return asdict(self)

    @classmethod
    def from_dict(cls, data: dict[str, Any]) -> "PeriodicExcitation":
        return cls(**{k: v for k, v in data.items() if k in cls.__dataclass_fields__})


EXCITATIONS.register("periodic", PeriodicExcitation)


def _uniform(seed: int, n: int) -> np.ndarray:
    """n uniform numbers in [0, 1) from splitmix64: identical on every platform."""
    out = np.empty(n)
    s = seed & _MASK
    for i in range(n):
        s = (s + 0x9E3779B97F4A7C15) & _MASK
        z = s
        z = ((z ^ (z >> 30)) * 0xBF58476D1CE4E5B9) & _MASK
        z = ((z ^ (z >> 27)) * 0x94D049BB133111EB) & _MASK
        z ^= z >> 31
        out[i] = (z >> 11) * 2.0 ** -53
    return out
