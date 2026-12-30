# Codex Android Bridge

Local-first, verifiable Android Computer Use Runtime for Codex running in a Termux Ubuntu environment. It is **not** an independent AI chat client and does **not** implement an MCP server.

Runtime path:

```text
Termux Ubuntu -> phone_adb.sh -> Ubuntu /usr/bin/adb -> adbd on 127.0.0.1:5555
  -> shell-protected com.kaori.codex bridge -> Android APIs / Accessibility / Shizuku / ADB server
```

The exported bridge receiver remains protected by `android.permission.DUMP`, so ordinary third-party apps cannot invoke it. The APK itself stays an ordinary Android UID; a broadcast from ADB shell does not transfer shell UID 2000 to app code. `phone_adb.sh` continues to start the Ubuntu ADB server on `127.0.0.1:5037` and connect `127.0.0.1:5555`; the app can then use `adb.status` and `adb.shell`.

## What Is Included

- **Modular tool registry**: 155 tools declared in one JSON catalog (`app/src/main/assets/tool-catalog.json`) with JSON Schema, defaults, ranges, backends, SDK/capability metadata, timeout, mutability, cancellation and idempotency. `docs/TOOLS.md` and `skills/android-control/references/tools.md` are generated from it.
- **Unified backward-compatible protocol**: flat envelope (`ok`, `requestId`, `protocolVersion`, `tool`, `executed`, `verified`, `durationMs`, `backend`, `frameId`, `errorCode`, `status`) added to legacy fields. Existing `op=ping/tools/trace/tool` broadcasts and `arg64.*` arguments remain supported; `argsJson64`/`args64` are added.
- **Execution control**: lane-based queue (serialized UI writes, serialized other writes, bounded read concurrency, async lane), request idempotency/conflict detection, cooperative cancellation (`bridge.cancel`), per-tool timeout with `outcomeUnknown` on uncertain side effects, `tools.batch`, and `bridge.stats` telemetry.
- **UI element references**: `e1`, `e2` refs tied to `frameId`/window/package/rotation/bounds/fingerprint; stale refs fail with `stale_reference` instead of clicking the wrong node. No long-lived `AccessibilityNodeInfo` retention.
- **Compact UI dumps and selectors**: `ui.dump` modes `full`, `compact`, `interactive`, `tree`, `diff`; filtering, depth/result limits, pagination, field selection. Legacy text/description/resource/class selectors, structured JSON AND/OR/NOT/relative selectors and an XPath subset. Tools: `ui.find`, `ui.find_all`, `ui.exists`, `ui.get_element`, `ui.get_attribute`, `ui.count`, `ui.scroll_to`.
- **Unified observation**: `ui.observe` returns foreground/window info, accessibility tree/refs, screenshot file reference, OCR (`auto` uses Accessibility first), Set-of-Marks annotation preview, rotation/coordinate mapping, `frameId`, `windowId`, timestamp and fingerprint. Same-frame screenshot/OCR caches avoid duplicate capture and detect inconsistent captures.
- **Events and smart waits**: Accessibility event bus with bounded buffers, subscriptions, filtering, debounce/merge, long-poll (`event.subscribe/poll/unsubscribe`); event-driven waits `ui.wait`, `ui.wait_changed`, `ui.wait_stable`, `ui.wait_appeared`, `ui.wait_disappeared`, `ui.wait_package`, and `ui.diff`.
- **Local workflow engine**: stored JSON/YAML workflows executed by the bridge through normal tools (no LLM/network): variables/interpolation, conditions/branches, finite loops, set/assert, step timeout/retry/onError, step output references, pause/resume/cancel, structured status/results, save/list/get/update/delete/validate/run/status/schedule/unschedule/import/export.
- **Screen/media**: `screen.capture/crop/thumbnail/info/diff` (PNG/JPEG/WebP, regions, resizing, quality, annotations, cache, file refs), `screen.record_start/stop/status` via ADB `screenrecord`, `screen.stream_start/stop/status` via a token-protected loopback-only MJPEG-like socket (never Broadcast frames, no external port by default).
- **System management**: app list/info/current/activities/launch/stop/restart/install/uninstall/open URL/start activity/clear cache/data; file list/stat/exists/search/copy/move/rename/mkdir/hash/read_text/write_text/compress/extract plus existing chunked transfers/backups; device storage/memory/CPU/thermal/uptime/system/permissions; network status/interfaces/Wi-Fi/connectivity; logcat query/subscribe/poll/unsubscribe; display info/rotation/brightness/density/resolution; clipboard read/write/clear; navigation and Unicode text input tools.
- **SDKs**: dependency-free Python SDK (`sdk/python`) and TypeScript SDK (`sdk/typescript`) for Broadcast ADB calls and optional loopback JSON transport, discovery, typed dynamic tool calls, chunked files/media, events, batching, workflows and structured errors.
- **Agent Skill**: `skills/android-control/` with quick start, generated tool reference, recipes, error recovery and runnable scripts.
- **Lightweight Android dashboard**: tool browser/test runner, UI/annotated screenshot preview, workflow editor/list/run/status, schedules, recording/streaming and stats.

