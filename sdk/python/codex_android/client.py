"""High-level Python client for the Codex Android Bridge."""

from __future__ import annotations

import base64
import hashlib
import json
import os
import time
from typing import Any, Dict, Iterable, Iterator, List, Mapping, Optional, Sequence, Tuple

from .errors import BridgeToolError, TimeoutError as BridgeTimeoutError, WorkflowError, error_for_code
from .result import BridgeResult, ToolInfo, to_camel
from .transport import AdbBroadcastTransport, CommandRunner, LocalServerTransport, Transport


def _serialize_arg(value: Any) -> Optional[str]:
    if value is None:
        return None
    if isinstance(value, bool):
        return "true" if value else "false"
    if isinstance(value, (dict, list, tuple)):
        return json.dumps(value, ensure_ascii=False, separators=(",", ":"))
    if isinstance(value, bytes):
        return base64.b64encode(value).decode("ascii")
    return str(value)


def normalize_args(args: Mapping[str, Any]) -> Dict[str, str]:
    result: Dict[str, str] = {}
    for key, value in args.items():
        serialized = _serialize_arg(value)
        if serialized is not None:
            result[to_camel(key)] = serialized
    return result


class _ToolNamespace:
    def __init__(self, bridge: "AndroidBridge", prefix: str):
        self._bridge = bridge
        self._prefix = prefix

    def __getattr__(self, name: str) -> Any:
        if name.startswith("_"):
            raise AttributeError(name)
        tool_name = f"{self._prefix}.{name}"

        def invoke(**kwargs: Any) -> BridgeResult:
            return self._bridge.call(tool_name, **kwargs)

        invoke.__name__ = name
        invoke.__doc__ = f"Invoke {tool_name} with keyword arguments."
        return invoke


class EventSubscription:
    """Iterator/poll helper for event.subscribe / event.poll / event.unsubscribe."""

    def __init__(
        self,
        bridge: "AndroidBridge",
        subscription_id: str,
        *,
        default_wait_ms: int = 1000,
        max_events: int = 100,
    ):
        self.bridge = bridge
        self.subscription_id = subscription_id
        self.default_wait_ms = default_wait_ms
        self.max_events = max_events
        self.closed = False
        self._last_seq: Optional[int] = None

    def poll(self, wait_ms: Optional[int] = None, max_events: Optional[int] = None) -> BridgeResult:
        kwargs: Dict[str, Any] = {
            "subscription_id": self.subscription_id,
            "wait_ms": self.default_wait_ms if wait_ms is None else wait_ms,
            "max_events": self.max_events if max_events is None else max_events,
        }
        if self._last_seq is not None:
            kwargs["since_seq"] = self._last_seq
        result = self.bridge.call("event.poll", **kwargs)
        if result.ok and result.count:
            self._last_seq = int(result.next_seq)
        return result

    def __iter__(self) -> Iterator[BridgeResult]:
        while not self.closed:
            result = self.poll()
            if not result.ok:
                break
            events = result.get("events") or []
            if not events:
                continue
            for event in events:
                yield event

    def close(self) -> None:
        if self.closed:
            return
        self.closed = True
        try:
            self.bridge.call("event.unsubscribe", subscription_id=self.subscription_id, _raise=False)
        except Exception:
            pass

    def __enter__(self) -> "EventSubscription":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()


