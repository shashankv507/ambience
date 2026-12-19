"""Named registries: the mechanism behind every extension point.

New implementations (an FIR fitter, a music-reference excitation, an ML target)
register under a stable name, so configs and profiles can refer to them by name
across Python, C++ and Kotlin.
"""
from __future__ import annotations

from typing import Callable, Generic, Iterator, TypeVar

T = TypeVar("T")


class Registry(Generic[T]):
    def __init__(self, kind: str) -> None:
        self.kind = kind
        self._items: dict[str, T] = {}

    def register(self, name: str, item: T | None = None, *, replace: bool = False):
        """Register ``item`` under ``name``; usable directly or as a decorator."""

        def _add(obj: T) -> T:
            if name in self._items and not replace:
                raise KeyError(f"{self.kind} '{name}' already registered")
            self._items[name] = obj
            return obj

        if item is not None:
            return _add(item)
        return _add

    def get(self, name: str) -> T:
        try:
            return self._items[name]
        except KeyError:
            known = ", ".join(sorted(self._items)) or "none"
            raise KeyError(f"unknown {self.kind} '{name}' (known: {known})") from None

    def create(self, name: str, *args, **kwargs):
        factory = self.get(name)
        if not callable(factory):
            raise TypeError(f"{self.kind} '{name}' is not a factory")
        return factory(*args, **kwargs)  # type: ignore[operator]

    def names(self) -> list[str]:
        return sorted(self._items)

    def __contains__(self, name: object) -> bool:
        return name in self._items

    def __iter__(self) -> Iterator[str]:
        return iter(self.names())

    def __len__(self) -> int:
        return len(self._items)


Factory = Callable[..., T]
