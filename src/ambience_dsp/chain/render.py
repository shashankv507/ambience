"""Renderers (extension point ``Renderer``): CombinedCurve → engine configuration.

* ``DynamicsProcessingRenderer`` — Android DynamicsProcessing pre-EQ bands
  (piecewise-constant gain per band, defined by upper cutoff). ADR_002.
* ``BiquadCascadeRenderer`` — exact biquads for engines that run our own DSP
  (capture engine, desktop, golden tests).
Future: FIR kernel renderer.
"""
from __future__ import annotations

import heapq
from dataclasses import dataclass, field
from typing import Any, Mapping, Protocol

import numpy as np

from ..core.registry import Registry
from ..core.serialization import serializable
from ..filters import FilterSet
from .combine import CombinedCurve
from .layers import FilterLayer


@dataclass(frozen=True)
class LimiterConfig:
    threshold_dbfs: float
    attack_ms: float
    release_ms: float
    ratio: float = 20.0

    def to_dict(self) -> dict[str, Any]:
        return {"threshold_dbfs": self.threshold_dbfs, "attack_ms": self.attack_ms, "release_ms": self.release_ms,
                "ratio": self.ratio}


def _limiter(curve: CombinedCurve) -> LimiterConfig:
    s = curve.chain.safety
    return LimiterConfig(s.limiter_threshold_dbfs, s.limiter_attack_ms, s.limiter_release_ms)


def band_centres(cutoffs_hz: np.ndarray) -> np.ndarray:
    """Geometric centre of each band (i spans (cutoff[i-1], cutoff[i]]; band 0 starts at min(20 Hz, cutoff/2))."""
    cut = np.asarray(cutoffs_hz, float)
    lower = np.concatenate([[min(20.0, cut[0] / 2)], cut[:-1]])
    return np.sqrt(lower * cut)


@serializable
@dataclass(frozen=True)
class BandEqConfig:
    """Engine-ready config for DynamicsProcessing. Band i spans (cutoff[i-1], cutoff[i]]."""

    KIND = "band_eq_config"

    input_gain_db: float
    cutoffs_hz: tuple[float, ...]
    gains_db: tuple[float, ...]
    limiter: LimiterConfig
    rms_error_db: float = 0.0
    max_error_db: float = 0.0
    warnings: tuple[str, ...] = ()

    def reconstruct_db(self, freqs: np.ndarray, interpolation: str = "step") -> np.ndarray:
        """Band gains (no input gain) as the engine would apply them at ``freqs``.

        ``step``: each band's gain holds across the band (what the renderer assumes).
        ``linear``: gains blend linearly in log-frequency between band centres
        (geometric means of the band edges; the first band starts at 20 Hz or half its
        cutoff). Which one DynamicsProcessing does is measured on the device (ADR_008).
        """
        freqs = np.asarray(freqs, float)
        cut = np.asarray(self.cutoffs_hz, float)
        gains = np.asarray(self.gains_db, float)
        if interpolation == "step":
            idx = np.searchsorted(cut, freqs, side="left")
            return gains[np.minimum(idx, len(gains) - 1)]
        if interpolation == "linear":
            return np.interp(np.log(freqs), np.log(band_centres(cut)), gains)
        raise ValueError(f"unknown interpolation '{interpolation}'")

    def to_dict(self) -> dict[str, Any]:
        return {"input_gain_db": self.input_gain_db, "cutoffs_hz": list(self.cutoffs_hz), "gains_db": list(self.gains_db),
                "limiter": self.limiter.to_dict(), "rms_error_db": self.rms_error_db, "max_error_db": self.max_error_db,
                "warnings": list(self.warnings)}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "BandEqConfig":
        return cls(d["input_gain_db"], tuple(d["cutoffs_hz"]), tuple(d["gains_db"]), LimiterConfig(**d["limiter"]),
                   d.get("rms_error_db", 0.0), d.get("max_error_db", 0.0), tuple(d.get("warnings", ())))


@serializable
@dataclass(frozen=True)
class BiquadConfig:
    KIND = "biquad_config"

    filters: FilterSet
    limiter: LimiterConfig
    warnings: tuple[str, ...] = ()

    def to_dict(self) -> dict[str, Any]:
        return {"filters": self.filters.to_dict(), "limiter": self.limiter.to_dict(), "warnings": list(self.warnings)}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "BiquadConfig":
        return cls(FilterSet.from_dict(d["filters"]), LimiterConfig(**d["limiter"]), tuple(d.get("warnings", ())))


