---
name: android-control
description: Control an Android device through the local Codex Android Bridge (Accessibility, ADB, Shizuku, OCR, workflows, screen capture) from Termux Ubuntu or a host shell.
---

# Android Control with Codex Android Bridge

Use this skill when a task requires observing or operating an Android device through the `com.kaori.codex` bridge. The bridge is a local-first runtime (not an AI chat client, not MCP).

## Quick Start

1. Confirm the bridge is reachable:
   ```sh
   adb devices                     # expect 127.0.0.1:5555 device
   PYTHONPATH=sdk/python python3 skills/android-control/scripts/check_bridge.py
   ```
   In Termux Ubuntu, `phone_adb.sh` normally starts the local adb server and connects `127.0.0.1:5555`.
2. Discover tools/capabilities before guessing arguments:
   ```sh
   PYTHONPATH=sdk/python python3 skills/android-control/scripts/bridge_tools.py --category ui
   ```
3. Prefer one `ui.observe` call over several `ui.dump`/screenshot/OCR calls:
   ```python
   from codex_android import AndroidBridge
   phone = AndroidBridge()
   frame = phone.ui.observe(accessibility=True, screenshot=True, annotations=True, compact=True)
   phone.ui.click(ref="e2", frame_id=frame.frame_id)
   ```
4. Verify mutations with the returned `executed`/`verified` fields plus a fresh `ui.observe` or `ui.diff`; never treat dispatch alone as success.

See `references/tools.md` for the complete generated tool catalog (JSON Schemas, defaults, backends, limits), `references/recipes.md` for common flows, and `references/errors.md` for error codes and recovery.

## Core Rules

- **Frames and refs are short-lived.** Pass `frameId` when using `ref`; a changed package/window/rotation/fingerprint returns `stale_frame`/`stale_reference`. Re-observe instead of retrying stale coordinates.
- **Selectors:** legacy `text`/`description`/`resource`/`className` with `fuzzy`/`mode`; structured `selector` JSON; XPath subset (`//Button[@text='搜索']`). Ambiguous matches return `ambiguous_selector` with candidates; add `index`, a relative selector (`parent`, `child`, `ancestor`, `descendant`, `sibling`) or `ref`.
- **Token efficiency:** use `ui.dump(mode="compact")` / `ui.observe(compact=True, limit=...)`; request only needed perception (`accessibility`, `screenshot`, `ocr="auto"`); use `ui.diff` instead of full dumps.
- **Waiting:** prefer `ui.wait_changed`, `ui.wait_stable`, `ui.wait_appeared`, `ui.wait_disappeared`, `ui.wait_package` and event subscriptions over fixed sleeps. `ui.wait` is event-driven with polling fallback.
- **Backends:** Accessibility is preferred for UI; ADB (via local adb server) for shell/key events/screencap fallback/recording/logcat/settings; Shizuku only with explicit authorization; ML Kit on-device OCR for zh/en/ja. Tools report `backend` and fail truthfully when a backend is unavailable.
- **Batching and automation:** `tools.batch` reduces Broadcast overhead; `workflow.*` stores declarative JSON/YAML and executes through the same tools. Mutating tools are not blindly retried; only read-only idempotent tools may use workflow `retries`.
- **Safety and limits:** keep `targetPackage` on UI actions when targeting a specific app. Never bypass `FLAG_SECURE`, protected content, permission dialogs, or Android confirmation UIs. Clipboard reads are restricted in background on Android 10+. Install sessions may require user confirmation. Schedules are process-local and subject to Android background/Doze limits. Large images/videos are file references; download with `file.read_chunk` (SDK `download_file`/`download_media`).
- **No MCP / no cloud:** the Python and TypeScript SDKs speak the bridge Broadcast protocol (or optional opt-in loopback JSON server). No network server is required.

## Token-Saving Pattern

1. `ui.observe(compact=True)` once (add `screenshot=True, annotations=True` only when visual grounding is needed).
2. Act with `ref` + `frameId` (or a unique selector).
3. Reuse `ui.diff` / `wait_changed` for confirmation; avoid full tree dumps after every action.
4. Use `tools.batch` for independent reads; use `workflow.run` for multi-step repeated sequences and poll `workflow.status`.
5. Download large media via file references instead of asking for inline Base64.
