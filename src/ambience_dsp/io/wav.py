"""WAV input/output."""
from __future__ import annotations

from pathlib import Path

import numpy as np
from scipy.io import wavfile

from ..measurement.conditioning import to_float, to_mono


def read_wav(path: str | Path, channel: int | None = None) -> tuple[np.ndarray, int]:
    """Read a WAV file as float mono (``channel`` selects one; default averages)."""
    fs, data = wavfile.read(str(path))
    return to_mono(to_float(data), channel), int(fs)


def write_wav(path: str | Path, x: np.ndarray, fs: int, bits: int = 16, seed: int = 0) -> None:
    """Write mono audio. 16-bit uses TPDF dither (maximum playback compatibility on
    phones and drum modules); 32 writes IEEE float."""
    x = np.asarray(x, float)
    if np.max(np.abs(x)) > 1.0:
        raise ValueError("signal exceeds full scale")
    path = Path(path)
    path.parent.mkdir(parents=True, exist_ok=True)
    if bits == 32:
        wavfile.write(str(path), fs, x.astype(np.float32))
    elif bits == 16:
        rng = np.random.default_rng(seed)
        lsb = 1 / 32768
        dither = (rng.uniform(-0.5, 0.5, x.size) + rng.uniform(-0.5, 0.5, x.size)) * lsb
        pcm = np.clip(np.round((x + dither) * 32767), -32768, 32767).astype(np.int16)
        wavfile.write(str(path), fs, pcm)
    else:
        raise ValueError("bits must be 16 or 32")
