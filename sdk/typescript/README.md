# codex-android-bridge (TypeScript SDK)

ESM Node 18+ client for the local Codex Android Bridge.

```ts
import { AndroidBridge } from "codex-android-bridge";

const phone = new AndroidBridge({ serial: "127.0.0.1:5555" });
const screen = await phone.call("ui.observe", {
  accessibility: true, screenshot: true, annotations: true, compact: true,
});
await phone.call("ui.click", { ref: "e2", frame_id: screen.frame_id });
await phone.close();
```

```sh
npm install && npm run build && npm test
```

Features mirror the Python SDK: Broadcast transport (`adb shell am broadcast`), optional `LocalServerTransport` (loopback JSON-lines + token), dynamic namespaces, chunked file/media helpers, batching, event subscriptions, workflow run/wait, structured errors and result key aliases (`frame_id` ↔ `frameId`).

See `docs/SDK.md` at repo root for details and limitations.
