# Error Codes and Recovery

Bridge responses keep legacy `ok`, `error`, `executed`, `verified`, `action` fields and add `protocolVersion`, `requestId`, `tool`, `durationMs`, `backend`, `frameId`, `errorCode`, `status`.

| errorCode | Meaning | Recovery |
| --- | --- | --- |
| `invalid_argument` | Missing/ill-typed/out-of-range argument | Read the tool schema in `tools.md`; fix argument names (camelCase) and types. |
| `unknown_tool` | Tool not in catalog | List tools with `tools` / `bridge_tools.py`; check spelling. |
| `unsupported_operation` / `unsupported_sdk` | OS/backend cannot perform tool on this Android version | Check `minSdk` and `backends`; choose an available backend. |
| `accessibility_unavailable` | Codex accessibility service not connected | Enable the service in Android Accessibility settings; rerun `check_bridge.py`. |
| `accessibility_error` | Accessibility action rejected or targetPackage mismatch | Inspect `expectedPackage`/`actualPackage`; refresh UI state. |
| `stale_frame` | `frameId` expired, UI/window/rotation/package changed, or unknown frame | Capture a fresh `ui.observe`/`ui.dump` frame; never reuse old coordinates. |
| `stale_reference` | `ref` no longer matches a visible node | Re-observe and use the new `ref` + `frameId`. |
| `not_found` | Selector/path/run/subscription not found | Verify selector, path, runId, or subscription lifetime. |
| `ambiguous_selector` | Multiple nodes matched | Response includes `candidates`; add `index`, relative selectors, or use `ref`. |
| `not_editable` / `not_actionable` | Node lacks editable/scrollable/click action | Pick the correct child/parent or use coordinate gesture. |
| `backend_unavailable` | ADB/Shizuku/PackageInstaller/recording backend unavailable | Check `adb.status`, `shizuku.status`, device connection. |
| `permission_denied` | Permission/confirmation required (e.g. `app.clear_data`) | Request user/permission or set explicit confirm. |
| `restricted` | Android background restriction (e.g. clipboard on Android 10+) | Bring app to foreground or use supported alternative; do not fake data. |
| `timeout` | Tool/step/workflow timeout | Check device load; increase supported timeout or simplify; `outcomeUnknown` may be true for side-effecting calls. |
| `cancelled` | Request/workflow cancelled | Confirm desired state; do not assume rollback. |
| `conflict` / `busy` | Duplicate request ID with different args, active recording/stream, too many runs | Use a new requestId or wait for running operation. |
| `limit_exceeded` | Loop/step/result limit exceeded | Reduce loop count, split work, paginate. |
| `assertion_failed` | Workflow `assert` failed | Inspect workflow results and current UI. |
| `workflow_error` | Workflow parse/execution/state error | Run `workflow.validate`; inspect `workflow.status`. |
| `io_error` | File/media IO failure | Check path containment, size limits, chunked upload. |
| `internal_error` | Unexpected failure | Collect `bridge.health`, `logcat.query`, retry once if safe. |

`executed` means the command/gesture was dispatched/completed; `verified` means post-action evidence was observed. For timeouts/cancellation of side-effecting actions, `outcomeUnknown=true` means the outcome cannot be assumed.
