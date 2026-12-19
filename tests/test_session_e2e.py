"""End-to-end: measure a simulated room over 'Bluetooth', build a profile, apply the
correction to playback, re-measure and verify — the full M2 flow."""
import numpy as np
import pytest
from scipy import signal

from ambience_dsp.analysis import RoomInfo
from ambience_dsp.chain import ChainConfig, DynamicsProcessingRenderer, combine, style_layer
from ambience_dsp.core import dumps, loads
from ambience_dsp.filters import LOW_SHELF, FilterSet, FilterSpec
from ambience_dsp.measurement import LogSweep
from ambience_dsp.session import MeasurementSession, RoomProfile, SessionConfig, verify
from ambience_dsp.sim import SimMode, SimulatedRoom, simulate_recording

ROOM = SimulatedRoom(modes=(SimMode(42, 2.5, 10), SimMode(63, 3.5, 12), SimMode(97, 2.0, 9), SimMode(141, 1.5, 8)))
SWEEP = LogSweep(duration_s=3, post_silence_s=1.5)
POSITIONS = range(4)


def _session(playback_filter: FilterSet | None = None) -> MeasurementSession:
    s = MeasurementSession(SessionConfig(excitation=SWEEP), room=RoomInfo(4.1, 3.4, 2.6), device={"name": "Sim PA"})
    sig = SWEEP.signal()
    if playback_filter is not None:
        sig = signal.sosfilt(playback_filter.sos(48000), sig) * 10 ** (playback_filter.preamp_db / 20)
    for p in POSITIONS:
        s.add_recording(simulate_recording(ROOM, sig, position=p, seed=p, delay_s=0.18), 48000)
    return s


@pytest.fixture(scope="module")
def profile() -> RoomProfile:
    return _session().build_profile("Drum room")


def test_profile_meets_success_criteria(profile):
    m = profile.fit_metrics
    assert m["peak_rms_after_db"] < 0.3 * m["peak_rms_before_db"]
    assert m["max_peak_after_db"] <= 3.0
    c = profile.constraints
    assert c.low_limit_hz and 25 < c.low_limit_hz < 50
    for spec in profile.correction:
        assert spec.fc >= c.low_limit_hz
        if spec.gain_db > 0:
            assert spec.gain_db <= c.max_boost_db and spec.q <= c.max_boost_q


def test_verification_sweep_confirms_improvement(profile):
    corrected = _session(profile.correction.with_filters(profile.correction.filters)).average()
    v = verify(profile, corrected)
    assert v.improved and v.peak_rms_after_db < 0.5 * v.peak_rms_before_db
    assert v.matches_prediction, v


def test_profile_json_roundtrip(profile):
    back = loads(dumps(profile))
    assert isinstance(back, RoomProfile) and back.correction == profile.correction
    assert back.room == profile.room and back.device == {"name": "Sim PA"}
    np.testing.assert_allclose(back.target_db, profile.target_db)


def test_profile_feeds_chain_and_android_render(profile):
    chain = ChainConfig((profile.layer(0.75), style_layer(FilterSet.of([FilterSpec(LOW_SHELF, 100, 3, 0.7)]))))
    cfg = DynamicsProcessingRenderer().render(combine(chain))
    assert cfg.rms_error_db < 0.5 and cfg.input_gain_db <= 0


def test_session_requires_measurements():
    with pytest.raises(ValueError):
        MeasurementSession().average()
