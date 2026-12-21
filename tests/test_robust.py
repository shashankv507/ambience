"""PLAN_002 P5: a sweep that disagrees with the others is left out."""
import numpy as np

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.measurement import LogSweep, SweepSequence
from ambience_dsp.measurement.robust import outlier_sweeps
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.sim import SimulatedRoom, simulate_recording

F = FrequencyGrid(20, 20000, 48).freqs()


def _sweeps(n: int, bump: int | None = None) -> np.ndarray:
    rng = np.random.default_rng(1)
    s = np.tile(-10 * np.log10(F / 100), (n, 1)) + rng.normal(0, 0.2, (n, F.size))
    if bump is not None:
        s[bump] += 2.0 * ((F > 1000) & (F < 4000))
    return s


def test_the_odd_sweep_out_is_found():
    assert outlier_sweeps(F, _sweeps(4, bump=2)) == (2,)
    assert outlier_sweeps(F, _sweeps(4)) == ()


def test_two_sweeps_cannot_blame_either():
    assert outlier_sweeps(F, _sweeps(2, bump=1)) == ()


def test_session_leaves_out_a_glitched_sweep():
    sweep = LogSweep(pre_silence_s=0.5, post_silence_s=1.5)
    seq = SweepSequence(sweep, 3)
    play = seq.signal()
    start = seq.warmup.signal().size + seq.sweep.signal().size  # second measured sweep
    i0, i1 = start + int(0.5 * 48000 + sweep.time_at(1000) * 48000), start + int(0.5 * 48000 + sweep.time_at(3000) * 48000)
    play[i0:i1] *= 10 ** (3 / 20)  # the stream jumps 3 dB louder for 1–3 kHz of that sweep
    rec = simulate_recording(SimulatedRoom(), play, delay_s=0.18, noise_dbfs=-90)
    m = MeasurementSession(SessionConfig(excitation=sweep)).add_sequence(rec, 48000, seq)
    assert m.quality.rejected_sweeps == (1,) and m.quality.sweeps == 2
    assert any("Left out sweep 2 of 3" in i for i in m.quality.issues)
