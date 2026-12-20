import numpy as np
import pytest
from scipy import signal

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.core.types import ImpulseResponse
from ambience_dsp.measurement import LogSweep
from ambience_dsp.measurement.noise import noise_profile
from ambience_dsp.measurement.uncertainty import (
    noise_floor_db, region_quality, uncertainty_db, window_energy,
)
from ambience_dsp.response import FractionalOctave, FrequencyDependentWindow, TimeWindow, ir_to_response
from ambience_dsp.core.types import FrequencyResponse
from ambience_dsp.sim import simulate_recording

FS = 48000
SW = LogSweep(duration_s=3.0, pre_silence_s=1.0, post_silence_s=1.0)
F = FrequencyGrid(20, 20000, 48).freqs()


def _coloured(n, seed, level_dbfs=-60.0):
    """Noise falling ~6 dB/octave above 100 Hz (room-like: rumble-heavy)."""
    rng = np.random.default_rng(seed)
    b, a = signal.butter(1, 100 / (FS / 2))
    x = signal.lfilter(b, a, rng.normal(size=n)) + 0.05 * rng.normal(size=n)
    return x / np.std(x) * 10 ** (level_dbfs / 20)


def _smooth(db, frac=3):
    return FractionalOctave(frac).apply(FrequencyResponse(F, db)).magnitude_db


@pytest.mark.parametrize("window", [TimeWindow(), FrequencyDependentWindow()])
def test_analytic_noise_floor_matches_monte_carlo(room, window):
    clean = simulate_recording(room, SW.signal(), noise_dbfs=-200)
    ir = SW.extract_ir(clean)
    start = ir.meta["source_peak_index"] - ir.peak_index
    prof = noise_profile(_coloured(5 * FS, seed=99), FS, F)
    floor = noise_floor_db(prof, SW, clean.size, window_energy(window, ir, F), F)
    powers = []
    for seed in range(6):
        h = SW.deconvolve(_coloured(clean.size, seed))[:clean.size]
        nir = ImpulseResponse(h[start:start + ir.samples.size], FS, ir.peak_index)
        powers.append(10 ** (ir_to_response(nir, F, window).magnitude_db / 10))
    mc = 10 * np.log10(np.mean(powers, axis=0))
    sel = (F > 30) & (F < 15000)
    d = _smooth(mc)[sel] - _smooth(floor)[sel]
    assert abs(np.median(d)) < 0.7
    assert np.max(np.abs(d)) < 2.5


def test_predicted_uncertainty_matches_observed_spread(room):
    clean = simulate_recording(room, SW.signal(), noise_dbfs=-200)
    noise_level = -50.0  # deliberately noisy (and broadband) so the spread is measurable in every region
    ir0 = SW.extract_ir(clean)
    energy = window_energy(TimeWindow(), ir0, F)
    white = lambda n, seed: np.random.default_rng(seed).normal(size=n) * 10 ** (noise_level / 20)
    prof = noise_profile(white(5 * FS, 50), FS, F)
    floor = noise_floor_db(prof, SW, clean.size, energy, F)
    base = ir_to_response(ir0, F).magnitude_db
    runs = []
    for seed in range(12):
        rec = clean + white(clean.size, seed)
        runs.append(_smooth(ir_to_response(SW.extract_ir(rec), F).magnitude_db, 6))
    observed = np.std(runs, axis=0, ddof=1)
    predicted = uncertainty_db(F, base, floor, energy.t_eff_s, 6)
    for lo, hi in ((25, 250), (250, 1000), (1000, 5000), (5000, 15000)):
        sel = (F >= lo) & (F < hi)
        o, p = np.sqrt(np.mean(observed[sel] ** 2)), np.sqrt(np.mean(predicted[sel] ** 2))
        assert 0.5 < p / o < 2.0, (lo, hi, o, p)


