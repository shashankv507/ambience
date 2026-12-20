"""On-device check of how the EQ engine applies band gains (ADR_008).

Two sweeps at one mic position, EQ bypassed and with a known test config; their
difference cancels room, speaker and mic, leaving what the engine actually did. That
is compared with the renderer's two candidate models: gains held per band (step) or
blended between band centres (linear).
"""
from __future__ import annotations

from dataclasses import dataclass
from typing import Any

import numpy as np

from ..chain import BandEqConfig, LimiterConfig
from ..core.types import FrequencyResponse
from ..response import FractionalOctave

COMB_BAND = (400.0, 2500.0)   # alternating 0 / -6 dB in blocks of two bands: step → square, linear → triangle
COMB_DEPTH_DB = -6.0
BASS_BLOCK = (45.0, 90.0)     # wide -9 dB block: low-frequency band accuracy
BASS_DEPTH_DB = -9.0
CHECK_BAND = (40.0, 12000.0)
SMOOTHING = 24.0
MAX_RMS_DB = 1.5              # above this for both models: the engine does something else
MIN_MARGIN_DB = 0.3           # models closer than this (where they differ): inconclusive
DISCRIMINATE_DB = 0.5         # "where they differ": the two smoothed models more than this apart


def engine_test_config(limiter: LimiterConfig, n_bands: int = 128) -> BandEqConfig:
    """Log-spaced bands (the engine's own layout, so it passes through unchanged) with the test pattern."""
    lo, hi = np.log(20.0), np.log(20000.0)
    cut = [24000.0 if i == n_bands - 1 else float(np.exp(lo + (hi - lo) * (i + 1) / n_bands)) for i in range(n_bands)]
    centres = [float(np.exp(lo + (hi - lo) * (i + 0.5) / n_bands)) for i in range(n_bands)]
    gains = []
    comb = [i for i, f in enumerate(centres) if COMB_BAND[0] <= f <= COMB_BAND[1]]
    for i, f in enumerate(centres):
        if BASS_BLOCK[0] <= f <= BASS_BLOCK[1]:
            gains.append(BASS_DEPTH_DB)
        elif comb and comb[0] <= i <= comb[-1]:
            gains.append(COMB_DEPTH_DB if ((i - comb[0]) // 2) % 2 == 1 else 0.0)
        else:
            gains.append(0.0)
    return BandEqConfig(0.0, tuple(cut), tuple(gains), limiter)


@dataclass(frozen=True)
class EngineCheckResult:
    freqs: np.ndarray
    measured_db: np.ndarray          # processed - bypass, smoothed
    model_db: dict[str, np.ndarray]  # smoothed, offset-aligned per model
    rms_db: dict[str, float]         # where the models differ: decides the verdict
    fit_rms_db: dict[str, float]     # whole check band: large for both means the engine does something else
    offset_db: dict[str, float]
    verdict: str                     # "step" | "linear" | "inconclusive" | "mismatch"

    def to_dict(self) -> dict[str, Any]:
        return {"freqs": self.freqs, "measured_db": self.measured_db, "model_db": self.model_db,
                "rms_db": self.rms_db, "fit_rms_db": self.fit_rms_db, "offset_db": self.offset_db, "verdict": self.verdict}


def engine_check(bypass: FrequencyResponse, processed: FrequencyResponse, config: BandEqConfig,
                 band: tuple[float, float] = CHECK_BAND, smoothing: float = SMOOTHING) -> EngineCheckResult:
    sm = FractionalOctave(smoothing, "power")
    f = bypass.freqs
    diff = sm.apply(processed.interpolate(f)).magnitude_db - sm.apply(bypass).magnitude_db
    sel = (f >= band[0]) & (f <= band[1])
    models, offsets = {}, {}
    for name in ("step", "linear"):
        m = sm.apply(FrequencyResponse(f, config.reconstruct_db(f, name))).magnitude_db
        off = float(np.median(diff[sel] - m[sel]))  # overall level (input gain, playback drift) is not under test
        models[name] = m + off
        offsets[name] = off
    # Judge the models only where they disagree; elsewhere both are ~0 dB and would dilute the difference.
    disc = sel & (np.abs((models["step"] - offsets["step"]) - (models["linear"] - offsets["linear"])) > DISCRIMINATE_DB)
    if not disc.any():
        disc = sel
    rms = {k: float(np.sqrt(np.mean((diff[disc] - m[disc]) ** 2))) for k, m in models.items()}
    fit = {k: float(np.sqrt(np.mean((diff[sel] - m[sel]) ** 2))) for k, m in models.items()}
    best = min(rms, key=rms.get)
    other = "linear" if best == "step" else "step"
    if fit[best] > MAX_RMS_DB:
        verdict = "mismatch"
    elif rms[other] - rms[best] < MIN_MARGIN_DB:
        verdict = "inconclusive"
    else:
        verdict = best
    return EngineCheckResult(f[sel], diff[sel], {k: v[sel] for k, v in models.items()}, rms, fit, offsets, verdict)
