"""Filter file formats (extension point ``FilterFormat``).

* ``apo``  — Equalizer APO config; also AutoEQ ``ParametricEQ.txt`` and Wavelet imports.
* ``rew``  — Room EQ Wizard "Generic" filter export.
* ``json`` — Ambience versioned envelope (lossless).
"""
from __future__ import annotations

import math
import re
from dataclasses import dataclass
from typing import Protocol

from ..core.registry import Registry
from ..core.serialization import dumps, loads
from ..filters import (
    ALL_PASS, BAND_PASS, HIGH_PASS, HIGH_SHELF, LOW_PASS, LOW_SHELF, NOTCH, PEAKING, FilterSet, FilterSpec,
)


class FilterFormat(Protocol):
    name: str
    extension: str

    def dumps(self, filters: FilterSet) -> str: ...

    def loads(self, text: str) -> FilterSet: ...


FORMATS: Registry[FilterFormat] = Registry("filter format")

_TO_CODE = {PEAKING: "PK", LOW_SHELF: "LSC", HIGH_SHELF: "HSC", NOTCH: "NO", BAND_PASS: "BP", ALL_PASS: "AP"}
_FROM_CODE = {
    "PK": PEAKING, "PEQ": PEAKING, "LSC": LOW_SHELF, "LS": LOW_SHELF, "LSQ": LOW_SHELF, "HSC": HIGH_SHELF,
    "HS": HIGH_SHELF, "HSQ": HIGH_SHELF, "HP": HIGH_PASS, "HPQ": HIGH_PASS, "LP": LOW_PASS, "LPQ": LOW_PASS,
    "NO": NOTCH, "BP": BAND_PASS, "AP": ALL_PASS,
}
_LINE = re.compile(
    r"^\s*Filter\s*\d*\s*:\s*(?P<state>ON|OFF)\s+(?P<code>[A-Z]+)"
    r"(?:\s+Fc\s+(?P<fc>[-+\d.eE]+)\s*Hz)?"
    r"(?:\s+Gain\s+(?P<gain>[-+\d.eE]+)\s*dB)?"
    r"(?:\s+Q\s+(?P<q>[-+\d.eE]+))?",
    re.IGNORECASE,
)
_PREAMP = re.compile(r"^\s*Preamp\s*:\s*(?P<db>[-+\d.eE]+)\s*dB", re.IGNORECASE)


def butterworth_qs(order: int) -> list[float]:
    """Section Qs of an even-order Butterworth as cascaded 2nd-order stages."""
    if order % 2:
        raise ValueError("odd-order high/low-pass filters are not representable in this format")
    n = order
    return [1 / (2 * math.cos((2 * k - 1) * math.pi / (2 * n))) for k in range(1, n // 2 + 1)]


def _filter_lines(filters: FilterSet, width: bool) -> list[str]:
    lines = []
    i = 0
    for spec in filters.filters:
        state = "ON" if spec.enabled else "OFF"
        if spec.kind in (HIGH_PASS, LOW_PASS):
            code = "HPQ" if spec.kind == HIGH_PASS else "LPQ"
            qs = [spec.q] if spec.order == 2 else butterworth_qs(spec.order)
            for q in qs:
                i += 1
                lines.append(_fmt(i, state, code, spec.fc, None, q, width))
            continue
        code = _TO_CODE.get(spec.kind)
        if code is None:
            raise ValueError(f"filter kind {spec.kind!r} not supported by this format")
        i += 1
        gain = spec.gain_db if spec.type.has_gain else None
        lines.append(_fmt(i, state, code, spec.fc, gain, spec.q, width))
    return lines


def _fmt(i: int, state: str, code: str, fc: float, gain: float | None, q: float, width: bool) -> str:
    if width:  # REW column layout
        s = f"Filter {i:>2}: {state:<3} {code:<8} Fc {fc:>9.2f} Hz"
        if gain is not None:
            s += f"  Gain {gain:>6.2f} dB"
        return s + f"  Q {q:>7.3f}"
    s = f"Filter {i}: {state} {code} Fc {fc:g} Hz"
    if gain is not None:
        s += f" Gain {gain:.2f} dB"
    return s + f" Q {q:.4g}"


def _parse(text: str, name: str) -> FilterSet:
    preamp = 0.0
    specs: list[FilterSpec] = []
    for line in text.splitlines():
        m = _PREAMP.match(line)
        if m:
            preamp += float(m.group("db"))
            continue
        m = _LINE.match(line)
        if not m or not m.group("fc"):
            continue
        code = m.group("code").upper()
        kind = _FROM_CODE.get(code)
        if kind is None:
            raise ValueError(f"unsupported filter type {code!r}")
        q = float(m.group("q")) if m.group("q") else 1 / math.sqrt(2)
        gain = float(m.group("gain")) if m.group("gain") and kind in (PEAKING, LOW_SHELF, HIGH_SHELF) else 0.0
        specs.append(FilterSpec(kind, float(m.group("fc")), gain, q, 2, m.group("state").upper() == "ON"))
    return FilterSet.of(specs, preamp, name)


@dataclass(frozen=True)
class EqualizerApoFormat:
    name: str = "apo"
    extension: str = ".txt"

    def dumps(self, filters: FilterSet) -> str:
        return "\n".join([f"Preamp: {filters.preamp_db:.2f} dB", *_filter_lines(filters, False)]) + "\n"

    def loads(self, text: str) -> FilterSet:
        return _parse(text, "imported")


@dataclass(frozen=True)
class RewFormat:
    name: str = "rew"
    extension: str = ".txt"

    def dumps(self, filters: FilterSet) -> str:
        header = ["Filter Settings file", "", "Exported by Ambience", "", "Equaliser: Generic", ""]
        return "\n".join(header + _filter_lines(filters, True)) + "\n"

    def loads(self, text: str) -> FilterSet:
        return _parse(text, "imported")


@dataclass(frozen=True)
class AmbienceJsonFormat:
    name: str = "json"
    extension: str = ".json"

    def dumps(self, filters: FilterSet) -> str:
        return dumps(filters)

    def loads(self, text: str) -> FilterSet:
        obj = loads(text)
        if not isinstance(obj, FilterSet):
            raise ValueError("document is not a filter set")
        return obj


for _f in (EqualizerApoFormat(), RewFormat(), AmbienceJsonFormat()):
    FORMATS.register(_f.name, _f)
FORMATS.register("autoeq", EqualizerApoFormat(name="autoeq"))
