"""Lightweight Python SDK for the local Codex Android Bridge Broadcast protocol."""

from .client import AndroidBridge, EventSubscription
from .errors import (
    AmbiguousSelectorError,
    AssertionFailedError,
    BackendUnavailableError,
    BridgeError,
    BridgeToolError,
    BridgeTransportError,
    BusyError,
    CancelledError,
    ConflictError,
    InvalidArgumentError,
    LimitExceededError,
    NotFoundError,
    PermissionDeniedError,
    RestrictedError,
    StaleFrameError,
    StaleReferenceError,
    TimeoutError,
    UnknownToolError,
    UnsupportedSdkError,
    WorkflowError,
    error_for_code,
)
from .result import BridgeResult, ToolInfo
from .transport import (
    AdbBroadcastTransport,
    CommandResult,
    LocalServerTransport,
    Transport,
)

__all__ = [
    "AndroidBridge",
    "EventSubscription",
    "BridgeResult",
    "ToolInfo",
    "Transport",
    "AdbBroadcastTransport",
    "LocalServerTransport",
    "CommandResult",
    "BridgeError",
    "BridgeToolError",
    "BridgeTransportError",
    "InvalidArgumentError",
    "UnknownToolError",
    "UnsupportedSdkError",
    "StaleFrameError",
    "StaleReferenceError",
    "AmbiguousSelectorError",
    "NotFoundError",
    "TimeoutError",
    "CancelledError",
    "PermissionDeniedError",
    "RestrictedError",
    "BackendUnavailableError",
    "ConflictError",
    "BusyError",
    "LimitExceededError",
    "AssertionFailedError",
    "WorkflowError",
    "error_for_code",
]

__version__ = "1.0.0"