class AndroidBridge:
    """Client for one Android device running the Codex bridge."""

    def __init__(
        self,
        transport: Optional[Transport] = None,
        *,
        adb_path: str = "adb",
        serial: Optional[str] = None,
        adb_args: Optional[Sequence[str]] = None,
        runner: Optional[CommandRunner] = None,
        timeout: float = 65.0,
        request_timeout_ms: Optional[int] = None,
        local_port: Optional[int] = None,
        local_token: Optional[str] = None,
        local_host: str = "127.0.0.1",
    ):
        if transport is not None:
            self._transport = transport
        elif local_port is not None and local_token is not None:
            self._transport = LocalServerTransport(
                local_port,
                local_token,
                host=local_host,
                timeout=timeout,
            )
        else:
            self._transport = AdbBroadcastTransport(
                adb_path=adb_path,
                serial=serial,
                adb_args=adb_args,
                runner=runner,
                timeout=timeout,
                request_timeout_ms=request_timeout_ms,
            )
        self.timeout = timeout

    # --- transport / generic calls -----------------------------------------

    def request(
        self,
        tool: str,
        args: Optional[Mapping[str, Any]] = None,
        *,
        request_id: Optional[str] = None,
        raise_on_error: bool = True,
        timeout: Optional[float] = None,
    ) -> BridgeResult:
        normalized = normalize_args(args or {})
        payload = self._transport.request(
            "tool",
            tool=tool,
            args=normalized,
            request_id=request_id,
            timeout=timeout or self.timeout,
        )
        result = BridgeResult(payload)
        if raise_on_error and not result.get("ok", False):
            code = str(result.get("errorCode") or "internal_error")
            message = str(result.get("error") or f"{tool} failed")
            raise error_for_code(code, message, payload)
        return result

    def call(self, tool: str, **kwargs: Any) -> BridgeResult:
        """Calls a tool with snake_case keyword arguments mapped to bridge camelCase args."""
        request_id = kwargs.pop("_request_id", None)
        raise_on_error = kwargs.pop("_raise_on_error", True)
        timeout = kwargs.pop("_timeout", None)
        return self.request(
            tool,
            kwargs,
            request_id=request_id,
            raise_on_error=raise_on_error,
            timeout=timeout,
        )

    def call_raw(self, tool: str, **kwargs: Any) -> BridgeResult:
        kwargs["_raise_on_error"] = False
        return self.call(tool, **kwargs)

    def __getattr__(self, name: str) -> Any:
        if name.startswith("_"):
            raise AttributeError(name)
        return _ToolNamespace(self, name)

    def close(self) -> None:
        self._transport.close()

    def __enter__(self) -> "AndroidBridge":
        return self

    def __exit__(self, exc_type: Any, exc: Any, tb: Any) -> None:
        self.close()

    # --- discovery / diagnostics ------------------------------------------

    def ping(self) -> BridgeResult:
        return BridgeResult(self._transport.request("ping", timeout=self.timeout))

    def tools_catalog_response(self) -> BridgeResult:
        return BridgeResult(self._transport.request("tools", timeout=self.timeout))

    def list_tools(self, category: Optional[str] = None) -> List[ToolInfo]:
        payload = self.tools_catalog_response()
        catalog = payload.get("catalog") or {}
        tools = catalog.get("tools") or []
        result = [ToolInfo.from_dict(item) for item in tools]
        if category:
            result = [tool for tool in result if tool.category == category]
        return result

    def tool_names(self) -> List[str]:
        payload = self.tools_catalog_response()
        return [str(name) for name in (payload.get("tools") or [])]

    def tool_info(self, name: str) -> Optional[ToolInfo]:
        for tool in self.list_tools():
            if tool.name == name:
                return tool
        return None

    def capabilities(self) -> BridgeResult:
        return self.call("bridge.capabilities")

    def health(self) -> BridgeResult:
        return self.call("bridge.health")

    def stats(self) -> BridgeResult:
        return self.call("bridge.stats")

    def cancel_request(self, request_id: str) -> BridgeResult:
        return self.call("bridge.cancel", request_id=request_id)

    def wait_for_request(self, request_id: str, timeout: float = 65.0, poll_interval: float = 0.2) -> BridgeResult:
        deadline = time.monotonic() + timeout
        while True:
            result = self.call("bridge.result", request_id=request_id, _raise_on_error=False)
            if not result.get("pending", False):
                return result
            if time.monotonic() >= deadline:
                raise BridgeTimeoutError(f"Request {request_id} did not finish within {timeout}s", code="timeout")
            time.sleep(poll_interval)

    # --- batch / workflows / events ---------------------------------------

    def batch(self, calls: Iterable[Any], continue_on_error: bool = False) -> BridgeResult:
        normalized: List[Dict[str, Any]] = []
        for item in calls:
            if isinstance(item, Mapping):
                tool = item.get("tool")
                args = item.get("args") or {}
            else:
                tool, args = item
            if not tool:
                raise ValueError("Batch item is missing tool")
            normalized.append({"tool": tool, "args": normalize_args(args)})
        return self.call("tools.batch", calls=normalized, continue_on_error=continue_on_error)

    def subscribe_events(self, types: Any = "all", **kwargs: Any) -> EventSubscription:
        poll_wait_ms = int(kwargs.pop("poll_wait_ms", 1000))
        max_poll_events = int(kwargs.pop("max_poll_events", 100))
        if isinstance(types, (list, tuple, set)):
            types = ",".join(str(item) for item in types)
        result = self.call("event.subscribe", types=types, **kwargs)
        subscription_id = str(result.get("subscriptionId"))
        return EventSubscription(
            self,
            subscription_id,
            default_wait_ms=poll_wait_ms,
            max_events=max_poll_events,
        )

    def run_workflow(
        self,
        workflow_id: Optional[str] = None,
        definition: Optional[str] = None,
        variables: Optional[Mapping[str, Any]] = None,
        *,
        wait: bool = False,
        wait_ms: int = 0,
        max_duration_ms: Optional[int] = None,
        _request_id: Optional[str] = None,
    ) -> BridgeResult:
        kwargs: Dict[str, Any] = {"wait": wait, "wait_ms": wait_ms}
        if workflow_id is not None:
            kwargs["id"] = workflow_id
        if definition is not None:
            kwargs["definition"] = definition
        if variables is not None:
            kwargs["variables"] = dict(variables)
        if max_duration_ms is not None:
            kwargs["max_duration_ms"] = max_duration_ms
        return self.call("workflow.run", _request_id=_request_id, **kwargs)

    def wait_workflow(
        self,
        run_id: str,
        *,
        timeout: float = 120.0,
        poll_interval: float = 0.25,
        include_results: bool = True,
        raise_on_failure: bool = False,
    ) -> BridgeResult:
        deadline = time.monotonic() + timeout
        while True:
            remaining_ms = max(0, min(2000, int((deadline - time.monotonic()) * 1000)))
            result = self.call(
                "workflow.status",
                run_id=run_id,
                include_results=include_results,
                wait_ms=remaining_ms,
            )
            status = str(result.get("status") or "")
            if status not in ("queued", "running", "paused"):
                if raise_on_failure and status in ("failed", "timeout", "cancelled"):
                    raise WorkflowError(
                        str(result.get("error") or f"Workflow {status}"),
                        code=str(result.get("errorCode") or "workflow_error"),
                        response=result.to_dict(),
                    )
                return result
            if time.monotonic() >= deadline:
                raise BridgeTimeoutError(f"Workflow {run_id} did not finish within {timeout}s", code="timeout")
            time.sleep(poll_interval)

    # --- file / media helpers ---------------------------------------------

    def read_file_chunk(self, path: str, offset: int = 0, length: int = 32768) -> BridgeResult:
        return self.call("file.read_chunk", path=path, offset=offset, length=length)

    def download_file(self, path: str, destination: str, *, chunk_size: int = 32768) -> Dict[str, Any]:
        offset = 0
        expected_sha = None
        size = None
        hash_obj = hashlib.sha256()
        parent = os.path.dirname(os.path.abspath(destination))
        if parent:
            os.makedirs(parent, exist_ok=True)
        temporary = destination + ".part"
        try:
            with open(temporary, "wb") as handle:
                while True:
                    result = self.read_file_chunk(path, offset, chunk_size)
                    raw = base64.b64decode(str(result.get("content64") or ""))
                    handle.write(raw)
                    hash_obj.update(raw)
                    offset = int(result.next_offset)
                    size = int(result.size)
                    expected_sha = result.get("sha256")
                    if result.eof:
                        break
            actual_sha = hash_obj.hexdigest()
            if expected_sha and actual_sha.lower() != str(expected_sha).lower():
                raise BridgeToolError("Downloaded file SHA-256 mismatch", code="io_error")
            os.replace(temporary, destination)
        except Exception:
            if os.path.exists(temporary):
                try:
                    os.remove(temporary)
                except OSError:
                    pass
            raise
        return {"path": destination, "size": size or os.path.getsize(destination), "sha256": expected_sha or actual_sha}

    def upload_file(
        self,
        path: str,
        source: str,
        *,
        overwrite: bool = False,
        chunk_size: int = 24000,
    ) -> BridgeResult:
        total_size = os.path.getsize(source)
        hash_obj = hashlib.sha256()
        with open(source, "rb") as handle:
            while True:
                block = handle.read(65536)
                if not block:
                    break
                hash_obj.update(block)
        sha256 = hash_obj.hexdigest()
        begin = self.call(
            "file.write_begin",
            path=path,
            size=total_size,
            overwrite=overwrite,
            sha256=sha256,
        )
        handle_id = str(begin.get("handle"))
        offset = 0
        try:
            with open(source, "rb") as handle:
                while True:
                    chunk = handle.read(chunk_size)
                    if not chunk:
                        break
                    self.call(
                        "file.write_chunk",
                        handle=handle_id,
                        content64=base64.b64encode(chunk).decode("ascii"),
                        offset=offset,
                    )
                    offset += len(chunk)
            if offset != total_size:
                raise BridgeToolError("Source file changed while uploading", code="io_error")
            return self.call("file.write_commit", handle=handle_id, sha256=sha256)
        except Exception:
            self.call("file.write_cancel", handle=handle_id, _raise_on_error=False)
            raise

    def download_media(self, result: Any, destination: str, *, path_key: str = "path") -> Dict[str, Any]:
        data = result.to_dict() if isinstance(result, BridgeResult) else dict(result)
        path = data.get(path_key)
        if not path:
            nested = data.get("annotations") or data.get("screenshot")
            if isinstance(nested, dict):
                path = nested.get("path")
        if not path:
            raise ValueError("Result does not contain a media file path")
        return self.download_file(str(path), destination)

    def save_screenshot(self, result: Any, destination: str, annotated: bool = False) -> Dict[str, Any]:
        data = result.to_dict() if isinstance(result, BridgeResult) else dict(result)
        key = "annotations" if annotated else "screenshot"
        nested = data.get(key)
        if isinstance(nested, dict) and nested.get("path"):
            return self.download_file(str(nested["path"]), destination)
        return self.download_media(data, destination)


__all__ = ["AndroidBridge", "EventSubscription", "normalize_args", "ToolInfo"]
