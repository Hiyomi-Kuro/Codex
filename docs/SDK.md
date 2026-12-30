# Python and TypeScript SDKs

Both SDKs target this project's own protocol (Broadcast via ADB shell, optional loopback JSON server). They do not depend on MCP and do not re-implement Android operations.

## Python (`sdk/python`)

No third-party dependencies; Python 3.8+. Use from the repo:

```sh
export PYTHONPATH="$PWD/sdk/python"
python3 -m codex_android tools --category ui
python3 -m codex_android call ui.dump '{"mode":"compact","limit":80}'
python3 -m codex_android observe --screenshot --annotations --ocr auto
python3 -m codex_android file-get screenshots/example.png /tmp/example.png
```

Library usage:

```python
from codex_android import AndroidBridge

phone = AndroidBridge(serial="127.0.0.1:5555", timeout=65)
# Default transport: adb shell am broadcast -a com.kaori.codex.CODEX_BRIDGE ...
screen = phone.ui.observe(accessibility=True, screenshot=True, annotations=True, compact=True)
phone.ui.click(ref="e2", frame_id=screen.frame_id)     # snake_case -> frameId
print(screen.accessibility.text)
phone.download_media(screen, "/tmp/screen.png", path_key="path")
phone.close()
```

- **Result objects**: `BridgeResult` supports attribute access with snake_case/camelCase aliases (`result.frame_id` → `frameId`), `get`, `to_dict`, `to_json`; `bool(result)` reflects `ok` for response objects.
- **Discovery**: `list_tools(category=None) -> List[ToolInfo]`, `tool_names()`, `tool_info(name)`, `capabilities()`, `ping()`, `health()`, `stats()`.
- **Errors**: `stale_frame` → `StaleFrameError`, `stale_reference` → `StaleReferenceError`, `ambiguous_selector` → `AmbiguousSelectorError` (with `.candidates`), plus `InvalidArgumentError`, `BackendUnavailableError`, `PermissionDeniedError`, `RestrictedError`, `TimeoutError`, `CancelledError`, `ConflictError`, `BusyError`, `NotFoundError`, `WorkflowError`, etc. Pass `_raise_on_error=False` for raw results.
- **Calls**: `phone.ui.click(...)` dynamic namespaces (tools `ui.*`, `app.*`, `file.*`, `event.*`, `screen.*`, `workflow.*`, `bridge.*`, `tools.batch`, ...); `phone.call(tool, **kwargs)`, `phone.request(tool, dict, request_id=..., raise_on_error=..., timeout=...)`.
- **Request IDs/idempotency**: `_request_id=` lets callers supply a stable ID for idempotent tools; duplicates return `deduplicated=true`, mismatched args return `conflict`.
- **Chunked files/media**: `download_file(path, dest)`, `upload_file(path, source, overwrite=False)`, `download_media(result, dest)`, `save_screenshot(result, dest, annotated=False)`.
- **Batch/workflows**: `batch([...])` → `tools.batch`; `run_workflow(id/definition, variables=..., wait=...)`; `wait_workflow(run_id, timeout=..., raise_on_failure=...)`.
- **Events**: `with phone.subscribe_events("window_state,text", package="com.example.app") as sub: events = sub.poll(wait_ms=2000)`; iterator API `for event in sub:`.
- **Optional loopback**: `started = phone.bridge.server_start()` → `AndroidBridge(local_port=started.port, local_token=started.token)` after `adb forward tcp:<port> tcp:<port>`. Keep Broadcast as the default.
- **Custom transport**: pass `transport=` or `runner=` (callable `(argv, timeout) -> CommandResult`) for tests/alternate adb paths.

Run tests: `cd sdk/python && python3 -m unittest discover -s tests -v` (no device needed; fake runner + real loopback socket test).

## TypeScript (`sdk/typescript`)

Node 18+, ESM, only dev dependencies `typescript` and `@types/node`:

```sh
cd sdk/typescript
npm install
npm run build
npm test
```

```ts
import { AndroidBridge } from "codex-android-bridge";

const phone = new AndroidBridge({ serial: "127.0.0.1:5555" });
const screen = await phone.call("ui.observe", {
  accessibility: true, screenshot: true, annotations: true, compact: true,
});
await phone.call("ui.click", { ref: "e2", frame_id: screen.frame_id });
// Dynamic namespace helper is also available: await phone.ui.click(...)
await phone.close();
```

APIs mirror Python: `call/callRaw/request`, `listTools/toolNames/capabilities/health/stats/ping`, `batch`, `subscribeEvents` → `EventSubscription` (`poll`, `events()` async iterator, `close`), `runWorkflow/waitWorkflow`, `downloadFile/uploadFile/downloadMedia/saveScreenshot`, `AdbBroadcastTransport`, `LocalServerTransport`, structured `BridgeToolError` subclasses.

Argument keys are converted snake_case → camelCase; booleans serialize to `"true"`/`"false"`, objects/arrays to JSON strings; results support snake_case property aliases through a Proxy.

## Protocol Compatibility

Both SDKs:
- call `op=tool` with `argsJson64` (base64 JSON of arguments) and parse `data="<base64 response>"` from `am broadcast` output;
- verify response `ok` against `errorCode` and map structured exceptions;
- treat `executed` and `verified` separately and expose `outcomeUnknown` on timeout/cancel;
- support chunked transfer verification with SHA-256;
- never require cloud services or MCP.
