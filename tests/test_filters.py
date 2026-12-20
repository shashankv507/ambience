import numpy as np
import pytest
from scipy import signal

from ambience_dsp.core import dumps, loads
from ambience_dsp.filters import (
    FILTER_TYPES, HIGH_PASS, HIGH_SHELF, LOW_SHELF, NOTCH, PEAKING, FilterSet, FilterSpec, band_layout, biquad, graphic_eq, graphic_from_response,
)

FS = 48000


def db_at(spec, f):
    return float(FilterSet.of([spec]).response_db(np.array([f]), FS)[0])


@pytest.mark.parametrize("gain", [-12.0, -3.0, 6.0])
def test_peaking_gain_exact_at_fc(gain):
    assert db_at(FilterSpec(PEAKING, 63, gain, 4), 63) == pytest.approx(gain, abs=1e-6)
    assert abs(db_at(FilterSpec(PEAKING, 63, gain, 4), 5000)) < 0.05


def test_shelves_reach_gain():
    assert db_at(FilterSpec(LOW_SHELF, 200, 6, 0.707), 20) == pytest.approx(6, abs=0.1)
    assert db_at(FilterSpec(HIGH_SHELF, 2000, -4, 0.707), 18000) == pytest.approx(-4, abs=0.15)


@pytest.mark.parametrize("order", [1, 2, 4, 6])
def test_butterworth_minus3db_at_fc(order):
    assert db_at(FilterSpec(HIGH_PASS, 80, order=order), 80) == pytest.approx(-3.01, abs=0.05)


def test_notch_is_deep():
    assert db_at(FilterSpec(NOTCH, 1000, q=5), 1000) < -100


def test_vectorised_response_matches_scipy():
    f = np.geomspace(20, 20000, 200)
    fs = FilterSet.of([FilterSpec(PEAKING, 100, -6, 3), FilterSpec(HIGH_PASS, 40, order=4)])
    sos = fs.sos(FS)
    _, h = signal.sosfreqz(sos, worN=f, fs=FS)
    np.testing.assert_allclose(fs.response(f, FS), h, rtol=1e-9, atol=1e-12)


def test_every_registered_type_designs():
    for name in FILTER_TYPES:
        t = FILTER_TYPES.get(name)
        spec = FilterSpec(name, 1000, 3.0 if t.has_gain else 0.0, 1.0)
        assert spec.sos(FS).shape[1] == 6


def test_strength_scaling():
    fs = FilterSet.of([FilterSpec(PEAKING, 60, -10, 5), FilterSpec(HIGH_PASS, 30)])
    half = fs.scaled(0.5)
    assert half.filters[0].gain_db == -5 and half.filters[1].enabled
    zero = fs.scaled(0)
    np.testing.assert_allclose(zero.response_db(np.array([30.0, 60.0])), 0, atol=1e-9)


def test_validation():
    with pytest.raises(ValueError):
        FilterSpec(HIGH_PASS, 100, gain_db=3)
    with pytest.raises(KeyError):
        FilterSpec("nope", 100)
    with pytest.raises(ValueError):
        FilterSpec(PEAKING, 30000, 1, 1).sos(FS)


def test_filterset_roundtrip():
    fs = FilterSet.of([FilterSpec(PEAKING, 60, -10, 5)], preamp_db=-2, name="x")
    assert loads(dumps(fs)) == fs


def test_graphic_eq_bands_sum_smoothly():
    g = graphic_eq([3.0] * 10)
    f = np.geomspace(60, 8000, 300)
    db = g.response_db(f, FS)
    assert db.max() - db.min() < 3.0  # constant-ish plateau, no deep ripples


def test_q_bandwidth_inverse():
    assert biquad.q_to_octave_bandwidth(biquad.octave_bandwidth_to_q(1 / 3)) == pytest.approx(1 / 3)


@pytest.mark.parametrize("n", [5, 10, 15, 31])
def test_band_layouts_are_ascending_and_sized(n):
    c = band_layout(n)
    assert len(c) == n and list(c) == sorted(c)


def test_unknown_band_layout_rejected():
    with pytest.raises(ValueError):
        band_layout(12)


@pytest.mark.parametrize("n", [5, 10, 15, 31])
def test_graphic_from_response_matches_source_at_centres(n):
    src = FilterSet.of([FilterSpec(PEAKING, 63, -9, 6), FilterSpec(HIGH_SHELF, 6000, 4, 0.7)])
    c = np.asarray(band_layout(n))
    g = graphic_from_response(src, n)
    err = graphic_eq(g, c).response_db(c, include_preamp=False) - src.response_db(c, include_preamp=False)
    assert np.abs(err).max() < 0.05


def test_graphic_from_response_round_trips_same_layout():
    g = [4, 3, 0, 0, 0, -2, 0, 1, 2, 2]
    assert graphic_from_response(graphic_eq(g), 10) == pytest.approx(g, abs=1e-6)


def test_graphic_from_response_clips_gains():
    g = graphic_from_response(FilterSet.of([FilterSpec(PEAKING, 1000, 20, 1)]), 10, max_gain_db=12)
    assert max(g) <= 12.0
