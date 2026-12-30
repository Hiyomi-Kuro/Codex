import { AndroidBridge } from "../sdk/typescript/src/index.js";

const phone = new AndroidBridge({ serial: "127.0.0.1:5555" });
const screen = await phone.call("ui.observe", {
  accessibility: true,
  screenshot: true,
  annotations: true,
  compact: true,
});
const annotatedPath = screen.get("annotations")?.get("path");
if (annotatedPath) {
  await phone.downloadFile(annotatedPath, "/tmp/codex-annotated.png");
}
try {
  await phone.call("ui.click", { ref: "e2", frame_id: screen.frame_id });
} finally {
  await phone.close();
}
