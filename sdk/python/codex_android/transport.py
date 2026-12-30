"""Transports for the Broadcast protocol and optional loopback JSON-lines server."""

from __future__ import annotations

import base64
import json
import os
import re
import socket
import subprocess
import uuid
from dataclasses import dataclass
from typing import Any, Callable, Dict, List, Mapping, Optional, Sequence

from .errors import BridgeTransportError

BROADCAST_ACTION = "com.kaori.codex.CODEX_BRIDGE"
_DATA_RE = re.compile(r'data="([^"]*)"')
_DATA_PLAIN_RE = re.compile(r"data=([^\s,]+)")


@dataclass
class CommandResult:
    returncode: int
    stdout: str
    stderr: str


CommandRunner = Callable[[Sequence[str], float], CommandResult]


def _default_runner(argv: Sequence[str], timeout: float) -> CommandResult:
    try:
        completed = subprocess.run(
            list(argv),
            capture_output=True,
            text=True,
            timeout=timeout,
            check=False,
        )
        return CommandResult(completed.returncode, completed.stdout or "", completed.stderr or "")
    except subprocess.TimeoutExpired as exc:
        raise BridgeTransportError(f"adb command timed out after {timeout}s") from exc
    except FileNotFoundError as exc:
        raise BridgeTransportError(f"adb executable not found: {argv[0]}") from exc
    except OSError as exc:
        raise BridgeTransportError(f"Unable to run adb: {exc}") from exc


class Transport:
    def request(
        self,
        op: str,
        *,
        tool: Optional[str] = None,
        args: Optional[Mapping[str, str]] = None,
        request_id: Optional[str] = None,
        timeout: float = 65.0,
    ) -> Dict[str, Any]:
        raise NotImplementedError

    def close(self) -> None:
        pass


class AdbBroadcastTransport(Transport):
    """Invokes `adb shell am broadcast` against the DUMP-protected receiver."""

    def __init__(
        self,
        adb_path: str = "adb",
        serial: Optional[str] = None,
        *,
        adb_args: Optional[Sequence[str]] = None,
        runner: Optional[CommandRunner] = None,
        timeout: float = 65.0,
        request_timeout_ms: Optional[int] = None,
    ):
        self.adb_path = adb_path
        self.serial = serial
        self.adb_args = list(adb_args or [])
        self.runner = runner or _default_runner
        self.timeout = timeout
        self.request_timeout_ms = request_timeout_ms

    def build_command(
        self,
        op: str,
        *,
        tool: Optional[str] = None,
        args: Optional[Mapping[str, str]] = None,
        request_id: Optional[str] = None,
    ) -> List[str]:
        request_id = request_id or ("py-" + uuid.uuid4().hex[:20])
        command: List[str] = [self.adb_path]
        if self.serial:
            command += ["-s", self.serial]
        command += self.adb_args
        command += [
            "shell",
            "am",
            "broadcast",
            "-a",
            BROADCAST_ACTION,
            "--es",
            "op",
            op,
            "--es",
            "requestId",
            request_id,
        ]
        if tool:
            command += ["--es", "tool", tool]
        if args:
            encoded = base64.b64encode(
                json.dumps(dict(args), ensure_ascii=False, separators=(",", ":")).encode("utf-8")
            ).decode("ascii")
            command += ["--es", "argsJson64", encoded]
        if self.request_timeout_ms:
            command += ["--es", "timeoutMs", str(int(self.request_timeout_ms))]
        return command

    def request(
        self,
        op: str,
        *,
        tool: Optional[str] = None,
        args: Optional[Mapping[str, str]] = None,
        request_id: Optional[str] = None,
        timeout: float = 65.0,
    ) -> Dict[str, Any]:
        command = self.build_command(op, tool=tool, args=args, request_id=request_id)
        result = self.runner(command, timeout or self.timeout)
        output = ((result.stdout or "") + "\n" + (result.stderr or "")).strip()
        match = _DATA_RE.search(output) or _DATA_PLAIN_RE.search(output)
        if not match:
            raise BridgeTransportError(
                "am broadcast produced no result data; check DUMP permission, receiver package and adb connection",
                stdout=result.stdout,
                stderr=result.stderr,
                returncode=result.returncode,
            )
        try:
            decoded = base64.b64decode(match.group(1), validate=True).decode("utf-8")
            payload = json.loads(decoded)
        except Exception as exc:
            raise BridgeTransportError(
                f"Unable to decode bridge result data: {exc}",
                stdout=result.stdout,
                stderr=result.stderr,
                returncode=result.returncode,
            ) from exc
        if not isinstance(payload, dict):
            raise BridgeTransportError("Bridge returned a non-object response")
        return payload


class LocalServerTransport(Transport):
    """Optional persistent JSON-lines transport to the loopback bridge server.

    Use `adb forward tcp:<local> tcp:<devicePort>` so 127.0.0.1:<local> forwards
    to the app's loopback-only server. The auth token comes from bridge.server_start.
    """

    def __init__(self, port: int, token: str, *, host: str = "127.0.0.1", timeout: float = 65.0):
        self.host = host
        self.port = int(port)
        self.token = token
        self.timeout = timeout
        self._sock: Optional[socket.socket] = None
        self._file = None

    def _connect(self) -> None:
        if self._sock is not None:
            return
        try:
            self._sock = socket.create_connection((self.host, self.port), timeout=self.timeout)
            self._file = self._sock.makefile("rwb")
        except OSError as exc:
            self._sock = None
            self._file = None
            raise BridgeTransportError(f"Unable to connect to loopback bridge {self.host}:{self.port}: {exc}") from exc

    def request(
        self,
        op: str,
        *,
        tool: Optional[str] = None,
        args: Optional[Mapping[str, str]] = None,
        request_id: Optional[str] = None,
        timeout: float = 65.0,
    ) -> Dict[str, Any]:
        self._connect()
        assert self._sock is not None and self._file is not None
        payload: Dict[str, Any] = {
            "token": self.token,
            "requestId": request_id or ("py-" + uuid.uuid4().hex[:20]),
        }
        if op in ("tools", "ping"):
            payload["op"] = op
        else:
            payload["tool"] = tool
            payload["args"] = dict(args or {})
        data = json.dumps(payload, ensure_ascii=False, separators=(",", ":")) + "\n"
        try:
            self._sock.settimeout(timeout or self.timeout)
            self._file.write(data.encode("utf-8"))
            self._file.flush()
            line = self._file.readline()
            if not line:
                raise BridgeTransportError("Loopback bridge closed the connection")
            return json.loads(line.decode("utf-8"))
        except BridgeTransportError:
            self.close()
            raise
        except Exception as exc:
            self.close()
            raise BridgeTransportError(f"Loopback bridge request failed: {exc}") from exc

    def close(self) -> None:
        try:
            if self._file is not None:
                self._file.close()
        finally:
            self._file = None
        try:
            if self._sock is not None:
                self._sock.close()
        finally:
            self._sock = None
