"""Microphone calibration file parsing (miniDSP UMIK / generic text formats).

Accepted: lines of ``freq gain_db [phase]`` separated by spaces, tabs, commas or
semicolons. Header/comment lines are skipped; a ``Sens Factor =-1.23dB`` header
is captured as sensitivity.
"""
from __future__ import annotations

import re
from pathlib import Path

import numpy as np

from ..response.calibration import MicCalibration

_SENS = re.compile(r"sens(?:itivity)?\s*factor\s*=\s*([-+]?\d+(?:\.\d+)?)", re.IGNORECASE)
_NUM = re.compile(r"^[-+]?(?:\d+\.?\d*|\.\d+)(?:[eE][-+]?\d+)?$")


def parse_calibration(text: str, mic_id: str) -> MicCalibration:
    freqs: list[float] = []
    gains: list[float] = []
    sensitivity = None
    for raw in text.splitlines():
        line = raw.strip()
        if not line:
            continue
        m = _SENS.search(line)
        if m:
            sensitivity = float(m.group(1))
            continue
        parts = [p for p in re.split(r"[\s,;]+", line) if p]
        if len(parts) < 2 or not (_NUM.match(parts[0]) and _NUM.match(parts[1])):
            continue
        f, g = float(parts[0]), float(parts[1])
        if f > 0 and (not freqs or f > freqs[-1]):
            freqs.append(f)
            gains.append(g)
    if len(freqs) < 2:
        raise ValueError("no calibration data found")
    return MicCalibration(mic_id, np.array(freqs), np.array(gains), sensitivity, {"source": "file"})


def load_calibration(path: str | Path, mic_id: str | None = None) -> MicCalibration:
    path = Path(path)
    return parse_calibration(path.read_text(encoding="utf-8", errors="replace"), mic_id or path.stem)
