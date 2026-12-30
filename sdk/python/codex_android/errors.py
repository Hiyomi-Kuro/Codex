"""Structured exceptions mapped from Codex Bridge errorCode values."""

from __future__ import annotations

from typing import Any, Dict, Optional


class BridgeError(Exception):
    """Base exception for bridge transport and tool failures."""

    def __init__(self, message: str, *, code: str = "bridge_error", response: Optional[Dict[str, Any]] = None):
        super().__init__(message)
        self.message = message
        self.code = code
        self.response = response or {}

    def __str__(self) -> str:
        if self.code and self.code != "bridge_error":
            return f"[{self.code}] {self.message}"
        return self.message


class BridgeTransportError(BridgeError):
    """Raised when the ADB broadcast or local socket transport fails."""

    def __init__(self, message: str, *, stdout: str = "", stderr: str = "", returncode: Optional[int] = None):
        super().__init__(message, code="transport_error")
        self.stdout = stdout
        self.stderr = stderr
        self.returncode = returncode


class BridgeToolError(BridgeError):
    """Raised when a bridge tool returns ok=false."""

    def __init__(
        self,
        message: str,
        *,
        code: str = "internal_error",
        response: Optional[Dict[str, Any]] = None,
        details: Optional[Dict[str, Any]] = None,
    ):
        super().__init__(message, code=code, response=response)
        self.details = details or {}


class InvalidArgumentError(BridgeToolError):
    pass


class UnknownToolError(BridgeToolError):
    pass


class UnsupportedSdkError(BridgeToolError):
    pass


class StaleFrameError(BridgeToolError):
    pass


class StaleReferenceError(BridgeToolError):
    pass


class AmbiguousSelectorError(BridgeToolError):
    def __init__(self, message: str, *, response: Optional[Dict[str, Any]] = None, details: Optional[Dict[str, Any]] = None):
        super().__init__(message, code="ambiguous_selector", response=response, details=details)
        self.candidates = (response or {}).get("candidates", [])


class NotFoundError(BridgeToolError):
    pass


class TimeoutError(BridgeToolError):
    pass


class CancelledError(BridgeToolError):
    pass


class PermissionDeniedError(BridgeToolError):
    pass


class RestrictedError(BridgeToolError):
    pass


class BackendUnavailableError(BridgeToolError):
    pass


class ConflictError(BridgeToolError):
    pass


class BusyError(BridgeToolError):
    pass


class LimitExceededError(BridgeToolError):
    pass


class AssertionFailedError(BridgeToolError):
    pass


class WorkflowError(BridgeToolError):
    pass


_CODE_MAP = {
    "invalid_argument": InvalidArgumentError,
    "unknown_tool": UnknownToolError,
    "unsupported_operation": UnsupportedSdkError,
    "unsupported_sdk": UnsupportedSdkError,
    "accessibility_unavailable": BackendUnavailableError,
    "accessibility_error": BridgeToolError,
    "stale_frame": StaleFrameError,
    "stale_reference": StaleReferenceError,
    "not_found": NotFoundError,
    "ambiguous_selector": AmbiguousSelectorError,
    "not_editable": BridgeToolError,
    "not_actionable": BridgeToolError,
    "backend_unavailable": BackendUnavailableError,
    "permission_denied": PermissionDeniedError,
    "restricted": RestrictedError,
    "timeout": TimeoutError,
    "cancelled": CancelledError,
    "conflict": ConflictError,
    "busy": BusyError,
    "limit_exceeded": LimitExceededError,
    "assertion_failed": AssertionFailedError,
    "workflow_error": WorkflowError,
    "io_error": BridgeToolError,
    "internal_error": BridgeToolError,
}


def error_for_code(code: str, message: str, response: Optional[Dict[str, Any]] = None) -> BridgeToolError:
    """Builds the structured exception subclass for a bridge errorCode."""

    cls = _CODE_MAP.get(code, BridgeToolError)
    details = (response or {}).get("details")
    if cls is AmbiguousSelectorError:
        return AmbiguousSelectorError(message, response=response, details=details)
    return cls(message, code=code, response=response, details=details)
