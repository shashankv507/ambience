import numpy as np
import pytest

from ambience_dsp.core import FrequencyResponse
from ambience_dsp.filters import PEAKING, FilterSet, FilterSpec
from ambience_dsp.fitting import FitConstraints, PeqFitter
from ambience_dsp.measurement import LogSweep
from ambience_dsp.response import PowerAverage, RoomEqSmoothing, ir_to_response
from ambience_dsp.sim import SimMode, SimulatedRoom, simulate_recording
from ambience_dsp.targets import FlatTarget, HouseCurve, PointsTarget, RolloffTarget, align, target_from_dict

BOOMY = SimulatedRoom(modes=(SimMode(42, 2.5, 10), SimMode(63, 3.5, 12), SimMode(97, 2.0, 9), SimMode(141, 1.5, 8)))


def test_house_curve_shape(freqs):
    t = HouseCurve().evaluate(freqs)
    assert t[0] == pytest.approx(4, abs=0.3)
    assert t[np.argmin(abs(freqs - 1000))] == pytest.approx(0, abs=0.2)
    assert t[-1] == pytest.approx(-0.5 * np.log2(20), abs=0.1)


def test_rolloff_and_points(freqs):
    t = RolloffTarget(FlatTarget(), 45, 4).evaluate(freqs)
    assert t[np.argmin(abs(freqs - 45))] == pytest.approx(-3, abs=0.1)
    p = PointsTarget(((1000, 0), (20, 6)))
    assert p.evaluate(np.array([20.0]))[0] == 6


def test_target_dict_roundtrip(freqs):
    t = RolloffTarget(HouseCurve(bass_gain_db=6), 40)
    np.testing.assert_allclose(target_from_dict(t.to_dict()).evaluate(freqs), t.evaluate(freqs))
    np.testing.assert_allclose(target_from_dict(FlatTarget().to_dict()).evaluate(freqs), 0)


def test_align_uses_reference_band(freqs):
    m = FrequencyResponse(freqs, np.full(freqs.size, -7.0))
    assert align(np.zeros(freqs.size), m)[0] == pytest.approx(-7)


def test_fitter_inverts_known_peak(freqs):
    true = FilterSet.of([FilterSpec(PEAKING, 63, 8, 6)])
    m = FrequencyResponse(freqs, true.response_db(freqs))
    res = PeqFitter().fit(m, np.zeros(freqs.size), FitConstraints())
    assert res.metrics["max_peak_after_db"] < 0.5
    main = min(res.filters, key=lambda s: s.gain_db)
    assert main.fc == pytest.approx(63, rel=0.03) and main.gain_db == pytest.approx(-8, abs=1)


def test_fitter_never_fills_narrow_null(freqs):
    null = FilterSet.of([FilterSpec(PEAKING, 80, -20, 8)])
    m = FrequencyResponse(freqs, null.response_db(freqs))
    res = PeqFitter().fit(m, np.zeros(freqs.size), FitConstraints())
    assert all(s.q <= 2.0 for s in res.filters if s.gain_db > 0)
    assert res.correction_db.max() <= 3.0 + 1e-6


@pytest.fixture(scope="module")
def boomy_average(freqs):
    sw = LogSweep(duration_s=3, post_silence_s=1.5)
    resps = [ir_to_response(sw.extract_ir(simulate_recording(BOOMY, sw.signal(), position=p, seed=p)), freqs)
             for p in range(5)]
    return RoomEqSmoothing().apply(PowerAverage().combine(resps))


@pytest.mark.parametrize("target", [FlatTarget(), HouseCurve()])
def test_fitter_on_simulated_room_meets_success_criteria(freqs, boomy_average, target):
    tgt = align(RolloffTarget(target, 45).evaluate(freqs), boomy_average)
    c = FitConstraints(low_limit_hz=40)
    res = PeqFitter().fit(boomy_average, tgt, c)
    m = res.metrics
    assert m["peak_rms_after_db"] < 0.3 * m["peak_rms_before_db"]
    assert m["max_peak_after_db"] <= 3.0
    assert res.correction_db.max() <= c.max_boost_db + 0.05
    assert len(res.filters) <= c.max_filters
    for s in res.filters:
        assert s.fc >= 40
        if s.gain_db > 0:
            assert s.q <= c.max_boost_q + 1e-6


def test_protected_band_is_ignored(freqs):
    true = FilterSet.of([FilterSpec(PEAKING, 63, 8, 6)])
    m = FrequencyResponse(freqs, true.response_db(freqs))
    res = PeqFitter().fit(m, np.zeros(freqs.size), FitConstraints(protected_bands=((50, 80),)))
    assert len(res.filters) == 0 or all(abs(s.gain_db) < 3 for s in res.filters)


def test_constraints_validation_and_roundtrip():
    with pytest.raises(ValueError):
        FitConstraints(f_min=300, f_max=100)
    c = FitConstraints(protected_bands=((50, 60),), low_limit_hz=35)
    assert FitConstraints.from_dict(c.to_dict()) == c
