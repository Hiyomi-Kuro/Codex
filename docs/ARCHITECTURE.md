# Architecture

## Modules

| Area | Files | Responsibility |
| --- | --- | --- |
| Protocol/registry | `protocol/CodexProtocol.kt`, `CodexToolCatalog.kt`, `CodexToolRegistry.kt`, `CodexExecutionQueue.kt`, `CodexStats.kt` | Catalog loading, schema validation/defaults, envelope, lanes, idempotency, cancellation, stats |
| UI model/selectors | `ui/UiModel.kt`, `CodexSelector.kt`, `UiRefRegistry.kt` | Pure node/snapshot model, compact/tree/diff formatting, legacy+JSON+XPath selectors, bounded frame/ref registry |
| Accessibility | `accessibility/UiTreeCollector.kt`, `bridge/CodexAccessibilityService.kt`, `CodexUiTools.kt`, `CodexObserveTool.kt` | Snapshot capture, node actions, ref validation, waits, unified observe, annotations |
| Vision/screen | `bridge/CodexScreenCapture.kt`, `CodexOcr.kt`, `CodexTemplateMatcher.kt`, `CodexFrameCache.kt`, `screen/*`, `bridge/CodexScreenTools.kt`, `CodexScreenRecorder.kt`, `CodexScreenStream.kt` | Screenshot/OCR/template matching, image diff, crop/thumbnail, media references, recording, loopback stream |
| Events | `event/CodexEventBus.kt`, `bridge/CodexAccessibilityService.kt` | Debounced/coalesced bounded event ring, subscriptions, long-poll, appeared/disappeared derivation |
| Workflow | `workflow/MiniYaml.kt`, `WorkflowModels.kt`, `WorkflowExpression.kt`, `WorkflowEngine.kt`, `bridge/CodexWorkflowRuntime.kt` | JSON/YAML parser/validator, pure execution engine, persistent definitions, async runs, schedules |
| System tools | `bridge/CodexAppTools.kt`, `CodexFileStore.kt`, `CodexDeviceTools.kt`, `CodexNetworkDisplayTools.kt`, `CodexLogcat.kt` | App, file, device, network, display, clipboard, logcat tools |
| Bridge I/O | `bridge/CodexBridgeReceiver.kt`, `CodexBridgeHandlers.kt`, `CodexLocalServer.kt` | DUMP-protected Broadcast entry, 155 handler registrations, optional loopback JSON-lines server |
| SDK/agent | `sdk/python`, `sdk/typescript`, `skills/android-control`, `scripts/generate_docs.py` | Clients, skill, generated docs/tools reference |

## Tool Pipeline

1. Broadcast receiver receives `op=tool`, `tool` and arguments (`arg64.*`, `args64`, `argsJson64`).
2. `CodexToolRegistry.execute` loads the catalog, validates/coerces arguments against JSON Schema and applies defaults.
3. `CodexExecutionQueue` selects a lane:
   - `ui`: single thread, serializes accessibility UI writes and UI actions.
   - `write`: single thread, serializes other mutating tools (file/app changes).
   - `read`: fixed 3-thread pool for read-only tools.
   - `async`: 2-thread pool for batch/workflow/control tools; child workflow steps call back through normal lanes.
4. Handler runs with a `CodexRequestContext` deadline/cancellation flag. Timeout/cancel interrupts the worker and returns structured `timeout`/`cancelled` with `outcomeUnknown=true` where side effects may have happened.
5. Registry merges the envelope while preserving legacy top-level fields and records `CodexStats`. Receiver persists final results in `CodexRequestStore` (`bridge.result`) and returns base64 JSON as Broadcast result data.

Idempotency/duplicate detection: the same `requestId` + identical arguments for idempotent tools returns the cached result (`deduplicated=true`) without re-execution; a different fingerprint returns `conflict`; a duplicate `requestId` for non-idempotent/mutating tools is rejected with `conflict` + `duplicateDetected=true` without re-execution. Mutating tools are never automatically retried.

## Frames, Refs and Coordinates

