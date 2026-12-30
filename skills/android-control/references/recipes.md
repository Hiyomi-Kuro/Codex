# Android Bridge Recipes

## 1. Observe once, act by ref, verify

```python
from codex_android import AndroidBridge

phone = AndroidBridge()
frame = phone.ui.observe(
    accessibility=True,
    screenshot=True,
    annotations=True,
    compact=True,
    target_package="com.android.settings",
)
# compact lines are in frame.accessibility.text; annotated image in frame.annotations.path
phone.ui.click(ref="e2", frame_id=frame.frame_id, target_package="com.android.settings")
after = phone.ui.observe(compact=True, target_package="com.android.settings")
print(after.accessibility.text)
```

## 2. Wait with events, not sleeps

```python
phone.ui.wait_package(package="com.android.settings", timeout_ms=8000)
phone.ui.wait_appeared(text="蓝牙", timeout_ms=5000, target_package="com.android.settings")
phone.ui.wait_stable(stable_ms=400, timeout_ms=5000)
with phone.subscribe_events("window_state,text,focus", package="com.android.settings") as sub:
    events = sub.poll(wait_ms=2000)
```

## 3. Selectors and list rows

```python
# Structured selector with relative parent/child matching
selector = {
    "className": {"contains": "LinearLayout"},
    "descendant": {"and": [
        {"text": {"contains": "蓝牙"}},
        {"checked": True},
    ]},
}
row = phone.ui.find(selector=selector, target_package="com.android.settings")
phone.ui.click(ref=row.ref, frame_id=row.frame_id)

# XPath subset and disambiguation
phone.ui.click(selector="//Button[@text='确定']", index=1)
```

## 4. Text input and keyboard edge cases

```python
phone.ui.input_text(ref="e4", frame_id=frame.frame_id, text="搜索词", clear=True)
# or replace_text / clear_text / select_text / submit / press_key
phone.ui.get_text(ref="e4", frame_id=frame.frame_id)
```

Unicode/emoji are sent through Accessibility `ACTION_SET_TEXT` (preferred). If the node rejects native input, check the returned error instead of assuming the text was written.

## 5. Drag/swipe and multi-gesture

```python
phone.ui.swipe(direction="up", duration_ms=400, target_package="com.example.app")
phone.ui.multi_gesture(strokes=[
    {"startX": 0.2, "startY": 0.8, "endX": 0.2, "endY": 0.2, "durationMs": 300},
    {"startX": 0.8, "startY": 0.8, "endX": 0.8, "endY": 0.2, "durationMs": 300},
], frame_id=frame.frame_id)
```

## 6. Declarative workflow

```yaml
name: open-bluetooth-settings
variables:
  target: 蓝牙

steps:
  - launch:
      package: com.android.settings
  - wait:
      text: ${target}
      timeoutMs: 5000
  - click:
      text: ${target}
  - assert:
      exists:
        text: 设备名称
  - screenshot:
      name: result
```

```python
created = phone.workflow.create(definition=open("workflow.yaml").read())
started = phone.workflow.run(id=created.id)
final = phone.wait_workflow(started.run_id, timeout=30)
```

Workflow `retries` are only valid for read-only idempotent tools. `workflow.schedule` is in-process and subject to Android background limits.

## 7. Files, screenshots and media

```python
shot = phone.screen.capture(format="png", max_dimension=1080)
phone.download_media(shot, "/tmp/screen.png")
phone.upload_file("inbox/apk-info.txt", "/tmp/apk-info.txt", overwrite=True)
phone.upload_file("apps/app.apk", "/tmp/app.apk", overwrite=True)
print(phone.file.list(path="screenshots", limit=20))
```

`file.write_begin/chunk/commit` handles <= 64 MiB uploads with SHA-256; files are confined to app-specific storage. ZIP extraction rejects path traversal.

## 8. Logs and diagnostics

```python
logs = phone.logcat.query(level="W", tag="ActivityManager", lines=100)
err = phone.workflow.create(definition="name: bad\nsteps: []")
print(phone.bridge.health(), phone.bridge.stats())
```

## 9. Optional loopback transport (high-frequency calls)

```python
started = phone.bridge.server_start()
phone.close()
fast = AndroidBridge(local_port=started.port, local_token=started.token)
# In Termux Ubuntu first: adb forward tcp:<started.port> tcp:<started.port>
```

`bridge.server_start` binds only `127.0.0.1` and requires the random token; stop with `bridge.server_stop`. This is opt-in and does not replace the Broadcast path.
