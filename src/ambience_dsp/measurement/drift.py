"""Clock-drift estimation for sweep measurements (PLAN_002 P3, ADR_012).

A Bluetooth link plays at the sender's clock and the phone records at its own. The recording is the
sweep stretched by (1 + d), with d up to ~0.25 % on the TD-17 link, and it differs per playback. A
stretched exponential sweep is itself an exact exponential sweep (f/(1+d), duration·(1+d)), so
deconvolving with :meth:`LogSweep.stretched` removes the drift with no resampling.

Uncompensated, each frequency lands d·t(f) away from where it should, t(f) being when the sweep plays
it: bass arrives several ms *before* the treble-dominated IR peak and is clipped by the analysis
window's lead-in, by an amount that changes with every playback (ADR_012 measured 2.0 → 0.8 dB of
playback-to-playback bass difference).

Estimation: arrival time of octave bands 500 Hz–8 kHz (analytic band envelopes from one FFT; modal
bass rings and is excluded), regressed on t(f); the slope is d. Two passes, the second on the
compensated IR. Applied only when the fit is clean and the value plausible.
"""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
from scipy import fft

from ..core.types import ImpulseResponse
from .sweep import LogSweep

BANDS_HZ = (500.0, 1000.0, 2000.0, 4000.0, 8000.0)
MIN_BANDS = 3
SEARCH_S = 0.03          # look for each band's arrival within ±30 ms of the IR peak
MAX_DRIFT = 0.01         # beyond 1 % it is not clock drift
MIN_DRIFT = 5e-5         # below 50 ppm the bass error is < 0.05 dB: leave the IR untouched
MAX_RESIDUAL_S = 0.5e-3  # arrivals must lie on a line within this RMS, else the estimate is not trusted
PASSES = 2


@dataclass(frozen=True)
class DriftEstimate:
    drift: float          # recording clock stretch: received = sweep stretched by (1 + drift); 0 when not applied
    measured: float       # the fitted value, applied or not
    residual_s: float     # RMS deviation of the band arrivals from the fitted line
    bands: int            # bands (or sweeps, for "sequence") used
    applied: bool
    method: str = "bands"

    @property
    def ppm(self) -> float:
        return self.measured * 1e6


def usable_bands(sweep: LogSweep) -> list[float]:
    """Octave bands lying a full octave inside the swept range (each band's weight spans ±1 octave)."""
    return [fc for fc in BANDS_HZ if fc / 2 >= sweep.f_start and fc * 2 <= sweep.f_end]


def band_arrivals(ir: ImpulseResponse, bands: list[float]) -> np.ndarray:
    """Arrival of each band's energy relative to the IR peak (s): envelope peak of the analytic signal
    band-limited by a cos² weight over ±1 octave in log frequency, refined parabolically."""
    h = ir.samples
    n = fft.next_fast_len(h.size, real=True)  # 2·3·5-smooth, as the Kotlin port
    spec = np.fft.fft(h, n)
    f = np.fft.fftfreq(n, 1 / ir.fs)
    pk = ir.peak_index
    lo = max(pk - int(SEARCH_S * ir.fs), 0)
    hi = min(pk + int(SEARCH_S * ir.fs), h.size - 1)
    out = []
    for fc in bands:
        x = np.log2(np.where(f > 0, f, 1.0) / fc)
        w = np.where((f > 0) & (np.abs(x) < 1), np.cos(np.pi / 2 * x) ** 2, 0.0)
        env = np.abs(np.fft.ifft(spec * w))
        i = lo + int(np.argmax(env[lo:hi + 1]))
        pos = float(i)
        if 0 < i < n - 1:
            a, b, c = env[i - 1], env[i], env[i + 1]
            den = a - 2 * b + c
            if den < 0:
                pos = i + 0.5 * (a - c) / den
        out.append((pos - pk) / ir.fs)
    return np.array(out)


BAND_TIME_POINTS = 400  # linear-frequency points per band for a shaped sweep's band-weighted play time


