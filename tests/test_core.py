import numpy as np
import pytest

from ambience_dsp.core import (
    FrequencyGrid, FrequencyResponse, ImpulseResponse, Registry, dumps, is_log_uniform, loads,
)


def test_grid_is_log_uniform_and_inclusive():
    f = FrequencyGrid(20, 20000, 48).freqs()
    assert f[0] == pytest.approx(20) and f[-1] == pytest.approx(20000)
    assert is_log_uniform(f)
    assert len(f) == round(np.log2(1000) * 48) + 1


def test_grid_validation():
    with pytest.raises(ValueError):
        FrequencyGrid(100, 50)


def test_response_validation_and_interp():
    with pytest.raises(ValueError):
        FrequencyResponse([1, 1], [0, 0])
    r = FrequencyResponse([10, 100, 1000], [0, 10, 20])
    assert r.interpolate(np.array([np.sqrt(10 * 100)])).magnitude_db[0] == pytest.approx(5)
    assert r.band_level(50, 2000, "mean") == pytest.approx(15)


def test_json_roundtrip():
    r = FrequencyResponse([10, 100], [1.5, -2.0], meta={"src": "x"})
    back = loads(dumps(r))
    np.testing.assert_allclose(back.magnitude_db, r.magnitude_db)
    assert back.meta == {"src": "x"}
    ir = ImpulseResponse(np.arange(5.0), 48000, 2, 0.25)
    back = loads(dumps(ir))
    assert back.peak_index == 2 and back.delay_s == 0.25


def test_rejects_future_schema():
    import json
    doc = json.loads(dumps(FrequencyResponse([10, 100], [0, 0])))
    doc["schema_version"] = 999
    with pytest.raises(ValueError):
        loads(json.dumps(doc))


def test_registry():
    reg = Registry("thing")
    reg.register("a", 1)
    with pytest.raises(KeyError):
        reg.register("a", 2)
    with pytest.raises(KeyError, match="known: a"):
        reg.get("b")
