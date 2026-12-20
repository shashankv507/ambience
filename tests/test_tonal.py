"""Tone correction (ADR_006): broad, gentle EQ above the room-mode region."""
import numpy as np
import pytest

from ambience_dsp.core import DEFAULT_GRID
from ambience_dsp.core.types import FrequencyResponse
from ambience_dsp.filters import HIGH_PASS, HIGH_SHELF, LOW_PASS, PEAKING, FilterSet, FilterSpec
from ambience_dsp.fitting import FitConstraints, TonalSettings, fit_tone, metrics, tonal_constraints
from ambience_dsp.session import RoomProfile

FREQS = DEFAULT_GRID.freqs()
PHONE = FilterSet.of([FilterSpec(HIGH_PASS, 350.0, order=4), FilterSpec(PEAKING, 3000.0, 6.0, 1.5),
                      FilterSpec(LOW_PASS, 14000.0, order=2)])
MODAL = FitConstraints(f_max=300.0, low_limit_hz=380.0)


def _response(fset: FilterSet, rng_seed: int | None = None) -> FrequencyResponse:
    db = fset.response_db(FREQS) if len(fset) else np.zeros(FREQS.size)
    if rng_seed is not None:  # position-like ripple the smoothing must ignore
        db = db + np.random.default_rng(rng_seed).normal(0, 1.5, FREQS.size)
    return FrequencyResponse(FREQS, db)


@pytest.fixture(scope="module")
def phone_tone():
    return fit_tone(_response(PHONE, 1), np.zeros(FREQS.size), FilterSet(), MODAL)


def test_cuts_the_speakers_presence_peak(phone_tone):
    cuts = [f for f in phone_tone.filters.filters if f.gain_db < 0]
    assert any(2000 <= f.fc <= 4500 and f.gain_db <= -2.5 for f in cuts)
    m = phone_tone.metrics
    assert m["peak_rms_after_db"] < 0.5 * m["peak_rms_before_db"]


def test_tonal_limits_hold(phone_tone):
    s, c = TonalSettings(), phone_tone.constraints
    assert c.f_min == pytest.approx(380.0) and c.f_max == pytest.approx(s.uncalibrated_f_max)
    assert len(phone_tone.filters) <= s.max_filters
    for f in phone_tone.filters.filters:
        assert -s.max_cut_db - 1e-9 <= f.gain_db <= s.max_boost_db + 1e-9
        assert s.q_min - 1e-6 <= f.q <= s.q_max + 1e-6
        if f.gain_db > 0:
            assert f.q <= s.max_boost_q + 1e-6 and f.fc >= c.low_limit_hz
    dense = np.geomspace(20, 20000, 3000)
    curve = phone_tone.filters.response_db(dense)
    assert curve.max() <= s.max_boost_db + 1e-6
    assert curve[dense < c.low_limit_hz].max() <= 0.5  # nothing pushed into what the speaker cannot play


def test_flat_speaker_needs_no_tone_correction():
    tone = fit_tone(_response(FilterSet()), np.zeros(FREQS.size), FilterSet(), MODAL)
    assert tone is not None and len(tone.filters) == 0


def test_level_offset_alone_is_not_corrected():
    tone = fit_tone(FrequencyResponse(FREQS, np.full(FREQS.size, 7.0)), np.zeros(FREQS.size), FilterSet(), MODAL)
    assert len(tone.filters) == 0


def test_room_correction_is_accounted_for():
    """A modal cut that spills above 300 Hz is part of what the tone fit sees."""
    modal = FilterSet.of([FilterSpec(PEAKING, 280.0, -6.0, 1.0)])
    tone = fit_tone(_response(FilterSet()), np.zeros(FREQS.size), modal, FitConstraints(f_max=300.0))
    assert tone.measured.magnitude_db[np.argmin(abs(FREQS - 330))] < -2
    assert all(f.gain_db <= 2.0 for f in tone.filters.filters)


def test_no_tone_band_when_speaker_starts_high():
    assert tonal_constraints(FitConstraints(f_max=300.0, low_limit_hz=6000.0)) is None
    assert fit_tone(_response(PHONE), np.zeros(FREQS.size), FilterSet(), FitConstraints(f_max=300.0, low_limit_hz=6000.0)) is None


def test_protected_bands_and_weights_carry_over():
    modal = FitConstraints(f_max=300.0, low_limit_hz=380.0, protected_bands=((1000.0, 1200.0),))
    c = tonal_constraints(modal)
    w = metrics.evaluation_weights(FREQS, c)
    assert w[(FREQS > 1000) & (FREQS < 1200)].sum() == 0 and w[(FREQS > 2000) & (FREQS < 3000)].min() == 1


def test_profile_round_trip_with_and_without_tone(phone_tone):
    from test_session_e2e import _session  # reuse the simulated drum room
    session = _session()
    p = session.build_profile("Drum room")
    assert p.tone is not None and p.tone.constraints.f_min >= p.constraints.f_max
    back = RoomProfile.from_dict(p.to_dict())
    assert back.tone.filters.to_dict() == p.tone.filters.to_dict()
    assert back.tone_layer() is not None or len(p.tone.filters) == 0
    d = p.to_dict(); d.pop("tone")
    assert RoomProfile.from_dict(d).tone is None  # profiles from before ADR_006 still load
    assert session.build_profile("No tone", report=p.report, tone=None).tone is None


def test_tone_verification_on_a_colored_speaker():
    """Full loop: colored speaker in the drum room → profile → play through both layers → verify."""
    from test_session_e2e import _session
    from ambience_dsp.filters import HIGH_SHELF
    from ambience_dsp.session import verify, verify_tone

    coloration = FilterSet.of([FilterSpec(PEAKING, 2500.0, 5.0, 1.2), FilterSpec(HIGH_SHELF, 7000.0, -3.0, 0.7)])
    p = _session(coloration).build_profile("Colored")
    assert p.tone is not None and len(p.tone.filters) > 0
    both = FilterSet.of(list(coloration.filters) + list(p.correction.filters) + list(p.tone.filters))
    corrected = _session(both).average()
    tv = verify_tone(p, corrected)
    # ≥ 30 %: with uncertainty gating (ADR_011) small corrections inside the 4-position error bar are not made.
    assert tv.improved and tv.rms_after_db < 0.7 * tv.rms_before_db, tv
    assert tv.matches_prediction, tv
    v = verify(p, corrected, include_tone=True)
    assert v.improved and v.matches_prediction, v
    assert verify_tone(p.__class__.from_dict({**p.to_dict(), "tone": None}), corrected) is None


def test_tone_band_stops_at_5k_without_mic_calibration():
    """An uncalibrated phone mic's treble is not trusted: nothing above 5 kHz is corrected."""
    dull_top = FilterSet.of([FilterSpec(HIGH_SHELF, 7000, -4, 0.7)])
    plain = fit_tone(_response(dull_top), np.zeros(FREQS.size), FilterSet(), MODAL)
    assert plain.constraints.f_max == pytest.approx(5000.0)
    assert all(f.fc <= 5000.0 * 1.0001 for f in plain.filters.filters)
    cal = fit_tone(_response(dull_top), np.zeros(FREQS.size), FilterSet(), MODAL, calibrated=True)
    assert cal.constraints.f_max == pytest.approx(10000.0)
    assert any(f.fc > 5000.0 and f.gain_db > 0 for f in cal.filters.filters)
