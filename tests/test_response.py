import numpy as np
import pytest

from ambience_dsp.core import FrequencyResponse, ImpulseResponse
from ambience_dsp.response import (
    DbAverage, FractionalOctave, FrequencyDependentWindow, MicCalibration, PowerAverage, Psychoacoustic,
    TimeWindow, ir_to_response, spread_db,
)


def test_dirac_is_flat(freqs):
    s = np.zeros(4800)
    s[100] = 1.0
    ir = ImpulseResponse(s, 48000, 100)
    for w in (TimeWindow(), FrequencyDependentWindow()):
        r = ir_to_response(ir, freqs, w)
        np.testing.assert_allclose(r.magnitude_db, 0, atol=0.01)
        np.testing.assert_allclose(r.phase_rad, 0, atol=0.01)


@pytest.mark.parametrize("smoother", [FractionalOctave(6), FractionalOctave(3, "db"), Psychoacoustic()])
def test_smoothing_keeps_flat_flat(freqs, smoother):
    r = FrequencyResponse(freqs, np.full(freqs.size, -3.0))
    np.testing.assert_allclose(smoother.apply(r).magnitude_db, -3.0, atol=1e-9)


def test_smoothing_reduces_narrow_peak(freqs):
    mag = np.zeros(freqs.size)
    mag[np.argmin(np.abs(freqs - 100))] = 20
    r = FrequencyResponse(freqs, mag)
    assert FractionalOctave(3).apply(r).magnitude_db.max() < 10
    # cubic mean keeps peaks higher than power mean
    assert Psychoacoustic().apply(r).magnitude_db.max() > FractionalOctave(3, "power").apply(r).magnitude_db.max()


def test_averages(freqs):
    a = FrequencyResponse(freqs, np.zeros(freqs.size))
    b = FrequencyResponse(freqs, np.full(freqs.size, -100.0))
    assert PowerAverage().combine([a, b]).magnitude_db[0] == pytest.approx(10 * np.log10(0.5), abs=1e-6)
    assert DbAverage().combine([a, b]).magnitude_db[0] == pytest.approx(-50)
    assert spread_db([a, b]).magnitude_db[0] == pytest.approx(50)
    with pytest.raises(ValueError):
        PowerAverage().combine([a, b], weights=[0, 0])


def test_calibration_subtracts(freqs):
    cal = MicCalibration("m", [20, 100, 20000], [-6, 0, 0])
    r = cal.apply(FrequencyResponse(freqs, np.zeros(freqs.size)))
    assert r.magnitude_db[0] == pytest.approx(6)
    assert r.interpolate(np.array([1000.0])).magnitude_db[0] == pytest.approx(0)
