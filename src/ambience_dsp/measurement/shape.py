"""Shaped exponential sweeps (PLAN_002 P4, ADR_013).

A plain exponential sweep spends equal time in every octave. A shaped sweep is a chain of exponential
segments between knot frequencies, each with its own rate: segment i lasts in proportion to
``weight_i · ln(f_{i+1}/f_i)``, so a weight of 2 doubles the time, and therefore the energy, the
sweep puts into that band (constant amplitude). Frequency is continuous across knots and the phase is
analytic in each segment, so:

- deconvolution by spectral division works unchanged (it divides by the sweep's own spectrum);
- harmonic distortion still lands before the main peak, at least ``min_rate · ln k`` early;
- a clock-stretched shaped sweep is again an exact shaped sweep (knots ÷ (1+d), durations × (1+d)),
  which keeps ADR_012's drift compensation exact.
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Sequence

import numpy as np


@dataclass(frozen=True)
class Segments:
    f0: np.ndarray      # start frequency of each segment
    f1: np.ndarray      # end frequency
    rate: np.ndarray    # L_i: time for the frequency to grow by a factor e within segment i
    t0: np.ndarray      # start time of each segment (s, from the start of the sweep body)
    cycles0: np.ndarray  # phase at each segment's start, in cycles

    def cycles(self, t: np.ndarray) -> np.ndarray:
        """Instantaneous phase (cycles) at sweep times ``t``."""
        i = np.clip(np.searchsorted(self.t0, t, side="right") - 1, 0, self.f0.size - 1)
        return self.cycles0[i] + self.f0[i] * self.rate[i] * (np.exp((t - self.t0[i]) / self.rate[i]) - 1)

    def rate_at(self, f: np.ndarray) -> np.ndarray:
        """Local rate L at frequency ``f`` (that of its segment)."""
        f = np.clip(np.asarray(f, float), self.f0[0], self.f1[-1])
        return self.rate[np.clip(np.searchsorted(self.f0, f, side="right") - 1, 0, self.f0.size - 1)]

    def time_at(self, f: np.ndarray) -> np.ndarray:
        """When the sweep plays frequency ``f`` (clamped to its range)."""
        f = np.clip(np.asarray(f, float), self.f0[0], self.f1[-1])
        i = np.clip(np.searchsorted(self.f0, f, side="right") - 1, 0, self.f0.size - 1)
        return self.t0[i] + self.rate[i] * np.log(f / self.f0[i])


def validate(f_start: float, f_end: float, knots: Sequence[float], weights: Sequence[float]) -> None:
    if not knots and not weights:
        return
    if len(weights) != len(knots) + 1:
        raise ValueError("a shape needs one more weight than knots")
    edges = [f_start, *knots, f_end]
    if any(b <= a for a, b in zip(edges, edges[1:])):
        raise ValueError("shape knots must increase strictly inside (f_start, f_end)")
    if any(not w > 0 for w in weights):
        raise ValueError("shape weights must be positive")


def segments(f_start: float, f_end: float, duration_s: float, knots: Sequence[float] = (),
             weights: Sequence[float] = ()) -> Segments:
    edges = np.array([f_start, *knots, f_end], float)
    w = np.asarray(weights if weights else [1.0], float)
    ln = np.log(edges[1:] / edges[:-1])
    rate = duration_s * w / np.sum(w * ln)
    seg_t = rate * ln
    seg_cycles = rate * (edges[1:] - edges[:-1])
    t0 = np.concatenate([[0.0], np.cumsum(seg_t)[:-1]])
    c0 = np.concatenate([[0.0], np.cumsum(seg_cycles)[:-1]])
    return Segments(edges[:-1], edges[1:], rate, t0, c0)
