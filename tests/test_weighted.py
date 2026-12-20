"""PLAN_002 P2 (ADR_011): uncertainty-weighted averaging and uncertainty-gated fitting."""
import numpy as np
import pytest

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.core.types import FrequencyResponse
from ambience_dsp.filters import PEAKING, FilterSet, FilterSpec
from ambience_dsp.fitting import FitConstraints, PeqFitter
from ambience_dsp.response import PowerAverage
from ambience_dsp.session.combine import weighted_average

F = FrequencyGrid(20, 20000, 48).freqs()


def test_equal_uncertainty_is_the_plain_power_average():
    rng = np.random.default_rng(1)
    mags = rng.normal(0, 3, (4, F.size))
    wa = weighted_average(F, mags, np.full((4, F.size), 0.2))
    plain = PowerAverage().combine([FrequencyResponse(F, m) for m in mags]).magnitude_db
    assert np.allclose(wa.magnitude_db, plain, atol=1e-9)


def test_badly_measured_position_is_down_weighted_only_where_it_is_bad():
    mags = np.zeros((3, F.size))
    mags[2] += 6.0                              # one position reads 6 dB high everywhere
    u = np.full((3, F.size), 0.1)
    bad = (F > 1000) & (F < 4000)
    u[2, bad] = 10.0                            # …but is only untrustworthy in 1–4 kHz
    wa = weighted_average(F, mags, u, smoothed_db=mags)
    assert np.all(wa.weights[2, bad] < 0.05)
    assert np.allclose(wa.weights[:, F < 500], 1 / 3, atol=0.02)  # genuine spread elsewhere: equal weights


def test_average_uncertainty_reflects_position_agreement():
    rng = np.random.default_rng(2)
    agree = rng.normal(0, 0.2, (4, F.size))
    disagree = rng.normal(0, 3.0, (4, F.size))
    u = np.full((4, F.size), 0.05)
    ua = weighted_average(F, agree, u).uncertainty_db
    ud = weighted_average(F, disagree, u).uncertainty_db
    assert np.median(ud) == pytest.approx(3.0 / 2, rel=0.3)   # ≈ τ/√P
    assert np.median(ua) < 0.2
    one = weighted_average(F, agree[:1], u[:1])
    assert np.allclose(one.uncertainty_db, 0.05) and np.allclose(one.magnitude_db, agree[0])


def _measured(*specs):
    return FrequencyResponse(F, FilterSet.of(list(specs)).response_db(F, 48000))


def test_fitter_skips_features_inside_the_uncertainty():
    m = _measured(FilterSpec(PEAKING, 100, 7.0, 6.0), FilterSpec(PEAKING, 160, 2.0, 5.0))
    c = FitConstraints(f_min=30, f_max=300)
    plain = PeqFitter().fit(m, np.zeros(F.size), c)
    assert any(abs(f.fc - 160) < 20 for f in plain.filters.filters)
    u = np.where((F > 130) & (F < 200), 1.5, 0.1)  # the small 160 Hz bump is within 2σ
    gated = PeqFitter().fit(m, np.zeros(F.size), c, u)
    assert not any(abs(f.fc - 160) < 30 for f in gated.filters.filters)
    assert any(abs(f.fc - 100) < 5 and f.gain_db < -5 for f in gated.filters.filters)  # the real mode is kept


def test_fitter_without_uncertainty_is_unchanged():
    m = _measured(FilterSpec(PEAKING, 80, 6.0, 5.0), FilterSpec(PEAKING, 140, 4.0, 4.0))
    c = FitConstraints(f_min=30, f_max=300)
    a = PeqFitter().fit(m, np.zeros(F.size), c)
    b = PeqFitter().fit(m, np.zeros(F.size), c, np.zeros(F.size))
    assert a.filters.to_dict() == b.filters.to_dict()


def test_region_verification_verdicts(room):
    from ambience_dsp.filters import FilterSet
    from test_session_e2e import _session
    from ambience_dsp.session import verify_regions
    from ambience_dsp.filters import PEAKING, FilterSpec
    s = _session(FilterSet.of([FilterSpec(PEAKING, 1000.0, 0.0, 1.0)]))  # flat speaker
    p = s.build_profile("Room", tone=None)
    corrected = _session(FilterSet.of(list(p.correction.filters))).average()
    rv = {r.name: r for r in verify_regions(p, corrected)}
    assert rv["bass"].verdict == "improved" and rv["bass"].improvement_db > 1.0
    same = {r.name: r for r in verify_regions(p, s.average())}  # nothing applied: no reliable change claimed
    assert all(r.verdict != "improved" for r in same.values())
    noisy = {r.name: r for r in verify_regions(p, corrected, np.full(corrected.freqs.size, 5.0))}
    assert noisy["bass"].verdict == "unchanged"  # same change, but too uncertain to claim


def test_uncertain_region_raises_a_specific_issue(room):
    from ambience_dsp.measurement import LogSweep
    from ambience_dsp.session import MeasurementSession, SessionConfig
    from ambience_dsp.sim import simulate_recording
    sw = LogSweep(duration_s=3.0, pre_silence_s=1.0, post_silence_s=1.0)
    quiet = MeasurementSession(SessionConfig(excitation=sw)).add_recording(simulate_recording(room, sw.signal(), noise_dbfs=-85), 48000)
    noisy = MeasurementSession(SessionConfig(excitation=sw)).add_recording(simulate_recording(room, sw.signal(), noise_dbfs=-12), 48000)
    assert not any("uncertain" in i for i in quiet.quality.issues)
    assert any("uncertain" in i and "above the room noise" in i for i in noisy.quality.issues), noisy.quality.issues


def test_region_verification_against_the_same_position(room):
    """Verifying at one position against the room average would credit position differences to the correction."""
    from ambience_dsp.filters import PEAKING, FilterSet, FilterSpec
    from test_session_e2e import _session
    from ambience_dsp.session import verify_regions
    s = _session(FilterSet.of([FilterSpec(PEAKING, 1000.0, 0.0, 1.0)]))
    p = s.build_profile("Room", tone=None)
    pos1 = s.measurements[0]
    same = {r.name: r for r in verify_regions(p, pos1.response, pos1.regional_uncertainty_db(),
                                              before=pos1.response, before_uncertainty_db=pos1.regional_uncertainty_db())}
    assert all(abs(r.improvement_db) < 1e-9 and r.verdict == "unchanged" for r in same.values())
