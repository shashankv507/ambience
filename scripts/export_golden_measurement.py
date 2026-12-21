"""Export measurement-pipeline golden vectors for the Kotlin port (ADR_003).

    uv run python scripts/export_golden_measurement.py golden/

Writes ``measurement/pos{N}.wav`` (simulated sweep recordings, 16-bit, read back so
Python and Kotlin process identical samples) and ``measurement.json`` with the
expected output of every stage. Each stage also gets its own Python-computed
input, so a port mismatch points at exactly one stage.
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path
from dataclasses import replace
from types import SimpleNamespace

import numpy as np
from scipy import signal

from ambience_dsp.analysis import AnalysisContext, analyze
from ambience_dsp.analysis.base import local_deviation
from ambience_dsp.analysis.decay import band_decay
from ambience_dsp.core import FrequencyResponse, jsonable
from ambience_dsp.filters import HIGH_SHELF, PEAKING, FilterSet, FilterSpec
from ambience_dsp.fitting import FitConstraints, PeqFitter, TonalSettings, fit_tone, tonal_constraints
from ambience_dsp.io.wav import read_wav, write_wav
from ambience_dsp.measurement import LogSweep, SweepSequence, assess
from ambience_dsp.measurement.drift import band_arrivals, band_times, estimate_drift, usable_bands
from ambience_dsp.measurement.noise import noise_profile
from ambience_dsp.response import FractionalOctave, PowerAverage, RoomEqSmoothing, TimeWindow, ir_to_response
from ambience_dsp.session import MeasurementSession, SessionConfig, derive_constraints, verify_regions, verify_tone
from ambience_dsp.session.combine import weighted_average
from ambience_dsp.session.measurement import level_offset_db
from ambience_dsp.session.plan import band_limited, plan_sweep, plan_top_up, shape_edges
from ambience_dsp.sim import SimMode, SimulatedRoom, simulate_recording
from ambience_dsp.targets import HouseCurve, RolloffTarget, align
from golden_p5 import p5_case

SWEEP = LogSweep(duration_s=2.0, pre_silence_s=0.5, post_silence_s=1.0)
ROOM = SimulatedRoom(modes=(SimMode(42, 2.5, 10), SimMode(63, 3.5, 12), SimMode(97, 2.0, 9), SimMode(141, 1.5, 8)))
POSITIONS = 3
DELAY_S = 0.21
# A speaker coloration for the tone stage: presence peak, honky midrange, dull top.
COLORATION = FilterSet.of([FilterSpec(PEAKING, 2500.0, 5.0, 1.2), FilterSpec(PEAKING, 700.0, 3.0, 1.0),
                           FilterSpec(HIGH_SHELF, 7000.0, -3.0, 0.7)])


def peaks_case(x: np.ndarray, prominence: float) -> dict:
    p, props = signal.find_peaks(x, prominence=prominence)
    w = signal.peak_widths(x, p, rel_height=0.5) if p.size else (np.array([]),) * 4
    return {"x": x, "prominence": prominence, "peaks": p, "prominences": props["prominences"],
            "left_ips": w[2], "right_ips": w[3]}


def brown_noise(n: int, level_db: float, seed: int) -> np.ndarray:
    b, a = signal.butter(1, 20 / 24000)
    y = signal.lfilter(b, a, np.random.default_rng(seed).standard_normal(n))
    return y / np.std(y) * 10 ** (level_db / 20)


def plan_case(out: Path) -> dict:
    """P4 (ADR_013): shaped sweep, band limit, sweep plan, top-up plan, merged top-up."""
    base = band_limited(SWEEP, calibrated=False)
    shaped = replace(base, shape_hz=(80.0, 250.0, 2000.0), shape_weights=(1.0, 4.0, 1.0, 0.5))
    knot_t = int(float(shaped.time_at(250.0)) * SWEEP.fs)
    probe = [25.0, 80.0, 100.0, 250.0, 1000.0, 2000.0, 5000.0]
    sd_path = out / "measurement" / "shaped_drift.wav"
    write_wav(sd_path, simulate_recording(ROOM, shaped.signal(), delay_s=DELAY_S, drift=0.002, noise_dbfs=-70, seed=14), SWEEP.fs)
    sd_rec, _ = read_wav(sd_path)
    sd_est = estimate_drift(shaped, sd_rec)
    sd_m = MeasurementSession(SessionConfig(excitation=shaped)).add_recording(sd_rec, SWEEP.fs)

    seq = SweepSequence(base, repeats=2)
    ref_path = out / "measurement" / "plan_reference.wav"
    x = np.r_[seq.signal(), np.zeros(SWEEP.fs)]
    write_wav(ref_path, simulate_recording(ROOM, x, delay_s=DELAY_S, noise_dbfs=-100, seed=15, gain_db=-18) + brown_noise(x.size, -28, 115),
              SWEEP.fs)
    ref_rec, _ = read_wav(ref_path)
    s = MeasurementSession(SessionConfig(excitation=base))
    m = s.add_sequence(ref_rec, SWEEP.fs, seq, "P")
    plan = plan_sweep(base, m, repeats=2)
    top = plan_top_up(m, seq)
    assert plan.shaped and top is not None and top.cause == "noise", (plan.region_u_db, top)
    top_path = out / "measurement" / "plan_top_up.wav"
    tx = np.r_[top.sequence.signal(), np.zeros(SWEEP.fs)]
    write_wav(top_path, simulate_recording(ROOM, tx, delay_s=DELAY_S, noise_dbfs=-100, seed=16, gain_db=-17.5)
              + brown_noise(tx.size, -28, 116), SWEEP.fs)
    top_rec, _ = read_wav(top_path)
    part = MeasurementSession(SessionConfig(excitation=base)).add_sequence(top_rec, SWEEP.fs, top.sequence)
    merged = s.add_top_up("P", top_rec, SWEEP.fs, top.sequence)
    return {
        "base": base.to_dict(),
        "shaped": {"params": shaped.to_dict(), "body_head": shaped.sweep()[:2000], "body_length": shaped.sweep().size,
                   "body_at_knot": shaped.sweep()[knot_t - 500: knot_t + 500], "knot_index": knot_t - 500,
                   "probe_hz": probe, "time_at": shaped.time_at(np.array(probe)), "min_rate": shaped.min_rate,
                   "bands": usable_bands(shaped), "band_times": band_times(shaped, usable_bands(shaped)),
                   "stretched_head": shaped.stretched(0.002).sweep()[:2000]},
        "shaped_drift": {"wav": sd_path.name, "measured": sd_est.measured, "residual_s": sd_est.residual_s,
                         "applied": sd_est.applied, "response_db": sd_m.response.magnitude_db},
        "edges": shape_edges(base.f_start, base.f_end),
        "reference": {"wav": ref_path.name, "response_db": m.response.magnitude_db, "noise_floor_db": m.noise_floor_db,
                      "regional_u": m.regional_uncertainty_db(), "regions": [r.to_dict() for r in m.quality.regions]},
        "plan": {"shape_hz": plan.sweep.shape_hz, "shape_weights": plan.sweep.shape_weights,
                 "predicted_u_db": plan.predicted_u_db, "region_u_db": plan.region_u_db},
        "top_up": {"repeats": top.sequence.repeats, "cause": top.cause, "regions": list(top.regions),
                   "shape_hz": top.sequence.sweep.shape_hz, "shape_weights": top.sequence.sweep.shape_weights,
                   "region_u_db": top.region_u_db, "wav": top_path.name},
        "merged": {"level_offset_db": level_offset_db(m, part), "response_db": merged.response.magnitude_db,
                   "regional_u": merged.regional_uncertainty_db(), "uncertainty_6": merged.uncertainty_db(6),
                   "regions": [r.to_dict() for r in merged.quality.regions], "issues": list(merged.quality.issues),
                   "sweeps": merged.quality.sweeps},
    }


def main() -> None:
    ap = argparse.ArgumentParser()
    ap.add_argument("out", type=Path)
    out = ap.parse_args().out
    (out / "measurement").mkdir(parents=True, exist_ok=True)

    session = MeasurementSession(SessionConfig(excitation=SWEEP))
    positions = []
    for p in range(POSITIONS):
        path = out / "measurement" / f"pos{p}.wav"
        write_wav(path, simulate_recording(ROOM, SWEEP.signal(), position=p, seed=p, delay_s=DELAY_S), SWEEP.fs)
        rec, fs = read_wav(path)
        ir = SWEEP.extract_ir(rec, 1.0)
        q = assess(rec, ir, fs, SWEEP.pre_silence_s, sweep=SWEEP)
        m = session.add_recording(rec, fs, f"Position {p + 1}")
        positions.append({
            "wav": path.name, "source_peak_index": ir.meta["source_peak_index"], "peak_index": ir.peak_index,
            "delay_s": ir.delay_s, "ir_head": ir.samples[:2400], "ir_length": ir.samples.size,
            "response_db": m.response.magnitude_db,
            "noise_floor_db": m.noise_floor_db, "t_eff_s": m.t_eff_s, "uncertainty_6": m.uncertainty_db(6),
            "regions": [r.to_dict() for r in m.quality.regions],
            "quality": {"peak_dbfs": q.peak_dbfs, "clip_fraction": q.clip_fraction, "ir_snr_db": q.ir_snr_db,
                        "band_snr_db": {str(k): v for k, v in q.band_snr_db.items()}, "issues": list(q.issues)},
        })

    freqs = session.measurements[0].response.freqs
    avg = session.average()
    report = session.analyze()
    fine, dev = local_deviation(avg)
    ctx_metrics = {k: v for k, v in report.metrics.items() if k != "position_spread"}

    c = derive_constraints(report, FitConstraints(fs=SWEEP.fs))
    target = RolloffTarget(HouseCurve(), float(report.metrics["low_cutoff_hz"]))
    measured = RoomEqSmoothing().apply(avg)
    target_db = align(target.evaluate(freqs), measured)
    fit = PeqFitter().fit(measured, target_db, c)
    colored = avg.with_magnitude(avg.magnitude_db + COLORATION.response_db(freqs, SWEEP.fs), stage="colored")
    tone_target = target.evaluate(freqs)
    tone = fit_tone(colored, tone_target, fit.filters, c)
    # "Measured with both layers": colored average + both corrections, 1.5 dB quieter (headroom gain).
    both_db = fit.filters.response_db(freqs, SWEEP.fs) + tone.filters.response_db(freqs, SWEEP.fs)
    corrected = colored.with_magnitude(colored.magnitude_db + both_db - 1.5, stage="corrected")
    tone_check = verify_tone(SimpleNamespace(tone=tone), corrected)

    # Repeated sweeps in one playback (warm-up + 3), noisy, with Bluetooth latency.
    seq = SweepSequence(SWEEP, repeats=3)
    seq_path = out / "measurement" / "sequence.wav"
    write_wav(seq_path, simulate_recording(ROOM, np.r_[seq.signal(), np.zeros(SWEEP.fs)], delay_s=DELAY_S, gain_db=-12,
                                           noise_dbfs=-60, seed=11), SWEEP.fs)
    seq_rec, _ = read_wav(seq_path)
    sm = MeasurementSession(SessionConfig(excitation=SWEEP)).add_sequence(seq_rec, SWEEP.fs, seq)
    sq = sm.quality

    # Noise profile of the first recording's leading silence, plus the sweep's noise gain and residual.
    rec0, _ = read_wav(out / "measurement" / "pos0.wav")
    ir_0 = SWEEP.extract_ir(rec0, 1.0)
    quiet = rec0[: int((SWEEP.pre_silence_s + ir_0.delay_s) * SWEEP.fs) - int(0.05 * SWEEP.fs)]
    prof = noise_profile(quiet, SWEEP.fs, freqs)
    resid = SWEEP.residual(rec0, ir_0)
    noise_case = {"length": quiet.size, "psd": prof.psd, "band_level_db": prof.band_level_db,
                  "stationarity_db": prof.stationarity_db, "noise_gain": SWEEP.noise_gain(freqs, rec0.size),
                  "residual_length": resid.size, "residual_head": resid[:2000], "residual_rms": float(np.sqrt(np.mean(resid**2)))}

    # P3 (ADR_012): recorder clock drift, single sweep (band fit) and sequence (sweep-to-sweep).
    d_path, ds_path = out / "measurement" / "drift_single.wav", out / "measurement" / "drift_sequence.wav"
    write_wav(d_path, simulate_recording(ROOM, SWEEP.signal(), delay_s=DELAY_S, drift=0.002, noise_dbfs=-70, seed=12),
              SWEEP.fs)
    write_wav(ds_path, simulate_recording(ROOM, np.r_[seq.signal(), np.zeros(SWEEP.fs)], delay_s=DELAY_S, gain_db=-12,
                                          drift=0.0015, noise_dbfs=-70, seed=13), SWEEP.fs)
    d_rec, _ = read_wav(d_path)
    ds_rec, _ = read_wav(ds_path)
    d_est = estimate_drift(SWEEP, d_rec)
    d_nominal_ir = SWEEP.extract_ir(d_rec, 1.0)
    d_m = MeasurementSession(SessionConfig(excitation=SWEEP)).add_recording(d_rec, SWEEP.fs)
    ds_m = MeasurementSession(SessionConfig(excitation=SWEEP)).add_sequence(ds_rec, SWEEP.fs, seq)
    drift_case = {
        "single": {"wav": d_path.name, "bands": usable_bands(SWEEP),
                   "nominal_arrivals_s": band_arrivals(d_nominal_ir, usable_bands(SWEEP)),
                   "measured": d_est.measured, "residual_s": d_est.residual_s, "applied": d_est.applied,
                   "stretched_head": SWEEP.stretched(d_est.drift).sweep()[:2000],
                   "response_db": d_m.response.magnitude_db, "drift_ppm": d_m.quality.drift_ppm,
                   "method": d_m.quality.drift_method, "peak_index": d_m.ir.peak_index},
        "sequence": {"wav": ds_path.name, "drift_ppm": ds_m.quality.drift_ppm, "method": ds_m.quality.drift_method,
                     "segment_lengths": [x.size for x in seq.segments(ds_rec, ds_m.quality.drift_ppm * 1e-6)],
                     "response_db": ds_m.response.magnitude_db, "ir_snr_db": ds_m.quality.ir_snr_db},
    }

    # P2 (ADR_011): uncertainty-weighted averaging, gated fit, per-region verification.
    wrng = np.random.default_rng(21)
    w_mags = wrng.normal(0, 4, (3, freqs.size))
    w_u = wrng.uniform(0.05, 2.0, (3, freqs.size))
    w_sm = np.array([FractionalOctave(6).apply(FrequencyResponse(freqs, m)).magnitude_db for m in w_mags])
    w_plain, w_smooth = weighted_average(freqs, w_mags, w_u), weighted_average(freqs, w_mags, w_u, w_sm)
    wa = session.weighted()
    fit_u = PeqFitter().fit(measured, target_db, c, wa.uncertainty_db)
    v_profile = replace(session.build_profile("Golden room", tone=None), measured=measured, target_db=target_db, constraints=c,
                        measured_noise_uncertainty_db=wa.noise_uncertainty_db)
    v_corrected = avg.with_magnitude(avg.magnitude_db + fit.filters.response_db(freqs, SWEEP.fs) - 1.5, stage="corrected")
    v_regions = verify_regions(v_profile, v_corrected, wa.noise_uncertainty_db)
    weighted_case = {
        "synthetic": {"mags_db": w_mags, "u_db": w_u, "smoothed_db": w_sm,
                      **{f"{k}_{n}": getattr(w, a) for n, w in (("plain", w_plain), ("smooth", w_smooth))
                         for k, a in (("db", "magnitude_db"), ("u", "uncertainty_db"), ("noise_u", "noise_uncertainty_db"),
                                      ("tau", "tau_db"))}},
        "session": {"db": wa.magnitude_db, "u": wa.uncertainty_db, "noise_u": wa.noise_uncertainty_db, "tau": wa.tau_db,
                    "u_frac3": session.weighted(3).uncertainty_db,
                    "regional_u": [m.regional_uncertainty_db() for m in session.measurements]},
        "fit": {"filters": fit_u.filters.to_dict(), "metrics": dict(fit_u.metrics)},
        "verify": {"corrected_db": v_corrected.magnitude_db,
                   "regions": [{"name": r.name, "rms_before_db": r.rms_before_db, "rms_after_db": r.rms_after_db,
                                "uncertainty_db": r.uncertainty_db, "peaks_only": r.peaks_only, "verdict": r.verdict}
                               for r in v_regions]},
    }

    ir0 = session.measurements[0].ir
    rng = np.random.default_rng(3)
    data = {
        "sweep": {"params": SWEEP.to_dict(), "body_head": SWEEP.sweep()[:2000], "body_length": SWEEP.sweep().size,
                  "signal_length": SWEEP.signal().size},
        "delay_s": DELAY_S,
        "noise": noise_case,
        "weighted": weighted_case,
        "drift": drift_case,
        "plan": plan_case(out),
        "p5": p5_case(out, ROOM, SWEEP, DELAY_S),
        "sequence": {"params": seq.to_dict(), "wav": seq_path.name, "signal_length": seq.signal().size,
                     "segment_lengths": [x.size for x in seq.segments(seq_rec)], "response_db": sm.response.magnitude_db,
                     "ir_head": sm.ir.samples[:2400], "peak_index": sm.ir.peak_index, "delay_s": sm.ir.delay_s,
                     "noise_floor_db": sm.noise_floor_db, "uncertainty_12": sm.uncertainty_db(12),
                     "regions": [r.to_dict() for r in sq.regions],
                     "quality": {"peak_dbfs": sq.peak_dbfs, "ir_snr_db": sq.ir_snr_db, "sweeps": sq.sweeps,
                                 "repeat_rms_db": sq.repeat_rms_db, "issues": list(sq.issues),
                                 "band_snr_db": {str(k): v for k, v in sq.band_snr_db.items()}}},
        "freqs": freqs,
        "positions": positions,
        "window": {"left_s": TimeWindow().left_s, "right_s": TimeWindow().right_s, "taper": TimeWindow().taper},
        "average_db": avg.magnitude_db,
        "smoothing": {"room_eq": RoomEqSmoothing().apply(avg).magnitude_db,
                      "frac3_power": FractionalOctave(3, "power").apply(avg).magnitude_db,
                      "frac1_db": FractionalOctave(1, "db").apply(avg).magnitude_db},
        "local_deviation": {"fine": fine, "dev": dev},
        "peaks": [peaks_case(dev, 3.0), peaks_case(-dev, 6.0), peaks_case(rng.normal(0, 2, 300), 1.5),
                  peaks_case(np.array([0, 1, 1, 1, 0, 2, 2, 0, 3, 0.0]), 0.5)],
        "decay": {"ir": ir0.samples, "fs": ir0.fs, "peak_index": ir0.peak_index,
                  "rt60_s": {str(b): band_decay(ir0, b).rt60_s for b in (63.0, 125.0, 250.0, 500.0, 1000.0, 2000.0, 4000.0)}},
        "analysis": {"metrics": ctx_metrics,
                     "findings": [{"kind": f.kind, "frequency_hz": f.frequency_hz, "severity": f.severity.value}
                                  for f in report.findings]},
        "fit": {"constraints": c.to_dict(), "target": target.to_dict(), "measured_db": measured.magnitude_db,
                "target_db": target_db, "filters": fit.filters.to_dict(), "metrics": dict(fit.metrics)},
        "tone": {"settings": TonalSettings().to_dict(), "calibrated": False,
                 "constraints_calibrated": tonal_constraints(c, TonalSettings(), calibrated=True).to_dict(), "average_db": colored.magnitude_db, "target_raw_db": tone_target,
                 "constraints": tone.constraints.to_dict(), "measured_db": tone.measured.magnitude_db,
                 "target_db": tone.target_db, "filters": tone.filters.to_dict(), "metrics": dict(tone.metrics),
                 "predicted_db": tone.predicted.magnitude_db,
                 "verify": {"corrected_db": corrected.magnitude_db, "rms_before_db": tone_check.rms_before_db,
                            "rms_after_db": tone_check.rms_after_db,
                            "prediction_error_rms_db": tone_check.prediction_error_rms_db}},
    }
    (out / "measurement.json").write_text(json.dumps(jsonable(data)))
    print(f"wrote {out / 'measurement.json'} and {POSITIONS} recordings")
    print("fit:", {k: round(v, 2) for k, v in fit.metrics.items()})
    print("tone:", [(f.fc, f.gain_db, f.q) for f in tone.filters.filters], {k: round(v, 2) for k, v in tone.metrics.items()})


if __name__ == "__main__":
    main()
