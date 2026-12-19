import numpy as np
import pytest

from ambience_dsp.chain import (
    BiquadCascadeRenderer, ChainConfig, CurveLayer, DynamicsProcessingRenderer, SafetyConfig, combine,
    correction_layer, protection_layer, soft_cap, style_layer,
)
from ambience_dsp.core import dumps, loads
from ambience_dsp.filters import LOW_SHELF, PEAKING, FilterSet, FilterSpec, graphic_eq

CORR = FilterSet.of([FilterSpec(PEAKING, 63, -9, 10), FilterSpec(PEAKING, 97, -6, 8), FilterSpec(PEAKING, 120, 2.5, 1.5)])
BASS = FilterSet.of([FilterSpec(LOW_SHELF, 100, 6, 0.7)])


def _at(curve, hz):
    return float(np.interp(np.log(hz), np.log(curve.freqs), curve.total_db))


def test_strength_zero_is_style_only(freqs):
    style = style_layer(BASS)
    a = combine(ChainConfig((correction_layer(CORR, 0.0), style)), freqs)
    b = combine(ChainConfig((style,)), freqs)
    np.testing.assert_allclose(a.total_db, b.total_db)


def test_strength_scales_correction_in_db(freqs):
    full = combine(ChainConfig((correction_layer(CORR, 1.0),)), freqs)
    half = combine(ChainConfig((correction_layer(CORR, 0.5),)), freqs)
    assert _at(half, 63) == pytest.approx(_at(full, 63) / 2, abs=0.3)


def test_boost_cap_and_headroom(freqs):
    loud = FilterSet.of([FilterSpec(LOW_SHELF, 150, 12, 0.7)])
    c = combine(ChainConfig((style_layer(loud), correction_layer(FilterSet.of([FilterSpec(PEAKING, 60, 3, 1)])))), freqs)
    assert c.total_db.max() < 6.0
    assert c.warnings and "limited" in c.warnings[0]
    assert c.final_db.max() <= -0.5 + 1e-9  # margin below 0 dB
    assert c.preamp_db == pytest.approx(-(c.total_db.max() + 0.5))


def test_no_headroom_needed_for_cuts(freqs):
    c = combine(ChainConfig((correction_layer(CORR.with_filters(CORR.filters[:2])),)), freqs)
    assert c.preamp_db == 0.0


def test_soft_cap_properties():
    x = np.linspace(-20, 20, 401)
    y = soft_cap(x, 6, 0.5)
    assert np.all(y < 6) and np.all(y <= x + 1e-12)
    assert np.allclose(y[x < 2], x[x < 2], atol=1e-3)


def test_protection_highpass(freqs):
    c = combine(ChainConfig((protection_layer(40, 4),)), freqs)
    assert _at(c, 20) < -20 and abs(_at(c, 200)) < 0.1


@pytest.mark.parametrize("n_bands", [64, 128])
def test_dynamics_processing_render_accuracy(freqs, n_bands):
    chain = ChainConfig((protection_layer(35), correction_layer(CORR, 0.8), style_layer(graphic_eq([2, 1, 0, -1, 0, 0, 1, 2, 3, 2]))))
    c = combine(chain, freqs)
    cfg = DynamicsProcessingRenderer(n_bands=n_bands).render(c)
    assert len(cfg.cutoffs_hz) == n_bands and list(cfg.cutoffs_hz) == sorted(cfg.cutoffs_hz)
    assert cfg.cutoffs_hz[-1] == 24000
    assert cfg.rms_error_db < (0.5 if n_bands >= 128 else 0.8)
    assert cfg.input_gain_db == c.preamp_db
    # adaptive: more bands in the 40-150 Hz region than an even split would give
    even_share = np.log2(150 / 40) / np.log2(20000 / 20) * n_bands
    in_bass = sum(40 <= f <= 150 for f in cfg.cutoffs_hz)
    assert in_bass > even_share
    assert isinstance(loads(dumps(cfg)), type(cfg))


def test_biquad_render_matches_when_uncapped(freqs):
    gentle = FilterSet.of([FilterSpec(LOW_SHELF, 100, 4, 0.7)])
    chain = ChainConfig((correction_layer(CORR, 0.7), style_layer(gentle)))
    c = combine(chain, freqs)
    cfg = BiquadCascadeRenderer().render(c)
    np.testing.assert_allclose(cfg.filters.response_db(c.freqs, 48000, include_preamp=False), c.total_db, atol=0.05)
    assert cfg.filters.preamp_db == c.preamp_db and not cfg.warnings


def test_biquad_render_warns_on_curve_layer(freqs):
    chain = ChainConfig((CurveLayer("goal", np.array([20.0, 20000.0]), np.array([1.0, 1.0])),))
    cfg = BiquadCascadeRenderer().render(combine(chain, freqs))
    assert any("not a filter layer" in w for w in cfg.warnings)


def test_chain_roundtrip_and_replace(freqs):
    chain = ChainConfig((correction_layer(CORR, 0.6), style_layer(BASS), CurveLayer("goal", np.array([20.0, 2e4]), np.array([0.0, 1.0]))),
                        SafetyConfig(max_total_boost_db=4))
    back = loads(dumps(chain))
    np.testing.assert_allclose(combine(back, freqs).total_db, combine(chain, freqs).total_db)
    swapped = chain.replace_layer(correction_layer(CORR, 0.2))
    assert swapped.layer("correction").strength == 0.2 and len(swapped.layers) == 3


def test_validation():
    with pytest.raises(ValueError):
        correction_layer(CORR, 1.5)
    with pytest.raises(ValueError):
        SafetyConfig(limiter_threshold_dbfs=1)
    assert SafetyConfig().limiter_enabled
