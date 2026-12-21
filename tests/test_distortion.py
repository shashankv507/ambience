"""PLAN_002 P5 (review 2.3b): harmonic distortion read from the sweep's harmonic impulse responses."""
import numpy as np
import pytest

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.core.regions import DEFAULT_REGIONS
from ambience_dsp.measurement import LogSweep, SweepSequence
from ambience_dsp.measurement.distortion import harmonic_distortion
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.sim import SimulatedRoom, simulate_recording

ROOM = SimulatedRoom()
F = FrequencyGrid(20, 20000, 48).freqs()
SWEEP = LogSweep(pre_silence_s=0.5, post_silence_s=2.0)


def _thd(a: float, noise_dbfs: float = -90, sweep: LogSweep = SWEEP):
    rec = simulate_recording(ROOM, sweep.signal(), delay_s=0.18, noise_dbfs=noise_dbfs, distortion=a)
    ir = sweep.extract_ir(rec)
    return harmonic_distortion(sweep, [rec], [ir.meta["source_peak_index"]], F)


def test_third_harmonic_of_a_soft_clipper_is_recovered():
    # tanh(a·x)/a at amplitude A: third harmonic ≈ a²A²/12 of the fundamental (2.1 % for a = 1, A = 0.5)
    d = _thd(1.0)
    for r in DEFAULT_REGIONS[:3]:
        pct, limited = d.region(r)
        assert pct == pytest.approx(2.08, rel=0.15) and not limited


def test_a_clean_chain_reads_at_the_noise_floor():
    d = _thd(0.0, noise_dbfs=-50)
    assert all(d.region(r)[1] for r in DEFAULT_REGIONS)


def test_shaped_sweeps_are_not_read():
    shaped = LogSweep(shape_hz=(250.0,), shape_weights=(2.0, 1.0))
    assert harmonic_distortion(shaped, [shaped.signal()], [0], F) is None


def test_session_reports_distortion_per_region_and_warns_when_loud():
    seq = SweepSequence(SWEEP, 2)
    rec = simulate_recording(ROOM, seq.signal(), delay_s=0.18, noise_dbfs=-90, distortion=3.0)
    m = MeasurementSession(SessionConfig(excitation=SWEEP)).add_sequence(rec, 48000, seq)
    bass = next(r for r in m.quality.regions if r.name == "bass")
    assert bass.distortion_pct > 10 and not bass.distortion_limited
    assert any("distorts" in i for i in m.quality.issues)
