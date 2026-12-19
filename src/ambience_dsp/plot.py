"""Optional plots (requires the ``plot`` extra: matplotlib)."""
from __future__ import annotations

from pathlib import Path

import numpy as np

from .session.profile import RoomProfile


def plot_profile(profile: RoomProfile, path: str | Path, positions=None) -> Path:
    import matplotlib

    matplotlib.use("Agg")
    import matplotlib.pyplot as plt

    path = Path(path)
    f = profile.measured.freqs
    fig, (ax1, ax2) = plt.subplots(2, 1, figsize=(11, 8), sharex=True, gridspec_kw={"height_ratios": [3, 1.4]})
    for p in positions or ():
        ax1.semilogx(p.freqs, p.magnitude_db, color="0.82", lw=0.7)
    ax1.semilogx(f, profile.measured.magnitude_db, label="Measured (average)", color="#c0392b", lw=1.6)
    ax1.semilogx(f, profile.target_db, label="Target", color="0.25", ls="--", lw=1.2)
    ax1.semilogx(f, profile.predicted.magnitude_db, label="Predicted with correction", color="#1f6fb2", lw=1.6)
    for lo, hi in profile.report.protected_bands:
        ax1.axvspan(lo, hi, color="#f5b041", alpha=0.18, lw=0)
    c = profile.constraints
    ax1.axvspan(c.f_min, c.f_max, color="#1f6fb2", alpha=0.05, lw=0)
    ref = float(np.median(profile.measured.magnitude_db[(f > 300) & (f < 3000)]))
    ax1.set_ylim(ref - 30, ref + 18)
    ax1.set_ylabel("dB")
    ax1.set_title(f"{profile.name}: measured vs. target (shaded orange = dips EQ can't fix)")
    ax1.legend(loc="lower left")
    ax1.grid(True, which="both", alpha=0.3)
    corr = profile.correction.response_db(f, c.fs)
    ax2.semilogx(f, corr, color="#1f6fb2")
    ax2.axhline(0, color="0.5", lw=0.8)
    ax2.set_ylabel("Correction dB")
    ax2.set_xlabel("Frequency (Hz)")
    ax2.set_xlim(20, 20000)
    ax2.grid(True, which="both", alpha=0.3)
    fig.tight_layout()
    path.parent.mkdir(parents=True, exist_ok=True)
    fig.savefig(path, dpi=120)
    plt.close(fig)
    return path
