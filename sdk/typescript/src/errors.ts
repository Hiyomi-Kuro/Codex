/** Structured errors mapped from Codex Bridge errorCode values. */

export class BridgeError extends Error {
  readonly code: string;
  readonly response: Record<string, any>;

  constructor(message: string, code = "bridge_error", response: Record<string, any> = {}) {
    super(message);
    this.name = new.target.name;
    this.code = code;
    this.response = response;
  }
}

export class BridgeTransportError extends BridgeError {
  readonly stdout: string;
  readonly stderr: string;
  readonly returncode?: number | null;

  constructor(
    message: string,
    options: { stdout?: string; stderr?: string; returncode?: number | null } = {},
  ) {
    super(message, "transport_error");
    this.stdout = options.stdout ?? "";
    this.stderr = options.stderr ?? "";
    this.returncode = options.returncode;
  }
}

export class BridgeToolError extends BridgeError {
  readonly details: Record<string, any>;

  constructor(
    message: string,
    code = "internal_error",
    response: Record<string, any> = {},
    details: Record<string, any> = {},
  ) {
    super(message, code, response);
    this.details = details ?? {};
  }
}

export class InvalidArgumentError extends BridgeToolError {}
export class UnknownToolError extends BridgeToolError {}
export class UnsupportedSdkError extends BridgeToolError {}
export class StaleFrameError extends BridgeToolError {}
export class StaleReferenceError extends BridgeToolError {}
export class NotFoundError extends BridgeToolError {}
export class BridgeTimeoutError extends BridgeToolError {}
export class CancelledError extends BridgeToolError {}
export class PermissionDeniedError extends BridgeToolError {}
export class RestrictedError extends BridgeToolError {}
export class BackendUnavailableError extends BridgeToolError {}
export class ConflictError extends BridgeToolError {}
export class BusyError extends BridgeToolError {}
export class LimitExceededError extends BridgeToolError {}
export class AssertionFailedError extends BridgeToolError {}
export class WorkflowError extends BridgeToolError {}

export class AmbiguousSelectorError extends BridgeToolError {
  readonly candidates: any[];
  constructor(message: string, response: Record<string, any> = {}) {
    super(message, "ambiguous_selector", response, response.details ?? {});
    this.candidates = response.candidates ?? [];
  }
}

type ErrorCtor = new (
  message: string,
  code?: string,
  response?: Record<string, any>,
  details?: Record<string, any>,
) => BridgeToolError;

export function errorForCode(
  code: string,
  message: string,
  response: Record<string, any> = {},
): BridgeToolError {
  if (code === "ambiguous_selector") return new AmbiguousSelectorError(message, response);
  const map: Record<string, ErrorCtor> = {
    invalid_argument: InvalidArgumentError,
    unknown_tool: UnknownToolError,
    unsupported_operation: UnsupportedSdkError,
    unsupported_sdk: UnsupportedSdkError,
    accessibility_unavailable: BackendUnavailableError,
    accessibility_error: BridgeToolError,
    stale_frame: StaleFrameError,
    stale_reference: StaleReferenceError,
    not_found: NotFoundError,
    not_editable: BridgeToolError,
    not_actionable: BridgeToolError,
    backend_unavailable: BackendUnavailableError,
    permission_denied: PermissionDeniedError,
    restricted: RestrictedError,
    timeout: BridgeTimeoutError,
    cancelled: CancelledError,
    conflict: ConflictError,
    busy: BusyError,
    limit_exceeded: LimitExceededError,
    assertion_failed: AssertionFailedError,
    workflow_error: WorkflowError,
    io_error: BridgeToolError,
    internal_error: BridgeToolError,
  };
  const ctor = map[code] ?? BridgeToolError;
  return new ctor(message, code, response, response.details ?? {});
}
