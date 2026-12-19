"""Measurement-quality, bandwidth and position-spread passes."""
from __future__ import annotations

from dataclasses import dataclass

import numpy as np

from ..response.averaging import spread_db
from ..response.smoothing import FractionalOctave
from .base import ANALYSIS_PASSES, AnalysisContext, Finding, Severity


@ANALYSIS_PASSES.register("quality")
@dataclass(frozen=True)
class QualityPass:
    name: str = "quality"

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        findings: list[Finding] = []
        seen: set[str] = set()
        for i, q in enumerate(ctx.qualities):
            for issue in q.issues:
                if issue not in seen:
                    seen.add(issue)
                    findings.append(Finding("measurement_quality", "Measurement quality", issue, Severity.WARNING,
                                            data={"position": i}))
        delays = [q.delay_s for q in ctx.qualities if q.delay_s is not None]
        if delays:
            d = float(np.median(delays))
            ctx.metrics["output_delay_ms"] = d * 1000
            if d > 0.05:
                findings.append(Finding(
                    "output_delay", "Output delay", f"Sound reaches the microphone about {d * 1000:.0f} ms after playback "
                    "starts (typical for Bluetooth). This does not affect the measurement.", Severity.INFO, value=d * 1000))
        return findings


@ANALYSIS_PASSES.register("bandwidth")
@dataclass(frozen=True)
class BandwidthPass:
    """Finds the speaker's low-frequency limit (−N dB relative to the reference band)."""

    name: str = "bandwidth"

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        s = ctx.settings
        sm = FractionalOctave(3, "power").apply(ctx.average)
        ref = sm.band_level(*s.reference_band)
        f, m = sm.freqs, sm.magnitude_db
        below = (m < ref - s.low_cutoff_drop_db) & (f <= 200)
        run = np.logical_and.accumulate(below)  # contiguous from the bottom of the range
        cutoff = float(f[np.nonzero(run)[0][-1] + 1]) if run.any() else float(f[0])
        ctx.metrics["low_cutoff_hz"] = cutoff
        ctx.metrics["reference_level_db"] = ref
        if cutoff <= f[0] * 1.01:
            text = f"Bass extends below {f[0]:.0f} Hz."
        else:
            text = (f"Bass extends down to about {cutoff:.0f} Hz (-{s.low_cutoff_drop_db:g} dB). "
                    "Correction will not boost below this, to protect the speaker.")
        return [Finding("low_cutoff", "Speaker bass extension", text, Severity.INFO, cutoff, cutoff)]


@ANALYSIS_PASSES.register("spread")
@dataclass(frozen=True)
class SpreadPass:
    name: str = "spread"

    def run(self, ctx: AnalysisContext) -> list[Finding]:
        if len(ctx.positions) < 2:
            return []
        smoothed = [FractionalOctave(6, "power").apply(p) for p in ctx.positions]
        sp = spread_db(smoothed)
        sel = (sp.freqs >= max(ctx.low_cutoff_hz, 20)) & (sp.freqs <= ctx.modal_upper_hz)
        mean_spread = float(sp.magnitude_db[sel].mean()) if sel.any() else 0.0
        ctx.metrics["bass_position_spread_db"] = mean_spread
        ctx.metrics["position_spread"] = sp
        if mean_spread < ctx.settings.spread_warn_db:
            return [Finding("position_spread", "Consistent bass", f"Bass varies by about +/-{mean_spread:.1f} dB between "
                            "positions, so one correction suits the whole area.", Severity.INFO, value=mean_spread)]
        return [Finding(
            "position_spread", "Bass changes a lot between positions",
            f"Bass varies by about +/-{mean_spread:.1f} dB between measured positions. The correction is a compromise "
            "for the whole area.", Severity.NOTICE, value=mean_spread,
            suggestion="Measure closer to where you usually sit or play, or reduce the measured area.")]