Excluded by design: no MCP server/registration, no game-specific automation features, no separate permission approval/audit system, no root/cloud dependency. Existing OCR, template matching, multi-gesture, file transaction backups, `frameId`, `targetPackage`, DUMP gate and operation verification semantics are preserved.

## Build

Requirements: JDK 17+, Android SDK platform 36/build-tools 36 (GitHub workflow installs them), network only for Gradle dependency resolution.

```sh
chmod +x gradlew
./gradlew --no-daemon :app:assembleDebug
# APK: app/build/outputs/apk/debug/app-debug.apk
```

If `JAVA_HOME` points at a JRE-only install, use a JDK and export `ANDROID_HOME`. Existing debug keystore workflow (`.github/workflows/release-debug-apk.yml`) is unchanged.

## Install & Use (Termux Ubuntu)

1. Build/install the debug APK (`adb install -r app-debug.apk`).
2. Open the **Codex** app once, enable its Accessibility service, allow notifications and (if needed) install permissions.
3. From Termux Ubuntu, connect ADB (`phone_adb.sh` or `adb connect 127.0.0.1:5555`).
4. Check the bridge:

```sh
PYTHONPATH=sdk/python python3 skills/android-control/scripts/check_bridge.py
PYTHONPATH=sdk/python python3 skills/android-control/scripts/bridge_tools.py --category ui
```

5. Python example:

```python
from codex_android import AndroidBridge

phone = AndroidBridge()
screen = phone.ui.observe(accessibility=True, screenshot=True, annotations=True, compact=True)
phone.ui.click(ref="e2", frame_id=screen.frame_id)
phone.ui.wait_stable(stable_ms=300, timeout_ms=3000)
phone.close()
```

Raw Broadcast example (legacy-compatible):

```sh
adb shell am broadcast -a com.kaori.codex.CODEX_BRIDGE --es op tool --es tool ui.dump \
  --es requestId demo-1 --es arg64.mode Y29tcGFjdA==
```

## Documentation

- [Architecture](docs/ARCHITECTURE.md)
- [Protocol & compatibility envelope](docs/PROTOCOL.md)
- [Generated tool reference (155 tools)](docs/TOOLS.md)
- [Error codes](docs/ERRORS.md)
- [Workflow tutorial](docs/WORKFLOWS.md)
- [Python/TypeScript SDKs](docs/SDK.md)
- [Android version/backend matrix & restrictions](docs/COMPATIBILITY.md)
- [Testing](docs/TESTING.md)
- [Benchmarks](docs/BENCHMARKS.md)
- [Agent Skills usage](skills/android-control/SKILL.md)

## Tests & Benchmarks

```sh
./gradlew --no-daemon :app:testDebugUnitTest        # JVM unit tests
cd sdk/python && python3 -m unittest discover -s tests -v
python3 scripts/generate_docs.py --check            # catalog/docs consistency
python3 benchmarks/run_device_bench.py --help       # run against a real device
```

## License / Attribution

Implementation follows the repository's existing Kotlin/Android structure. Reference project ideas (uiautomator2, Appium, Maestro, mobile-mcp, mobilerun, scrcpy, midscene, Airtest, Open-AutoGLM) informed interface design without adding new dependencies or copying code.

## Preserved Visual / Game Automation and Verification Behaviors

- `ui.ocr` captures one in-memory frame through AccessibilityService; `language=zh|en|ja`, normalized `left/top/right/bottom` region and `maxDimension` bound OCR work. Coordinates use the current `display` coordinate space; `sourceImage`, `cropRect`, `analysisSize`, `scale`, `offset`, `displaySize`, `rotation`, `windowInsets` and `reportedMetrics` are returned.
- `frameId` remains short-lived metadata only. Gestures using it are rejected after rotation, viewport, foreground-package, window/fingerprint, or TTL changes. Screenshots whose pixels cannot be mapped to the gesture display are rejected.
- Templates are stored with `file.write` or the chunked upload flow and matched with `ui.template_match`/`ui.template_tap` (`templatePath`); results include `matched`, `confidence`, normalized center, bounds and expiring `frameId`. Offline bounded grayscale template matching is retained without OpenCV.
- `ui.tap`, `ui.double_tap`, `ui.long_press`, `ui.swipe`, `ui.multi_gesture` accept normalized display/window coordinates; `verified` means requested post-action evidence was observed, not just dispatch success.
- `device.info` preserves raw `width`/`height` and adds `gestureWidth`/`gestureHeight`; verification requires visible state evidence, `executed=true` is dispatch completion, and already-present `expectedText` does not prove a transition.
- Screen pixels are analyzed in memory and released after each request (except the short-lived single-frame cache used for same-frame reuse); bridge requests remain behind the existing DUMP permission gate and optional `targetPackage` foreground checks.
