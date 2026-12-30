# Protocol

Protocol version: `1.0` (`protocolVersion` in every response and in `ping`/`tools`).

## Broadcast Entry (preserved)

- Action: `com.kaori.codex.CODEX_BRIDGE`
- Receiver: `com.kaori.codex.bridge.CodexBridgeReceiver`, protected by `android.permission.DUMP`.
- Operations (`op`):
  - `ping`: bridge/package/uid/protocolVersion/accessibilityConnected.
  - `tools`: legacy `tools` name array plus `toolCount` and full `catalog` (schemas/metadata).
  - `trace`: message64 delivery check.
  - `tool`: invokes `tool` through the registry.
- Extras:
  - `requestId`: optional `[A-Za-z0-9._-]{1,96}`; generated if absent.
  - `timeoutMs`: optional outer timeout (clamped 1 s..65 s in receiver; tool catalog timeout also applies).
  - `tool`: tool name.
  - Arguments: legacy `arg64.<name>` (base64 UTF-8 each) plus new `argsJson64` and `args64` (base64 of a JSON object whose values are converted to strings). Values from individual `arg64.*` override JSON object values. Empty base64 string is passed as `""`.
- Result: `setResultCode(0 if ok else 1)` and `setResultData(base64(JSON response))`. `am broadcast` prints `data="<base64>"`, parsed by both SDKs. Final responses are also persisted for `bridge.result` / a bounded TTL (30 min).

## Unified Response Envelope (flat, backward compatible)

All legacy fields (`ok`, `error`, `action`, `before`, `after`, `verification`, `changed`, OCR fields, etc.) remain at the top level. Added fields:

| Field | Type | Meaning |
| --- | --- | --- |
| `requestId` | string | Echoed request identifier |
| `protocolVersion` | string | `1.0` |
| `tool` | string | Tool/operation name |
| `status` | string | `ok`, `pending`, `timeout`, `cancelled`, `error`, or workflow status |
| `executed` | bool/null | Command/gesture dispatched/accepted; `null` when outcome is unknown after timeout/cancel |
| `verified` | bool | Post-action evidence confirmed (never true solely because dispatch succeeded) |
| `durationMs` | number | Handler/total elapsed ms |
| `backend` | string | Backend that executed the tool (`accessibility`, `adb`, `android`, `storage`, `mlkit`, `workflow`, `package_installer`, `bridge`, ...) |
| `frameId` | string/null | Frame metadata when applicable |
| `error` | string/null | Legacy human-readable error |
| `errorCode` | string/null | Structured code (see [ERRORS.md](ERRORS.md)) |
| `outcomeUnknown` | bool | Present on timeout/cancel; side-effect result cannot be assumed |

Pending workflows/pickers use `pending=true` and `status="pending"`; poll with `workflow.status`, `file.result`, or `bridge.result`.

## Validation and Idempotency

- `CodexToolCatalog` is the single source of truth (`app/src/main/assets/tool-catalog.json`) loaded from assets by `CodexToolRegistry`; `tools`/`bridge.server` return it dynamically and `docs/TOOLS.md` is generated from the same file.
- Schema validation supports required fields, string/integer/number/boolean/object/array types, enum, min/max, length, regex pattern, array item counts and nested object/array checks. Defaults from the catalog are applied before handler execution.
- `requestId` tracking applies to all tools: identical tool+args fingerprint for an idempotent tool returns the cached result with `deduplicated=true`; different args with the same `requestId` returns `conflict`; a duplicate `requestId` for a non-idempotent/mutating tool (click, uninstall, writes, batch, etc.) is rejected with `conflict` + `duplicateDetected=true` instead of being executed again. Use a new `requestId` for a deliberate new action.

## Execution Lanes

`ui` (single), `write` (single), `read` (3 concurrent), `async` (2 concurrent). `tools.batch`/`workflow.run` run on `async`; workflow steps invoke normal lanes using child request IDs (`<parent>:<step>:<shortid>`). Cancellation (`bridge.cancel` / `workflow.cancel`) sets the cooperative flag and cancels the active future.

## Large Results and Media

- File reads > 32 KiB return metadata + `chunked=true`; read with `file.read_chunk` (`offset`, `length<=32768`, `content64`, `eof`, `sha256`).
- Chunked uploads: `file.write_begin` → `file.write_chunk` (≤32 KiB) → `file.write_commit` (`sha256`) / `file.write_cancel`.
- ADB shell large output returns `outputHandle`; read with `adb.result_chunk` (`stream=stdout|stderr`).
- Screenshots/recordings are saved under app storage and returned as `{path,size,sha256,width,height,format,...}`; `inline=true` adds `content64` only for small (≤32 KiB) media.

## Optional Loopback JSON-Lines Server

Opt-in via `bridge.server_start` (binds `127.0.0.1` only, random token). Request line:

```json
{"token":"<token>","requestId":"optional","tool":"ui.dump","args":{"mode":"compact"}}
```

or `{"token":"...","op":"tools"}` / `{"op":"ping"}`. One JSON response per line with the same envelope. Stop with `bridge.server_stop`; status never reveals the token unless `revealToken=true`. From Termux Ubuntu use `adb forward tcp:<local> tcp:<devicePort>`; no external network exposure.

## Loopback Screen Stream Protocol

`screen.stream_start` returns `{host:"127.0.0.1", port, token, fps, maxDimension, quality, protocol:"codex-screen-stream/1"}`. Client connects to loopback (after `adb forward`), sends `CODEXSTREAM <token>\n`, receives `{"ok":true,"protocol":"codex-screen-stream/1"}\n`, then repeated frames: `4-byte big-endian header length | JSON header | 4-byte big-endian JPEG length | JPEG bytes`. Max 4 clients; tokens are not broadcast; frames are never sent over Broadcast.

## Android Permissions & Gates

- Receiver: `android.permission.DUMP` (only shell/root/adb can send).
- Manifest additions: `ACCESS_NETWORK_STATE`, `ACCESS_WIFI_STATE`, `REQUEST_INSTALL_PACKAGES` (install still shows system UI as required).
- Accessibility service retains `canRetrieveWindowContent`, `canPerformGestures`, `canTakeScreenshot`; `FLAG_SECURE` and protected content are never bypassed.