- `CodexDisplayGeometry`/`CodexCoordinateMath`/`CodexDisplayTransform` keep normalized `display`/`window` coordinate mapping and rotation-aware dimensions.
- `CodexFrameRegistry` stores short-lived geometry/fingerprint/window metadata (30 s TTL) for OCR/template/UI frames. Gestures validate frame geometry, package, fingerprint and window ID when a UI frame is used.
- `UiTreeCollector` builds an immutable `UiSnapshot` on the main thread from `rootInActiveWindow` (bounded depth/nodes) and assigns `e1..` refs. Only the snapshot data leaves the main thread; temporary `AccessibilityNodeInfo` references are never cached in refs.
- `UiRefRegistry` retains at most 12 recent snapshots for 30 s. Resolving a ref rebuilds a fresh snapshot and requires matching viewport/package/window ID/bounds/fingerprint and node identity; otherwise it throws `stale_reference`/`stale_frame`.

## Observation and Cache

`ui.observe`:
1. Captures geometry + accessibility snapshot, checks `targetPackage`.
2. Reuses `CodexFrameCache` only if the same frame ID, geometry and fingerprint are still valid (10 s TTL); otherwise captures via Accessibility screenshot (API 30+) or ADB `screencap` fallback.
3. Rebuilds a verification snapshot after capture and rejects the observation with `stale_frame` if UI/package/rotation/window changed during capture. Never mixes mismatched pixels and nodes.
4. Runs OCR on the same bitmap (`auto` skips OCR when Accessibility already has enough text), caches OCR keyed by region/language/size, renders Set-of-Marks annotation on a separate copy, saves media under app files (`screenshots/...`) and returns file references + optional SHA-256.

`CodexFrameCache` holds only one bitmap frame and recycles replaced bitmaps. Set-of-Marks `MarkSelector` deduplicates identical bounds/labels, skips invisible/tiny/full-screen containers, removes redundant labelled containers around smaller labelled children, and avoids overlapping label boxes.

## Events and Wait Strategy

`CodexAccessibilityService.onAccessibilityEvent` maps event types (`window_state_changed`, `windows_changed`, `foreground_package_changed`, `content_changed`, `text_changed`, `focus_changed`, `scrolled`, `rotation_changed` via `onConfigurationChanged`, `node_appeared`/`node_disappeared` via debounced snapshot diff). `CodexEventBus` provides bounded global/subscription buffers, filtering, debounce/merge, long-poll conditions and `awaitSequenceAfter` used by waits (`ui.wait`, `wait_changed`, `wait_stable`, `wait_appeared`, `wait_disappeared`, `wait_package`) with polling fallback.

## Workflow Engine

`WorkflowParser` parses JSON or a dependency-free YAML subset (`MiniYaml`) into typed steps (`ToolStep`, `IfStep`, `RepeatStep`, `ForEachStep`, `SetStep`, `AssertStep`, `ControlStep`). `WorkflowEngine` is Android-free and uses `WorkflowToolInvoker`; `CodexWorkflowRuntime` supplies an invoker that calls `CodexToolRegistry.executeChild` through the normal queue. Definitions live in `filesDir/codex-workflows/*.json`; run snapshots are memory-resident and persisted under `codex-workflow-runs` so a post-restart query reports `interrupted` rather than pretending to resume. Schedules use an in-process `ScheduledExecutorService` and explicitly report `durability=process` + Android background limitations.

## Storage, Safety and Persistence

- App files stay under `filesDir/codex-files` with canonical containment checks; destructive writes/deletes keep backups; chunked uploads are bounded (64 MiB max, 32 KiB chunks; media/video chunk reads up to 256 MiB) and SHA-256 verified; ZIP extraction rejects traversal/oversized entries.
- Media is written via `writeMedia` under `screenshots/` or `recordings/` and read in chunks via `file.read_chunk`; large Broadcast results are avoided.
- Receiver requires `android.permission.DUMP`. No root, cloud service, external server or MCP server is required.
- Optional local transports: `bridge.server_start` starts a token-protected JSON-lines server on `127.0.0.1` only; `screen.stream_start` starts an independent token-protected loopback socket stream (handshake `CODEXSTREAM <token>\n`; 4-byte BE header length + JSON header + 4-byte BE JPEG length + JPEG bytes). Neither accepts external network connections by default.
