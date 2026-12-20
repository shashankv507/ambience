import numpy as np
import pytest

from ambience_dsp.chain import LimiterConfig
from ambience_dsp.core import FrequencyGrid
from ambience_dsp.core.types import FrequencyResponse
from ambience_dsp.session import engine_check, engine_test_config

LIM = LimiterConfig(-1.0, 1.0, 60.0)
F = FrequencyGrid(20, 20000, 96).freqs()


def _room(seed=0):
    rng = np.random.default_rng(seed)
    return FrequencyResponse(F, np.convolve(rng.normal(0, 3, F.size), np.ones(9) / 9, "same"))


def _processed(room, engine_db, offset=-0.7, noise=0.15, seed=1):
    rng = np.random.default_rng(seed)
    return FrequencyResponse(F, room.magnitude_db + engine_db + offset + rng.normal(0, noise, F.size))


def test_test_config_has_engine_layout_and_pattern():
    cfg = engine_test_config(LIM)
    assert len(cfg.cutoffs_hz) == 128 and cfg.cutoffs_hz[-1] == 24000.0
    g = np.asarray(cfg.gains_db)
    assert g.min() == -9.0 and (g == -6.0).sum() >= 12 and cfg.input_gain_db == 0.0


@pytest.mark.parametrize("truth", ["step", "linear"])
def test_identifies_how_the_engine_applies_bands(truth):
    cfg = engine_test_config(LIM)
    room = _room()
    r = engine_check(room, _processed(room, cfg.reconstruct_db(F, truth)), cfg)
    assert r.verdict == truth
    assert r.rms_db[truth] < 0.3
    other = "linear" if truth == "step" else "step"
    assert r.rms_db[other] - r.rms_db[truth] > 0.5
    assert r.offset_db[truth] == pytest.approx(-0.7, abs=0.1)


def test_engine_that_ignores_the_config_is_a_mismatch():
    cfg = engine_test_config(LIM)
    room = _room()
    assert engine_check(room, _processed(room, np.zeros(F.size)), cfg).verdict == "mismatch"


def test_linear_reconstruction_passes_through_band_centres():
    from ambience_dsp.chain.render import band_centres
    cfg = engine_test_config(LIM)
    c = band_centres(np.asarray(cfg.cutoffs_hz))
    assert np.allclose(cfg.reconstruct_db(c[:-1], "linear"), np.asarray(cfg.gains_db)[:-1])
