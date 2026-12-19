"""Analyze sweep recordings: room report, correction filters, Android band config.

    uv run python scripts/analyze.py out/sweep.json rec1.wav rec2.wav rec3.wav \\
        --out out/drum_room --room 4.0x3.2x2.6 --target house --plot

Outputs in --out: report.txt, profile.json, correction_apo.txt, correction_rew.txt,
android_bands.json and (with --plot) profile.png.
"""
from __future__ import annotations

import argparse
import json
import sys
from pathlib import Path

from ambience_dsp.analysis import RoomInfo
from ambience_dsp.chain import ChainConfig, DynamicsProcessingRenderer, combine
from ambience_dsp.core import dumps
from ambience_dsp.fitting import FitConstraints
from ambience_dsp.io import FORMATS, load_calibration, read_wav
from ambience_dsp.measurement import LogSweep
from ambience_dsp.session import MeasurementSession, SessionConfig
from ambience_dsp.targets import FlatTarget, HouseCurve


def _room(text: str | None) -> RoomInfo | None:
    if not text:
        return None
    parts = [float(p) for p in text.lower().split("x")]
    if len(parts) != 3:
        raise SystemExit("--room must look like 4.0x3.2x2.6 (metres)")
    return RoomInfo(*parts)


def main() -> None:
    if hasattr(sys.stdout, "reconfigure"):
        sys.stdout.reconfigure(encoding="utf-8", errors="replace")
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sweep", type=Path, help="sweep JSON sidecar written by make_sweep.py")
    ap.add_argument("recordings", type=Path, nargs="+", help="one WAV per measurement position")
    ap.add_argument("--out", type=Path, required=True)
    ap.add_argument("--name", default="Room profile")
    ap.add_argument("--room", help="room size LxWxH in metres, e.g. 4.0x3.2x2.6")
    ap.add_argument("--mic-cal", type=Path, help="microphone calibration file (UMIK-style)")
    ap.add_argument("--channel", type=int, help="input channel to use (default: average)")
    ap.add_argument("--target", choices=["house", "flat"], default="house")
    ap.add_argument("--bass-gain", type=float, default=4.0, help="house curve bass lift (dB)")
    ap.add_argument("--max-boost", type=float, default=3.0)
    ap.add_argument("--max-filters", type=int, default=10)
    ap.add_argument("--plot", action="store_true")
    args = ap.parse_args()

    sweep = LogSweep.from_dict(json.loads(args.sweep.read_text()))
    cal = load_calibration(args.mic_cal) if args.mic_cal else None
    session = MeasurementSession(SessionConfig(excitation=sweep), calibration=cal, room=_room(args.room))
    for path in args.recordings:
        x, fs = read_wav(path, args.channel)
        m = session.add_recording(x, fs, label=path.stem)
        status = "ok" if m.quality.ok else "; ".join(m.quality.issues)
        print(f"  {path.name}: delay {1000 * (m.ir.delay_s or 0):.0f} ms, SNR {m.quality.ir_snr_db:.0f} dB - {status}")

    target = HouseCurve(bass_gain_db=args.bass_gain) if args.target == "house" else FlatTarget()
    constraints = FitConstraints(fs=sweep.fs, max_boost_db=args.max_boost, max_filters=args.max_filters)
    profile = session.build_profile(args.name, target, constraints)

    out = args.out
    out.mkdir(parents=True, exist_ok=True)
    lines = [f"# {profile.name}", f"Positions: {profile.positions}", "", "## Findings", *profile.report.summary_lines(),
             "", "## Correction"]
    m = profile.fit_metrics
    lines.append(f"Peaks above target (RMS): {m['peak_rms_before_db']:.1f} dB -> {m['peak_rms_after_db']:.1f} dB; "
                 f"worst peak {m['max_peak_before_db']:.1f} dB -> {m['max_peak_after_db']:.1f} dB")
    lines += [f"  {s.kind:<9} {s.fc:8.1f} Hz  {s.gain_db:+6.2f} dB  Q {s.q:5.2f}" for s in profile.correction]
    report = "\n".join(lines) + "\n"
    (out / "report.txt").write_text(report, encoding="utf-8")
    (out / "profile.json").write_text(dumps(profile), encoding="utf-8")
    (out / "correction_apo.txt").write_text(FORMATS.get("apo").dumps(profile.correction), encoding="utf-8")
    (out / "correction_rew.txt").write_text(FORMATS.get("rew").dumps(profile.correction), encoding="utf-8")
    bands = DynamicsProcessingRenderer().render(combine(ChainConfig((profile.layer(1.0),), fs=sweep.fs)))
    (out / "android_bands.json").write_text(dumps(bands), encoding="utf-8")
    if args.plot:
        from ambience_dsp.plot import plot_profile

        plot_profile(profile, out / "profile.png", [m.response for m in session.measurements])
    print(report)
    print(f"Wrote results to {out}")


if __name__ == "__main__":
    main()
