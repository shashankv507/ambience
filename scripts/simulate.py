"""Create simulated recordings of a boomy room, for trying analyze.py without hardware.

    uv run python scripts/simulate.py out/sweep.json out/sim --positions 4
"""
from __future__ import annotations

import argparse
import json
from pathlib import Path

from ambience_dsp.io import write_wav
from ambience_dsp.measurement import LogSweep
from ambience_dsp.sim import SimMode, SimulatedRoom, simulate_recording


def main() -> None:
    ap = argparse.ArgumentParser(description=__doc__, formatter_class=argparse.RawDescriptionHelpFormatter)
    ap.add_argument("sweep", type=Path)
    ap.add_argument("out", type=Path)
    ap.add_argument("--positions", type=int, default=4)
    ap.add_argument("--delay-ms", type=float, default=220.0, help="simulated Bluetooth latency")
    args = ap.parse_args()
    sweep = LogSweep.from_dict(json.loads(args.sweep.read_text()))
    room = SimulatedRoom(fs=sweep.fs, modes=(SimMode(42, 2.5, 10), SimMode(63, 3.5, 12), SimMode(97, 2.0, 9),
                                             SimMode(141, 1.5, 8)))
    for p in range(args.positions):
        rec = simulate_recording(room, sweep.signal(), position=p, seed=p, delay_s=args.delay_ms / 1000,
                                 gain_db=-10, noise_dbfs=-75)
        write_wav(args.out / f"pos{p + 1}.wav", rec, sweep.fs, bits=32)
    print(f"Wrote {args.positions} recordings to {args.out}")


if __name__ == "__main__":
    main()
