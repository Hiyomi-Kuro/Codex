# Error Codes

Every failure response contains legacy `error` (string) and structured `errorCode` (string). The same table is included in `skills/android-control/references/errors.md` for agents.

| errorCode | Typical cause | Recovery |
| --- | --- | --- |
| `invalid_argument` | Missing/unknown type/out-of-range/enum/pattern failure | Read `docs/TOOLS.md` schema and fix argument names/types |
| `unknown_tool` | Tool not registered/cataloged | Use `tools`/`bridge_tools.py` to list tools |
| `unsupported_operation` / `unsupported_sdk` | Operation or Android API not supported | Check `minSdk`, use another backend/API |
| `accessibility_unavailable` | Accessibility service not connected | Enable Codex accessibility service |
| `accessibility_error` | Node action rejected / targetPackage mismatch | Inspect package/window; refresh observation |
| `stale_frame` | Frame expired/UI/window/rotation/package changed | Re-observe; do not reuse coordinates |
| `stale_reference` | Ref no longer points to same visible node | Re-observe and use new `ref` + `frameId` |
| `not_found` | Selector/path/run/subscription/session missing | Verify resource and lifetime |
| `ambiguous_selector` | Multiple matches | Response has `candidates`; add `index`/relative selector/ref |
| `not_editable` / `not_actionable` | Node lacks editable/scrollable/click action | Choose correct node or coordinate gesture |
| `backend_unavailable` | ADB/Shizuku/PackageInstaller/capture backend unavailable | Check `adb.status`, `shizuku.status`, permissions |
| `permission_denied` | Explicit confirmation/permission missing | Request permission or `confirm=true` where documented |
| `restricted` | Android background restriction (e.g. clipboard Android 10+) | Bring app foreground / use supported path; never fake data |
| `timeout` | Tool/step/workflow deadline exceeded | Check `outcomeUnknown`, inspect state before retrying |
| `cancelled` | Request/workflow cancelled/interrupted | Check actual state; no automatic rollback |
| `conflict` / `busy` | Duplicate requestId with different args, active recording/stream, too many runs | Use new requestId or wait |
| `limit_exceeded` | Loop/step/result limits exceeded | Reduce loop count/split/paginate |
| `assertion_failed` | Workflow `assert` failed | Inspect workflow results and UI |
| `workflow_error` | Workflow parse/execution/state failure | `workflow.validate`, `workflow.status` |
| `io_error` | File/media IO failure, SHA-256/size mismatch, zip limits | Check path, size and chunk integrity |
| `internal_error` | Unexpected error | Collect `bridge.health`, `bridge.stats`, `logcat.query` |
