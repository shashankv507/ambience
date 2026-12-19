import numpy as np
import pytest

from ambience_dsp.analysis import (
    AnalysisContext, AnalysisReport, RoomInfo, Severity, analyze, band_decay,
)
from ambience_dsp.core import FrequencyResponse, ImpulseResponse, dumps, loads
from ambience_dsp.measurement import LogSweep, assess
from ambience_dsp.response import PowerAverage, ir_to_response
from ambience_dsp.sim import SimMode, SimulatedRoom, simulate_recording

ROOM = SimulatedRoom(modes=(SimMode(42, 2.5, 10), SimMode(63, 3.5, 12), SimMode(97, 2.0, 9), SimMode(141, 1.5, 8)))
TRUE_MODES = (42, 63, 97, 141)


@pytest.fixture(scope="module")
def report(freqs):
    sw = LogSweep(duration_s=3, post_silence_s=1.5)
    irs, resps, qs = [], [], []
    for p in range(4):
        rec = simulate_recording(ROOM, sw.signal(), position=p, seed=p, delay_s=0.21)
        ir = sw.extract_ir(rec)
        irs.append(ir)
        resps.append(ir_to_response(ir, freqs))
        qs.append(assess(rec, ir, 48000, sw.pre_silence_s))
    ctx = AnalysisContext(PowerAverage().combine(resps), resps, irs, qs, RoomInfo(4.1, 3.4, 2.6))
    return analyze(ctx)


def test_finds_simulated_modes(report):
    found = [f.frequency_hz for f in report.by_kind("room_mode")]
    for true in TRUE_MODES:
        assert any(abs(f / true - 1) < 0.04 for f in found), (true, found)
    assert all(0 < f.value < 30 for f in report.by_kind("room_mode"))


def test_rt60_and_delay(report):
    rt = report.metrics["rt60_s"]
    for band in (500.0, 1000.0, 2000.0):
        assert rt[band] == pytest.approx(ROOM.rt60_s, rel=0.15)
    assert report.metrics["output_delay_ms"] == pytest.approx(210, abs=1)


def test_low_cutoff_and_schroeder(report):
    assert 25 < report.metrics["low_cutoff_hz"] < 50
    assert 150 <= report.metrics["correction_upper_hz"] <= 400


def test_protected_bands_never_cover_modes(report):
    for lo, hi in report.protected_bands:
        for m in report.metrics["modes"]:
            assert not lo < m["freq"] < hi


def test_findings_sorted_and_serialisable(report):
    ranks = [f.severity.rank for f in report.findings]
    assert ranks == sorted(ranks, reverse=True)
    back = loads(dumps(report))
    assert isinstance(back, AnalysisReport) and len(back.findings) == len(report.findings)
    np.testing.assert_allclose(np.array(back.protected_bands), np.array(report.protected_bands))
    assert all(line.isascii() for line in report.summary_lines())


def test_band_decay_on_pure_exponential():
    fs = 48000
    t = np.arange(int(1.5 * fs)) / fs
    rng = np.random.default_rng(0)
    s = rng.standard_normal(t.size) * np.exp(-6.91 * t / 0.8)
    r = band_decay(ImpulseResponse(s, fs, 0), 1000.0)
    assert r.t30_s == pytest.approx(0.8, rel=0.1)


def test_room_mode_prediction():
    room = RoomInfo(5.0, 4.0, 2.5)
    first = room.modes(100)[0]
    assert first.freq == pytest.approx(343 / 10) and first.type == "axial"
    assert room.match(34.5).description == "first length mode"


def test_noisy_measurement_is_flagged(freqs):
    sw = LogSweep(duration_s=3, post_silence_s=1.5)
    rec = simulate_recording(ROOM, sw.signal(), noise_dbfs=-12)
    ir = sw.extract_ir(rec)
    r = ir_to_response(ir, freqs)
    rep = analyze(AnalysisContext(r, [r], [ir], [assess(rec, ir, 48000, sw.pre_silence_s)]))
    assert any(f.kind == "measurement_quality" and f.severity is Severity.WARNING for f in rep.findings)
