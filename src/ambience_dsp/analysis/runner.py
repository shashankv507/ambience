"""Runs analysis passes in order and packages the report."""
from __future__ import annotations

from dataclasses import dataclass, field
from typing import Any, Mapping, Sequence

from ..core.serialization import jsonable, serializable
from ..core.types import FrequencyResponse
from .base import ANALYSIS_PASSES, AnalysisContext, AnalysisPass, Finding

DEFAULT_PASSES = ("quality", "bandwidth", "decay", "schroeder", "spread", "modes", "nulls")


@serializable
@dataclass(frozen=True)
class AnalysisReport:
    KIND = "analysis_report"

    findings: tuple[Finding, ...]
    metrics: Mapping[str, Any] = field(default_factory=dict)

    @property
    def protected_bands(self) -> tuple[tuple[float, float], ...]:
        return tuple(tuple(b) for b in self.metrics.get("protected_bands", ()))

    def by_kind(self, kind: str) -> list[Finding]:
        return [f for f in self.findings if f.kind == kind]

    def summary_lines(self) -> list[str]:
        icon = {"info": "[i]", "notice": "[!]", "warning": "[!!]"}
        lines = []
        for f in self.findings:
            line = f"{icon[f.severity.value]} {f.title}: {f.detail}"
            if f.suggestion:
                line += f"  -> {f.suggestion}"
            lines.append(line)
        return lines

    def to_dict(self) -> dict[str, Any]:
        metrics = {k: (v.to_dict() if isinstance(v, FrequencyResponse) else v) for k, v in self.metrics.items()}
        return {"findings": [f.to_dict() for f in self.findings], "metrics": jsonable(metrics)}

    @classmethod
    def from_dict(cls, d: Mapping[str, Any]) -> "AnalysisReport":
        metrics = dict(d.get("metrics", {}))
        if isinstance(metrics.get("position_spread"), dict):
            metrics["position_spread"] = FrequencyResponse.from_dict(metrics["position_spread"])
        if "rt60_s" in metrics:
            metrics["rt60_s"] = {float(k): v for k, v in metrics["rt60_s"].items()}
        return cls(tuple(Finding.from_dict(f) for f in d.get("findings", [])), metrics)


def analyze(ctx: AnalysisContext, passes: Sequence[str | AnalysisPass] = DEFAULT_PASSES) -> AnalysisReport:
    findings: list[Finding] = []
    for p in passes:
        impl = ANALYSIS_PASSES.create(p) if isinstance(p, str) else p
        findings.extend(impl.run(ctx))
    findings.sort(key=lambda f: (-f.severity.rank, f.frequency_hz if f.frequency_hz is not None else 0.0))
    return AnalysisReport(tuple(findings), dict(ctx.metrics))