def test_noise_profile_levels_and_stationarity():
    steady = _coloured(4 * FS, 1)
    p = noise_profile(steady, FS, F)
    bands = np.array(p.bands_hz)
    # Steady noise: no excess from 100 Hz up; below, 4 s holds few independent values, so allow up to the
    # 3 dB "bursty" threshold.
    assert np.all(p.stationarity_db[bands >= 100] < 1.5) and np.all(p.stationarity_db < 3.0)
    bursty = steady.copy()
    bursty[FS:FS + FS // 4] += 0.05 * np.random.default_rng(2).normal(size=FS // 4)  # a 0.25 s burst
    assert np.max(bursty_stat := noise_profile(bursty, FS, F).stationarity_db) > 3.0
    assert p.psd_db[np.searchsorted(F, 50)] > p.psd_db[np.searchsorted(F, 5000)] + 20  # rumble-heavy shape kept
    assert noise_profile(steady, FS, F).to_dict() == type(p).from_dict(p.to_dict()).to_dict()


def test_region_quality_reports_each_region(room):
    clean = simulate_recording(room, SW.signal(), noise_dbfs=-200)
    ir = SW.extract_ir(clean)
    e = window_energy(TimeWindow(), ir, F)
    prof = noise_profile(_coloured(3 * FS, 3, -70), FS, F)
    floor = noise_floor_db(prof, SW, clean.size, e, F)
    rq = region_quality(F, ir_to_response(ir, F).magnitude_db, floor, e.t_eff_s)
    assert [r.name for r in rq] == ["bass", "low_mid", "mid", "treble"]
    assert all(r.snr_db > 20 and r.uncertainty_db < 0.5 and r.repeat_db is None for r in rq)
    assert type(rq[0]).from_dict(rq[0].to_dict()) == rq[0]


def test_session_attaches_region_quality_and_uncertainty(room):
    from ambience_dsp.measurement import SweepSequence
    from ambience_dsp.session import MeasurementSession, SessionConfig
    quiet = MeasurementSession(SessionConfig(excitation=SW)).add_recording(
        simulate_recording(room, SW.signal(), noise_dbfs=-80, seed=1), FS)
    loud = MeasurementSession(SessionConfig(excitation=SW)).add_recording(
        simulate_recording(room, SW.signal(), noise_dbfs=-50, seed=1), FS)
    assert [r.name for r in quiet.quality.regions] == ["bass", "low_mid", "mid", "treble"]
    for q, l in zip(quiet.quality.regions, loud.quality.regions):
        assert l.snr_db == pytest.approx(q.snr_db - 30, abs=3)          # 30 dB more noise, seen in every region
        assert l.uncertainty_db > 10 * q.uncertainty_db
    u = loud.uncertainty_db(6)
    assert u.shape == loud.response.freqs.shape and np.all(u > 0)
    seq = SweepSequence(SW, 4)
    rec = simulate_recording(room, np.r_[seq.signal(), np.zeros(FS)], noise_dbfs=-50, seed=1)
    four = MeasurementSession(SessionConfig(excitation=SW)).add_sequence(rec, FS, seq)
    assert four.n_avg == 4 and four.sweeps_db.shape[0] == 4
    for one_r, four_r in zip(loud.quality.regions, four.quality.regions):
        assert four_r.uncertainty_db == pytest.approx(one_r.uncertainty_db / 2, rel=0.35)  # ≈ 1/√4
        assert four_r.repeat_db is not None


def test_residual_ignores_clock_drift_and_catches_in_sweep_noise(room):
    clean = simulate_recording(room, np.r_[SW.signal(), np.zeros(FS)], noise_dbfs=-140, delay_s=0.6)
    k = 1.0015  # 0.15 % clock mismatch, as measured on the TD-17 link
    sig = np.interp(np.arange(int(SW.signal().size * k)) / k, np.arange(SW.signal().size), SW.signal())
    drifted = simulate_recording(room, np.r_[sig, np.zeros(FS)], noise_dbfs=-140, delay_s=0.6)
    burst = clean.copy()
    a = int((SW.pre_silence_s + 0.6 + 1.0) * FS)
    burst[a:a + FS // 2] += 0.01 * np.random.default_rng(0).normal(size=FS // 2)  # noise burst mid-sweep
    level = lambda x: 10 * np.log10(np.mean(SW.residual(x, SW.extract_ir(x)) ** 2))
    assert level(clean) < -90 and level(drifted) < -60
    assert level(burst) > -50  # silence before the sweep would have missed it
