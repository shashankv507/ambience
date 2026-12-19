import numpy as np
import pytest

from ambience_dsp.filters import HIGH_PASS, LOW_SHELF, PEAKING, FilterSet, FilterSpec
from ambience_dsp.io import FORMATS, butterworth_qs, parse_calibration, read_wav, write_wav

FS = FilterSet.of([FilterSpec(PEAKING, 63.5, -8.25, 9.5), FilterSpec(LOW_SHELF, 105, 4, 0.71)], preamp_db=-4.5)
F = np.geomspace(20, 20000, 300)


@pytest.mark.parametrize("fmt", ["apo", "rew", "json", "autoeq"])
def test_format_roundtrip_preserves_response(fmt):
    f = FORMATS.get(fmt)
    back = f.loads(f.dumps(FS))
    np.testing.assert_allclose(back.response_db(F, include_preamp=False), FS.response_db(F, include_preamp=False), atol=0.02)


def test_apo_preamp_and_parse_autoeq_style():
    text = "Preamp: -6.2 dB\nFilter 1: ON PK Fc 21 Hz Gain 6.7 dB Q 1.100\nFilter 2: OFF LSC Fc 105 Hz Gain 5.0 dB Q 0.70\n"
    fs = FORMATS.get("apo").loads(text)
    assert fs.preamp_db == -6.2 and len(fs) == 2 and not fs.filters[1].enabled
    assert FORMATS.get("apo").loads(FORMATS.get("apo").dumps(FS)).preamp_db == pytest.approx(-4.5)


def test_high_order_highpass_exported_as_butterworth_sections():
    hp = FilterSet.of([FilterSpec(HIGH_PASS, 40, order=4)])
    back = FORMATS.get("apo").loads(FORMATS.get("apo").dumps(hp))
    assert len(back) == 2
    np.testing.assert_allclose(back.response_db(F), hp.response_db(F), atol=0.01)
    assert sorted(butterworth_qs(4)) == pytest.approx([0.5412, 1.3066], abs=1e-3)
    with pytest.raises(ValueError):
        FORMATS.get("apo").dumps(FilterSet.of([FilterSpec(HIGH_PASS, 40, order=3)]))


def test_parse_umik_calibration():
    text = '"Sens Factor =-1.378dB, SERNO: 7000000"\n10.054\t-3.1\n20.0\t-0.9\t1.2\n1000 0\nnot numbers\n'
    cal = parse_calibration(text, "umik")
    assert cal.sensitivity_db == pytest.approx(-1.378) and cal.freqs.tolist() == [10.054, 20.0, 1000.0]
    with pytest.raises(ValueError):
        parse_calibration("nothing here", "x")


def test_wav_roundtrip(tmp_path):
    x = 0.5 * np.sin(np.arange(4800) / 5)
    write_wav(tmp_path / "a.wav", x, 48000, bits=16)
    y, fs = read_wav(tmp_path / "a.wav")
    assert fs == 48000 and np.max(np.abs(y - x)) < 1e-3
    write_wav(tmp_path / "b.wav", x, 48000, bits=32)
    assert np.allclose(read_wav(tmp_path / "b.wav")[0], x, atol=1e-6)
    with pytest.raises(ValueError):
        write_wav(tmp_path / "c.wav", x * 3, 48000)
