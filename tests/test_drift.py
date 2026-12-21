"""PLAN_002 P3 (ADR_012): recorder clock-drift estimation and compensation."""
import numpy as np
import pytest
from scipy import signal

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.core.types import FrequencyResponse
from ambience_dsp.measurement import LogSweep, SweepSequence
from ambience_dsp.core.types import ImpulseResponse
from ambience_dsp.measurement.drift import MIN_DRIFT, DriftEstimate, estimate_drift, sequence_drift
from ambience_dsp.response import FractionalOctave
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.sim import SimulatedRoom, simulate_recording

SWEEP = LogSweep(duration_s=5.0, pre_silence_s=1.0, post_silence_s=1.5)
ROOM = SimulatedRoom()
F = FrequencyGrid(20, 20000, 48).freqs()


def _band_err(a: FrequencyResponse, b: FrequencyResponse, lo: float, hi: float) -> float:
    d = FractionalOctave(3).apply(a).magnitude_db - FractionalOctave(3).apply(b).magnitude_db
    sel = (F >= lo) & (F < hi)
    return float(np.sqrt(np.mean(d[sel] ** 2)))


def _measure(drift: float, compensate: bool = True, noise_dbfs: float = -70.0):
    rec = simulate_recording(ROOM, SWEEP.signal(), delay_s=0.18, drift=drift, noise_dbfs=noise_dbfs)
    return MeasurementSession(SessionConfig(excitation=SWEEP, compensate_drift=compensate)).add_recording(rec, 48000)


def test_stretched_sweep_is_the_resampled_sweep():
    d = 0.002
    x = SWEEP.sweep()
    resampled = signal.resample(x, int(round(x.size * (1 + d))))
    analytic = SWEEP.stretched(d).sweep()
    n = min(resampled.size, analytic.size)
    core = slice(int(0.1 * 48000), n - int(0.1 * 48000))  # away from the fades
    assert np.corrcoef(resampled[core], analytic[core])[0, 1] > 0.9999
    assert SWEEP.stretched(0.0) is SWEEP


@pytest.mark.parametrize("drift", [0.0005, 0.002, -0.002])
def test_drift_is_estimated_from_band_arrivals(drift):
    rec = simulate_recording(ROOM, SWEEP.signal(), delay_s=0.18, drift=drift, noise_dbfs=-70)
    e = estimate_drift(SWEEP, rec)
    assert e.applied and e.method == "bands"
    assert e.measured == pytest.approx(drift, abs=3e-5)  # the speaker's own group delay biases it slightly


def test_no_drift_leaves_the_measurement_untouched():
    rec = simulate_recording(ROOM, SWEEP.signal(), delay_s=0.18, noise_dbfs=-70)
    e = estimate_drift(SWEEP, rec)
    assert abs(e.measured) < MIN_DRIFT and not e.applied and e.drift == 0.0
    on, off = _measure(0.0), _measure(0.0, compensate=False)
    assert np.array_equal(on.response.magnitude_db, off.response.magnitude_db)
    assert on.quality.drift_method is None and on.quality.drift_ppm is not None


def test_noise_only_recording_is_not_compensated():
    rng = np.random.default_rng(4)
    e = estimate_drift(SWEEP, rng.standard_normal(SWEEP.signal().size) * 0.01)
    assert not e.applied and e.drift == 0.0


def test_compensation_restores_the_bass_and_treble():
    """+0.2 %: bass arrives ~7 ms before the treble-led IR peak and the window's lead-in clips it."""
    ref = _measure(0.0).response
    raw = _measure(0.002, compensate=False).response
    comp = _measure(0.002)
    assert _band_err(raw, ref, 31, 250) > 1.5
    assert _band_err(comp.response, ref, 31, 250) < 0.2
    assert _band_err(comp.response, ref, 1000, 10000) < 0.1   # frequencies relabelled to the true axis
    assert comp.quality.drift_method == "bands" and comp.quality.drift_ppm == pytest.approx(2000, abs=30)


def test_sequence_measures_the_clock_and_averages_coherently():
    seq = SweepSequence(SWEEP, repeats=3)
    play = np.r_[seq.signal(), np.zeros(48000)]
    clean = simulate_recording(ROOM, play, delay_s=0.18, noise_dbfs=-70, seed=5)
    drifted = simulate_recording(ROOM, play, delay_s=0.18, noise_dbfs=-70, seed=5, drift=0.002)
    ref = MeasurementSession(SessionConfig(excitation=SWEEP)).add_sequence(clean, 48000, seq)
    m = MeasurementSession(SessionConfig(excitation=SWEEP)).add_sequence(drifted, 48000, seq)
    assert m.quality.drift_method == "sequence"
    assert m.quality.drift_ppm == pytest.approx(2000, abs=5)  # sweep-to-sweep timing: no speaker bias
    assert _band_err(m.response, ref.response, 31, 250) < 0.2
    assert _band_err(m.response, ref.response, 1000, 10000) < 0.1
    assert m.quality.ir_snr_db > ref.quality.ir_snr_db - 1.0    # coherent average still possible with drift


def _arrivals(drift: float, n: int = 2, slot: int = 360000) -> list[ImpulseResponse]:
    """IRs whose recording-sample peaks move by drift·slot per sweep (a single tap: no sub-sample part)."""
    out = []
    for i in range(n):
        h = np.zeros(400)
        h[100] = 1.0
        out.append(ImpulseResponse(h, 48000, 100, None, meta={"source_peak_index": 90000 + round(i * slot * drift)}))
    return out


def test_a_failed_band_fit_cannot_veto_the_sweeps():
    # The TD-17 case: band arrivals scattered by 4 ms gave -11 549 ppm and left two sweeps uncorrected.
    failed = DriftEstimate(0.0, -0.011549, 4.2e-3, 5, False)
    dr = sequence_drift(360000, _arrivals(0.00196), failed)
    assert dr.method == "sequence" and dr.applied
    assert dr.measured == pytest.approx(0.00196, abs=3e-6)


def test_a_clean_band_fit_still_vetoes_a_disagreeing_sequence():
    clean = DriftEstimate(0.004, 0.004, 1e-4, 5, True)
    assert sequence_drift(360000, _arrivals(0.00196), clean) is clean
