"""PLAN_002 P4 (ADR_013): band limit, noise-aware sweep planning, targeted top-ups, merging playbacks."""
import numpy as np
import pytest
from scipy import signal

from ambience_dsp.measurement import LogSweep, SweepSequence
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.session.measurement import level_offset_db
from ambience_dsp.session.plan import (
    MIN_SHARE, SUBSONIC_HZ, band_limited, fit_weights, plan_sweep, plan_top_up, shape_edges,
)
from ambience_dsp.session.session import swept_regions
from ambience_dsp.sim import SimulatedRoom, simulate_recording

ROOM = SimulatedRoom()
BASE = band_limited(LogSweep(duration_s=5.0, pre_silence_s=1.0, post_silence_s=1.5), calibrated=False)


def _brown(n: int, level_db: float, seed: int) -> np.ndarray:
    """Room-like noise: falls 6 dB/octave above 20 Hz."""
    b, a = signal.butter(1, 20 / 24000)
    y = signal.lfilter(b, a, np.random.default_rng(seed).standard_normal(n))
    return y / np.std(y) * 10 ** (level_db / 20)


def _recording(seq: SweepSequence, noise_db: float, seed: int, gain_db: float = -6.0) -> np.ndarray:
    x = seq.signal()
    rec = simulate_recording(ROOM, x, delay_s=0.18, noise_dbfs=-90, seed=seed, gain_db=gain_db)
    return rec + _brown(x.size, noise_db, seed + 100) if noise_db is not None else rec


def _measure(sweep: LogSweep, noise_db, seed: int, session=None, label="P"):
    seq = SweepSequence(sweep, 2)
    s = session or MeasurementSession(SessionConfig(excitation=sweep))
    return s, s.add_sequence(_recording(seq, noise_db, seed), 48000, seq, label=label)


def _region_u(m) -> dict:
    return {r.name: r.uncertainty_db for r in m.quality.regions}


def test_band_limit_ends_above_the_tone_correction():
    assert BASE.f_end == pytest.approx(5000 * 2 ** (2 / 3))
    assert band_limited(LogSweep(), calibrated=True).f_end == pytest.approx(10000 * 2 ** (2 / 3))
    narrow = LogSweep(f_end=4000.0)
    assert band_limited(narrow, calibrated=False) is narrow


def test_band_limited_measurement_reports_only_the_swept_regions():
    regions = swept_regions(BASE)
    assert [r.name for r in regions] == ["bass", "low_mid", "mid", "treble"]
    assert regions[-1].f_hi == pytest.approx(BASE.f_end)
    _, m = _measure(BASE, None, 1)
    assert m.quality.regions[-1].f_hi == pytest.approx(BASE.f_end)
    assert swept_regions(LogSweep(f_end=4000.0))[-1].name == "mid"


def test_fit_weights_keeps_the_plain_sweeps_total_time():
    edges = shape_edges(20.0, 8000.0)
    need = np.zeros(edges.size - 1)
    need[3:6] = 4.0
    w = fit_weights(need, edges)
    ln = np.log(edges[1:] / edges[:-1])
    assert np.sum(w * ln) == pytest.approx(ln.sum())
    assert np.all(w[3:6] == 4.0) and MIN_SHARE <= w[0] < 1.0


def test_quiet_room_keeps_the_plain_sweep():
    _, m = _measure(BASE, -40, 1)
    plan = plan_sweep(BASE, m, repeats=2)
    assert plan.sweep is BASE and not plan.shaped and plan.meets_target


def test_noisy_bass_gets_more_time_and_lower_uncertainty():
    _, plain = _measure(BASE, -10, 1)
    plan = plan_sweep(BASE, plain, repeats=2)
    assert plan.shaped
    seg = plan.sweep.segments()
    low = seg.f1 <= SUBSONIC_HZ
    assert np.all(seg.rate[low] <= BASE.rate * 1.0001)          # no extra dwell below 40 Hz
    bass = (seg.f0 >= 50) & (seg.f1 <= 250)
    assert seg.rate[bass].mean() > 2 * BASE.rate              # over budget: every need scaled down together
    _, shaped = _measure(plan.sweep, -10, 2)
    assert _region_u(shaped)["bass"] < 0.8 * _region_u(plain)["bass"]
    assert _region_u(shaped)["bass"] == pytest.approx(plan.region_u_db["bass"], rel=0.25)


def test_no_top_up_when_every_region_meets_its_target():
    _, m = _measure(BASE, -40, 1)
    assert plan_top_up(m, SweepSequence(BASE, 2)) is None


def test_noise_top_up_is_aimed_at_the_failing_region_and_merges_in():
    s, m = _measure(BASE, -14, 1)
    before = _region_u(m)
    assert before["bass"] > 0.5
    top = plan_top_up(m, SweepSequence(BASE, 2))
    assert top is not None and top.cause == "noise" and top.regions == ("bass",)
    assert top.sequence.sweep.shaped and top.sequence.repeats >= 2
    merged = s.add_top_up("P", _recording(top.sequence, -14, 5), 48000, top.sequence)
    after = _region_u(merged)
    assert len(s.measurements) == 1 and len(merged.parts) == 2
    assert merged.quality.sweeps == 2 + top.sequence.repeats
    assert after["bass"] < 0.8 * before["bass"]
    assert after["bass"] == pytest.approx(top.region_u_db["bass"], rel=0.25)


def test_merge_aligns_playback_levels():
    s, m = _measure(BASE, None, 1)
    seq = SweepSequence(BASE, 2)
    louder = _recording(seq, None, 2, gain_db=-5.0)
    part = MeasurementSession(SessionConfig(excitation=BASE)).add_sequence(louder, 48000, seq)
    assert level_offset_db(m, part) == pytest.approx(1.0, abs=0.05)
    merged = s.add_top_up("P", louder, 48000, seq)
    f = m.response.freqs
    sel = (f >= 40) & (f <= 5000)
    assert np.median(np.abs(merged.response.magnitude_db - m.response.magnitude_db)[sel]) < 0.05
    with pytest.raises(ValueError):
        s.add_top_up("missing", louder, 48000, seq)
