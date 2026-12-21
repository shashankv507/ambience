"""PLAN_002 P5: sweep vs pink noise vs multitone in one playback (the SBC cross-excitation check)."""
import numpy as np
import pytest
from scipy import signal

from ambience_dsp.measurement import LogSweep
from ambience_dsp.session.excitation_check import ExcitationCheckPlan, run_check
from ambience_dsp.sim import SimulatedRoom, simulate_recording

PLAN = ExcitationCheckPlan.for_sweep(LogSweep())


def _run(tilt_pink: bool):
    x = PLAN.signal()
    if tilt_pink:  # a chain that lifts the treble of dense signals only, by ~2 dB above 2 kHz
        a = PLAN.parts()[0].size
        b = a + PLAN.parts()[1].size
        x[a:b] += 0.26 * signal.sosfilt(signal.butter(2, 2000, "high", fs=48000, output="sos"), x[a:b])
    rec = simulate_recording(SimulatedRoom(), x, delay_s=0.7, noise_dbfs=-75, drift=0.002)
    return run_check(PLAN, rec, 48000)


def test_a_linear_chain_agrees():
    r = _run(False)
    assert r.verdict == "agree"
    assert all(v == pytest.approx(2000, abs=5) for v in r.drift_ppm.values())
    assert r.sweep.quality.drift_method == "periodic"  # the sweeps take the stream's drift from the periodic parts
    assert all(abs(rc.pink.median_db) < 0.1 and abs(rc.multitone.median_db) < 0.1 for rc in r.regions)
    assert all(rc.gap.nonlinear_limited for rc in r.regions)
    assert PLAN == ExcitationCheckPlan.from_dict(PLAN.to_dict())


def test_a_chain_that_treats_noise_differently_is_caught():
    r = _run(True)
    treble = next(rc for rc in r.regions if rc.name == "treble")
    assert r.verdict == "differ" and treble.pink.differs and treble.pink.median_db > 1.5
    assert not treble.multitone.differs
    assert not next(rc for rc in r.regions if rc.name == "bass").differs