class Renderer(Protocol):
    name: str

    def render(self, curve: CombinedCurve) -> Any: ...


RENDERERS: Registry[type] = Registry("renderer")


@RENDERERS.register("dynamics_processing")
@dataclass(frozen=True)
class DynamicsProcessingRenderer:
    """Adaptive band allocation: greedily split the band with the largest squared
    error until ``n_bands`` are used, so bands concentrate where the curve bends."""

    n_bands: int = 128
    f_min: float = 20.0
    f_max: float = 20000.0
    initial_bands: int = 16
    name: str = "dynamics_processing"

    def render(self, curve: CombinedCurve) -> BandEqConfig:
        f, y = curve.freqs, curve.total_db
        sel = (f >= self.f_min) & (f <= self.f_max)
        f, y = f[sel], y[sel]
        lf = np.log2(f)
        n0 = min(self.initial_bands, self.n_bands)
        edges = list(np.linspace(lf[0], lf[-1], n0 + 1))

        def stats(lo: float, hi: float, first: bool) -> tuple[float, float, int]:
            m = ((lf > lo) | (first & (lf >= lo))) & (lf <= hi)
            if not m.any():
                return 0.0, 0.0, 0
            g = float(y[m].mean())
            return float(np.sum((y[m] - g) ** 2)), g, int(m.sum())

        heap: list[tuple[float, float, float]] = []
        for i in range(n0):
            err, _, cnt = stats(edges[i], edges[i + 1], i == 0)
            heapq.heappush(heap, (-err if cnt >= 2 else 0.0, edges[i], edges[i + 1]))
        bands = n0
        while bands < self.n_bands and heap and heap[0][0] < 0:
            _, lo, hi = heapq.heappop(heap)
            mid = (lo + hi) / 2
            for a, b in ((lo, mid), (mid, hi)):
                err, _, cnt = stats(a, b, a == lf[0])
                heapq.heappush(heap, (-err if cnt >= 2 else 0.0, a, b))
            bands += 1
        intervals = sorted((lo, hi) for _, lo, hi in heap)
        cutoffs, gains = [], []
        for i, (lo, hi) in enumerate(intervals):
            _, g, cnt = stats(lo, hi, i == 0)
            if cnt == 0 and gains:
                g = gains[-1]
            cutoffs.append(float(2**hi))
            gains.append(g)
        cutoffs[-1] = curve.chain.fs / 2  # last band extends to Nyquist
        cfg = BandEqConfig(curve.preamp_db, tuple(cutoffs), tuple(gains), _limiter(curve), warnings=curve.warnings)
        err = cfg.reconstruct_db(f) - y
        return BandEqConfig(cfg.input_gain_db, cfg.cutoffs_hz, cfg.gains_db, cfg.limiter,
                            float(np.sqrt(np.mean(err**2))), float(np.max(np.abs(err))), curve.warnings)


@RENDERERS.register("biquad")
@dataclass(frozen=True)
class BiquadCascadeRenderer:
    """Exact cascade of every filter layer. Curve layers and the soft boost cap are
    not representable; the renderer reports the resulting deviation."""

    tolerance_db: float = 0.25
    name: str = "biquad"

    def render(self, curve: CombinedCurve) -> BiquadConfig:
        chain = curve.chain
        fset = FilterSet(name="combined")
        warnings = list(curve.warnings)
        for layer in chain.layers:
            if isinstance(layer, FilterLayer):
                fset = fset.concat(layer.effective)
            elif layer.enabled:
                warnings.append(f"Layer '{layer.name}' is not a filter layer and was skipped.")
        fset = FilterSet(fset.filters, curve.preamp_db, "combined")
        dev = np.abs(fset.response_db(curve.freqs, chain.fs, include_preamp=False) - curve.total_db)
        if dev.max() > self.tolerance_db:
            warnings.append(f"Biquad cascade deviates from the safe curve by up to {dev.max():.1f} dB "
                            "(boost cap or curve layers).")
        return BiquadConfig(fset, _limiter(curve), tuple(warnings))
