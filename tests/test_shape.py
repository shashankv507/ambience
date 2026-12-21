"""PLAN_002 P4 (ADR_013): shaped exponential sweeps."""
import numpy as np
import pytest
from scipy import signal

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.measurement import LogSweep
from ambience_dsp.response import FractionalOctave
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.sim import SimulatedRoom, simulate_recording

PLAIN = LogSweep(duration_s=5.0, pre_silence_s=1.0, post_silence_s=1.5)
SHAPED = LogSweep(duration_s=5.0, pre_silence_s=1.0, post_silence_s=1.5,
                  shape_hz=(80.0, 250.0, 2000.0), shape_weights=(1.0, 4.0, 1.0, 0.5))
ROOM = SimulatedRoom()
F = FrequencyGrid(20, 20000, 48).freqs()


def _measure(sweep: LogSweep, **kw) -> np.ndarray:
    rec = simulate_recording(ROOM, sweep.signal(), delay_s=0.18, noise_dbfs=-90, **kw)
    m = MeasurementSession(SessionConfig(excitation=sweep)).add_recording(rec, 48000)
    return FractionalOctave(3).apply(m.response).magnitude_db


def test_plain_sweep_is_unchanged_and_serialises_as_before():
    assert not PLAIN.shaped
    assert "shape_hz" not in PLAIN.to_dict()
    t = np.arange(int(round(PLAIN.duration_s * PLAIN.fs))) / PLAIN.fs
    L = PLAIN.rate
    body = np.sin(2 * np.pi * PLAIN.f_start * L * (np.exp(t / L) - 1))
    assert np.array_equal(PLAIN.sweep()[3000:-1000], (body * 10 ** (PLAIN.level_dbfs / 20))[3000:-1000])
    assert LogSweep.from_dict(SHAPED.to_dict()) == SHAPED


def test_segments_take_time_in_proportion_to_weight_and_join_continuously():
    seg = SHAPED.segments()
    assert seg.rate[1] / seg.rate[0] == pytest.approx(4.0)
    assert SHAPED.time_at(SHAPED.f_end) == pytest.approx(SHAPED.duration_s)
    assert SHAPED.time_at(SHAPED.f_start) == pytest.approx(0.0)
    # instantaneous frequency from the phase is continuous at each knot
    for k in SHAPED.shape_hz:
        t = float(SHAPED.time_at(k))
        dt = 1e-6
        f_lo = (seg.cycles(np.array([t])) - seg.cycles(np.array([t - dt])))[0] / dt
        f_hi = (seg.cycles(np.array([t + dt])) - seg.cycles(np.array([t])))[0] / dt
        assert f_lo == pytest.approx(k, rel=1e-3) and f_hi == pytest.approx(k, rel=1e-3)
    assert SHAPED.min_rate == pytest.approx(seg.rate.min())
    assert SHAPED.harmonic_offset_s(2) == pytest.approx(seg.rate.min() * np.log(2))


@pytest.mark.parametrize("bad", [dict(shape_hz=(100.0,), shape_weights=(1.0,)),
                                 dict(shape_hz=(100.0, 50.0), shape_weights=(1.0, 1.0, 1.0)),
                                 dict(shape_hz=(100.0,), shape_weights=(1.0, 0.0))])
def test_invalid_shapes_are_rejected(bad):
    with pytest.raises(ValueError):
        LogSweep(**bad)


def test_shaped_sweep_measures_the_same_room():
    sel = (F >= 30) & (F <= 15000)
    assert np.sqrt(np.mean((_measure(SHAPED) - _measure(PLAIN))[sel] ** 2)) < 0.15


def test_harmonic_distortion_stays_out_of_the_shaped_measurement():
    sel = (F >= 30) & (F <= 15000)
    clean, dist = _measure(SHAPED), _measure(SHAPED, distortion=3.0)
    d = dist - clean
    assert np.sqrt(np.mean((d - np.median(d[sel]))[sel] ** 2)) < 0.3


def test_stretched_shaped_sweep_is_the_resampled_sweep():
    d = 0.002
    x = SHAPED.sweep()
    resampled = signal.resample(x, int(round(x.size * (1 + d))))
    analytic = SHAPED.stretched(d).sweep()
    n = min(resampled.size, analytic.size)
    core = slice(int(0.1 * 48000), n - int(0.1 * 48000))
    assert np.corrcoef(resampled[core], analytic[core])[0, 1] > 0.9999


def test_drift_is_compensated_with_a_shaped_sweep():
    sel = (F >= 30) & (F <= 15000)
    rec = simulate_recording(ROOM, SHAPED.signal(), delay_s=0.18, noise_dbfs=-90, drift=0.002)
    m = MeasurementSession(SessionConfig(excitation=SHAPED)).add_recording(rec, 48000)
    # the speaker's group delay biases the band method by a constant (−64 ppm here; 0.3 ms over the sweep)
    assert m.quality.drift_method == "bands" and m.quality.drift_ppm == pytest.approx(2000, abs=80)
    got = FractionalOctave(3).apply(m.response).magnitude_db
    assert np.sqrt(np.mean((got - _measure(SHAPED))[sel] ** 2)) < 0.2