def band_times(sweep: LogSweep, bands: list[float]) -> np.ndarray:
    """What each band's arrival shift is proportional to: on a recording stretched by (1 + d), frequency f
    arrives d·(t(f) + L(f)) late (t: when the sweep plays f; L: its local rate, from the frequency
    scaling). For a plain sweep L is constant and t linear in log f, so t(fc) serves: the rest is a
    constant the fit's intercept absorbs. For a shaped sweep both bend at the knots; use the band's
    cos²-weighted mean over linear frequency, as :func:`band_arrivals` weights it (ADR_013)."""
    if not sweep.shaped:
        return sweep.time_at(np.asarray(bands))
    seg = sweep.segments()
    out = []
    for fc in bands:
        f = np.linspace(fc / 2, fc * 2, BAND_TIME_POINTS)
        w = np.cos(np.pi / 2 * np.log2(f / fc)) ** 2
        out.append(float(np.sum(w * (seg.time_at(f) + seg.rate_at(f))) / np.sum(w)))
    return np.array(out)


def _fit(sweep: LogSweep, bands: list[float], arrivals: np.ndarray) -> tuple[float, float]:
    t = band_times(sweep, bands)
    slope, icept = np.polyfit(t, arrivals, 1)
    resid = arrivals - (slope * t + icept)
    return float(slope), float(np.sqrt(np.mean(resid**2)))


def estimate_drift(sweep: LogSweep, recording: np.ndarray, ir_length_s: float = 1.0) -> DriftEstimate:
    bands = usable_bands(sweep)
    if len(bands) < MIN_BANDS:
        return DriftEstimate(0.0, 0.0, 0.0, len(bands), False)
    d, resid = 0.0, 0.0
    for _ in range(PASSES):
        ir = sweep.stretched(d).extract_ir(recording, ir_length_s)
        slope, resid = _fit(sweep, bands, band_arrivals(ir, bands))
        d = (1 + d) * (1 + slope) - 1
        if abs(d) > MAX_DRIFT:
            break
    ok = abs(d) <= MAX_DRIFT and resid <= MAX_RESIDUAL_S and abs(d) >= MIN_DRIFT
    return DriftEstimate(d if ok else 0.0, d, resid, len(bands), ok)


SEQUENCE_AGREEMENT = 5e-4  # sweep-to-sweep and band estimates differ by the speaker's group delay (~1.5e-4 seen)
SEQUENCE_MAX_RESIDUAL = 2.0  # samples: arrivals of 3+ sweeps must lie on a line


def _refined_peak(ir: ImpulseResponse) -> float:
    """Recording-sample position of the IR peak, refined parabolically on |h|."""
    h = np.abs(ir.samples)
    i = ir.peak_index
    pos = float(ir.meta.get("source_peak_index", i))
    if 0 < i < h.size - 1:
        a, b, c = h[i - 1], h[i], h[i + 1]
        den = a - 2 * b + c
        if den < 0:
            pos += 0.5 * (a - c) / den
    return pos


def clean_fit(bands: DriftEstimate) -> bool:
    """Whether a band estimate passed its own tests (enough bands, arrivals on a line, plausible value),
    whatever its size: only then may it overrule the sweep-to-sweep estimate."""
    return bands.bands >= MIN_BANDS and bands.residual_s <= MAX_RESIDUAL_S and abs(bands.measured) <= MAX_DRIFT


def sequence_drift(slot_samples: int, irs: list[ImpulseResponse], bands: DriftEstimate) -> DriftEstimate:
    """Drift from how far each sweep's arrival moves relative to its nominal slot (sweeps one slot apart).

    This measures the clock directly; the band fit also sees the speaker's group delay. Falls back to
    ``bands`` when there is one sweep, when arrivals do not lie on a line, or when a band fit that passed
    its own tests disagrees. A band fit that failed them cannot veto: on the TD-17 link its arrivals
    scattered by 2.6–4 ms and its −11 549 ppm overruled a correct 1961 ppm, leaving the sweeps uncorrected.
    Two sweeps always lie on a line; within one playback the arrivals were steady (stability test), so
    the pair is trusted rather than discarded."""
    if len(irs) < 2:
        return bands
    k = np.arange(len(irs)) * float(slot_samples)
    pk = np.array([_refined_peak(ir) for ir in irs])
    slope, icept = np.polyfit(k, pk, 1)
    resid = float(np.sqrt(np.mean((pk - (slope * k + icept)) ** 2)))
    d = float(slope)
    if abs(d) > MAX_DRIFT or resid > SEQUENCE_MAX_RESIDUAL or (clean_fit(bands) and
                                                               abs(d - bands.measured) > SEQUENCE_AGREEMENT):
        return bands
    applied = abs(d) >= MIN_DRIFT
    return DriftEstimate(d if applied else 0.0, d, resid / irs[0].fs, len(irs), applied, "sequence")
