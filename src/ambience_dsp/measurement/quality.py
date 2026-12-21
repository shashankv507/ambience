"""Measurement quality metrics and pass/fail thresholds."""
from __future__ import annotations

from dataclasses import asdict, dataclass, field
from typing import TYPE_CHECKING, Any, Sequence

import numpy as np
from scipy import signal

from ..core.types import FrequencyResponse, ImpulseResponse

if TYPE_CHECKING:
    from .sweep import LogSweep

OCTAVE_CENTERS = (31.5, 63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0, 8000.0, 16000.0)


@dataclass(frozen=True)
class QualityThresholds:
    min_peak_snr_db: float = 40.0
    min_band_snr_db: float = 20.0
    max_clip_fraction: float = 1e-4
    min_level_dbfs: float = -50.0
    max_repeat_rms_db: float = 1.5
    # Half the fitter's 1 dB tolerance: with the 2σ gate (ADR_011) every correction the fitter would make can pass.
    max_region_uncertainty_db: float = 0.5


@dataclass(frozen=True)
class RegionQuality:
    name: str
    f_lo: float
    f_hi: float
    fraction: float
    snr_db: float               # median smoothed SNR in the region (single sweep)
    uncertainty_db: float       # median uncertainty of the (averaged) measurement at the region's resolution
    repeat_db: float | None     # RMS sweep-to-sweep std at that resolution (None for one sweep)
    distortion_pct: float | None = None  # median harmonic distortion (orders 2–5) from the sweep (P5); None: not measured
    distortion_limited: bool = False     # that figure is at the noise floor: the true distortion is at most this

    def to_dict(self) -> dict[str, Any]:
        return dict(self.__dict__)

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "RegionQuality":
        return cls(d["name"], float(d["f_lo"]), float(d["f_hi"]), float(d["fraction"]), float(d["snr_db"]),
                   float(d["uncertainty_db"]), None if d.get("repeat_db") is None else float(d["repeat_db"]),
                   None if d.get("distortion_pct") is None else float(d["distortion_pct"]),
                   bool(d.get("distortion_limited", False)))


@dataclass(frozen=True)
class QualityReport:
    peak_dbfs: float
    clip_fraction: float
    ir_snr_db: float
    band_snr_db: dict[float, float] = field(default_factory=dict)
    delay_s: float | None = None
    issues: tuple[str, ...] = ()
    sweeps: int = 1                       # sweeps averaged into this measurement
    repeat_rms_db: float | None = None    # spread between those sweeps (None for one sweep)
    regions: tuple["RegionQuality", ...] = ()  # per-region SNR / uncertainty / repeat spread (PLAN_002)
    drift_ppm: float | None = None        # measured recorder clock drift (ADR_012); None when not estimated
    drift_method: str | None = None       # "sequence" (sweep-to-sweep arrival) or "bands"; None when not applied
    rejected_sweeps: tuple[int, ...] = ()  # sweeps left out as outliers (P5), 0-based within the playback

    @property
    def ok(self) -> bool:
        return not self.issues

    def to_dict(self) -> dict[str, Any]:
        d = asdict(self)
        d["band_snr_db"] = {str(k): v for k, v in self.band_snr_db.items()}
        d["issues"] = list(self.issues)
        d["regions"] = [r.to_dict() for r in self.regions]
        d["rejected_sweeps"] = list(self.rejected_sweeps)
        return d

    @classmethod
    def from_dict(cls, d: dict[str, Any]) -> "QualityReport":
        return cls(
            d["peak_dbfs"], d["clip_fraction"], d["ir_snr_db"],
            {float(k): v for k, v in d.get("band_snr_db", {}).items()},
            d.get("delay_s"), tuple(d.get("issues", ())), int(d.get("sweeps", 1)), d.get("repeat_rms_db"),
            tuple(RegionQuality.from_dict(r) for r in d.get("regions", ())),
            d.get("drift_ppm"), d.get("drift_method"), tuple(int(i) for i in d.get("rejected_sweeps", ())),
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


SWEEP_TAIL_S = 0.1


def swept_band_snr_db(recording: np.ndarray, arrival: int, noise: np.ndarray, fs: int, sweep: "LogSweep",
                      centers: Sequence[float] = OCTAVE_CENTERS, tail_s: float = SWEEP_TAIL_S) -> dict[float, float]:
    """Per-octave SNR measured only while the sweep is inside each octave.

    An exponential sweep is at frequency f at t(f) = rate·ln(f/f_start), so each octave
    is played for a fixed, short time (duration / number of octaves). Averaging the
    band power over the whole sweep instead dilutes it by that ratio (≈10 dB for a
    5 s, 10-octave sweep) and makes every band look noisier than it is. ``tail_s``
    keeps the room's decay and Bluetooth timing jitter inside the window. Signal and
    noise use the same Welch segment length, so their band sums compare directly.
    """
    if noise.size < fs // 10:
        return {}
    out: dict[float, float] = {}
    for fc in centers:
        lo, hi = fc / np.sqrt(2), fc * np.sqrt(2)
        if hi >= fs / 2 or hi <= sweep.f_start or lo >= sweep.f_end:
            continue
        t0 = float(sweep.time_at(max(lo, sweep.f_start)))
        t1 = float(sweep.time_at(min(hi, sweep.f_end))) + tail_s
        seg = recording[arrival + int(t0 * fs): arrival + int(t1 * fs)]
        if seg.size < fs // 20:
            continue
        nper = min(8192, seg.size, noise.size)
        f, p_sig = signal.welch(seg, fs, nperseg=nper)
        _, p_noise = signal.welch(noise, fs, nperseg=nper)
        sel = (f >= lo) & (f < hi)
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
           thresholds: QualityThresholds = QualityThresholds(), correction_band: tuple[float, float] = (20, 300),
           sweep: "LogSweep | None" = None) -> QualityReport:
    """Compute quality metrics for one sweep recording and list any issues.

    With ``sweep`` given, band SNR is measured while the sweep is in each band
    (:func:`swept_band_snr_db`); without it, over a fixed 4 s window (legacy, understated).
    """
    pk = peak_dbfs(recording)
    clip = clip_fraction(recording)
    snr = ir_snr_db(ir)
    delay = ir.delay_s or 0.0
    arrival = int(max(pre_silence_s + delay, 0) * fs)
    guard = int(0.05 * fs)
    noise = recording[: max(arrival - guard, 0)]
    if sweep is not None:
        bands = swept_band_snr_db(recording, arrival, noise, fs, sweep)
    else:
        bands = band_snr_db(recording[arrival: arrival + int(1.0 * fs) * 4], noise, fs)

    return QualityReport(pk, clip, snr, bands, ir.delay_s, quality_issues(pk, clip, snr, bands, thresholds, correction_band))


