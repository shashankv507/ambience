"""Reverberation analysis: RT60 / EDT per octave band and the Schroeder frequency."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
from scipy import signal

from ..core.types import ImpulseResponse
from .base import ANALYSIS_PASSES, AnalysisContext, Finding, Severity

OCTAVES = (63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0)


@dataclass(frozen=True)
class DecayResult:
    band_hz: float
    edt_s: float | None
    t20_s: float | None
    t30_s: float | None

    @property
    def rt60_s(self) -> float | None:
        return self.t30_s or self.t20_s or self.edt_s


def energy_decay_curve(x: np.ndarray, fs: int, smooth_ms: float = 10.0) -> np.ndarray:
    """Schroeder backward integral in dB with noise subtraction and truncation."""
    e = x**2
    noise = float(np.mean(e[-max(len(e) // 10, 1):]))
    win = max(int(smooth_ms * 1e-3 * fs), 1)
    env = np.convolve(e, np.ones(win) / win, mode="same")
    above = np.nonzero(env > 2 * noise)[0]  # truncate where decay meets the noise floor (+3 dB)
    end = int(above[-1]) + 1 if above.size else len(e)
    edc = np.cumsum(np.maximum(e[:end] - noise, 0)[::-1])[::-1]
    if edc[0] <= 0:
        return np.array([0.0])
    return 10 * np.log10(np.maximum(edc / edc[0], 1e-12))


def _fit_decay(edc_db: np.ndarray, fs: int, start_db: float, end_db: float) -> float | None:
    idx = np.nonzero((edc_db <= start_db) & (edc_db >= end_db))[0]
    if idx.size < 4 or edc_db.min() > end_db:
        return None
    t = idx / fs
    slope, _ = np.polyfit(t, edc_db[idx], 1)
    return float(-60.0 / slope) if slope < 0 else None


def band_decay(ir: ImpulseResponse, band_hz: float) -> DecayResult:
    fs = ir.fs
    lo, hi = band_hz / np.sqrt(2), min(band_hz * np.sqrt(2), fs * 0.45)
    sos = signal.butter(3, [lo, hi], btype="bandpass", fs=fs, output="sos")
    x = signal.sosfiltfilt(sos, ir.samples)[ir.peak_index:]
    edc = energy_decay_curve(x, fs)
    return DecayResult(band_hz, _fit_decay(edc, fs, 0, -10), _fit_decay(edc, fs, -5, -25), _fit_decay(edc, fs, -5, -35))


@ANALYSIS_PASSES.register("decay")
@dataclass(frozen=True)
class DecayPass:
    name: str = "decay"
    bands: tuple[float, ...] = OCTAVES

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        if not ctx.impulse_responses:
            return []
        per_band: dict[float, float] = {}
        for b in self.bands:
            vals = [r.rt60_s for r in (band_decay(ir, b) for ir in ctx.impulse_responses) if r.rt60_s]
            if vals:
                per_band[b] = float(np.median(vals))
        ctx.metrics["rt60_s"] = per_band
        mids = [per_band[b] for b in (500.0, 1000.0) if b in per_band]
        if not mids:
            return []
        mid = float(np.mean(mids))
        ctx.metrics["rt60_mid_s"] = mid
        out = [Finding("rt60", "Reverberation", f"Sound takes about {mid:.2f} s to die away (RT60, mid frequencies).",
                       Severity.NOTICE if mid > ctx.settings.rt60_warn_s else Severity.INFO, value=mid,
                       suggestion=("Soft furnishings, rugs or panels will make the room less echoey."
                                   if mid > ctx.settings.rt60_warn_s else None))]
        bass = [per_band[b] for b in (63.0, 125.0) if b in per_band]
        if bass and max(bass) > 1.5 * mid and max(bass) > 0.4:
            out.append(Finding(
                "bass_ringing", "Bass rings on", f"Bass notes keep ringing ({max(bass):.2f} s) much longer than mid "
                "frequencies. EQ reduces the boom but cannot shorten ringing fully.", Severity.NOTICE, value=max(bass),
                suggestion="Bass traps in room corners are the most effective fix for ringing bass."))
        return out


@ANALYSIS_PASSES.register("schroeder")
@dataclass(frozen=True)
class SchroederPass:
    """Upper limit of the modal region = sensible upper limit for room correction."""

    name: str = "schroeder"
    min_hz: float = 150.0
    max_hz: float = 400.0

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        rt = ctx.metrics.get("rt60_mid_s")
        if ctx.room is None or rt is None:
            ctx.metrics["correction_upper_hz"] = ctx.settings.default_upper_hz
            return []
        fs = 2000.0 * np.sqrt(rt / ctx.room.volume_m3)
        upper = float(np.clip(fs, self.min_hz, self.max_hz))
        ctx.metrics["schroeder_hz"] = float(fs)
        ctx.metrics["correction_upper_hz"] = upper
        return [Finding("schroeder", "Room-mode region", f"Below about {fs:.0f} Hz this room's sound is dominated by "
                        f"individual resonances. Correction is applied up to {upper:.0f} Hz.", Severity.INFO, fs, fs)]
