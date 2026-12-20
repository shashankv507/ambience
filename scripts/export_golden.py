"""Export golden vectors: reference outputs the C++/Kotlin ports must reproduce (ADR_003).

    uv run python scripts/export_golden.py golden/
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

import numpy as np

from ambience_dsp.chain import ChainConfig, DynamicsProcessingRenderer, combine, correction_layer, protection_layer, soft_cap, style_layer
from ambience_dsp.core import FrequencyGrid, FrequencyResponse, jsonable
from ambience_dsp.filters import FILTER_TYPES, LOW_SHELF, PEAKING, FilterSet, FilterSpec, HIGH_SHELF, BAND_COUNTS, band_layout, graphic_eq, graphic_from_response
from ambience_dsp.response import FractionalOctave, Psychoacoustic, RoomEqSmoothing

GRID = FrequencyGrid(20, 20000, 24).freqs()


def filters_vectors() -> dict:
    cases = []
    for fs in (44100, 48000):
        for kind in FILTER_TYPES:
            t = FILTER_TYPES.get(kind)
            for order in ((2, 4) if t.uses_order else (2,)):
                spec = FilterSpec(kind, 100.0, -6.0 if t.has_gain else 0.0, 2.0, order)
                cases.append({"fs": fs, "spec": spec.to_dict(), "sos": spec.sos(fs).tolist(),
                              "freqs": GRID.tolist(), "db": FilterSet.of([spec]).response_db(GRID, fs).tolist()})
    return {"cases": cases}


def chain_vectors() -> dict:
    corr = FilterSet.of([FilterSpec(PEAKING, 63, -9, 10), FilterSpec(PEAKING, 120, 2.5, 1.5)])
    chain = ChainConfig((protection_layer(35), correction_layer(corr, 0.75),
                         style_layer(graphic_eq([4, 3, 0, 0, 0, 0, 0, 1, 2, 2])),
                         style_layer(FilterSet.of([FilterSpec(LOW_SHELF, 90, 5, 0.7)]), "Bass")))
    curve = combine(chain, GRID)
    bands = DynamicsProcessingRenderer(n_bands=64).render(curve)
    x = np.linspace(-10, 15, 101)
    return {"chain": chain.to_dict(), "freqs": GRID.tolist(), "total_db": curve.total_db.tolist(),
            "preamp_db": curve.preamp_db, "bands": bands.to_dict(),
            "soft_cap": {"cap": 6.0, "knee": 0.5, "x": x.tolist(), "y": soft_cap(x, 6.0, 0.5).tolist()}}


def graphic_vectors() -> dict:
    """Band layouts and fader fitting (custom EQ band-count changes, free bands → faders)."""
    sources = {
        "graphic10": graphic_eq([4, 3, 0, 0, 0, -2, 0, 1, 2, 2]),
        "parametric": FilterSet.of([FilterSpec(PEAKING, 63, -9, 6), FilterSpec(HIGH_SHELF, 6000, 4, 0.7),
                                    FilterSpec(PEAKING, 2500, 14, 2)]),
    }
    cases = [{"source": name, "source_filters": fs.to_dict(), "n_bands": n, "centers": list(band_layout(n)),
              "gains": graphic_from_response(fs, n),
              "graphic_q": graphic_eq([1.0] * n).filters[0].q}
             for name, fs in sources.items() for n in BAND_COUNTS]
    return {"cases": cases}


def engine_check_vectors() -> dict:
    """Engine test pattern, step/linear reconstruction and the on-device check analysis (ADR_008)."""
    from ambience_dsp.chain import LimiterConfig
    from ambience_dsp.chain.render import band_centres
    from ambience_dsp.session import engine_check, engine_test_config
    cfg = engine_test_config(LimiterConfig(-1.0, 1.0, 60.0))
    f = FrequencyGrid(20, 20000, 96).freqs()
    rng = np.random.default_rng(7)
    room = np.convolve(rng.normal(0, 3, f.size), np.ones(9) / 9, "same")
    processed = room + cfg.reconstruct_db(f, "step") - 0.7 + rng.normal(0, 0.15, f.size)
    r = engine_check(FrequencyResponse(f, room), FrequencyResponse(f, processed), cfg)
    return {"config": cfg.to_dict(), "freqs": f.tolist(), "centres": band_centres(np.asarray(cfg.cutoffs_hz)).tolist(),
            "step_db": cfg.reconstruct_db(f, "step").tolist(), "linear_db": cfg.reconstruct_db(f, "linear").tolist(),
            "bypass_db": room.tolist(), "processed_db": processed.tolist(), "result": r.to_dict()}


def smoothing_vectors() -> dict:
    rng = np.random.default_rng(1)
    f = FrequencyGrid(20, 20000, 48).freqs()
    r = FrequencyResponse(f, rng.normal(0, 4, f.size))
    return {"freqs": f.tolist(), "input_db": r.magnitude_db.tolist(),
            "outputs": {name: s.apply(r).magnitude_db.tolist() for name, s in (
                ("frac6_power", FractionalOctave(6)), ("psychoacoustic", Psychoacoustic()), ("room_eq", RoomEqSmoothing()))}}


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("out", type=Path)
    args = ap.parse_args()
    args.out.mkdir(parents=True, exist_ok=True)
    for name, fn in (("filters", filters_vectors), ("chain", chain_vectors), ("smoothing", smoothing_vectors),
                     ("graphic", graphic_vectors), ("engine_check", engine_check_vectors)):
        (args.out / f"{name}.json").write_text(json.dumps(jsonable(fn())))
        print(f"wrote {args.out / (name + '.json')}")


if __name__ == "__main__":
    main()
