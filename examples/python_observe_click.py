"""Example: observe a compact annotated frame and click by element ref."""

from codex_android import AndroidBridge

with AndroidBridge() as phone:
    frame = phone.ui.observe(
        accessibility=True,
        screenshot=True,
        annotations=True,
        compact=True,
        max_dimension=1080,
    )
    print(frame.accessibility.text)
    if frame.annotations and frame.annotations != None:
        phone.download_media(frame, "/tmp/codex-annotated.png", path_key="path")
    click = phone.ui.click(ref="e2", frame_id=frame.frame_id)
    print("executed=", click.executed, "verified=", click.verified)