REGION_LABELS = {"bass": "Bass", "low_mid": "Low mids", "mid": "Mids", "treble": "Treble"}
CORRECTED_REGIONS = ("bass", "low_mid", "mid")  # treble is not corrected without a calibrated mic
NOISY_SNR_DB = 30.0  # below this the uncertainty is noise-driven, above it the chain or position changed
DISTORTION_WARN_PCT = 10.0  # harmonic distortion above this in a corrected region: the test level is too high


def region_issues(regions: Sequence["RegionQuality"], thresholds: "QualityThresholds") -> tuple[str, ...]:
    """Regions used for correction whose uncertainty exceeds ``max_region_uncertainty_db``, with the likely cause."""
    out = []
    for r in regions:
        if r.name not in CORRECTED_REGIONS or r.uncertainty_db <= thresholds.max_region_uncertainty_db:
            continue
        label = REGION_LABELS.get(r.name, r.name)
        if r.repeat_db is None or r.snr_db < NOISY_SNR_DB:
            out.append(f"{label} measurement is uncertain (±{r.uncertainty_db:.1f} dB): the test sound is only {r.snr_db:.0f} dB above "
                       "the room noise there. Raise the volume or make the room quieter.")
        else:
            out.append(f"{label} measurement is uncertain (±{r.uncertainty_db:.1f} dB): the repeated sweeps disagree. "
                       "Keep the phone still and the room quiet, then measure again.")
    return tuple(out)


def distortion_issues(regions: Sequence["RegionQuality"]) -> tuple[str, ...]:
    """Corrected regions where the speaker distorted audibly during the sweep (not at the noise floor)."""
    loud = [r for r in regions if r.name in CORRECTED_REGIONS and r.distortion_pct is not None
            and not r.distortion_limited and r.distortion_pct > DISTORTION_WARN_PCT]
    if not loud:
        return ()
    worst = max(loud, key=lambda r: r.distortion_pct)
    names = ", ".join(REGION_LABELS.get(r.name, r.name).lower() for r in loud)
    return (f"The speaker distorts in the {names} ({worst.distortion_pct:.0f} % in the "
            f"{REGION_LABELS.get(worst.name, worst.name).lower()}). The measurement is still valid, but lower the "
            "volume a little: the correction is meant for normal listening levels.",)


def rejected_issue(rejected: Sequence[int], total: int) -> tuple[str, ...]:
    if not rejected:
        return ()
    which = ", ".join(str(i + 1) for i in rejected)
    return (f"Left out sweep {which} of {total}: it disagreed with the others (a glitch in the stream or a noise).",)


def quality_issues(pk: float, clip: float, snr: float, bands: dict[float, float], thresholds: QualityThresholds,
                   correction_band: tuple[float, float] = (20, 300), repeat_rms_db: float | None = None) -> tuple[str, ...]:
    """User-facing problems with a measurement, in the order they should be fixed."""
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
    if repeat_rms_db is not None and repeat_rms_db > thresholds.max_repeat_rms_db:
        issues.append(f"Repeated sweeps disagree ({repeat_rms_db:.1f} dB). Keep the phone still and the room quiet.")
    return tuple(issues)
