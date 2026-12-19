"""Versioned JSON envelope shared by Python, C++ and Kotlin.

Every serializable type implements ``to_dict()`` / ``from_dict()`` and registers
a stable ``kind``. Files are wrapped as::

    {"format": "ambience", "schema_version": 1, "kind": "filter_set", "data": {...}}
"""
from __future__ import annotations

import json
from enum import Enum
from typing import Any, Protocol, TypeVar

import numpy as np

from .registry import Registry

FORMAT = "ambience"
SCHEMA_VERSION = 1


class Serializable(Protocol):
    KIND: str

    def to_dict(self) -> dict[str, Any]: ...

    @classmethod
    def from_dict(cls, data: dict[str, Any]): ...


KINDS: Registry[type] = Registry("serializable kind")

S = TypeVar("S")


def serializable(cls: type[S]) -> type[S]:
    """Class decorator registering ``cls.KIND`` for envelope loading."""
    KINDS.register(cls.KIND, cls)  # type: ignore[attr-defined]
    return cls


def jsonable(value: Any) -> Any:
    """Convert numpy/enum/tuple values into plain JSON types (recursively)."""
    if isinstance(value, np.ndarray):
        return value.tolist()
    if isinstance(value, (np.floating, np.integer)):
        return value.item()
    if isinstance(value, Enum):
        return value.value
    if hasattr(value, "to_dict"):
        return value.to_dict()
    if isinstance(value, dict):
        return {str(k): jsonable(v) for k, v in value.items()}
    if isinstance(value, (list, tuple)):
        return [jsonable(v) for v in value]
    return value


def to_envelope(obj: Serializable) -> dict[str, Any]:
    return {
        "format": FORMAT,
        "schema_version": SCHEMA_VERSION,
        "kind": obj.KIND,
        "data": jsonable(obj.to_dict()),
    }


def from_envelope(envelope: dict[str, Any]):
    if envelope.get("format") != FORMAT:
        raise ValueError("not an Ambience document")
    version = envelope.get("schema_version")
    if not isinstance(version, int) or version > SCHEMA_VERSION:
        raise ValueError(f"unsupported schema_version {version!r} (max {SCHEMA_VERSION})")
    cls = KINDS.get(envelope["kind"])
    return cls.from_dict(envelope["data"])


def dumps(obj: Serializable, indent: int | None = 2) -> str:
    return json.dumps(to_envelope(obj), indent=indent)


def loads(text: str):
    return from_envelope(json.loads(text))
