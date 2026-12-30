# Android Version, Backend and Capability Compatibility

## Backends

| Backend | Used for | Requirements / limits |
| --- | --- | --- |
| Accessibility (`accessibility`) | UI snapshots/selectors/actions/gestures/global actions, ref validation, events, accessibility screenshots | Codex Accessibility service enabled; screenshot API 30+; gestures/global actions best-effort and verified via post-action state |
| ADB (`adb`) | `adb.shell`, screencap fallback, keyevent fallback, force-stop/pm clear, screenrecord, logcat, settings rotation/brightness, `pidof` | Local ADB server reachable on `127.0.0.1:5037` with device `127.0.0.1:5555`; shell restrictions apply; no root |
| Android APIs (`android`) | PackageManager, Intents, display/window metrics, memory/storage, network, clipboard, battery/thermal | Normal app UID permissions; Android background/service restrictions apply |
| ML Kit (`mlkit`) | On-device OCR zh/en/ja | Bundled models; API 30+ capture frame |
| Storage (`storage`) | App-specific files, backups, chunked transfer, media files, SAF picker | App-private `filesDir`; 64 MiB upload/file limit, 32 KiB broadcast chunks, 256 MiB chunked media read, canonical path containment |
| Shizuku (`shizuku`) | Confirmed shell execution, status/auth request | Shizuku installed/running/authorized by user; requires `confirmed=true` for `shizuku.shell` |
| PackageInstaller (`package_installer`) | `app.install` + `app.install_status` | `REQUEST_INSTALL_PACKAGES`; Android confirmation UI may appear; streaming from app storage |
| Workflow (`workflow`) | Local JSON/YAML automation, persistence, in-process scheduler | Process-local runs/schedules; background/Doze may delay/drop schedules |

## Android Version Notes

| Feature | API requirement |
| --- | --- |
| Accessibility screenshots (`ui.ocr`, `ui.template_*`, `ui.observe` screenshot, `screen.capture` Accessibility path) | Android 11 / API 30+; older devices can use ADB `screencap` fallback for `screen.capture`/`ui.observe` (OCR still needs a supported capture path and `CodexOcr` enforces API 30+ for direct OCR) |
| `ui.dismiss_notifications` | Android 12 / API 31+ (`GLOBAL_ACTION_DISMISS_NOTIFICATION_SHADE`) |
| `ui.lock_screen` | Android 9 / API 28+ |
| `app.install` PackageInstaller | Android 5+ (API 21+), target app requires system confirmation; `setRequireUserAction` API 31+ |
| `file.export_media` | Android 10 / API 29+ (MediaStore downloads) |
| `powerManager.currentThermalStatus` | Android 10 / API 29+; thermal headroom API 30+; battery temperature fallback on older |
| `display.set_rotation` / `display.set_brightness` | Uses ADB `settings put`; actual system behavior varies by OEM/Android |
| `screen.record_start/stop` | ADB `screenrecord` (Android 4.4+); max duration 300 s; no audio; secure surfaces are recorded black/blocked per system policy |
| Clipboard background read | Android 10+ restricts background apps; returns `restricted`/empty truthfully, never cached data |
| Package visibility (`app.list` labels) | Android 11+ package visibility queries may limit third-party app details unless `<queries>`/permissions allow |
| Wi-Fi SSID/BSSID | Often redacted unless location/foreground requirements are met; response marks `ssidRedacted` and never invents values |

## System Restrictions (Never Bypassed)

- `FLAG_SECURE` / protected surfaces are not bypassed by Accessibility screenshots, ADB `screencap`, or `screenrecord`; they can appear black/empty.
- Screen recording/streaming uses system-supported ADB/Accessibility capture; no hidden MediaProjection consent bypass. `screen.record_*` needs a reachable ADB server.
- `screen.stream_*` binds `127.0.0.1` only, requires a random token, and is opt-in; use `adb forward` from Termux Ubuntu. It never opens external interfaces by default and never sends frames over Broadcast.
- `app.stop`, `app.clear_cache`, `app.clear_data`, `display.set_*`, `logcat.*` need ADB; `app.clear_data` requires `confirm=true` and refuses clearing the bridge app itself. `app.stop` refuses self-stop.
- `app.uninstall`, `app.install`, `app.clear_data` etc. may still require Android/ OEM confirmation or fail with truthful backend errors.
- Background activity starts may be blocked by Android 10+; `app.launch`/`app.start_activity` report dispatch vs verified foreground separately.
- Clipboard access, Wi-Fi details, location, notification access, Shizuku authorization and accessibility enabling are user-controlled.
- Workflows/schedules are in-process only: process death marks persisted running runs `interrupted`; exact timing is not guaranteed under Doze/background limits. No promise of resuming after reboot.
- File operations are confined to app-specific storage; user-selected files require SAF (`file.pick`/`file.save`); no root filesystem access.
- No MCP server or external network service; no root dependency; no cloud dependency.

## Verified vs Environment-Limited

The repository environment used for this implementation has no attached real Android device/emulator, so:
- APK build, JVM unit tests, Python SDK tests, catalog/doc generation and static checks can be verified locally.
- Instrumentation tests are provided under `app/src/androidTest` and can be run on a device/emulator with ADB: `./gradlew connectedDebugAndroidTest`.
- Hardware/backend behavior (Accessibility screenshots, OCR ML Kit, template matching gestures, Shizuku, screenrecord, PackageInstaller UI, loopback stream over real adb forward) requires a real device to validate end-to-end; the code reports backend/SDK errors truthfully instead of faking results.
