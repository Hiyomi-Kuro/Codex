"""Result wrappers with attribute access and JSON conveniences."""

from __future__ import annotations

import json
import re
from dataclasses import dataclass
from typing import Any, Dict, Iterator, List, Mapping, Optional

_SNAKE_RE = re.compile(r"([a-z0-9])([A-Z])")


def to_camel(name: str) -> str:
    if "_" not in name:
        return name
    parts = name.split("_")
    return parts[0] + "".join(part[:1].upper() + part[1:] for part in parts[1:])


def to_snake(name: str) -> str:
    return _SNAKE_RE.sub(r"\1_\2", name).lower()


class BridgeResult:
    """Mapping/attribute view over a bridge JSON response.

    Supports both camelCase response keys and snake_case Python attributes:
    `result.frame_id` resolves `frameId`.
    """

    def __init__(self, payload: Optional[Mapping[str, Any]] = None):
        self._data: Dict[str, Any] = dict(payload or {})

    def _resolve_key(self, name: str) -> Optional[str]:
        if name in self._data:
            return name
        camel = to_camel(name)
        if camel in self._data:
            return camel
        return None

    def __getattr__(self, name: str) -> Any:
        if name.startswith("_"):
            raise AttributeError(name)
        key = self._resolve_key(name)
        if key is None:
            raise AttributeError(f"BridgeResult has no field {name!r}")
        return _wrap(self._data[key])

    def __getitem__(self, key: str) -> Any:
        return _wrap(self._data[key])

    def __contains__(self, key: object) -> bool:
        return isinstance(key, str) and self._resolve_key(key) is not None

    def get(self, key: str, default: Any = None) -> Any:
        resolved = self._resolve_key(key)
        if resolved is None:
            return default
        return _wrap(self._data[resolved])

    def keys(self) -> Any:
        return self._data.keys()

    def items(self) -> Iterator[Any]:
        for key, value in self._data.items():
            yield key, _wrap(value)

    def values(self) -> Iterator[Any]:
        for value in self._data.values():
            yield _wrap(value)

    def to_dict(self) -> Dict[str, Any]:
        return json.loads(json.dumps(self._data, ensure_ascii=False))

    def to_json(self, indent: Optional[int] = None) -> str:
        return json.dumps(self._data, ensure_ascii=False, indent=indent)

    def __bool__(self) -> bool:
        if "ok" in self._data:
            return bool(self._data["ok"])
        return bool(self._data)

    def __repr__(self) -> str:
        return f"BridgeResult({self._data!r})"

    def __str__(self) -> str:
        return self.to_json(indent=2)


class BridgeList(list):
    """List of wrapped values with convenience return semantics."""


def _wrap(value: Any) -> Any:
    if isinstance(value, Mapping):
        return BridgeResult(value)
    if isinstance(value, list):
        return BridgeList(_wrap(item) for item in value)
    return value


@dataclass(frozen=True)
class ToolInfo:
    name: str
    category: str
    summary: str
    description: str
    params: Dict[str, Any]
    defaults: Dict[str, Any]
    backends: List[str]
    min_sdk: Optional[int]
    timeout_ms: int
    mutating: bool
    cancellable: bool
    idempotent: bool
    lane: str
    tags: List[str]
    raw: Dict[str, Any]

    @classmethod
    def from_dict(cls, data: Mapping[str, Any]) -> "ToolInfo":
        if hasattr(data, "to_dict"):
            raw = data.to_dict()  # type: ignore[attr-defined]
        else:
            raw = json.loads(json.dumps(dict(data), ensure_ascii=False))
        return cls(
            name=str(raw.get("name", "")),
            category=str(raw.get("category", "")),
            summary=str(raw.get("summary", "")),
            description=str(raw.get("description", "")),
            params=dict(raw.get("params") or {}),
            defaults=dict(raw.get("defaults") or {}),
            backends=list(raw.get("backends") or []),
            min_sdk=raw.get("minSdk"),
            timeout_ms=int(raw.get("timeoutMs") or 0),
            mutating=bool(raw.get("mutating", False)),
            cancellable=bool(raw.get("cancellable", False)),
            idempotent=bool(raw.get("idempotent", False)),
            lane=str(raw.get("lane", "")),
            tags=list(raw.get("tags") or []),
            raw=raw,
        )
