"""PLAN_002 P5: periodic pink noise and log multitone, synchronous averaging, drift by resampling."""
import numpy as np
import pytest
from scipy import signal

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.measurement import LogSweep
from ambience_dsp.measurement.periodic import PeriodicExcitation, _uniform
from ambience_dsp.measurement.periodic_analysis import analyse_periodic
from ambience_dsp.measurement.resample import stretch
from ambience_dsp.response import FractionalOctave, TimeWindow, ir_to_response
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.sim import SimulatedRoom, simulate_recording

ROOM = SimulatedRoom()
F = FrequencyGrid(20, 20000, 48).freqs()
SWEEP = LogSweep(pre_silence_s=1.0, post_silence_s=1.5)


@pytest.fixture(scope="module")
def sweep_ir():
    rec = simulate_recording(ROOM, SWEEP.signal(), delay_s=0.18, noise_dbfs=-90)
    return MeasurementSession(SessionConfig(excitation=SWEEP)).add_recording(rec, 48000).ir


def _sm(r):
    return FractionalOctave(6).apply(r).magnitude_db


def test_phases_are_reproducible_splitmix64():
    # anchor for the Kotlin port (splitmix64; seed 0 gives the reference value 0xE220A8397B1DCDAF)
    assert int(_uniform(0, 1)[0] * 2**53) == 0xE220A8397B1DCDAF >> 11
    assert _uniform(1, 3) == pytest.approx([0.5665615751722809, 0.7457817572627011, 0.9710027535867962], abs=1e-15)


@pytest.mark.parametrize("kind", ["pink", "multitone"])
def test_signal_repeats_exactly_at_the_set_peak(kind):
    ex = PeriodicExcitation(kind)
    s = ex.signal()
    a, b = ex.block_start(2), ex.block_start(3)
    assert np.allclose(s[a:b], s[b:b + ex.period_n])
    assert np.max(np.abs(ex.period())) == pytest.approx(10 ** (ex.level_dbfs / 20))
    if kind == "multitone":
        bins = ex.bins()
        assert np.all(bins % 2 == 1) and bins[0] * ex.df >= ex.f_start and bins[-1] * ex.df <= ex.f_end


def test_stretch_puts_a_drifted_recording_back_on_the_player_clock():
    x = np.random.default_rng(0).standard_normal(48000)
    x = signal.sosfilt(signal.butter(8, 20000, fs=48000, output="sos"), x)
    y = signal.resample(x, int(round(x.size * 1.002)))
    z = stretch(y, y.size / x.size - 1)
    core = slice(200, x.size - 200)
    assert 10 * np.log10(np.mean((z[core] - x[core]) ** 2) / np.mean(x[core] ** 2)) < -70


@pytest.mark.parametrize("drift", [0.0, 0.002])
def test_pink_measures_what_the_sweep_measures(sweep_ir, drift):
    ex = PeriodicExcitation("pink")
    rec = simulate_recording(ROOM, ex.signal(), delay_s=0.7, noise_dbfs=-80, drift=drift)
    r = analyse_periodic(ex, rec)
    assert r.drift.applied == (drift != 0) and r.drift.measured == pytest.approx(drift, abs=2e-6)
    assert r.delay_s == pytest.approx(0.7, abs=0.01)
    sel = (F >= 30) & (F <= 15000)
    d = _sm(ir_to_response(r.impulse_response(), F, TimeWindow())) - _sm(ir_to_response(sweep_ir, F, TimeWindow()))
    assert np.sqrt(np.mean((d - np.median(d[sel]))[sel] ** 2)) < 0.05


def test_multitone_matches_the_sweep_at_its_tones_and_separates_distortion(sweep_ir):
    ex = PeriodicExcitation("multitone")
    clean = analyse_periodic(ex, simulate_recording(ROOM, ex.signal(), delay_s=0.7, noise_dbfs=-80, drift=0.002))
    f = clean.freqs
    d = _sm(clean.response()) - _sm(ir_to_response(sweep_ir, f, TimeWindow()))
    sel = (f >= 30) & (f <= 15000)
    assert np.sqrt(np.mean((d - np.median(d[sel]))[sel] ** 2)) < 0.05
    dist = analyse_periodic(ex, simulate_recording(ROOM, ex.signal(), delay_s=0.7, noise_dbfs=-80, drift=0.002,
                                                   distortion=2.0))
    ratio = lambda g: 10 * np.log10(g.coherent.sum() / g.tone_power.sum())  # noqa: E731
    assert ratio(dist.gap) > ratio(clean.gap) + 20


def test_too_short_a_recording_is_refused():
    ex = PeriodicExcitation("pink")
    with pytest.raises(ValueError, match="too short"):
        analyse_periodic(ex, ex.signal()[: ex.block_start(4)])
