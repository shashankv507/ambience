"""Room-mode (peak) and cancellation-null (dip) detection."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np
from scipy import signal

from ..filters.biquad import octave_bandwidth_to_q
from ..response.averaging import spread_db
from ..response.smoothing import FractionalOctave
from .base import ANALYSIS_PASSES, AnalysisContext, Finding, Severity, local_deviation, width_octaves


@ANALYSIS_PASSES.register("modes")
@dataclass(frozen=True)
class ModesPass:
    name: str = "modes"
    max_reported: int = 8

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        s = ctx.settings
        f = ctx.average.freqs
        _, dev = local_deviation(ctx.average)
        lo = max(20.0, ctx.low_cutoff_hz * 0.9)
        idx = np.nonzero((f >= lo) & (f <= ctx.modal_upper_hz))[0]
        if idx.size < 3:
            return []
        off = int(idx[0])
        seg = dev[idx[0]: idx[-1] + 1]  # detect within the range only, so prominences are local
        peaks, props = signal.find_peaks(seg, prominence=s.mode_prominence_db)
        if not peaks.size:
            return []
        widths = signal.peak_widths(seg, peaks, rel_height=0.5)
        peaks = peaks + off
        widths = (widths[0], widths[1], widths[2] + off, widths[3] + off)
        order = np.argsort(props["prominences"])[::-1][: self.max_reported]
        out: list[Finding] = []
        modes = []
        for k in order:
            i = int(peaks[k])
            height = float(props["prominences"][k])
            bw = max(width_octaves(f, widths[2][k], widths[3][k]), 1e-3)
            freq = float(f[i])
            match = ctx.room.match(freq, c=s.speed_of_sound) if ctx.room else None
            cause = f" It matches the room's {match.description} ({match.freq:.0f} Hz)." if match else ""
            sev = Severity.WARNING if height >= 6 else Severity.NOTICE
            modes.append({"freq": freq, "height_db": height, "q": octave_bandwidth_to_q(bw)})
            out.append(Finding(
                "room_mode", f"Boom at {freq:.0f} Hz",
                f"The room exaggerates {freq:.0f} Hz by about {height:.1f} dB.{cause}", sev, freq, height,
                "Room correction can reduce this.", {"q": octave_bandwidth_to_q(bw), "predicted": match.freq if match else None}))
        ctx.metrics["modes"] = sorted(modes, key=lambda m: m["freq"])
        return out


@ANALYSIS_PASSES.register("nulls")
@dataclass(frozen=True)
class NullsPass:
    name: str = "nulls"
    pad_oct: float = 1 / 12

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        s = ctx.settings
        f = ctx.average.freqs
        _, dev = local_deviation(ctx.average)
        lo = max(20.0, ctx.low_cutoff_hz)
        idx = np.nonzero((f >= lo) & (f <= ctx.modal_upper_hz))[0]
        ctx.metrics["protected_bands"] = []
        if idx.size < 3:
            return []
        off = int(idx[0])
        neg = -dev[idx[0]: idx[-1] + 1]
        dips, props = signal.find_peaks(neg, prominence=s.null_depth_db)
        if not dips.size:
            return []
        widths = signal.peak_widths(neg, dips, rel_height=0.5)
        dips = dips + off
        widths = (widths[0], widths[1], widths[2] + off, widths[3] + off)
        mode_freqs = [m["freq"] for m in ctx.metrics.get("modes", [])]
        spread = None
        if len(ctx.positions) >= 2:
            spread = spread_db([FractionalOctave(12, "power").apply(p) for p in ctx.positions])
        out: list[Finding] = []
        bands = []
        for k, i in enumerate(dips):
            bw = width_octaves(f, widths[2][k], widths[3][k])
            if bw > s.null_max_width_oct:
                continue
            freq, depth = float(f[i]), float(props["prominences"][k])
            band = _exclude_modes((freq * 2 ** (-bw / 2 - self.pad_oct), freq * 2 ** (bw / 2 + self.pad_oct)),
                                  freq, mode_freqs)
            bands.append(band)
            local_spread = float(np.interp(freq, spread.freqs, spread.magnitude_db)) if spread is not None else None
            if local_spread is not None and local_spread > s.spread_warn_db:
                why = "It changes between positions, so it comes from where you are standing in the room's pattern."
                tip = "Moving your listening or playing position slightly will change it."
            else:
                d = s.speed_of_sound / (4 * freq)
                why = (f"It is similar at every position, which suggests either a reflection from a wall about {d:.2f} m "
                       "from the speaker cancelling the direct sound, or two neighbouring room resonances cancelling.")
                tip = f"Moving the speaker closer to or further from that wall (not about {d:.2f} m away) can fix it."
            out.append(Finding(
                "null", f"Dip at {freq:.0f} Hz", f"There is a {depth:.0f} dB dip at {freq:.0f} Hz. {why} "
                "EQ cannot fill dips like this, so correction leaves it alone.", Severity.NOTICE, freq, -depth, tip,
                {"band": band, "position_spread_db": local_spread}))
        ctx.metrics["protected_bands"] = bands
        return out


def _exclude_modes(band: tuple[float, float], null_hz: float, mode_freqs: list[float]) -> tuple[float, float]:
    """Shrink a protected band so it never covers a detected mode: modes must stay correctable.

    The edge facing a mode moves to the geometric midpoint between the null and the mode.
    """
    lo, hi = band
    for m in mode_freqs:
        if null_hz < m < hi:
            hi = min(hi, float(np.sqrt(null_hz * m)))
        elif lo < m < null_hz:
            lo = max(lo, float(np.sqrt(null_hz * m)))
    return (lo, hi)
