"""PLAN_002 P5 golden vectors: periodic excitations, resampling, sweep distortion, outlier sweeps, and the
cross-excitation check. Called by ``export_golden_measurement.py``; writes its WAVs next to the others."""
from __future__ import annotations

from dataclasses import replace
from pathlib import Path

import numpy as np

from ambience_dsp.core import FrequencyGrid
from ambience_dsp.core.regions import DEFAULT_REGIONS
from ambience_dsp.io.wav import read_wav, write_wav
from ambience_dsp.measurement import LogSweep
from ambience_dsp.measurement.distortion import harmonic_distortion
from ambience_dsp.measurement.periodic import PeriodicExcitation, _uniform
from ambience_dsp.measurement.periodic_analysis import analyse_periodic
from ambience_dsp.measurement.resample import stretch
from ambience_dsp.measurement.robust import outlier_sweeps, sweep_deviation_db
from ambience_dsp.session.excitation_check import ExcitationCheckPlan, run_check
from ambience_dsp.sim import simulate_recording

SMALL = dict(period_n=16384, periods=6, discard=2)  # 0.34 s periods, 3 analysed: small files, same code paths
PROBE = slice(0, None, 97)                          # every 97th excited bin


def _rec(out: Path, name: str, room, x: np.ndarray, **kw) -> tuple[str, np.ndarray]:
    path = out / "measurement" / name
    write_wav(path, simulate_recording(room, x, gain_db=-14, **kw), 48000)
    return path.name, read_wav(path)[0]


def _periodic(ex: PeriodicExcitation, name: str, rec: np.ndarray) -> dict:
    r = analyse_periodic(ex, rec)
    d = {"params": ex.to_dict(), "wav": name, "bins": int(ex.bins().size), "period_head": ex.period()[:2000],
         "signal_length": ex.signal().size, "drift_measured": r.drift.measured, "drift_residual_s": r.drift.residual_s,
         "drift_applied": r.drift.applied, "probe_freqs": r.freqs[PROBE],
         "probe_db": 20 * np.log10(np.abs(r.h[PROBE])), "probe_u_db": r.u_db[PROBE], "periods": r.periods,
         "bin_list": ex.bins() if ex.kind == "multitone" else []}
    if ex.kind == "pink":
        ir = r.impulse_response()
        d.update(delay_s=r.delay_s, ir_head=ir.samples[:2400], source_peak_index=ir.meta["source_peak_index"])
    return d


def _nulls(x: np.ndarray) -> list:
    return [None if np.isnan(v) else float(v) for v in x]  # JSON has no NaN


def p5_case(out: Path, room, sweep: LogSweep, delay_s: float) -> dict:
    rng = np.random.default_rng(51)
    x = rng.standard_normal(4000)
    pink = PeriodicExcitation("pink", **SMALL)
    mt = PeriodicExcitation("multitone", **SMALL)
    pn, prec = _rec(out, "periodic_pink.wav", room, pink.signal(), delay_s=delay_s, drift=0.002, noise_dbfs=-70, seed=21)
    mn, mrec = _rec(out, "periodic_multitone.wav", room, mt.signal(), delay_s=delay_s, drift=-0.0015,
                    noise_dbfs=-70, seed=22, distortion=1.5)

    freqs = FrequencyGrid(20, 20000, 48).freqs()
    dn, drec = _rec(out, "distortion.wav", room, sweep.signal(), delay_s=delay_s, noise_dbfs=-75, seed=23, distortion=1.0)
    peak = sweep.extract_ir(drec).meta["source_peak_index"]
    hd = harmonic_distortion(sweep, [drec], [peak], freqs)

    sweeps_db = np.tile(-10 * np.log10(freqs / 100), (4, 1)) + rng.normal(0, 0.2, (4, freqs.size))
    sweeps_db[2] += 2.0 * ((freqs > 1000) & (freqs < 4000))

    plan = ExcitationCheckPlan.for_sweep(sweep)
    plan = replace(plan, pink=replace(plan.pink, **SMALL), multitone=replace(plan.multitone, **SMALL))
    cx = plan.signal()
    cn, crec = _rec(out, "excitation_check.wav", room, cx, delay_s=delay_s, drift=0.002, noise_dbfs=-72, seed=24)
    check = run_check(plan, crec, 48000)
    return {
        "uniform_seed1": _uniform(1, 5),
        "stretch": {"input": x, "drift": 0.002, "output": stretch(x, 0.002)},
        "pink": _periodic(pink, pn, prec),
        "multitone": _periodic(mt, mn, mrec),
        "distortion": {"wav": dn, "peak": peak, "orders": list(hd.orders), "thd_db": _nulls(hd.thd_db), "floor_db": _nulls(hd.floor_db),
                       "regions": {r.name: list(hd.region(r)) for r in DEFAULT_REGIONS if hd.region(r) is not None}},
        "robust": {"freqs": freqs, "sweeps_db": sweeps_db, "deviation": sweep_deviation_db(freqs, sweeps_db),
                   "outliers": list(outlier_sweeps(freqs, sweeps_db))},
        "check": {"plan": plan.to_dict(), "wav": cn, "signal_length": cx.size, **check.to_dict(),
                  "pink_response_db": check.pink_response.magnitude_db},
    }
