from codex_android import AndroidBridge

phone = AndroidBridge()
screen = phone.ui.observe(accessibility=True, screenshot=True, annotations=True, compact=True)
print(screen.accessibility.text)
print("annotated screenshot:", screen.annotations.path)
phone.ui.click(ref="e2", frame_id=screen.frame_id)
phone.ui.wait_stable(stable_ms=300, timeout_ms=3000)
phone.close()
