import numpy as np
import pytest

from ambience_dsp.core import ImpulseResponse
from ambience_dsp.measurement import LogSweep, assess, condition, excitation_from_dict, repeatability_rms_db
from ambience_dsp.response import TimeWindow, ir_to_response
from ambience_dsp.sim import simulate_recording

BAND = (25, 15000)


def _band_err(a, b, freqs, lo=BAND[0], hi=BAND[1]):
    sel = (freqs >= lo) & (freqs <= hi)
    return np.abs(a[sel] - b[sel])


def test_sweep_spans_and_level(sweep):
    s = sweep.signal()
    assert s.size == int((0.5 + 3.0 + 1.5) * 48000)
    assert np.max(np.abs(s)) == pytest.approx(10 ** (-6 / 20), rel=1e-3)


@pytest.mark.parametrize("delay", [0.0, 0.25])
def test_recovers_room_response_and_bluetooth_delay(sweep, room, freqs, delay):
    rec = simulate_recording(room, sweep.signal(), delay_s=delay, gain_db=0, noise_dbfs=-100)
    ir = sweep.extract_ir(rec, ir_length_s=1.0)
    assert ir.delay_s == pytest.approx(delay, abs=1 / 48000 * 3)
    win = TimeWindow(right_s=0.5)
    measured = ir_to_response(ir, freqs, win).magnitude_db
    truth = ir_to_response(ImpulseResponse(room.impulse_response(), 48000, 0), freqs, TimeWindow(0, 0.5)).magnitude_db
    assert np.median(_band_err(measured, truth, freqs)) < 0.2
    assert np.percentile(_band_err(measured, truth, freqs, 30, 15000), 95) < 1.0


def test_distortion_is_gated_out(sweep, room, freqs):
    clean = sweep.extract_ir(simulate_recording(room, sweep.signal(), noise_dbfs=-100))
    dirty = sweep.extract_ir(simulate_recording(room, sweep.signal(), noise_dbfs=-100, distortion=3.0))
    a = ir_to_response(clean, freqs).magnitude_db
    b = ir_to_response(dirty, freqs).magnitude_db
    d = (a - b) - np.median(a - b)  # tanh compresses overall level slightly
    assert np.median(np.abs(d[(freqs > 30) & (freqs < 5000)])) < 0.5


def test_quality_flags_noise_and_clipping(sweep, room):
    rec = simulate_recording(room, sweep.signal(), noise_dbfs=-12, delay_s=0.1)
    ir = sweep.extract_ir(rec)
    q = assess(rec, ir, 48000, sweep.pre_silence_s)
    assert not q.ok and any("noise" in i.lower() for i in q.issues)
    clipped = np.clip(simulate_recording(room, sweep.signal(), gain_db=12), -1, 1)
    q2 = assess(clipped, sweep.extract_ir(clipped), 48000, sweep.pre_silence_s)
    assert any("clipped" in i for i in q2.issues)
    good = simulate_recording(room, sweep.signal(), noise_dbfs=-95)
    assert assess(good, sweep.extract_ir(good), 48000, sweep.pre_silence_s).ok


def test_repeatability(sweep, room, freqs):
    r1 = ir_to_response(sweep.extract_ir(simulate_recording(room, sweep.signal(), seed=1, noise_dbfs=-90)), freqs)
    r2 = ir_to_response(sweep.extract_ir(simulate_recording(room, sweep.signal(), seed=2, noise_dbfs=-90)), freqs)
    assert repeatability_rms_db(r1, r2, 20, 300) < 0.5


def test_conditioning_resamples_int_pcm():
    x = (np.sin(np.arange(44100) / 10) * 20000).astype(np.int16)
    y = condition(np.stack([x, x], 1), 44100, 48000)
    assert y.size == 48000 and np.max(np.abs(y)) < 1


def test_excitation_roundtrip(sweep):
    assert excitation_from_dict(sweep.to_dict()) == sweep


def test_invalid_sweep():
    with pytest.raises(ValueError):
        LogSweep(f_end=30000, fs=48000)


def test_swept_band_snr_matches_analytic_value():
    """Sweep + white noise: in-band SNR while the sweep is in the octave is known in closed form."""
    sw = LogSweep(duration_s=5.0, pre_silence_s=1.0, post_silence_s=1.0)
    rng = np.random.default_rng(3)
    sigma = 10 ** (-60 / 20)
    rec = sw.signal() + rng.normal(0, sigma, sw.signal().size)
    ir = sw.extract_ir(rec)
    swept = assess(rec, ir, 48000, sw.pre_silence_s, sweep=sw).band_snr_db
    legacy = assess(rec, ir, 48000, sw.pre_silence_s).band_snr_db
    amp = 10 ** (sw.level_dbfs / 20)
    for fc in (125.0, 1000.0, 4000.0):
        lo, hi = fc / np.sqrt(2), fc * np.sqrt(2)
        t_oct = sw.rate * np.log(2)
        sig = amp**2 / 2 * t_oct / (t_oct + 0.1)  # sine power, diluted only by the decay tail
        noise = sigma**2 * (hi - lo) / 24000
        expected = 10 * np.log10(sig / noise)
        assert swept[fc] == pytest.approx(expected, abs=1.0)
        assert swept[fc] - legacy[fc] > 6  # the old 4 s average understated every band
