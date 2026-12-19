"""Measurement quality metrics and pass/fail thresholds."""
from __future__ import annotations

from dataclasses import asdict, dataclass, field
from typing import Any, Sequence

import numpy as np
from scipy import signal

from ..core.types import FrequencyResponse, ImpulseResponse

OCTAVE_CENTERS = (31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)


@dataclass(frozen=True)
class QualityThresholds:
    min_peak_snr_db: float = 40.0
    min_band_snr_db: float = 20.0
    max_clip_fraction: float = 1e-4
    min_level_dbfs: float = -50.0
    max_repeat_rms_db: float = 1.5


@dataclass(frozen=True)
class QualityReport:
    peak_dbfs: float
    clip_fraction: float
    ir_snr_db: float
    band_snr_db: dict[float, float] = field(default_factory=dict)
    delay_s: float | None = None
    issues: tuple[str, ...] = ()

    @property
    def ok(self) -> bool:
        return not self.issues

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        d["band_snr_db"] = {str(k): v for k, v in self.band_snr_db.items()}
        d["issues"] = list(self.issues)
        return d

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "QualityReport":
        return cls(
            d["peak_dbfs"], d["clip_fraction"], d["ir_snr_db"],
            {float(k): v for k, v in d.get("band_snr_db", {}).items()},
            d.get("delay_s"), tuple(d.get("issues", ())),
        )


def peak_dbfs(x: np.ndarray) -> float:
    return float(20 * np.log10(max(np.max(np.abs(x)), 1e-12)))


def clip_fraction(x: np.ndarray, threshold: float = 0.999) -> float:
    return float(np.mean(np.abs(x) >= threshold))


def ir_snr_db(ir: ImpulseResponse, tail_fraction: float = 0.15) -> float:
    """Peak-to-noise ratio: main peak vs RMS of the last ``tail_fraction`` of the IR."""
    s = ir.samples
    tail = s[int(s.size * (1 - tail_fraction)):]
    noise = np.sqrt(np.mean(tail**2)) if tail.size else 1e-12
    return float(20 * np.log10(np.abs(s[ir.peak_index]) / max(noise, 1e-15)))


def band_snr_db(active: np.ndarray, noise: np.ndarray, fs: int,
                centers: Sequence[float] = OCTAVE_CENTERS) -> dict[float, float]:
    """Per-octave SNR comparing the PSD during the sweep against background noise."""
    if noise.size < fs // 10 or active.size < fs // 10:
        return {}
    nper = min(8192, noise.size, active.size)
    f, p_sig = signal.welch(active, fs, nperseg=nper)
    _, p_noise = signal.welch(noise, fs, nperseg=nper)
    out: dict[float, float] = {}
    for fc in centers:
        if fc * np.sqrt(2) >= fs / 2:
            continue
        sel = (f >= fc / np.sqrt(2)) & (f < fc * np.sqrt(2))
        if sel.any():
            out[fc] = float(10 * np.log10(np.sum(p_sig[sel]) / max(np.sum(p_noise[sel]), 1e-30)))
    return out


def repeatability_rms_db(a: FrequencyResponse, b: FrequencyResponse, f_lo: float = 20, f_hi: float = 20000) -> float:
    b = b.interpolate(a.freqs)
    sel = (a.freqs >= f_lo) & (a.freqs <= f_hi)
    d = a.magnitude_db[sel] - b.magnitude_db[sel]
    d = d - np.mean(d)  # ignore overall level change
    return float(np.sqrt(np.mean(d**2)))


def assess(recording: np.ndarray, ir: ImpulseResponse, fs: int, pre_silence_s: float,
           thresholds: QualityThresholds = QualityThresholds(), correction_band: tuple[float, float] = (20, 300)) -> QualityReport:
    """Compute quality metrics for one sweep recording and list any issues."""
    pk = peak_dbfs(recording)
    clip = clip_fraction(recording)
    snr = ir_snr_db(ir)
    delay = ir.delay_s or 0.0
    arrival = int(max(pre_silence_s + delay, 0) * fs)
    guard = int(0.05 * fs)
    noise = recording[: max(arrival - guard, 0)]
    active = recording[arrival: arrival + int(1.0 * fs) * 4]
    bands = band_snr_db(active, noise, fs)

    issues: list[str] = []
    if clip > thresholds.max_clip_fraction:
        issues.append(f"Recording clipped ({clip:.2%} of samples). Lower the playback or input level.")
    if pk < thresholds.min_level_dbfs:
        issues.append(f"Recording is very quiet ({pk:.0f} dBFS). Raise the speaker volume.")
    if snr < thresholds.min_peak_snr_db:
        issues.append(f"Low signal-to-noise ratio ({snr:.0f} dB). Reduce background noise or raise the volume.")
    weak = [fc for fc, v in bands.items() if correction_band[0] <= fc <= correction_band[1] and v < thresholds.min_band_snr_db]
    if weak:
        issues.append("Bass measurement is noisy at " + ", ".join(f"{fc:g} Hz" for fc in weak) + ".")
    return QualityReport(pk, clip, snr, bands, ir.delay_s, tuple(issues))
