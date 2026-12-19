"""Generate a measurement sweep WAV (+ JSON sidecar describing it).

Play the WAV through the system under test (e.g. phone → Bluetooth → TD-17 →
Thump) while recording with a mic, one recording per listening position. Start
recording before playback starts; latency is detected automatically.

    uv run python scripts/make_sweep.py out/sweep.wav --duration 5 --level -12
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from ambience_dsp.io import write_wav
from ambience_dsp.measurement import LogSweep


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("out", type=Path, help="output WAV path")
    ap.add_argument("--f-start", type=float, default=15.0)
    ap.add_argument("--f-end", type=float, default=20000.0)
    ap.add_argument("--duration", type=float, default=5.0, help="sweep length in seconds")
    ap.add_argument("--fs", type=int, default=48000)
    ap.add_argument("--level", type=float, default=-12.0, help="peak level in dBFS (start low, raise if quiet)")
    ap.add_argument("--pre-silence", type=float, default=1.0)
    ap.add_argument("--post-silence", type=float, default=3.0, help="covers Bluetooth latency + room decay")
    args = ap.parse_args()

    sweep = LogSweep(args.f_start, args.f_end, args.duration, args.fs, args.level,
                     pre_silence_s=args.pre_silence, post_silence_s=args.post_silence)
    write_wav(args.out, sweep.signal(), args.fs, bits=16)
    sidecar = args.out.with_suffix(".json")
    sidecar.write_text(json.dumps(sweep.to_dict(), indent=2))
    print(f"Wrote {args.out} ({sweep.signal().size / args.fs:.1f} s) and {sidecar}")


if __name__ == "__main__":
    main()
