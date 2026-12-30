# codex-android (Python SDK)

Zero-dependency client for the local Codex Android Bridge.

```python
from codex_android import AndroidBridge

phone = AndroidBridge()  # uses `adb shell am broadcast ...`
screen = phone.ui.observe(accessibility=True, screenshot=True, annotations=True, compact=True)
phone.ui.click(ref="e2", frame_id=screen.frame_id)
phone.download_media(screen, "/tmp/screen.png")
phone.close()
```

- `AndroidBridge(serial="127.0.0.1:5555", adb_path="adb", timeout=65)`
- Optional loopback transport: `AndroidBridge(local_port=..., local_token=...)`
- Dynamic namespaces: `phone.ui.*`, `phone.screen.*`, `phone.file.*`, `phone.workflow.*`, `phone.event.*`, `phone.tools.batch`, ...
- Helpers: `list_tools`, `capabilities`, `health`, `stats`, `batch`, `subscribe_events`, `run_workflow`, `wait_workflow`, `download_file`, `upload_file`, `download_media`, `save_screenshot`.
- Structured exceptions: `StaleFrameError`, `StaleReferenceError`, `AmbiguousSelectorError`, `BackendUnavailableError`, `TimeoutError`, ...
- CLI: `python3 -m codex_android tools|call|observe|file-get|file-put|workflow-run|ping|capabilities|health|stats`

Run tests: `python3 -m unittest discover -s tests -v` from `sdk/python`.
See also `docs/SDK.md` at repo root.
