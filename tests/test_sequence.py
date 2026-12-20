import numpy as np
import pytest

from ambience_dsp.core.types import ImpulseResponse
from ambience_dsp.measurement import LogSweep, QualityReport, SweepSequence, coherent_average
from ambience_dsp.response import FractionalOctave, ir_to_response
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.sim import simulate_recording

SW = LogSweep(duration_s=3.0, pre_silence_s=1.0, post_silence_s=1.0)


def _play(seq):
    """Playback plus the 1 s tail the app records after it."""
    return np.r_[seq.signal(), np.zeros(48000)]


def _session():
    return MeasurementSession(SessionConfig(excitation=SW))


def _truth(room, freqs):
    clean = simulate_recording(room, SW.signal(), noise_dbfs=-140)
    return FractionalOctave(12).apply(ir_to_response(SW.extract_ir(clean), freqs)).magnitude_db


def _err(m, truth, freqs, lo=30, hi=8000):
    got = FractionalOctave(12).apply(m.response).magnitude_db
    sel = (freqs >= lo) & (freqs <= hi)
    d = got[sel] - truth[sel]
    return float(np.sqrt(np.mean((d - np.median(d)) ** 2)))


def _bass_offset(m, truth, freqs):
    """Bass level relative to the midrange, measured minus truth (dB)."""
    d = FractionalOctave(12).apply(m.response).magnitude_db - truth
    return float(np.mean(d[(freqs >= 30) & (freqs <= 100)]) - np.median(d[(freqs >= 300) & (freqs <= 3000)]))


def test_signal_and_segments_line_up():
    seq = SweepSequence(SW, repeats=3)
    slot = SW.signal().size
    assert seq.signal().size == seq.warmup.signal().size + 3 * slot
    segs = seq.segments(np.zeros(seq.signal().size + 48000))
    assert len(segs) == 3 and all(s.size == slot + 48000 for s in segs)
    assert SweepSequence.from_dict(seq.to_dict()) == seq


def test_averaging_lowers_noise(room):
    noisy = dict(noise_dbfs=-55, delay_s=0.3, seed=4)
    one = _session().add_sequence(simulate_recording(room, _play(SweepSequence(SW, 1)), **noisy), 48000, SweepSequence(SW, 1))
    four = _session().add_sequence(simulate_recording(room, _play(SweepSequence(SW, 4)), **noisy), 48000, SweepSequence(SW, 4))
    assert four.quality.sweeps == 4 and four.ir.meta.get("averaged") == 4
    assert four.quality.ir_snr_db > one.quality.ir_snr_db + 4  # ≈ +6 dB for 4 sweeps
    assert four.quality.band_snr_db[125.0] == pytest.approx(one.quality.band_snr_db[125.0] + 6.0, abs=2.0)


def test_warmup_absorbs_a_bluetooth_fade_in(room, freqs):
    """The sink ramps up over the first 3 s of playback (as seen on the device: the first sweep's bass
    came out 6–10 dB low); only the warm-up sweep should feel it."""
    def faded(seq):
        rec = simulate_recording(room, _play(seq), noise_dbfs=-100, delay_s=0.5)
        n = int(3.0 * 48000)
        rec[:n] *= np.linspace(0.05, 1.0, n)
        return rec
    truth = _truth(room, freqs)
    with_warm = SweepSequence(SW, 2)
    without = SweepSequence(SW, 2, warmup_s=0)
    good = _session().add_sequence(faded(with_warm), 48000, with_warm)
    bad = _session().add_sequence(faded(without), 48000, without)
    assert _err(good, truth, freqs) < 0.3
    assert abs(_bass_offset(good, truth, freqs)) < 0.3
    assert _bass_offset(bad, truth, freqs) < -1.0


def test_misaligned_sweeps_fall_back_to_power_average():
    a = ImpulseResponse(np.r_[np.zeros(10), 1.0, np.zeros(100)], 48000, 10, 0.1, {"source_peak_index": 1000})
    b = ImpulseResponse(np.r_[np.zeros(10), 1.0, np.zeros(100)], 48000, 10, 0.2, {"source_peak_index": 1005})
    assert coherent_average([a, b]) is None
    c = ImpulseResponse(np.r_[np.zeros(10), 0.5, np.zeros(90)], 48000, 10, 0.1, {"source_peak_index": 1000})
    avg = coherent_average([a, c])
    assert avg.samples.size == 101 and avg.samples[10] == pytest.approx(0.75)


def test_disagreeing_sweeps_are_flagged(room):
    seq = SweepSequence(SW, 2)
    rec = simulate_recording(room, _play(seq), noise_dbfs=-100)
    slot = seq.warmup.signal().size + SW.signal().size  # second measured slot: someone steps in front of the mic
    mid = slot + int((SW.pre_silence_s + SW.duration_s / 2) * 48000)  # halfway through the sweep (~630 Hz up)
    rec[mid:slot + SW.signal().size] *= 0.25
    m = _session().add_sequence(rec, 48000, seq)
    assert m.quality.repeat_rms_db > 1.5
    assert any("disagree" in i for i in m.quality.issues)


def test_quality_report_round_trip_keeps_repeat_fields():
    q = QualityReport(-6.0, 0.0, 60.0, {125.0: 40.0}, 0.2, (), sweeps=3, repeat_rms_db=0.4)
    assert QualityReport.from_dict(q.to_dict()) == q


def test_long_bluetooth_delay_keeps_warmup_out_of_the_first_slot(room, freqs):
    seq = SweepSequence(SW, 2)
    m = _session().add_sequence(simulate_recording(room, _play(seq), noise_dbfs=-100, delay_s=0.85), 48000, seq)
    assert m.quality.repeat_rms_db < 0.2
    assert _err(m, _truth(room, freqs), freqs) < 0.3
